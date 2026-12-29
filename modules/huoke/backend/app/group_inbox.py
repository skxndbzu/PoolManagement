"""Owner-only group selection and durable inbox. The web process has no bot credentials."""
import hashlib
import json
import secrets
import time
from typing import Annotated, Literal, get_args
from datetime import datetime, timedelta, timezone

from fastapi import Depends, HTTPException, Response
from pydantic import Field, StrictBool, model_validator
from sqlalchemy import JSON, Float, String, func, select, text
from sqlalchemy.orm import Mapped, mapped_column

from .db import Base, Session, event, now
from .group_credentials import (RESET_NOTICE, credential_status, lock_credentials,
                                rotate_credential)
from .schemas import Strict


class Bridge(Base):
    __tablename__ = 'group_bridges'
    name: Mapped[str] = mapped_column(primary_key=True)
    account: Mapped[str] = mapped_column(default='')
    groups: Mapped[dict] = mapped_column(JSON, default=dict)
    selected: Mapped[list] = mapped_column(JSON, default=list)
    cursors: Mapped[dict] = mapped_column(JSON, default=dict)
    version: Mapped[int] = mapped_column(default=1)
    status: Mapped[str] = mapped_column(default='等待采集服务')
    checked: Mapped[str] = mapped_column(default=now)


class Inbox(Base):
    __tablename__ = 'group_inbox'
    key: Mapped[str] = mapped_column(primary_key=True)
    platform: Mapped[str]
    account: Mapped[str]
    room: Mapped[str]
    name: Mapped[str]
    sender: Mapped[str]
    label: Mapped[str]
    body: Mapped[str]
    published: Mapped[str]
    received: Mapped[str] = mapped_column(default=now, index=True)
    state: Mapped[str] = mapped_column(default='pending', index=True)
    lead_id: Mapped[int | None] = mapped_column(nullable=True)
    reason: Mapped[str] = mapped_column(default='')
    evidence: Mapped[str] = mapped_column(default='')
    retry_at: Mapped[float] = mapped_column(default=0)


class ReplyLink(Base):
    __tablename__ = 'group_reply_links'
    key: Mapped[str] = mapped_column(primary_key=True)
    parent: Mapped[str]


class GroupGap(Base):
    __tablename__ = 'group_gaps'
    key: Mapped[str] = mapped_column(primary_key=True)
    device: Mapped[str]
    platform: Mapped[str]
    account: Mapped[str]
    room: Mapped[str]
    observed: Mapped[str]
    previous_observed: Mapped[str | None] = mapped_column(nullable=True)
    reason: Mapped[str]
    previous_rows: Mapped[int]
    current_rows: Mapped[int]
    legacy_baseline: Mapped[bool] = mapped_column(default=False)
    received: Mapped[str] = mapped_column(default=now, index=True)


class GroupNotification(Base):
    __tablename__ = 'group_notifications'
    id: Mapped[int] = mapped_column(primary_key=True)
    key: Mapped[str] = mapped_column(String(64), unique=True, index=True)
    kind: Mapped[str] = mapped_column(String(16), index=True)
    lead_id: Mapped[int | None] = mapped_column(nullable=True, index=True)
    channel: Mapped[str] = mapped_column(String(16), default='telegram')
    recipient: Mapped[str] = mapped_column(String(64), default='')
    status: Mapped[str] = mapped_column(String(16), default='pending', index=True)
    attempts: Mapped[int] = mapped_column(default=0)
    retry_at: Mapped[float] = mapped_column(Float, default=0)
    created_at: Mapped[str] = mapped_column(default=now)
    accepted_at: Mapped[str] = mapped_column(default='')
    confirmed_at: Mapped[str] = mapped_column(default='')
    last_error: Mapped[str] = mapped_column(String(64), default='')
    payload: Mapped[dict] = mapped_column(JSON, default=dict)


class GroupSwitch(Base):
    __tablename__ = 'group_switches'
    name: Mapped[str] = mapped_column(String(16), primary_key=True)
    enabled: Mapped[bool] = mapped_column(default=False)
    updated_at: Mapped[str] = mapped_column(default=now)


SWITCHES = ('ai', 'notify', 'read')
DEFAULT_SWITCHES = {'read': True}

