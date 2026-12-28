from concurrent.futures import ThreadPoolExecutor

import pytest
from fastapi import HTTPException
from fastapi.testclient import TestClient
from pydantic import SecretStr
from sqlalchemy import select

from app.config import settings
from app.db import Event, Session
from app.group_inbox import Bridge, GroupGap, Inbox, ReplyLink, bridge
from app.group_ingest import Batch, Checkpoint, MAX_BYTES, gap_key, message_key, persist
from app.main import app


PATH = '/api/groups/ingest'
TOKEN = 'unit-test-collector-token-for-isolated-db'
AUTH = {'Authorization': 'Bearer ' + TOKEN}
DEVICE = 'test-pc'
GROUPS = [dict(id='g', name='模拟群'), dict(id='other', name='不采集')]
MSG = dict(id='m1', room='g', sender='member', label='访客', body='hello',
           published='2026-12-01T18:00:00+08:00')
GAP = dict(id='gp1', room='g', observed='2026-12-01T18:10:00+08:00',
           previous_observed='2026-12-01T18:00:00+08:00', reason='no_reliable_overlap',
           previous_rows=3, current_rows=3, legacy_baseline=False)
HEALTH = dict(binding_mode='bound', bound_rooms=['g'], rooms=[dict(
    room='g', last_read='2026-12-01T18:00:00+08:00',
    last_new='2026-12-01T18:05:00+08:00', baseline=True, pending=2,
    last_attempt='2026-12-01T18:06:00+08:00', status='error', fault='window_unavailable')])


@pytest.fixture(autouse=True)
def device(monkeypatch):
    monkeypatch.setattr(settings(), 'collector_token', SecretStr(TOKEN))
    monkeypatch.setattr(settings(), 'collector_device_id', DEVICE)


def post(client, **changes):
    data = dict(device_id=DEVICE, platform='qq', account='me', groups=GROUPS, cursor=0, messages=[])
    if changes.get("messages"):
        platform = "telegram_reader" if changes.get("platform", "qq") == "telegram" else changes.get("platform", "qq")
        account = changes.get("account", "me")
        with Session() as s:
            source = s.scalar(select(Bridge).filter_by(name=platform))
            epochs = source.cursors.get('selection_epochs', {}) if source and source.account == account else {}
        filled = []
        for message in changes["messages"]:
            if "epoch" not in message:
                token = epochs.get(message.get("room"))
                if token:
                    message = dict(message, epoch=token)
            filled.append(message)
        changes = dict(changes, messages=filled)
    if changes.get("gaps"):
        platform = "telegram_reader" if changes.get("platform", "qq") == "telegram" else changes.get("platform", "qq")
        account = changes.get("account", "me")
        with Session() as s:
            source = s.scalar(select(Bridge).filter_by(name=platform))
            epochs = source.cursors.get('selection_epochs', {}) if source and source.account == account else {}
        filled = []
        for gap in changes["gaps"]:
            if "epoch" not in gap:
                token = epochs.get(gap.get("room"))
                if token:
                    gap = dict(gap, epoch=token)
            filled.append(gap)
        changes = dict(changes, gaps=filled)
    return client.post(PATH, json=data | changes, headers=AUTH)


def choose(client, platform='qq', rooms=('g',)):
    source = client.get('/api/groups').json()['sources'][platform]
    client.post('/api/groups', json=dict(platform=platform, version=source['version'], groups=rooms)).raise_for_status()


def test_auth_scopes_and_disabled_device(client, monkeypatch):
    assert client.post(PATH, json={}).status_code == 401  # owner
    assert client.post(PATH, headers={'Authorization': 'Bearer test-operator'}, json={}).status_code == 401
    assert client.get('/api/groups', headers=AUTH).status_code == 401
    assert client.post('/api/groups', headers=AUTH, json=dict(platform='qq', version=1, groups=[])).status_code == 401
    assert post(client, device_id='unknown').status_code == 403
    monkeypatch.setattr(settings(), 'collector_token', SecretStr('too-short'))
    assert post(client).status_code == 503
    monkeypatch.setattr(settings(), 'collector_token', SecretStr(settings().reviewer_token))
    with pytest.raises(RuntimeError, match='独立令牌'), TestClient(app):
        pass


