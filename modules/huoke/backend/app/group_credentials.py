"""Owner-managed single-device collector credential rotation.

The environment collector token is the bootstrap credential and remains valid
until the owner explicitly rotates it, either through the rotation endpoint or
atomically by resetting a device binding. After the first rotation only a
random token issued here is accepted; the environment token is ignored. Only
the SHA-256 digest of the issued token is stored. The plaintext is returned once
by the owner-only rotation endpoint (or the reset endpoint that rotates) and is
never persisted or re-displayed. The single device identity
(COLLECTOR_DEVICE_ID) and binding/account exclusivity are unchanged; rotation
replaces only the shared secret.
"""
import hashlib
import secrets

from fastapi import Depends, HTTPException, Response
from pydantic import Field
from sqlalchemy import String, text
from sqlalchemy.orm import Mapped, mapped_column

from .config import settings
from .db import Base, Session, event, now
from .schemas import Strict


class DeviceCredential(Base):
    __tablename__ = 'group_device_credentials'
    id: Mapped[int] = mapped_column(primary_key=True, default=1)
    token_hash: Mapped[str] = mapped_column(String(64))
    version: Mapped[int] = mapped_column(default=1)
    rotated_at: Mapped[str] = mapped_column(default=now)


class CredentialRotation(Strict):
    version: int = Field(strict=True, ge=0)


TOKEN_NOTICE = ('采集设备令牌为全局凭据：旧令牌立即对所有来源失效，新令牌仅本次返回；'
                '请立即更新采集器配置。')
RESET_NOTICE = ('解除该来源绑定已同时轮换全局采集设备令牌：旧令牌立即对所有来源失效，'
                '新令牌仅本次返回；即使其他来源仍在采集，也必须更新采集器配置后才能继续上报。')


def token_hash(token: str) -> str:
    return hashlib.sha256(token.encode('utf-8')).hexdigest()


def lock_credentials(s):
    """Serialize credential changes with ingest's in-transaction re-check.

    SQLite uses its database write lock. PostgreSQL uses a transaction-scoped
    advisory lock so no row needs to exist before the first rotation.
    """
    if s.get_bind().dialect.name == 'sqlite':
        s.execute(text('BEGIN IMMEDIATE'))
    else:
        s.execute(text('SELECT pg_advisory_xact_lock(2026122901)'))


def environment_credential():
    cfg = settings()
    token = cfg.collector_token.get_secret_value()
    if (not cfg.collector_device_id or len(token) < 32
            or token in (cfg.operator_token, cfg.reviewer_token)):
        return None
    return {'device_id': cfg.collector_device_id, 'token_hash': token_hash(token), 'version': 0}


def active_credential():
    """Read-only snapshot used to reject unauthenticated requests early."""
    with Session() as s:
        row = s.get(DeviceCredential, 1)
        snapshot = None if row is None else (row.token_hash, row.version)
    if snapshot is not None:
        device_id = settings().collector_device_id
        if not device_id:
            return None
        return {'device_id': device_id, 'token_hash': snapshot[0], 'version': snapshot[1]}
    return environment_credential()


def credential_allows(s, presented_hash, device_id):
    """Authoritative check inside the ingest transaction.

    Callers must hold ``lock_credentials(s)`` so a rotation cannot commit
    between this check and the ingest commit.
    """
    row = s.get(DeviceCredential, 1)
    if row is not None:
        configured = settings().collector_device_id
        return (bool(configured) and device_id == configured
                and secrets.compare_digest(presented_hash, row.token_hash))
    environment = environment_credential()
    return bool(environment and device_id == environment['device_id']
                and secrets.compare_digest(presented_hash, environment['token_hash']))


def rotate_credential(s, actor, *, expected_version=None, reason='manual', notice=TOKEN_NOTICE):
    """Rotate the global credential inside the caller's transaction.

    The caller must already hold ``lock_credentials(s)``. The returned token is
    plaintext and must only be sent once in the response, never logged or
    stored again.
    """
    row = s.get(DeviceCredential, 1)
    current = row.version if row is not None else 0
    if expected_version is not None and current != expected_version:
        raise HTTPException(409, '采集凭据已更新，请刷新后再轮换')
    token = secrets.token_urlsafe(32)
    rotated_at = now()
    if row is None:
        row = DeviceCredential(id=1)
        s.add(row)
    row.token_hash = token_hash(token)
    row.version = current + 1
    row.rotated_at = rotated_at
    event(s, 'group_device_credential_rotated', settings().collector_device_id,
          version=row.version, previous_version=current, actor=actor, reason=reason)
    return {'version': row.version, 'token': token, 'rotated_at': rotated_at,
            'device_id': settings().collector_device_id,
            'scope': 'all_sources', 'notice': notice}


def credential_status(s):
    row = s.get(DeviceCredential, 1)
    device_id = settings().collector_device_id
    if row is not None:
        return {'mode': 'rotated', 'rotated': True, 'version': row.version,
                'rotated_at': row.rotated_at, 'device_id': device_id,
                'configured': bool(device_id)}
    environment = environment_credential()
    return {'mode': 'environment', 'rotated': False, 'version': 0, 'rotated_at': '',
            'device_id': device_id, 'configured': bool(environment and device_id)}


def register_credentials(app, reviewer):
    @app.post('/api/groups/device/rotate')
    def rotate_device(data: CredentialRotation, response: Response, actor=Depends(reviewer)):
        with Session.begin() as s:
            lock_credentials(s)
            credential = rotate_credential(s, actor, expected_version=data.version)
        # The one-time token must never be retained by a browser or proxy cache.
        response.headers['Cache-Control'] = 'no-store'
        return credential