def switch_enabled(s, name):
    row = s.get(GroupSwitch, name)
    return bool(row.enabled) if row is not None else DEFAULT_SWITCHES.get(name, False)


def notification_key(kind, target, recipient, channel='telegram'):
    raw = json.dumps([kind, target, recipient, channel], ensure_ascii=False)
    return hashlib.sha256(raw.encode()).hexdigest()


def ensure_selection_epochs(source):
    """Give every selected room an opaque generation token.

    The token changes whenever a room is deselected and later selected again.
    Tokens for rooms that stay selected across unrelated changes are preserved.
    """
    selected = [room for room in source.selected if room in source.groups]
    cursors = dict(source.cursors or {})
    existing = cursors.get('selection_epochs')
    existing = existing if isinstance(existing, dict) else {}
    epochs = {}
    for room in selected:
        token = existing.get(room)
        epochs[room] = token if isinstance(token, str) and token else secrets.token_hex(12)
    if epochs != existing:
        cursors['selection_epochs'] = epochs
        source.cursors = cursors
    return epochs


ReaderPlatform = Literal['qq', 'wechat', 'telegram_reader']
READER_PLATFORMS = get_args(ReaderPlatform)
STABLE_SENDER_PLATFORMS = frozenset({'telegram_reader'})
HEARTBEAT_TTL = timedelta(seconds=120)


class Selection(Strict):
    platform: ReaderPlatform
    version: int
    groups: list[str] = Field(max_length=500)


class Switches(Strict):
    ai: StrictBool | None = None
    notify: StrictBool | None = None
    read: StrictBool | None = None

    @model_validator(mode='after')
    def at_least_one(self):
        if self.ai is None and self.notify is None and self.read is None:
            raise ValueError('at least one switch is required')
        return self


class DeviceReset(Strict):
    platform: ReaderPlatform
    version: int


def bridge(s, name):
    row = s.scalar(select(Bridge).filter_by(name=name).with_for_update())
    if row is None:
        row = Bridge(name=name)
        s.add(row)
        s.flush()
    return row


def reader_status(row, timestamp):
    if row is None or not row.cursors.get('_device'):
        return dict(device_id='', online=False, checked='', status='等待本机采集器上报',
                    groups={}, selected=[], version=0, stats={}, health={},
                    binding_mode='unknown', bound_rooms=[], account='')
    online = timestamp - datetime.fromisoformat(row.checked) < HEARTBEAT_TTL
    health = row.cursors.get('health') if isinstance(row.cursors.get('health'), dict) else {}
    return dict(device_id=row.cursors['_device'], online=online, checked=row.checked,
                status=row.status if online else '本机采集器离线', groups=row.groups,
                selected=row.selected, version=row.version, stats={},
                health=health.get('rooms', {}), binding_mode=health.get('binding_mode', 'unknown'),
                bound_rooms=health.get('bound_rooms', []), account=row.account)


class PrivateChat(Strict):
    chat_id: str = Field(pattern=r'^[1-9][0-9]{0,15}$')


class PairCode(Strict):
    code: str = Field(pattern=r'^[0-9]{8}$')