def test_heartbeat_reports_finite_authorization_lease(client, monkeypatch):
    monkeypatch.setattr(settings(), 'collector_auth_lease_seconds', 600)
    assert post(client).json()['lease_seconds'] == 600


def test_read_switch_pauses_selection_and_rejects_batches(client):
    post(client).raise_for_status()
    choose(client)
    first = post(client).json()
    assert first['selected'] == ['g']
    token = first['epochs']['g']
    paused = client.post('/api/groups/switches', json={'read': False}).json()
    assert paused['read'] is False
    heartbeat = post(client).json()
    assert heartbeat['selected'] == [] and heartbeat['epochs'] == {}
    assert client.get('/api/groups').json()['sources']['qq']['selected'] == ['g']
    assert post(client, cursor=1, messages=[MSG]).status_code == 409
    assert post(client, gaps=[GAP]).status_code == 409
    assert client.post('/api/groups/switches', json={'read': True}).json()['read'] is True
    heartbeat = post(client).json()
    assert heartbeat['selected'] == ['g'] and heartbeat['epochs']['g'] == token
    assert post(client, cursor=1, messages=[MSG]).json()['accepted'] == 1


def test_invalid_batch_is_bounded_and_never_echoes_content(client):
    assert client.post(PATH, headers=AUTH, content=b'0' * (MAX_BYTES + 1)).status_code == 413
    for fields in [dict(command='send'), dict(platform='telegram_reader'), dict(groups=GROUPS * 2),
                   dict(messages=[MSG] * 101), dict(cursor=True), dict(cursor=-1),
                   dict(messages=[dict(MSG, body='private\x00')]),
                   dict(messages=[dict(MSG, body='private', published='2026-12-01T10:00:00')])]:
        response = post(client, **fields)
        assert response.status_code == 422
        assert 'private' not in response.text
    with Session() as s:
        assert not s.scalar(select(Bridge))


def test_heartbeat_health_is_stored_scoped_and_cleared_on_source_change(client):
    assert post(client, health=HEALTH).status_code == 200
    assert client.get('/api/groups').json()['sources']['qq']['health'] == {}
    choose(client)
    post(client, health=HEALTH).raise_for_status()
    source = client.get('/api/groups').json()['sources']['qq']
    assert source['binding_mode'] == 'bound'
    assert source['bound_rooms'] == ['g']
    assert source['health'] == {'g': {
        'last_read': '2026-12-01T18:00:00+08:00',
        'last_new': '2026-12-01T18:05:00+08:00',
        'baseline': True,
        'pending': 2,
        'last_attempt': '2026-12-01T18:06:00+08:00',
        'status': 'error',
        'fault': 'window_unavailable',
    }}
    assert post(client, health=HEALTH, messages=[MSG]).status_code == 422
    assert post(client, health=dict(HEALTH, rooms=[dict(HEALTH['rooms'][0], room='missing')])).status_code == 422
    assert post(client, health=dict(HEALTH, rooms=[dict(HEALTH['rooms'][0], status='ok')])).status_code == 422
    assert post(client, health=dict(HEALTH, rooms=[dict(HEALTH['rooms'][0], fault='Secret text')])).status_code == 422
    assert post(client, health=dict(HEALTH, bound_rooms=['missing'])).status_code == 422
    assert post(client, health=dict(HEALTH, rooms=HEALTH['rooms'] * 2)).status_code == 422
    assert post(client, account='other').status_code == 409
    assert client.get('/api/groups').json()['sources']['qq']['health']['g']['pending'] == 2


