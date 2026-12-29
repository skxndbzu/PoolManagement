"""Outbound-only collector protocol. Only an owner can change the selected rooms."""
import hashlib
import json
import re
import secrets
from datetime import timezone
from typing import Annotated, Literal

from fastapi import Depends, HTTPException, Request
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pydantic import AwareDatetime, Field, StrictBool, StringConstraints, ValidationError
from sqlalchemy import BigInteger, select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Mapped, mapped_column
from starlette.concurrency import run_in_threadpool

from .config import settings
from .db import Base, Session, event, now
from .group_credentials import active_credential, credential_allows, lock_credentials, token_hash
from .group_inbox import Bridge, GroupGap, Inbox, ReplyLink, bridge, ensure_selection_epochs, switch_enabled
from .schemas import Strict


class Checkpoint(Base):
    __tablename__ = 'group_collector_checkpoints'
    device: Mapped[str] = mapped_column(primary_key=True)
    platform: Mapped[str] = mapped_column(primary_key=True)
    account: Mapped[str] = mapped_column(primary_key=True)
    cursor: Mapped[int] = mapped_column(BigInteger)
    fingerprint: Mapped[str]


Identifier = Annotated[str, StringConstraints(min_length=1, max_length=128, pattern=r'^[^\x00-\x1f\x7f]+$', strip_whitespace=True)]
Label = Annotated[str, StringConstraints(min_length=1, max_length=256, pattern=r'^[^\x00]+$', strip_whitespace=True)]
STATUS = {'ready': '只读就绪', 'waiting': '等待目标群窗口', 'error': '读取不可用'}
MAX_BYTES = 4 * 1024 * 1024


class Room(Strict):
    id: Identifier
    name: Label


class Message(Strict):
    id: Identifier
    room: Identifier
    sender: Identifier
    label: Label
    body: Annotated[str, StringConstraints(min_length=1, max_length=4000, pattern=r'^[^\x00]+$', strip_whitespace=True)]
    published: AwareDatetime
    reply_to: Identifier | None = None
    epoch: Identifier | None = None


class Gap(Strict):
    id: Identifier
    room: Identifier
    observed: AwareDatetime
    previous_observed: AwareDatetime | None = None
    reason: Annotated[str, StringConstraints(min_length=1, max_length=64,
                                             pattern=r'^[a-z][a-z0-9_]*$')]
    previous_rows: int = Field(strict=True, ge=0, le=10000)
    current_rows: int = Field(strict=True, ge=0, le=10000)
    legacy_baseline: StrictBool = False
    epoch: Identifier | None = None


class RoomHealth(Strict):
    room: Identifier
    last_read: AwareDatetime | None = None
    last_new: AwareDatetime | None = None
    baseline: StrictBool = False
    pending: int = Field(strict=True, ge=0, le=1000000)
    last_attempt: AwareDatetime | None = None
    status: Literal['ready', 'waiting', 'error', 'unknown'] = 'unknown'
    fault: Annotated[str, StringConstraints(max_length=64, pattern=r'^[a-z0-9_]*$')] = ''


class DeviceHealth(Strict):
    binding_mode: Literal['bound', 'foreground', 'error', 'unknown'] = 'unknown'
    bound_rooms: list[Identifier] = Field(default_factory=list, max_length=500)
    rooms: list[RoomHealth] = Field(default_factory=list, max_length=500)


class Batch(Strict):
    device_id: str = Field(pattern=r'^[a-zA-Z0-9_-]{1,64}$')
    platform: Literal['qq', 'wechat', 'telegram']
    account: Identifier
    groups: list[Room] = Field(max_length=500)
    reader_status: Literal['ready', 'waiting', 'error'] = 'ready'
    cursor: int = Field(strict=True, ge=0, le=2**63 - 1)
    messages: list[Message] = Field(max_length=100)
    gaps: list[Gap] = Field(default_factory=list, max_length=100)
    health: DeviceHealth | None = None


def message_key(platform, account, room, mid):
    # Preserve the existing Inbox and ReplyLink key format across the cutover.
    raw = json.dumps([platform, account, room, mid], ensure_ascii=False)
    return hashlib.sha256(raw.encode()).hexdigest()


def gap_key(platform, account, room, gap_id):
    raw = json.dumps([platform, account, room, gap_id], ensure_ascii=False)
    return hashlib.sha256(raw.encode()).hexdigest()


def redact(value):
    return re.sub(r'(?i)(?:sk-[\w-]{12,}|\d{8,11}:[\w-]{35}|bearer\s+\S+)', '[已隐藏密钥]', value)


