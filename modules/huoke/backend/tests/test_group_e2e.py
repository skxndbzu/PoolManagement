"""Synthetic offline end-to-end harness for the group-reader pipeline.

The harness drives the real product code across three process-shaped layers:

    collector Spool/cycle/push  ->  POST /api/groups/ingest  ->  group_inbox.Inbox
        ->  group_worker.analyze_batch  ->  Lead + GroupNotification outbox
        ->  group_worker.notify  ->  fake Telegram delivery  ->  owner confirmation route

Everything runs in one pytest process against the isolated database from ``conftest.py``.
Process boundaries are simulated by closing/reopening the collector spool and by disposing
SQLAlchemy's engine between steps. No separate OS process is started.

Mocked boundaries (and only these):
* the model provider: ``httpx.post`` is replaced by a deterministic in-memory chat
  completion; the configured base URL is under ``.invalid`` and the fake asserts the URL;
* the Telegram Bot API: ``app.group_worker.telegram`` is replaced by a recorder;
* the collector's HTTPS hop: :class:`BackendTransport` sends the same JSON payloads
  through FastAPI's TestClient instead of ``http.client`` to a live host, keeping the
  real status-code mapping used by ``collector.Ingest.post``.

Real in this harness: device-token auth, selection versions/epochs and the read switch,
cursor/checkpoint replay rules, Inbox/ReplyLink persistence, triage output validation,
Lead and notification creation, the notification claim/accept/unknown/confirm state
machine, and the actual ``collector.Spool``, ``collector.push``, and ``collector.cycle``
implementations. No production database, account, Telegram bot, model endpoint, or
network service is used. The synthetic messages and labels are fixtures, not real data.
"""
import asyncio
import json
import re
import sys
import time
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient
from pydantic import SecretStr
from sqlalchemy import func, select

from app import group_worker as worker
from app.config import settings
from app.db import AnalysisCall, Lead, Session, engine
from app.group_inbox import Bridge, GroupNotification, Inbox
from app.group_ingest import Checkpoint, message_key
from app.main import app

COLLECTOR_DIR = Path(__file__).resolve().parents[4] / 'integrations' / 'windows-collector'
if str(COLLECTOR_DIR) not in sys.path:
    sys.path.insert(0, str(COLLECTOR_DIR))
try:
    import collector
except Exception:  # pragma: no cover - keep the rest of the backend suite importable elsewhere
    collector = None

# The collector spool seals its SQLite payloads with Windows DPAPI.
requires_collector = pytest.mark.skipif(
    collector is None or sys.platform != 'win32',
    reason='collector spool uses Windows DPAPI; run the cross-process harness on Windows')

TOKEN = 'e2e-collector-token-for-isolated-sqlite'
DEVICE = 'e2e-windows-device'
ACCOUNT = 'e2e-device-account'
OWNER_CHAT = '424242'
ROOM = 'e2e-room'
OTHER_ROOM = 'e2e-room-2'
GROUPS = [dict(id=ROOM, name='合成测试群'), dict(id=OTHER_ROOM, name='合成未选群')]
SOURCE = dict(enabled=True, platform='qq', account=ACCOUNT, groups=GROUPS)
BASE = dict(platform='qq', account=ACCOUNT, groups=GROUPS)

HIT_TEXT = '个人自用，想采购稳定的 GPT-4.1 API，按量付费，请推荐'
REVIEW_TEXT = '哪里有便宜的 GPT API'
EXCLUDE_TEXT = '我出低价 GPT API'


@pytest.fixture
def device(monkeypatch):
    """Enable the isolated collector credentials and the synthetic Telegram token."""
    monkeypatch.setattr(settings(), 'collector_token', SecretStr(TOKEN))
    monkeypatch.setattr(settings(), 'collector_device_id', DEVICE)
    monkeypatch.setattr(settings(), 'collector_auth_lease_seconds', 600)
    monkeypatch.setenv('TG_TOKEN', 'synthetic-telegram-token')
    monkeypatch.delenv('TG_PAIR', raising=False)
    return settings()


def message(mid, body=HIT_TEXT, **changes):
    data = dict(id=mid, room=ROOM, sender='synthetic-member-1', label='合成访客甲',
                body=body, published='2026-12-29T08:00:00+00:00')
    data.update(changes)
    return data