def test_selection_epoch_rejects_stale_and_missing_epochs(client):
    post(client).raise_for_status()
    choose(client)
    first = post(client).json()['epochs']['g']
    assert first
    source = client.get('/api/groups').json()['sources']['qq']
    client.post('/api/groups', json=dict(platform='qq', version=source['version'], groups=[])).raise_for_status()
    choose(client)
    second = post(client).json()['epochs']['g']
    assert second and second != first
    stale = post(client, messages=[dict(MSG, id='stale', epoch=first)], cursor=1)
    assert stale.status_code == 200
    assert stale.json()['rejected'] == ['stale']
    assert stale.json()['accepted'] == 0 and stale.json()['duplicates'] == 0
    with Session() as s:
        assert s.scalar(select(Inbox).where(Inbox.key == message_key('qq', 'me', 'g', 'stale'))) is None
    valid = post(client, messages=[dict(MSG, id='fresh', epoch=second)], cursor=2)
    assert valid.json()['accepted'] == 1
    raw = client.post(PATH, json=dict(
        device_id=DEVICE, platform='qq', account='me', groups=GROUPS, cursor=3,
        messages=[dict(MSG, id='noepoch')]), headers=AUTH)
    assert raw.status_code == 200
    assert raw.json()['rejected'] == ['noepoch']
    with Session() as s:
        assert s.scalar(select(Inbox).where(Inbox.key == message_key('qq', 'me', 'g', 'fresh')))
        assert s.scalar(select(Inbox).where(Inbox.key == message_key('qq', 'me', 'g', 'noepoch'))) is None


def test_epoch_for_continued_selection_survives_adding_another_group(client):
    post(client).raise_for_status()
    choose(client)
    first = post(client).json()['epochs']['g']
    source = client.get('/api/groups').json()['sources']['qq']
    client.post('/api/groups', json=dict(platform='qq', version=source['version'], groups=['g', 'other'])).raise_for_status()
    after = post(client).json()['epochs']
    assert after['g'] == first
    assert after['other']


def test_device_binding_is_exclusive_until_owner_reset(client):
    def push(device, account='me', groups=GROUPS):
        return persist(Batch(device_id=device, platform='qq', account=account,
                             groups=groups, cursor=0, messages=[]))

    push('pc-1')
    choose(client)
    with pytest.raises(HTTPException) as exc:
        push('pc-2')
    assert exc.value.status_code == 409
    with pytest.raises(HTTPException) as exc:
        push('pc-1', account='other')
    assert exc.value.status_code == 409
    source = client.get('/api/groups').json()['sources']['qq']
    assert source['device_id'] == 'pc-1' and source['account'] == 'me'
    assert source['selected'] == ['g'] and source['online']
    version = source['version']
    assert client.post('/api/groups/device/reset',
                       json={'platform': 'qq', 'version': version - 1}).status_code == 409
    assert client.post('/api/groups/device/reset',
                       json={'platform': 'qq', 'version': version}).status_code == 200
    source = client.get('/api/groups').json()['sources']['qq']
    assert not source['device_id'] and not source['selected'] and not source['groups']
    assert source['account'] == ''
    assert client.post('/api/groups/device/reset',
                       json={'platform': 'qq', 'version': source['version']}).status_code == 409
    push('pc-2')
    source = client.get('/api/groups').json()['sources']['qq']
    assert source['device_id'] == 'pc-2' and source['account'] == 'me' and source['online']
    with pytest.raises(HTTPException) as exc:
        push('pc-1')
    assert exc.value.status_code == 409


