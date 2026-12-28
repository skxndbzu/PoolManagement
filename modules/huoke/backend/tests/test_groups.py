import json
import time
from types import SimpleNamespace

import httpx
import pytest
from fastapi import HTTPException
from sqlalchemy import select

from app import group_worker as worker
from app.config import settings
from app.db import Session, AnalysisCall, Lead
from app.group_inbox import bridge
from app.group_ingest import Batch, persist


def test_pack_messages_preserves_attribution_and_defers_overflow():
    rows = [SimpleNamespace(key=i, platform='qq', account='a', room='r', sender=str(i), body='求 API')
            for i in range(300)]
    raw, originals, assignments = worker.pack_messages(rows, budget=2000)
    entries = json.loads(raw)
    assert 20 < len(entries) < 300
    assert len(entries) == len(originals) == len(assignments)
    assert entries[0]['speaker'] != entries[1]['speaker']
    assert entries[0]['index'] != entries[1]['index']


def upload(platform='qq', room='88', count=0, body='求推荐稳定的 API', cursor=1):
    return persist(Batch(device_id='laptop', platform=platform, account='123', cursor=cursor,
                         groups=[dict(id='88', name='测试群'), dict(id='89', name='安静群')],
                         messages=[dict(id=str(i), sender=str(i + 4), label='测试昵称', room=room, body=body,
                                        published='2026-01-01T12:34:56Z') for i in range(count)]))


def setup_group(client, platform='qq'):
    result = upload(platform)
    source = 'telegram_reader' if platform == 'telegram' else platform
    selection = dict(platform=source, version=result['version'], groups=['88'])
    chosen = client.post('/api/groups', json=selection)
    assert chosen.status_code == 200
    assert client.post('/api/groups', json=selection).status_code == 409
    assert client.get('/api/groups', headers={'Authorization': 'Bearer test-operator'}).status_code == 403
    return chosen.json()['version']


def model(monkeypatch, evidence):
    config = settings().model_copy(update=dict(llm_model='test', llm_base_url='https://model.test/v1',
                                  llm_api_key='mock', llm_input_per_million=1, llm_output_per_million=1))
    monkeypatch.setattr(worker, 'configured', lambda: True)
    monkeypatch.setattr(worker, 'model_settings', lambda: config)

    def post(url, **kwargs):
        payload = kwargs['json']['messages'][1]['content']
        assert '测试群' not in payload and '测试昵称' not in payload
        match = dict(index=0, evidence=evidence, reason='正在找稳定的模型接口')
        return httpx.Response(200, request=httpx.Request('POST', url), json={
            'usage': {'prompt_tokens': 80, 'completion_tokens': 20},
            'choices': [{'finish_reason': 'stop', 'message': {'content': json.dumps({'matches': [match]})}}]})
    monkeypatch.setattr(httpx, 'post', post)
    return config


def test_gateway_surfaces_removed_and_legacy_selection_inactive(client):
    for path in ('/onebot', '/api/groups/qq-login', '/api/groups/wechat-login'):
        assert client.post(path, json={}).status_code == 404
    assert not hasattr(worker, 'receiver') and not hasattr(worker, 'collect')
    with Session.begin() as s:
        old = bridge(s, 'qq')
        old.account, old.status = '123', '等待 QQ 登录或连接'
        old.groups, old.selected = {'88': {'name': '旧群'}}, ['88']
    dashboard = client.get('/api/groups').json()
    assert not {'qr', 'wx_qr', 'wx_failed'}.intersection(dashboard)
    source = dashboard['sources']['qq']
    assert not source['online'] and not source['groups'] and not source['selected']
    assert client.post('/api/groups', json=dict(platform='qq', groups=['88'], version=1)).status_code == 409
    assert upload()['selected'] == []
    with pytest.raises(HTTPException) as exc:
        upload(count=1)
    assert exc.value.status_code == 409


@pytest.mark.parametrize('platform', ['qq', 'wechat', 'telegram'])
def test_reader_ai_and_bot_pipeline(client, monkeypatch, platform):
    setup_group(client, platform)
    assert upload(platform, count=1)['accepted'] == 1
    assert upload(platform, count=1)['duplicates'] == 1
    assert client.get('/api/groups').json()['counts'] == {'pending': 1}
    cfg = model(monkeypatch, '推荐稳定的 API')
    cfg.ai_daily_budget = 0.000001
    assert '识别 1' in worker.analyze_batch()
    with Session() as s:
        assert s.scalar(select(AnalysisCall)).estimated_usd is None
        assert s.get(Lead, 2).author == '测试昵称'
    monkeypatch.setenv('TG_TOKEN', 'mock')
    monkeypatch.setenv('TG_PAIR', 'a' * 24)
    sent = []

    def fake(method, **params):
        if method == 'getUpdates':
            msg = {'text': '/start ' + 'a' * 24, 'chat': {'type': 'private', 'id': 42}, 'from': {'id': 42}}
            return {'result': [{'message': dict(msg, text='/start')},
                               {'message': dict(msg, chat={'type': 'group', 'id': 1})}, {'message': msg}]}
        sent.append(params)
        raise httpx.ReadTimeout('timeout')
    monkeypatch.setattr(worker, 'telegram', fake)
    assert '未知' in worker.notify()
    worker.notify()
    assert len(sent) == 1 and sent[0]['chat_id'] == '42' and '测试昵称' in sent[0]['text']
    assert client.get('/api/groups').json()['leads'][0]['state'] == 'unknown'