def open_spool(tmp_path):
    return collector.Spool(tmp_path / 'collector-spool.sqlite')


def run_cycle(api, spool, reader):
    return asyncio.run(collector.cycle(api, SOURCE, spool, reader))


def switches(client, **values):
    response = client.post('/api/groups/switches', json=values)
    assert response.status_code == 200, response.text
    return response.json()


class BackendTransport:
    """``collector.Ingest``-compatible transport whose only fake is the network hop.

    Status mapping mirrors ``collector.Ingest.post`` so ``collector.push``/``cycle`` keep
    their real receipt, ack, retry, and permission semantics. Two injectors simulate the
    two real-world failures the contracts are built around: a request that never reaches
    the backend, and a response lost after the backend committed it.
    """

    def __init__(self, client):
        self.client = client
        self.calls = []
        self.replies = []
        self.offline = False
        self.lose_next_receipt = False
        self.fail_messages_before_commit = False

    def post(self, data):
        self.calls.append(dict(data))
        if self.offline:
            raise ConnectionError('simulated network outage')
        if self.fail_messages_before_commit and data.get('messages'):
            self.fail_messages_before_commit = False
            raise ConnectionError('simulated failure before the request reached the backend')
        response = self.client.post(
            '/api/groups/ingest', json=dict(data, device_id=DEVICE),
            headers={'Authorization': 'Bearer ' + TOKEN})
        if response.status_code == 429:
            retry_after = response.headers.get('Retry-After', '30')
            raise collector.RateLimited(int(retry_after) if str(retry_after).isdigit() else 30)
        if response.status_code >= 500:
            raise ConnectionError(f'ingest {response.status_code}')
        if response.status_code != 200:
            raise PermissionError(f'ingest {response.status_code}')
        reply = response.json()
        self.replies.append(reply)
        if self.lose_next_receipt and data.get('messages'):
            self.lose_next_receipt = False
            raise ConnectionError('simulated lost receipt after the backend commit')
        return reply


class FakeTelegram:
    """Bot API recorder. Pairing uses the owner-code route, so getUpdates stays empty."""

    def __init__(self):
        self.sent = []
        self.updates = []
        self.crash_next = False

    def __call__(self, method, **params):
        if method == 'getUpdates':
            return {'result': self.updates}
        self.sent.append((method, dict(params)))
        if self.crash_next:
            self.crash_next = False
            # BaseException on purpose: the worker is "killed" after it claimed the row,
            # before it could record the platform result.
            raise SystemExit('simulated worker death after the notification claim')
        return {'ok': True}


class SyntheticReader:
    """Device-side reader stand-in. It writes ordinary events into the real spool."""

    def __init__(self):
        self.events = []
        self.calls = []

    def add(self, *events):
        self.events.extend(events)

    async def __call__(self, source, spool, selected):
        self.calls.append(set(selected))
        chosen = [event for event in self.events if event['room'] in selected]
        self.events = [event for event in self.events if event['room'] not in selected]
        for room in sorted({event['room'] for event in chosen}):
            rows = [event for event in chosen if event['room'] == room]
            spool.append(room, rows, f'synthetic-checkpoint-{len(self.calls)}',
                         observed='2026-12-29T08:05:00+00:00')
        return 'ready'


def triage(entries):
    decisions = []
    for entry in entries:
        text = entry['text']
        if text == HIT_TEXT:
            decisions.append(dict(
                index=entry['index'], decision='hit', reason='合成个人采购需求',
                evidence=[dict(kind='personal', text='个人自用'),
                          dict(kind='model', text='GPT-4.1 API'),
                          dict(kind='intent', text='按量付费')]))
        elif text == REVIEW_TEXT:
            decisions.append(dict(index=entry['index'], decision='review', reason='缺少个人自用证据'))
        elif text == EXCLUDE_TEXT:
            decisions.append(dict(index=entry['index'], decision='exclude', reason='卖家广告',
                                  evidence=[]))
        else:
            raise AssertionError('unexpected synthetic message: ' + text)
    return decisions