def test_no_gateway_selection_inheritance_or_cross_account_checkpoint(client):
    with Session.begin() as s:
        old = bridge(s, 'qq')
        old.account, old.groups, old.selected, old.cursors = 'me', {'g': {'name': '模拟群'}}, ['g'], {'g': 10}
    assert post(client, cursor=1, messages=[MSG]).status_code == 409
    assert post(client, cursor=500, reader_status='waiting').json()['selected'] == []
    source = client.get('/api/groups').json()['sources']['qq']
    assert source['device_id'] == DEVICE and source['status'] == '等待目标群窗口' and source['online']
    assert post(client, cursor=1, messages=[MSG]).status_code == 409
    choose(client)
    assert post(client, cursor=1, messages=[MSG]).json()['accepted'] == 1
    assert post(client, account='other').status_code == 409
    assert post(client, account='other', cursor=1, messages=[MSG]).status_code == 409
    back = post(client).json()
    assert back['selected'] == ['g'] and back['cursor'] == 1


def test_gap_heartbeat_requires_selection_and_is_idempotent(client):
    assert post(client, gaps=[GAP]).status_code == 409
    post(client).raise_for_status()
    choose(client)
    assert post(client, gaps=[dict(GAP, id='gp-other', room='other')]).status_code == 409
    with Session() as s:
        assert not s.scalar(select(GroupGap))
    body = post(client, gaps=[GAP, GAP]).json()
    assert body['gaps_accepted'] == 1 and body['gaps_duplicates'] == 1
    repeated = post(client, gaps=[GAP]).json()
    assert repeated['gaps_accepted'] == 0 and repeated['gaps_duplicates'] == 1
    with Session() as s:
        row = s.get(GroupGap, gap_key('qq', 'me', 'g', 'gp1'))
        assert row.device == DEVICE and row.platform == 'qq' and row.account == 'me'
        assert row.room == 'g' and row.reason == 'no_reliable_overlap'
        assert row.observed == '2026-12-01T10:10:00+00:00'
        assert row.previous_observed == '2026-12-01T10:00:00+00:00'
        assert (row.previous_rows, row.current_rows, row.legacy_baseline) == (3, 3, False)
    assert post(client, gaps=[dict(GAP, current_rows=4)]).status_code == 409
    assert post(client, account='other', gaps=[dict(GAP, id='gp2')]).status_code == 409
    dashboard = client.get('/api/groups').json()['sources']['qq']
    assert dashboard['gaps'] == {'g': {'count': 1, 'last': '2026-12-01T10:10:00+00:00'}}
    with Session() as s:
        events = list(s.scalars(select(Event).filter_by(kind='collector_gap')))
        assert len(events) == 1 and 'gp1' not in str(events[0].detail)


def test_gap_epoch_must_match_current_selection(client):
    post(client).raise_for_status()
    choose(client)
    first = post(client).json()['epochs']['g']
    source = client.get('/api/groups').json()['sources']['qq']
    client.post('/api/groups', json=dict(platform='qq', version=source['version'], groups=[])).raise_for_status()
    choose(client)
    second = post(client).json()['epochs']['g']
    assert first and second and first != second

    stale = dict(GAP, id='gp-stale', epoch=first)
    body = post(client, gaps=[stale]).json()
    assert body['gaps_rejected'] == ['gp-stale']
    assert body['gaps_accepted'] == 0 and body['gaps_duplicates'] == 0

    missing = dict(GAP, id='gp-missing', epoch=None)
    body = post(client, gaps=[missing]).json()
    assert body['gaps_rejected'] == ['gp-missing']

    fresh = dict(GAP, id='gp-fresh', epoch=second)
    body = post(client, gaps=[fresh]).json()
    assert body['gaps_accepted'] == 1 and body['gaps_rejected'] == []
    with Session() as s:
        assert s.scalar(select(GroupGap).filter_by(key=gap_key('qq', 'me', 'g', 'gp-fresh')))
        assert s.scalar(select(GroupGap).filter_by(key=gap_key('qq', 'me', 'g', 'gp-stale'))) is None
        events = list(s.scalars(select(Event).filter_by(kind='collector_gap')))
        assert any(row.detail.get('rejected') == 1 for row in events)
        assert any(row.detail.get('accepted') == 1 for row in events)