def append_messages(s, source, data, messages=None):
    selected = set(source.selected).intersection(source.groups)
    unique = {}
    for msg in (data.messages if messages is None else messages):
        if msg.room not in selected or msg.sender == data.account:
            raise HTTPException(409, '仅接收已选群的其他成员消息')
        key = message_key(source.name, data.account, msg.room, msg.id)
        if key in unique and unique[key] != msg:
            raise HTTPException(409, '批次内相同消息标识对应不同内容')
        unique[key] = msg
    existing = set(s.scalars(select(Inbox.key).where(Inbox.key.in_(unique.keys()))))
    for key, msg in unique.items():
        if key in existing:
            continue
        s.add(Inbox(key=key, platform=source.name, account=data.account, room=msg.room,
                    name=source.groups[msg.room]['name'], sender=msg.sender, label=redact(msg.label),
                    body=redact(msg.body), published=msg.published.astimezone(timezone.utc).isoformat()))
        if msg.reply_to:
            parent = message_key(source.name, data.account, msg.room, msg.reply_to)
            s.add(ReplyLink(key=key, parent=parent))
    return len(unique) - len(existing)


def append_gaps(s, source, data, gaps=None):
    selected = set(source.selected).intersection(source.groups)
    unique = {}
    for gap in (data.gaps if gaps is None else gaps):
        if gap.room not in selected:
            raise HTTPException(409, '仅接收已选群的读取缺口')
        key = gap_key(source.name, data.account, gap.room, gap.id)
        if key in unique and unique[key] != gap:
            raise HTTPException(409, '批次内相同缺口标识对应不同内容')
        unique[key] = gap
    existing = {row.key: row for row in s.scalars(select(GroupGap).where(GroupGap.key.in_(unique.keys())))}
    for key, gap in unique.items():
        values = (
            data.device_id, source.name, data.account, gap.room,
            gap.observed.astimezone(timezone.utc).isoformat(),
            gap.previous_observed.astimezone(timezone.utc).isoformat()
            if gap.previous_observed else None,
            gap.reason, gap.previous_rows, gap.current_rows, bool(gap.legacy_baseline))
        if row := existing.get(key):
            if (row.device, row.platform, row.account, row.room, row.observed,
                    row.previous_observed, row.reason, row.previous_rows, row.current_rows,
                    bool(row.legacy_baseline)) != values:
                raise HTTPException(409, '相同缺口标识对应不同内容')
            continue
        s.add(GroupGap(
            key=key, device=values[0], platform=values[1], account=values[2], room=values[3],
            observed=values[4], previous_observed=values[5], reason=values[6],
            previous_rows=values[7], current_rows=values[8], legacy_baseline=values[9]))
    return len(unique) - len(existing)