class FakeModel:
    """Deterministic chat-completions endpoint. No provider process or network is involved."""

    def __init__(self):
        self.calls = []

    def install(self, monkeypatch):
        config = settings().model_copy(update=dict(
            llm_model='synthetic-e2e-model', llm_base_url='https://model.invalid/v1',
            llm_api_key='synthetic-no-network', llm_input_per_million=0.0,
            llm_output_per_million=0.0))
        monkeypatch.setattr(worker, 'configured', lambda: True)
        monkeypatch.setattr(worker, 'model_settings', lambda: config)
        monkeypatch.setattr(httpx, 'post', self.post)
        return self

    def post(self, url, **kwargs):
        assert url == 'https://model.invalid/v1/chat/completions'
        user = kwargs['json']['messages'][1]['content']
        entries = json.loads(user)
        self.calls.append(entries)
        # Nicknames and room titles are not part of the provider payload.
        assert '合成访客甲' not in user and '合成测试群' not in user
        return httpx.Response(200, request=httpx.Request('POST', url), json={
            'usage': {'prompt_tokens': 120, 'completion_tokens': 40},
            'choices': [{'finish_reason': 'stop',
                         'message': {'content': json.dumps({'decisions': triage(entries)},
                                                           ensure_ascii=False)}}]})


def pair_owner(client, telegram, chat=OWNER_CHAT):
    """Bind the synthetic owner through the real challenge/confirm/notify routes."""
    response = client.post('/api/groups/telegram/challenge', json={'chat_id': chat})
    assert response.status_code == 200, response.text
    assert worker.notify() == '等待私聊绑定'
    texts = [params.get('text', '') for _method, params in telegram.sent]
    code = re.search(r'[0-9]{8}', next(text for text in texts if '绑定码' in text)).group(0)
    confirmed = client.post('/api/groups/telegram/confirm', json={'code': code})
    assert confirmed.status_code == 200, confirmed.text
    with Session() as s:
        assert s.scalar(select(Bridge).filter_by(name='telegram')).account == chat


def seed_pending_lead(client, monkeypatch, tmp_path):
    """Drive discovery, selection, ingest, and fake triage up to one queued owner alert."""
    api = BackendTransport(client)
    spool = open_spool(tmp_path)
    reader = SyntheticReader()
    assert run_cycle(api, spool, reader) is True
    source = client.get('/api/groups').json()['sources']['qq']
    assert source['selected'] == [] and source['device_id'] == DEVICE

    chosen = client.post('/api/groups', json=dict(
        platform='qq', version=source['version'], groups=[ROOM]))
    assert chosen.status_code == 200, chosen.text
    switches(client, ai=True, notify=True)
    telegram = FakeTelegram()
    monkeypatch.setattr(worker, 'telegram', telegram)
    pair_owner(client, telegram)

    reader.add(message('synthetic-seed'))
    assert run_cycle(api, spool, reader) is True
    FakeModel().install(monkeypatch)
    assert '识别 1' in worker.analyze_batch()
    with Session() as s:
        notice = s.scalar(select(GroupNotification).where(GroupNotification.kind == 'lead'))
        inbox = s.scalar(select(Inbox).where(Inbox.lead_id == notice.lead_id))
        assert notice.status == 'pending' and inbox.state == 'ready'
        return api, spool, reader, telegram, notice.id, notice.lead_id, inbox.key