def test_fabricated_evidence_and_deselection(client, monkeypatch):
    version = setup_group(client)
    upload(count=1, body='你好')
    model(monkeypatch, '采购 API')
    assert '核查' in worker.analyze_batch()
    assert client.get('/api/groups').json()['counts'] == {'review': 1}
    client.post('/api/groups', json=dict(platform='qq', version=version, groups=[])).raise_for_status()
    with pytest.raises(HTTPException) as exc:
        upload(count=2, body='你好', cursor=2)
    assert exc.value.status_code == 409
    assert client.get('/api/groups').json()['counts'] == {'review': 1}


def test_private_pairing_and_successful_push(client, monkeypatch):
    setup_group(client)
    monkeypatch.delenv('TG_PAIR', raising=False)
    monkeypatch.setenv('TG_TOKEN', 'mock')
    path = '/api/groups/telegram'
    assert client.post(path, json={}, headers={'Authorization': 'Bearer test-operator'}).status_code == 403
    old, new = [client.post(path, json={}).json()['link'].split('start=')[1] for _ in range(2)]
    sent = []

    def fake(method, **params):
        if method == 'getUpdates':
            return {'result': [{'message': {'chat': {'type': 'private', 'id': uid},
                                'from': {'id': uid}, 'text': '/start ' + code}}
                                for uid, code in [(11, old), (22, new)]]}
        sent.append(params)
        return {'ok': True}
    monkeypatch.setattr(worker, 'telegram', fake)
    upload(count=1, body='需要购买 API')
    model(monkeypatch, '需要购买 API')
    worker.analyze_batch()
    assert worker.notify() == '推送成功'
    worker.notify()
    assert len(sent) == 1 and sent[0]['chat_id'] == '22'
    assert client.post(path, json={}).status_code == 409
    assert client.get('/api/groups').json()['counts'] == {'sent': 1}


def test_room_rotation_and_heartbeat(client):
    version = setup_group(client)
    selection = dict(platform='qq', version=version, groups=['88', '89'])
    assert client.post('/api/groups', json={**selection, 'page_sizes': {'88': 25}}).status_code == 422
    client.post('/api/groups', json=selection).raise_for_status()
    assert upload(count=100)['accepted'] == 100
    upload(room='89', count=1, cursor=2)
    with Session.begin() as s:
        assert {m.room for m in worker.eligible(s, 'pending', 2)} == {'88', '89'}
    source = client.get('/api/groups').json()['sources']['qq']
    assert source['device_id'] == 'laptop' and source['online']
    assert source['stats']['88']['pending'] == 100
    with Session.begin() as s:
        bridge(s, 'qq').checked = '2000-01-01T00:00:00+00:00'
    stale = client.get('/api/groups').json()['sources']['qq']
    assert not stale['online'] and stale['selected'] == ['88', '89']


def test_truncated_batch_requeues_and_splits(client, monkeypatch):
    setup_group(client)
    upload(count=4, body='需要购买 API')
    model(monkeypatch, '购买 API')
    with monkeypatch.context() as patch:
        patch.setattr(httpx,'post',lambda *a,**kw: httpx.Response(200,request=httpx.Request('POST','https://model.test'),
            json={'choices':[{'finish_reason':'length'}]}))
        assert '缩小' in worker.analyze_batch()
    assert client.get('/api/groups').json()['counts'] == {'pending':4}
    assert '本批 2 条' in worker.analyze_batch()

def test_outbound_owner_pair_and_hourly_result(client, monkeypatch):
    from app.db import ChannelRun, now
    monkeypatch.setenv('TG_TOKEN','test')
    sent = []
    def fake(method, **params):
        assert method == 'sendMessage'
        sent.append(params)
        return {'ok': True}
    monkeypatch.setattr(worker,'telegram',fake)
    path = '/api/groups/telegram'
    client.post(path+'/challenge',json={'chat_id':'42'}).raise_for_status()
    assert worker.notify() == '等待私聊绑定'
    import re
    code = re.search(r'[0-9]{8}',sent[0]['text']).group()
    assert client.post(path+'/confirm',json={'code':'00000000' if code!='00000000' else '11111111'}).status_code == 400
    client.post(path+'/confirm',json={'code':code}).raise_for_status()
    worker.notify()
    with Session.begin() as s:
        b = bridge(s,'telegram')
        b.cursors = {'report_end':int(time.time())-3700}
        s.add(ChannelRun(channel='github',status='success',finished_at=now()))
    monkeypatch.setattr(worker.time,'time',lambda: worker.datetime.now(worker.timezone.utc).timestamp()+2)
    worker.notify()
    worker.notify()
    assert len(sent)==2 and sent[1]['chat_id']=='42' and 'github' in sent[1]['text']