def register_groups(app, reviewer):
    @app.post('/api/groups/switches')
    def set_switches(data: Switches, actor=Depends(reviewer)):
        with Session.begin() as s:
            for name in SWITCHES:
                value = getattr(data, name)
                if value is None:
                    continue
                row = s.get(GroupSwitch, name)
                if row is None:
                    row = GroupSwitch(name=name, enabled=value)
                    s.add(row)
                else:
                    row.enabled, row.updated_at = value, now()
                event(s, 'group_switch', name, enabled=value)
            s.flush()
            result = {name: switch_enabled(s, name) for name in SWITCHES}
        return result

    @app.post('/api/groups/notifications/{notice_id}/confirm')
    def confirm_notification(notice_id: int, actor=Depends(reviewer)):
        with Session.begin() as s:
            notice = s.get(GroupNotification, notice_id)
            if notice is None:
                raise HTTPException(404, '通知不存在')
            if notice.status != 'sent':
                raise HTTPException(409, '只有平台已接受的通知可以确认收到')
            if not notice.confirmed_at:
                notice.confirmed_at = now()
                event(s, 'group_notification_confirmed', str(notice.id), notification_kind=notice.kind)
            return {'confirmed_at': notice.confirmed_at}

    @app.post('/api/groups/telegram/challenge')
    def challenge(data: PrivateChat, actor=Depends(reviewer)):
        with Session.begin() as s:
            b = bridge(s, 'telegram')
            if b.account:
                raise HTTPException(409, '私聊已绑定')
            if time.time() < b.cursors.get('requested', 0) + 60:
                raise HTTPException(429, '请稍候一分钟再申请')
            b.cursors = dict(target=data.chat_id, requested=time.time(), delivery='queued')
        return {'status': 'queued'}

    @app.post('/api/groups/telegram/confirm')
    def confirm(data: PairCode, actor=Depends(reviewer)):
        with Session.begin() as s:
            b = bridge(s, 'telegram')
            c = b.cursors
            if b.account or not c.get('target') or c.get('expires', 0) <= time.time() or c.get('tries', 0) >= 5:
                raise HTTPException(409, '请重新申请绑定码')
            valid = secrets.compare_digest(hashlib.sha256(data.code.encode()).hexdigest(), c.get('digest',''))
            if valid:
                b.account, b.cursors = c['target'], {}
                event(s, 'telegram_paired')
            else:
                b.cursors = {**c, 'tries': c.get('tries',0) + 1}
        if not valid:
            raise HTTPException(400, '绑定码不匹配')
        return {'status': 'paired'}

    @app.post('/api/groups/telegram')
    def telegram_link(data: Strict, actor=Depends(reviewer)):
        with Session.begin() as s:
            b = bridge(s, 'telegram')
            if b.account:
                raise HTTPException(409, '机器人已绑定')
            code = secrets.token_urlsafe(24)
            b.cursors = {'hash': hashlib.sha256(code.encode()).hexdigest(), 'expires': time.time() + 600}
            event(s, 'telegram_link_requested')
        return {'link': 'https://t.me/bluebirdTower_bot?start=' + code}

    @app.get('/api/groups')
    def dashboard(page: Annotated[int, Field(ge=1, le=10000000)] = 1, actor=Depends(reviewer)):
        with Session() as s:
            rows = {row.name: row for row in s.scalars(select(Bridge))}
            timestamp = datetime.now(timezone.utc)
            sources = {name: reader_status(rows.get(name), timestamp) for name in READER_PLATFORMS}
            for name in ('ai', 'telegram'):
                if row := rows.get(name):
                    sources[name] = dict(status=row.status, checked=row.checked)
            counts = dict(s.execute(select(Inbox.state, func.count()).group_by(Inbox.state)).all())
            if tg := rows.get('telegram'):
                sources['telegram'].update(bound=bool(tg.account), challenge=tg.cursors.get('delivery'),
                                           report=tg.cursors.get('report_status'))
            china = timezone(timedelta(hours=8))
            midnight = timestamp.astimezone(china).replace(hour=0, minute=0, second=0, microsecond=0)
            pending = Inbox.state.in_(['pending', 'analyzing'])
            for name in READER_PLATFORMS:
                if not sources[name]['selected']:
                    continue
                b = rows[name]
                stats = s.execute(select(Inbox.room,
                    func.count().filter(Inbox.received >= midnight.astimezone(timezone.utc).isoformat()),
                    func.count().filter(pending), func.min(Inbox.received).filter(pending),
                    func.count(Inbox.lead_id)).where(Inbox.platform == b.name, Inbox.account == b.account,
                        Inbox.room.in_(b.selected)).group_by(Inbox.room))
                sources[name]['stats'] = {room: dict(today=n, pending=p, oldest=t, leads=l)
                                          for room, n, p, t, l in stats}
                gaps = s.execute(select(GroupGap.room, func.count(), func.max(GroupGap.observed))
                                 .where(GroupGap.platform == b.name, GroupGap.account == b.account,
                                        GroupGap.room.in_(b.selected))
                                 .group_by(GroupGap.room))
                sources[name]['gaps'] = {room: dict(count=n, last=last) for room, n, last in gaps}
            matched = select(Inbox).where(Inbox.lead_id.is_not(None))
            customers = s.scalar(select(func.count()).select_from(
                matched.where(Inbox.platform.in_(STABLE_SENDER_PLATFORMS))
                .with_only_columns(Inbox.platform, Inbox.sender).distinct().subquery()))
            unverified_leads = s.scalar(select(func.count()).select_from(
                matched.where(Inbox.platform.notin_(STABLE_SENDER_PLATFORMS)).subquery()))
            total = s.scalar(select(func.count(Inbox.lead_id)))
            lead_rows = list(s.scalars(matched.order_by(Inbox.lead_id.desc()).offset((page-1)*100).limit(100)))
            notices = {}
            if lead_rows:
                lead_ids = [m.lead_id for m in lead_rows]
                for notice in s.scalars(select(GroupNotification).where(
                        GroupNotification.lead_id.in_(lead_ids)).order_by(GroupNotification.id)):
                    notices[notice.lead_id] = notice
            leads = []
            for m in lead_rows:
                item = dict(platform=m.platform, room=m.name, sender=m.sender, label=m.label,
                            sender_verified=m.platform in STABLE_SENDER_PLATFORMS,
                            published=m.published, state=m.state, reason=m.reason,
                            evidence=m.evidence, lead_id=m.lead_id)
                notice = notices.get(m.lead_id)
                item['notification'] = None if notice is None else dict(
                    id=notice.id, status=notice.status, attempts=notice.attempts,
                    accepted_at=notice.accepted_at, confirmed_at=notice.confirmed_at,
                    retry_at=notice.retry_at)
                leads.append(item)
            notice_counts = dict(s.execute(select(GroupNotification.status, func.count())
                                  .group_by(GroupNotification.status)).all())
            unconfirmed = s.scalar(select(func.count(GroupNotification.id)).where(
                GroupNotification.kind == 'lead', GroupNotification.status == 'sent',
                GroupNotification.accepted_at != '', GroupNotification.confirmed_at == '')) or 0
            notifications = {status: notice_counts.get(status, 0)
                             for status in ('blocked', 'pending', 'sending', 'sent', 'unknown', 'rejected')}
            notifications['unconfirmed'] = unconfirmed
            switches = {name: switch_enabled(s, name) for name in SWITCHES}
            return dict(sources=sources, counts=counts, leads=leads, page=page, total=total,
                        customers=customers, unverified_leads=unverified_leads,
                        notifications=notifications, switches=switches,
                        collector=credential_status(s))

    @app.post('/api/groups/device/reset')
    def reset_device(data: DeviceReset, response: Response, actor=Depends(reviewer)):
        with Session.begin() as s:
            lock_credentials(s)
            b = bridge(s, data.platform)
            if not b.cursors.get('_device'):
                raise HTTPException(409, '当前没有已绑定设备')
            if b.version != data.version:
                raise HTTPException(409, '群列表已更新，请刷新后再解除设备绑定')
            old_device, old_account = b.cursors.get('_device'), b.account
            credential = rotate_credential(s, actor, reason='device_reset', notice=RESET_NOTICE)
            b.cursors, b.account, b.groups, b.selected = {}, '', {}, []
            b.version += 1
            b.status = '等待本机采集器重新绑定'
            event(s, 'group_device_reset', b.name, device=old_device, account=old_account,
                  credential_version=credential['version'])
            result = {'version': b.version, 'credential': credential}
        # The one-time token must never be retained by a browser or proxy cache.
        response.headers['Cache-Control'] = 'no-store'
        return result

    @app.post('/api/groups')
    def choose(data: Selection, actor=Depends(reviewer)):
        with Session.begin() as s:
            if s.get_bind().dialect.name == 'sqlite':
                s.execute(text('BEGIN IMMEDIATE'))
            b = bridge(s, data.platform)
            if not b.cursors.get('_device') or b.version != data.version or not set(data.groups).issubset(b.groups):
                raise HTTPException(409, '群列表已更新，请刷新后重选')
            b.selected = sorted(set(data.groups))
            ensure_selection_epochs(b)
            b.version += 1
            event(s, 'group_selection', b.name, count=len(b.selected))
            return {'version': b.version}