@requires_collector
def test_collector_spool_to_lead_and_owner_confirmation(client, monkeypatch, tmp_path, device):
    api = BackendTransport(client)
    spool = open_spool(tmp_path)
    reader = SyntheticReader()

    # Discovery: the device reports its catalog; nothing is read before owner selection.
    assert run_cycle(api, spool, reader) is True
    source = client.get('/api/groups').json()['sources']['qq']
    assert source['device_id'] == DEVICE and source['selected'] == []
    assert reader.calls == [] and spool.pending() == 0

    chosen = client.post('/api/groups', json=dict(
        platform='qq', version=source['version'], groups=[ROOM]))
    assert chosen.status_code == 200, chosen.text
    assert switches(client, read=True, ai=True, notify=True) == {
        'ai': True, 'notify': True, 'read': True}

    telegram = FakeTelegram()
    monkeypatch.setattr(worker, 'telegram', telegram)
    pair_owner(client, telegram)

    # One hit, one review, one exclusion, and a duplicate of the hit (the spool's
    # (room, message-id) key must collapse it). The reader stores them in the real sealed
    # spool; cycle pulls the selection epoch from the heartbeat, stamps the spooled rows,
    # and pushes.
    reader.add(message('synthetic-hit'), message('synthetic-hit'),
               message('synthetic-review', REVIEW_TEXT),
               message('synthetic-exclude', EXCLUDE_TEXT))
    assert run_cycle(api, spool, reader) is True
    assert spool.pending() == 0 and reader.calls == [{ROOM}]

    epoch = spool.get('epochs')[ROOM]
    assert epoch and spool.get('lease_until') > time.time()
    pushes = [call for call in api.calls if call['messages']]
    assert len(pushes) == 1 and pushes[0]['cursor'] == 1
    assert len(pushes[0]['messages']) == 3
    assert {row['id'] for row in pushes[0]['messages']} == {
        'synthetic-hit', 'synthetic-review', 'synthetic-exclude'}
    assert {row['epoch'] for row in pushes[0]['messages']} == {epoch}
    receipt = api.replies[-1]
    assert receipt['accepted'] == 3 and receipt['duplicates'] == 0 and receipt['rejected'] == []
    assert receipt['epochs'][ROOM] == epoch
    assert receipt['lease_seconds'] == 600

    keys = {mid: message_key('qq', ACCOUNT, ROOM, mid)
            for mid in ('synthetic-hit', 'synthetic-review', 'synthetic-exclude')}
    with Session() as s:
        rows = {row.key: row for row in s.scalars(select(Inbox))}
        assert set(rows) == set(keys.values())
        assert all(row.state == 'pending' and row.platform == 'qq' and row.account == ACCOUNT
                   for row in rows.values())
        assert {row.room for row in rows.values()} == {ROOM}
        assert {row.sender for row in rows.values()} == {'synthetic-member-1'}

    # Fake AI provider. The worker validates the decision schema and evidence quotes; three
    # rows become one Lead, one review item, and one cleared exclusion in one transaction.
    model = FakeModel().install(monkeypatch)
    result = worker.analyze_batch()
    assert '识别 1' in result and '待核 1' in result and '排除 1' in result
    assert len(model.calls) == 1 and len(model.calls[0]) == 3

    # Re-running triage finds no pending row and creates no second Lead or outbox row.
    assert worker.analyze_batch() == '已配置 · 等待新消息'
    assert len(model.calls) == 1

    with Session() as s:
        rows = {row.key: row for row in s.scalars(select(Inbox))}
        assert rows[keys['synthetic-hit']].state == 'ready'
        assert rows[keys['synthetic-review']].state == 'review'
        assert rows[keys['synthetic-review']].body == REVIEW_TEXT
        assert rows[keys['synthetic-exclude']].state == 'ignored'
        assert rows[keys['synthetic-exclude']].body == ''
        leads = list(s.scalars(select(Lead).where(Lead.source == 'qq')))
        assert len(leads) == 1
        lead = leads[0]
        assert lead.source_key == 'group:' + keys['synthetic-hit']
        assert lead.author == '合成访客甲' and lead.text == HIT_TEXT
        assert {item['kind'] for item in lead.analysis['evidence_items']} == {
            'personal', 'model', 'intent'}
        call = s.scalar(select(AnalysisCall))
        assert call.status == 'success' and call.result['hits'] == 1
        notice = s.scalar(select(GroupNotification))
        assert notice.kind == 'lead' and notice.lead_id == lead.id
        assert notice.status == 'pending' and notice.recipient == OWNER_CHAT
        assert notice.payload == {'platform': 'qq'} and notice.attempts == 0
        assert s.scalar(select(func.count()).select_from(GroupNotification)) == 1
        notice_id, lead_id = notice.id, lead.id

    # Fake Telegram transport: one platform-accepted alert, still unconfirmed by the owner.
    before = len(telegram.sent)
    assert worker.notify() == '已发送 1 条提醒'
    delivered = telegram.sent[before:]
    assert len(delivered) == 1 and delivered[0][0] == 'sendMessage'
    assert delivered[0][1]['chat_id'] == OWNER_CHAT
    assert f'线索 #{lead_id}' in delivered[0][1]['text']
    assert '合成访客甲' not in delivered[0][1]['text'] and HIT_TEXT not in delivered[0][1]['text']

    with Session() as s:
        notice = s.get(GroupNotification, notice_id)
        assert notice.status == 'sent' and notice.attempts == 1
        assert notice.accepted_at and not notice.confirmed_at
        assert s.get(Inbox, keys['synthetic-hit']).state == 'sent'
        accepted_at = notice.accepted_at

    # A second notify cycle must not re-send the accepted alert.
    assert worker.notify() == '私聊已绑定 · 无待发提醒'
    assert len(telegram.sent) == before + 1

    dashboard = client.get('/api/groups').json()
    assert dashboard['notifications']['sent'] == 1
    assert dashboard['notifications']['unconfirmed'] == 1
    shown = next(row for row in dashboard['leads'] if row['lead_id'] == lead_id)
    assert shown['state'] == 'sent'
    assert shown['notification']['status'] == 'sent'
    assert shown['notification']['accepted_at'] == accepted_at
    assert shown['notification']['confirmed_at'] == ''

    # Owner confirmation is the separate, explicit second state.
    confirmed = client.post(f'/api/groups/notifications/{notice_id}/confirm')
    assert confirmed.status_code == 200, confirmed.text
    stamp = confirmed.json()['confirmed_at']
    assert stamp
    again = client.post(f'/api/groups/notifications/{notice_id}/confirm')
    assert again.status_code == 200 and again.json()['confirmed_at'] == stamp
    with Session() as s:
        assert s.get(GroupNotification, notice_id).confirmed_at == stamp
    dashboard = client.get('/api/groups').json()
    assert dashboard['notifications']['unconfirmed'] == 0
    assert next(row for row in dashboard['leads'] if row['lead_id'] == lead_id
                )['notification']['confirmed_at'] == stamp
    spool.db.close()