def persist(data, presented_hash=None):
    # The existing 'telegram' row belongs exclusively to Bot pairing and reports.
    platform = 'telegram_reader' if data.platform == 'telegram' else data.platform
    with Session.begin() as s:
        # Serialize credential rotation as well as initial discovery, updates
        # and owner selection. A token accepted before a rotation must not be
        # able to commit after it: re-check under the shared lock below.
        lock_credentials(s)
        if presented_hash is not None and not credential_allows(
                s, presented_hash, data.device_id):
            raise HTTPException(401, '设备令牌无效')
        if s.get_bind().dialect.name != 'sqlite':
            s.execute(insert(Bridge).values(name=platform).on_conflict_do_nothing())
        source = bridge(s, platform)
        same_source = source.cursors.get('_device') == data.device_id and source.account == data.account
        if source.cursors.get('_device') and not same_source:
            raise HTTPException(409, '该来源已绑定其他设备或账号，需所有者先解除旧绑定')
        checkpoint = s.get(Checkpoint, (data.device_id, platform, data.account))
        cursor = checkpoint.cursor if checkpoint else 0
        accepted = 0
        rejected = []
        gaps_accepted = 0
        gaps_considered = 0
        gaps_rejected = []
        if data.gaps and data.messages:
            raise HTTPException(422, '读取缺口只能随心跳上报')
        if data.health is not None and data.messages:
            raise HTTPException(422, '健康状态只能随心跳上报')
        if data.gaps and not same_source:
            raise HTTPException(409, '请先上报当前设备和账号的群列表，再由所有者选群')
        read_enabled = switch_enabled(s, 'read')
        if not read_enabled and (data.messages or data.gaps):
            raise HTTPException(409, '群聊采集已暂停')
        if not data.messages:
            # Only discovery/heartbeat changes the catalog. Retrying a spooled
            # message must never restore a stale room list or an old selection.
            groups = {room.id: {'name': redact(room.name)} for room in data.groups}
            if len(groups) != len(data.groups):
                raise HTTPException(422, '群标识重复')
            stable = same_source and groups == source.groups
            old_epochs = source.cursors.get('selection_epochs') if same_source else {}
            old_epochs = old_epochs if isinstance(old_epochs, dict) else {}
            kept = ([room for room in source.selected if room in groups
                     and groups[room] == source.groups.get(room)] if same_source else [])
            if not stable:
                cursors = {'_device': data.device_id}
                preserved = {room: old_epochs[room] for room in kept
                             if isinstance(old_epochs.get(room), str) and old_epochs[room]}
                if preserved:
                    cursors['selection_epochs'] = preserved
                source.selected = kept
                source.account = data.account
                source.cursors = cursors
                source.groups = groups
                source.version += 1
                event(s, 'collector_discovery', platform, device=data.device_id, count=len(groups))
            if data.health is not None:
                health_rooms = [item.room for item in data.health.rooms]
                if (len(set(health_rooms)) != len(health_rooms)
                        or not set(health_rooms).issubset(groups)
                        or not set(data.health.bound_rooms).issubset(groups)):
                    raise HTTPException(422, '健康状态与群列表不一致')
                if stable:
                    cursors = dict(source.cursors)
                    cursors['health'] = {
                        'binding_mode': data.health.binding_mode,
                        'bound_rooms': data.health.bound_rooms,
                        'rooms': {item.room: item.model_dump(mode='json', exclude={'room'})
                                  for item in data.health.rooms},
                    }
                    source.cursors = cursors
            source.status = STATUS[data.reader_status]
            epochs = ensure_selection_epochs(source)
            if data.gaps:
                selected = set(source.selected).intersection(source.groups)
                valid_gaps = []
                for gap in data.gaps:
                    if gap.room not in selected:
                        raise HTTPException(409, '仅接收已选群的读取缺口')
                    token = epochs.get(gap.room)
                    if not token or gap.epoch != token:
                        gaps_rejected.append(gap.id)
                    else:
                        valid_gaps.append(gap)
                gaps_considered = len(valid_gaps)
                gaps_accepted = append_gaps(s, source, data, gaps=valid_gaps)
                if gaps_accepted or gaps_rejected:
                    event(s, 'collector_gap', platform, device=data.device_id,
                          accepted=gaps_accepted, duplicates=len(valid_gaps) - gaps_accepted,
                          rejected=len(gaps_rejected))
        else:
            if not same_source:
                raise HTTPException(409, '请先上报当前设备和账号的群列表，再由所有者选群')
            selected = set(source.selected).intersection(source.groups)
            epochs = ensure_selection_epochs(source)
            valid = []
            for msg in data.messages:
                if msg.room not in selected or msg.sender == data.account:
                    raise HTTPException(409, '仅接收已选群的其他成员消息')
                token = epochs.get(msg.room)
                if not token or msg.epoch != token:
                    rejected.append(msg.id)
                else:
                    valid.append(msg)
            raw = json.dumps([m.model_dump(mode='json') for m in data.messages], ensure_ascii=False)
            fingerprint = hashlib.sha256(raw.encode()).hexdigest()
            if data.cursor <= cursor:
                if not checkpoint or data.cursor != cursor or checkpoint.fingerprint != fingerprint:
                    raise HTTPException(409, '游标回退或批次冲突，请核对本地暂存')
            else:
                accepted = append_messages(s, source, data, messages=valid)
                cursor = data.cursor
                if not checkpoint:
                    checkpoint = Checkpoint(device=data.device_id, platform=platform, account=data.account)
                    s.add(checkpoint)
                checkpoint.cursor, checkpoint.fingerprint = cursor, fingerprint
                event(s, 'collector_ingest', platform, device=data.device_id, cursor=cursor,
                      accepted=accepted, duplicates=len(valid) - accepted, rejected=len(rejected))
        source.checked = now()
        selection_tokens = source.cursors.get('selection_epochs')
        selection_tokens = selection_tokens if isinstance(selection_tokens, dict) else {}
        response_selected = source.selected if read_enabled else []
        return dict(cursor=cursor, selected=response_selected, version=source.version,
                    epochs={room: selection_tokens[room] for room in response_selected
                            if isinstance(room, str) and isinstance(selection_tokens.get(room), str)},
                    accepted=accepted, duplicates=len(data.messages) - accepted - len(rejected),
                    rejected=rejected,
                    gaps_accepted=gaps_accepted, gaps_duplicates=gaps_considered - gaps_accepted,
                    gaps_rejected=gaps_rejected,
                    lease_seconds=settings().collector_auth_lease_seconds)


def register_ingest(app):
    @app.post('/api/groups/ingest')
    async def ingest(request: Request, auth: HTTPAuthorizationCredentials | None = Depends(HTTPBearer(auto_error=False))):
        credential = await run_in_threadpool(active_credential)
        if credential is None:
            raise HTTPException(503, '尚未配置独立采集设备')
        presented = token_hash(auth.credentials) if auth else ''
        if not auth or not secrets.compare_digest(presented, credential['token_hash']):
            raise HTTPException(401, '设备令牌无效')
        # Authenticate and bound bytes before parsing. Never echo submitted messages.
        body = bytearray()
        async for chunk in request.stream():
            if len(body) + len(chunk) > MAX_BYTES:
                raise HTTPException(413, '采集批次过大')
            body.extend(chunk)
        try:
            data = Batch.model_validate_json(body)
        except ValidationError:
            raise HTTPException(422, '群列表、游标或消息格式有误') from None
        if data.device_id != credential['device_id']:
            raise HTTPException(403, '设备标识不符')
        return await run_in_threadpool(persist, data, presented)
