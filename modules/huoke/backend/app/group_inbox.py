"""Owner-only group selection and durable inbox. The web process has no bot credentials."""
import hashlib
import json
import secrets
import time
from typing import Annotated, Literal, get_args
from datetime import datetime, timedelta, timezone

from fastapi import Depends, HTTPException
from pydantic import Field
from sqlalchemy import JSON, Float, String, func, select, text
from sqlalchemy.orm import Mapped, mapped_column

from .db import Base, Session, event, now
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


def notification_key(kind, target, recipient, channel='telegram'):
    raw = json.dumps([kind, target, recipient, channel], ensure_ascii=False)
    return hashlib.sha256(raw.encode()).hexdigest()


ReaderPlatform = Literal['qq', 'wechat', 'telegram_reader']
READER_PLATFORMS = get_args(ReaderPlatform)
HEARTBEAT_TTL = timedelta(seconds=120)


class Selection(Strict):
    platform: ReaderPlatform
    version: int
    groups: list[str] = Field(max_length=500)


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
                    groups={}, selected=[], version=0, stats={})
    online = timestamp - datetime.fromisoformat(row.checked) < HEARTBEAT_TTL
    return dict(device_id=row.cursors['_device'], online=online, checked=row.checked,
                status=row.status if online else '本机采集器离线', groups=row.groups,
                selected=row.selected, version=row.version, stats={})


class PrivateChat(Strict):
    chat_id: str = Field(pattern=r'^[1-9][0-9]{0,15}$')


class PairCode(Strict):
    code: str = Field(pattern=r'^[0-9]{8}$')


def register_groups(app, reviewer):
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
                matched.with_only_columns(Inbox.platform, Inbox.sender).distinct().subquery()))
            total = s.scalar(select(func.count(Inbox.lead_id)))
            leads = [dict(platform=m.platform, room=m.name, sender=m.sender, label=m.label,
                          published=m.published, state=m.state, reason=m.reason,
                          evidence=m.evidence, lead_id=m.lead_id)
                     for m in s.scalars(matched.order_by(Inbox.lead_id.desc()).offset((page-1)*100).limit(100))]
            return dict(sources=sources, counts=counts, leads=leads, page=page, total=total, customers=customers)

    @app.post('/api/groups')
    def choose(data: Selection, actor=Depends(reviewer)):
        with Session.begin() as s:
            if s.get_bind().dialect.name == 'sqlite':
                s.execute(text('BEGIN IMMEDIATE'))
            b = bridge(s, data.platform)
            if not b.cursors.get('_device') or b.version != data.version or not set(data.groups).issubset(b.groups):
                raise HTTPException(409, '群列表已更新，请刷新后重选')
            b.selected = sorted(set(data.groups))
            b.version += 1
            event(s, 'group_selection', b.name, count=len(b.selected))
            return {'version': b.version}