@requires_collector
def test_lost_receipt_replay_after_spool_and_backend_restart(client, monkeypatch, tmp_path, device):
    api = BackendTransport(client)
    spool = open_spool(tmp_path)
    reader = SyntheticReader()
    assert run_cycle(api, spool, reader) is True
    source = client.get('/api/groups').json()['sources']['qq']
    chosen = client.post('/api/groups', json=dict(
        platform='qq', version=source['version'], groups=[ROOM]))
    assert chosen.status_code == 200, chosen.text

    reader.add(message('synthetic-lost'))
    api.lose_next_receipt = True
    with pytest.raises(ConnectionError):
        run_cycle(api, spool, reader)

    key = message_key('qq', ACCOUNT, ROOM, 'synthetic-lost')
    with Session() as s:
        assert s.get(Inbox, key) is not None
        assert s.scalar(select(func.count()).select_from(Inbox)) == 1
        checkpoint = s.get(Checkpoint, (DEVICE, 'qq', ACCOUNT))
        assert checkpoint.cursor == 1 and checkpoint.fingerprint
    # The backend committed, the device never saw the receipt: the spooled row must survive.
    assert spool.pending() == 1

    # Collector process restart: reopen the sealed spool from disk.
    spool.db.close()
    spool = collector.Spool(tmp_path / 'collector-spool.sqlite')
    assert spool.pending() == 1 and spool.get('epochs')[ROOM]

    # Backend process restart simulation: drop the connection pool and open a fresh app client.
    engine.dispose()
    with TestClient(app, headers={'Authorization': 'Bearer test-reviewer'}) as restarted:
        api = BackendTransport(restarted)
        assert asyncio.run(collector.cycle(api, SOURCE, spool, reader)) is True

    # The next heartbeat supplied the committed cursor; the retry uses cursor+1 with the same
    # message IDs, so the backend counts duplicates and the Inbox still has exactly one row.
    assert spool.pending() == 0
    pushes = [call for call in api.calls if call['messages']]
    assert len(pushes) == 1 and pushes[0]['cursor'] == 2
    assert [row['id'] for row in pushes[0]['messages']] == ['synthetic-lost']
    receipt = api.replies[-1]
    assert receipt['accepted'] == 0 and receipt['duplicates'] == 1 and receipt['rejected'] == []
    with Session() as s:
        assert s.scalar(select(func.count()).select_from(Inbox)) == 1
        assert s.get(Inbox, key) is not None
        assert s.get(Checkpoint, (DEVICE, 'qq', ACCOUNT)).cursor == 2
    spool.db.close()


