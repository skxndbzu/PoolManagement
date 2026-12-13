"""Owner-only group selection and durable inbox. The web process has no bot credentials."""
import base64
import hashlib
import secrets
import time
from pathlib import Path
from typing import Annotated, Literal
from datetime import datetime, timedelta, timezone

from fastapi import Depends, HTTPException
from pydantic import Field
from sqlalchemy import JSON, func, select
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


class Selection(Strict):
    platform: Literal['qq', 'wechat']
    version: int
    groups: list[str] = Field(max_length=500)
    page_sizes: dict[str, Annotated[int, Field(strict=True, ge=2, le=100)]] | None = None


def bridge(s, name):
    row = s.scalar(select(Bridge).filter_by(name=name).with_for_update())
    if row is None:
        row = Bridge(name=name)
        s.add(row)
        s.flush()
    return row


WX_LOGIN = Path('/run/wx-login')


def wechat_qr():
    images = sorted(WX_LOGIN.glob('login*.png'), key=lambda path: path.stat().st_mtime)
    if images and time.time() - images[-1].stat().st_mtime < 180:
        return base64.b64encode(images[-1].read_bytes()).decode()
    return ''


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

    @app.post('/api/groups/qq-login')
    def qq_login(data: Strict, actor=Depends(reviewer)):
        with Session.begin() as s:
            b = bridge(s, 'qq')
            if b.status != '等待 QQ 登录或连接' or not WX_LOGIN.is_dir():
                raise HTTPException(409, '请先检查 QQ 连接状态')
            if time.time() - b.cursors.get('_login', 0) < 10:
                raise HTTPException(429, '正在申请 QQ 登录码，请稍候')
            b.cursors = {**b.cursors, '_login': time.time()}
            (WX_LOGIN / 'qq-request').touch()
        return {'status': 'requested'}

    @app.post('/api/groups/wechat-login')
    def login(data: Strict, actor=Depends(reviewer)):
        with Session.begin() as s:
            b = bridge(s, 'wechat')
            if b.status != '等待微信扫码' or not WX_LOGIN.is_dir():
                raise HTTPException(409, '请先检查微信连接状态')
            if time.time() - b.cursors.get('_login', 0) < 60:
                raise HTTPException(429, '正在申请登录码，请稍候')
            b.cursors = {**b.cursors, '_login': time.time()}
            (WX_LOGIN / 'request').touch()
            event(s, 'wechat_login_requested')
        return {'status': 'requested'}

    @app.get('/api/groups')
    def dashboard(page: Annotated[int, Field(ge=1, le=10000000)] = 1, actor=Depends(reviewer)):
        with Session() as s:
            sources = {b.name: dict(status=b.status, checked=b.checked, groups=b.groups,
                                    selected=b.selected, version=b.version, page_sizes=b.cursors.get('_sizes', {}))
                       for b in s.scalars(select(Bridge))}
            counts = dict(s.execute(select(Inbox.state, func.count()).group_by(Inbox.state)).all())
            tg = s.get(Bridge, 'telegram')
            if tg:
                sources['telegram'].update(bound=bool(tg.account), challenge=tg.cursors.get('delivery'),
                                           report=tg.cursors.get('report_status'))
            china = timezone(timedelta(hours=8))
            midnight = datetime.now(china).replace(hour=0, minute=0, second=0, microsecond=0)
            pending = Inbox.state.in_(['pending', 'analyzing'])
            for b in s.scalars(select(Bridge).where(Bridge.name.in_(['qq', 'wechat']))):
                stats = s.execute(select(Inbox.room,
                    func.count().filter(Inbox.received >= midnight.astimezone(timezone.utc).isoformat()),
                    func.count().filter(pending), func.min(Inbox.received).filter(pending),
                    func.count(Inbox.lead_id)).where(Inbox.platform == b.name, Inbox.account == b.account,
                        Inbox.room.in_(b.selected)).group_by(Inbox.room))
                sources[b.name]['stats'] = {room: dict(today=n, pending=p, oldest=t, leads=l)
                                            for room,n,p,t,l in stats}
            matched = select(Inbox).where(Inbox.lead_id.is_not(None))
            customers = s.scalar(select(func.count()).select_from(
                matched.with_only_columns(Inbox.platform, Inbox.sender).distinct().subquery()))
            total = s.scalar(select(func.count(Inbox.lead_id)))
            leads = [dict(platform=m.platform, room=m.name, sender=m.sender, label=m.label,
                          published=m.published, state=m.state, reason=m.reason,
                          evidence=m.evidence, lead_id=m.lead_id)
                     for m in s.scalars(matched.order_by(Inbox.lead_id.desc()).offset((page-1)*100).limit(100))]
            qr = Path('/run/napcat-cache/qrcode.png')
            picture = ''
            if sources.get('qq', {}).get('status') == '等待 QQ 登录或连接' and qr.is_file():
                if time.time() - qr.stat().st_mtime < 130:
                    picture = base64.b64encode(qr.read_bytes()).decode()
            try:
                wx_qr = wechat_qr() if sources.get('wechat', {}).get('status') == '等待微信扫码' else ''
            except FileNotFoundError:
                wx_qr = ''
            return dict(sources=sources, counts=counts, leads=leads, page=page, total=total, customers=customers, qr=picture,
                        wx_qr=wx_qr, wx_failed=(WX_LOGIN / 'failed').exists())

    @app.post('/api/groups')
    def choose(data: Selection, actor=Depends(reviewer)):
        with Session.begin() as s:
            b = bridge(s, data.platform)
            if b.version != data.version or not set(data.groups).issubset(b.groups):
                raise HTTPException(409, '群列表已更新，请刷新后重选')
            if data.page_sizes is not None and not set(data.page_sizes).issubset(data.groups):
                raise HTTPException(422, '分页设置必须属于已选群聊')
            sizes = b.cursors.get('_sizes', {}) if data.page_sizes is None else data.page_sizes
            b.selected = sorted(set(data.groups))
            b.cursors = {k: v for k, v in b.cursors.items() if k in b.selected}
            if sizes:
                b.cursors = {**b.cursors, '_sizes': {k:v for k,v in sizes.items() if k in b.selected}}
            b.version += 1
            event(s, 'group_selection', b.name, count=len(b.selected))
            return {'version': b.version}