def test_gap_shapes_and_mixed_message_batches_are_rejected(client):
    post(client).raise_for_status()
    choose(client)
    assert post(client, messages=[MSG], gaps=[GAP], cursor=1).status_code == 422
    for fields in [
        dict(gaps=[GAP] * 101),
        dict(gaps=[dict(GAP, observed='2026-12-01T10:00:00')]),
        dict(gaps=[dict(GAP, legacy_baseline='false')]),
        dict(gaps=[dict(GAP, reason='NoReliable')]),
        dict(gaps=[dict(GAP, previous_rows=True)]),
        dict(gaps=[dict(GAP, extra=1)]),
    ]:
        response = post(client, **fields)
        assert response.status_code == 422
        assert 'gp1' not in response.text


@pytest.mark.parametrize(('platform', 'source'), [('qq', 'qq'), ('wechat', 'wechat'), ('telegram', 'telegram_reader')])
def test_replay_dedup_attribution_and_bot_separation(client, platform, source):
    with Session.begin() as s:
        bot = bridge(s, 'telegram')
        bot.account, bot.cursors = '123', {'report_status': '已提交'}
    post(client, platform=platform).raise_for_status()
    choose(client, source)
    second = dict(MSG, id='m2', reply_to='m1', body='bearer mock-secret')
    batch = dict(platform=platform, cursor=2**32, messages=[MSG, second, MSG])
    first = post(client, **batch).json()
    assert first['accepted'] == 2 and first['duplicates'] == 1
    assert post(client, **batch).json() == first | dict(accepted=0, duplicates=3)
    assert post(client, **dict(batch, messages=[MSG])).status_code == 409
    assert post(client, **dict(batch, cursor=1)).status_code == 409
    assert post(client, **dict(batch, cursor=2**32 + 1)).json()['duplicates'] == 3
    dashboard = client.get('/api/groups').json()['sources']
    assert dashboard[source]['stats']['g']['pending'] == 2
    assert dashboard['telegram']['bound'] and dashboard['telegram']['report'] == '已提交'
    with Session() as s:
        key = message_key(source, 'me', 'g', 'm2')
        row = s.get(Inbox, key)
        assert row.name == '模拟群' and row.sender == 'member' and row.body == '[已隐藏密钥]'
        assert row.published == '2026-12-01T10:00:00+00:00'
        assert s.get(ReplyLink, key).parent == message_key(source, 'me', 'g', 'm1')
        events = list(s.scalars(select(Event).filter_by(kind='collector_ingest')))
        assert len(events) == 2
        assert 'mock-secret' not in str(events[0].detail) and 'hello' not in str(events[0].detail)


def test_failed_batch_atomic_and_stale_groups_cannot_restore_selection(client):
    post(client).raise_for_status()
    choose(client)
    for other in [dict(MSG, room='other'), dict(MSG, sender='me'), dict(MSG, body='changed')]:
        assert post(client, messages=[MSG, other], cursor=2).status_code == 409
    with Session() as s:
        assert not s.scalar(select(Inbox)) and not s.scalar(select(Checkpoint))
    assert post(client, groups=GROUPS[1:]).json()['selected'] == []
    assert post(client, messages=[MSG], cursor=2).status_code == 409
    assert post(client).json()['selected'] == []


def test_renamed_room_needs_fresh_approval(client):
    post(client).raise_for_status()
    choose(client)
    assert post(client, groups=[dict(id='g', name='新群名')]).json()['selected'] == []
    assert post(client, cursor=1, messages=[MSG]).status_code == 409


def test_concurrent_retries_commit_once(client):
    post(client).raise_for_status()
    choose(client)
    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(lambda _: post(client, cursor=1, messages=[MSG]).json(), range(2)))
    assert sorted(r['accepted'] for r in results) == [0, 1]
    assert post(client).json()['cursor'] == 1