@requires_collector
def test_worker_restart_during_notification_never_replays(client, monkeypatch, tmp_path, device):
    api, spool, reader, telegram, notice_id, lead_id, inbox_key = seed_pending_lead(
        client, monkeypatch, tmp_path)
    spool.db.close()
    before = len(telegram.sent)

    # Simulate the worker being killed after it claimed the notification and called Telegram,
    # but before the platform result was persisted.
    telegram.crash_next = True
    with pytest.raises(SystemExit):
        worker.notify()
    with Session() as s:
        notice = s.get(GroupNotification, notice_id)
        assert notice.status == 'sending' and notice.attempts == 1
        assert s.get(Inbox, inbox_key).state == 'sending'

    # Startup recovery (called by group_worker.run) converts in-flight work to unknown.
    worker.recover_startup()
    with Session() as s:
        notice = s.get(GroupNotification, notice_id)
        assert notice.status == 'unknown' and notice.last_error == 'worker_restart'
        assert notice.accepted_at == '' and notice.confirmed_at == ''
        assert s.get(Inbox, inbox_key).state == 'unknown'
        assert s.get(Lead, lead_id).source_key == 'group:' + inbox_key

    # At-most-once: the restarted worker must not replay a receipt-unknown notification.
    assert worker.notify() == '私聊已绑定 · 无待发提醒'
    assert len(telegram.sent) == before + 1  # only the crashed attempt
    with Session() as s:
        notice = s.get(GroupNotification, notice_id)
        assert notice.status == 'unknown' and notice.attempts == 1
    assert client.post(f'/api/groups/notifications/{notice_id}/confirm').status_code == 409


@requires_collector
def test_read_pause_and_reselect_stale_epoch(client, monkeypatch, tmp_path, device):
    api = BackendTransport(client)
    spool = open_spool(tmp_path)
    reader = SyntheticReader()
    assert run_cycle(api, spool, reader) is True
    source = client.get('/api/groups').json()['sources']['qq']
    chosen = client.post('/api/groups', json=dict(
        platform='qq', version=source['version'], groups=[ROOM]))
    assert chosen.status_code == 200, chosen.text

    # A second heartbeat gives the device the selection epoch and the finite read lease.
    assert run_cycle(api, spool, reader) is True
    epoch = spool.get('epochs')[ROOM]
    assert epoch and spool.get('lease_until') > time.time()
    assert api.replies[-1]['lease_seconds'] == 600

    # Queue one row while the request never reaches the backend: it stays in the spool.
    reader.add(message('synthetic-paused'))
    api.fail_messages_before_commit = True
    with pytest.raises(ConnectionError):
        run_cycle(api, spool, reader)
    assert spool.pending() == 1
    with Session() as s:
        assert s.scalar(select(func.count()).select_from(Inbox)) == 0

    # Owner pauses reads. Heartbeats still work but advertise no selection and no epochs,
    # and a message batch is refused with 409 without creating a checkpoint.
    switches(client, read=False)
    heartbeat = api.post(dict(BASE, messages=[], cursor=0))
    assert heartbeat['selected'] == [] and heartbeat['epochs'] == {}
    with pytest.raises(PermissionError):
        api.post(dict(BASE, messages=[message('synthetic-refused', epoch=epoch)], cursor=1))
    with Session() as s:
        assert s.scalar(select(func.count()).select_from(Inbox)) == 0
        assert s.get(Checkpoint, (DEVICE, 'qq', ACCOUNT)) is None
    assert spool.pending() == 1

    # Resuming keeps the epoch for a room that stayed selected; the queued row is accepted.
    switches(client, read=True)
    assert run_cycle(api, spool, reader) is True
    assert spool.pending() == 0
    with Session() as s:
        assert s.get(Inbox, message_key('qq', ACCOUNT, ROOM, 'synthetic-paused')) is not None
    assert spool.get('epochs')[ROOM] == epoch
    assert api.replies[-1]['accepted'] == 1

    # Queue another row, then deselect and reselect: the room gets a new epoch. The queued
    # row still carries the old sealed epoch, so the backend rejects it and the collector
    # acks it after the receipt (the same deletion path as an accepted message).
    reader.add(message('synthetic-stale'))
    api.fail_messages_before_commit = True
    with pytest.raises(ConnectionError):
        run_cycle(api, spool, reader)
    assert spool.pending() == 1
    source = client.get('/api/groups').json()['sources']['qq']
    assert client.post('/api/groups', json=dict(
        platform='qq', version=source['version'], groups=[])).status_code == 200
    source = client.get('/api/groups').json()['sources']['qq']
    assert client.post('/api/groups', json=dict(
        platform='qq', version=source['version'], groups=[ROOM])).status_code == 200
    assert run_cycle(api, spool, reader) is True

    new_epoch = spool.get('epochs')[ROOM]
    assert new_epoch and new_epoch != epoch
    assert spool.pending() == 0
    with Session() as s:
        assert s.get(Inbox, message_key('qq', ACCOUNT, ROOM, 'synthetic-stale')) is None
    rejected = [reply for reply in api.replies if reply['rejected']]
    assert rejected[-1]['rejected'] == ['synthetic-stale']
    assert rejected[-1]['accepted'] == 0 and rejected[-1]['cursor'] == 2

    # A fresh row is stamped with the new epoch and is accepted normally.
    reader.add(message('synthetic-fresh'))
    assert run_cycle(api, spool, reader) is True
    with Session() as s:
        assert s.get(Inbox, message_key('qq', ACCOUNT, ROOM, 'synthetic-fresh')) is not None
    assert api.replies[-1]['accepted'] == 1 and api.replies[-1]['rejected'] == []
    spool.db.close()


@requires_collector
def test_lease_expiry_stops_offline_reads_until_next_heartbeat(client, monkeypatch, tmp_path, device):
    api = BackendTransport(client)
    spool = open_spool(tmp_path)
    reader = SyntheticReader()
    assert run_cycle(api, spool, reader) is True
    source = client.get('/api/groups').json()['sources']['qq']
    chosen = client.post('/api/groups', json=dict(
        platform='qq', version=source['version'], groups=[ROOM]))
    assert chosen.status_code == 200, chosen.text

    # The heartbeat grants a finite, server-configured lease; the device stores the deadline
    # and collection proceeds normally while it is online.
    assert run_cycle(api, spool, reader) is True
    epoch = spool.get('epochs')[ROOM]
    now = time.time()
    lease = spool.get('lease_until')
    assert now < lease <= now + 600 and lease - now > 590

    # Offline but inside the lease: local reading may continue with the cached selection and
    # epoch; the sealed queue simply waits for the next connected heartbeat.
    api.offline = True
    calls = len(reader.calls)
    reader.add(message('synthetic-inside-lease'))
    assert run_cycle(api, spool, reader) is False
    assert len(reader.calls) == calls + 1
    assert spool.pending() == 1

    # Offline after the lease deadline: no read and no upload. The reader event stays pending
    # because the product must not extend its own read authorization.
    spool.set('lease_until', time.time() - 1)
    reader.add(message('synthetic-after-lease'))
    assert run_cycle(api, spool, reader) is False
    assert len(reader.calls) == calls + 1
    assert [event['id'] for event in reader.events] == ['synthetic-after-lease']
    assert spool.pending() == 1

    # A fresh heartbeat renews the lease; both locally queued rows keep the same epoch and
    # are uploaded with one cursor advance.
    api.offline = False
    assert run_cycle(api, spool, reader) is True
    assert spool.pending() == 0
    assert spool.get('lease_until') > time.time()
    assert spool.get('epochs')[ROOM] == epoch
    with Session() as s:
        assert s.scalar(select(func.count()).select_from(Inbox)) == 2
        for mid in ('synthetic-inside-lease', 'synthetic-after-lease'):
            assert s.get(Inbox, message_key('qq', ACCOUNT, ROOM, mid)) is not None
    receipt = api.replies[-1]
    assert receipt['accepted'] == 2 and receipt['rejected'] == [] and receipt['cursor'] == 1
    spool.db.close()
