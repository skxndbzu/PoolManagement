import hmac
import json
import time
from types import SimpleNamespace

import httpx
import pytest
from fastapi.testclient import TestClient
from sqlalchemy import select

from app import group_worker as worker
from app.config import settings
from app.db import Session, AnalysisCall, Lead
from app.group_inbox import bridge
from app.group_sources import discover, wx_history


def test_pack_messages_preserves_attribution_and_defers_overflow():
    rows = [SimpleNamespace(key=i, platform='qq', account='a', room='r', sender=str(i), body='求 API')
            for i in range(300)]
    raw, originals, assignments = worker.pack_messages(rows, budget=2000)
    entries = json.loads(raw)
    assert 20 < len(entries) < 300
    assert len(entries) == len(originals) == len(assignments)
    assert entries[0]['speaker'] != entries[1]['speaker']
    assert entries[0]['index'] != entries[1]['index']


def setup_group(client):
    with Session.begin() as s:
        b = bridge(s, 'qq')
        b.account = '123'
        b.groups = {'88': {'name': '测试群'}}
    selection = dict(platform='qq', version=1, groups=['88'])
    assert client.post('/api/groups', json=selection).status_code == 200
    assert client.post('/api/groups', json=selection).status_code == 409
    assert client.get('/api/groups', headers={'Authorization': 'Bearer test-operator'}).status_code == 403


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


def test_signed_live_event_and_history_share_dedup(client):
    setup_group(client)
    event = dict(post_type='message', message_type='group', group_id=88, self_id=123,
                 message_id=11, user_id=456, message='求推荐模型 API', time=int(time.time()))
    with TestClient(worker.receiver('fixture')) as receiver:
        def send(payload):
            raw = json.dumps(payload, ensure_ascii=False).encode()
            signature = 'sha1=' + hmac.new(b'fixture', raw, 'sha1').hexdigest()
            return receiver.post('/onebot', content=raw, headers={'X-Signature': signature})
        assert receiver.post('/onebot', json=event).status_code == 403
        for change in [dict(group_id=89), dict(self_id=321), dict(user_id=123),
                       dict(message_type='private'), dict(post_type='notice')]:
            assert send(dict(event, **change)).status_code == 204
        assert client.get('/api/groups').json()['counts'] == {}
        assert send(event).status_code == 204
        assert send(event).status_code == 204
        with Session.begin() as s:
            assert bridge(s, 'qq').cursors == {}
        assert client.get('/api/groups').json()['counts'] == {'pending': 1}
        worker.ingest('qq', '123', '88', 2, [worker.qq_record(event, '123', '88', 0)], 100)
        assert client.get('/api/groups').json()['counts'] == {'pending': 1}
        with Session.begin() as s:
            assert bridge(s, 'qq').cursors == {'88': 100}


def test_qq_pipeline(client, monkeypatch):
    setup_group(client)
    msg = dict(message_type='group', group_id=88, message_id=99, user_id=456, time=int(time.time()),
               sender={'card': '测试昵称'}, message=[{'type': 'text', 'data': {'text': '求推荐稳定的 API'}}])

    def handler(request):
        data = {'get_login_info': {'user_id': 123}, 'get_status': {'online': True},
                'get_group_list': [{'group_id': 88, 'group_name': '测试群'}],
                'get_group_msg_history': {'messages': [msg, dict(msg, user_id=123, message_id=100),
                    dict(msg, message_type='private', message_id=101), dict(msg, group_id=89, message_id=102),
                    dict(msg, time=1, message_id=103)]}}[request.url.path[1:]]
        return httpx.Response(200, json=dict(status='ok', retcode=0, data=data))
    monkeypatch.setattr(worker, 'connection', lambda _: httpx.Client(
        base_url='http://onebot.test/', transport=httpx.MockTransport(handler)))
    for _ in range(2):
        assert '正在采集' in worker.collect('qq')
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
    setup_group(client)
    worker.ingest('qq', '123', '88', 2, [('1', '4', 'user', '你好', '')], 1)
    model(monkeypatch, '采购 API')
    assert '核查' in worker.analyze_batch()
    assert client.get('/api/groups').json()['counts'] == {'review': 1}
    client.post('/api/groups', json=dict(platform='qq', version=2, groups=[])).raise_for_status()
    worker.ingest('qq', '123', '88', 2, [('2', '4', 'user', '你好', '')], 2)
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
    worker.ingest('qq', '123', '88', 2, [('1', '4', 'user', '需要购买 API', '')], 1)
    model(monkeypatch, '需要购买 API')
    worker.analyze_batch()
    assert worker.notify() == '推送成功'
    worker.notify()
    assert len(sent) == 1 and sent[0]['chat_id'] == '22'
    assert client.post(path, json={}).status_code == 409
    assert client.get('/api/groups').json()['counts'] == {'sent': 1}


def test_wechat_unread_only(monkeypatch):
    monkeypatch.setenv('WECHAT_ACCOUNT', 'abc')
    msg = dict(id='m1', threadId='room', accountId='abc', senderId='s', type=1, direction='incoming', body='hi')

    def handler(request):
        assert request.method == 'GET'
        if request.url.path.endswith('/threads'):
            return httpx.Response(200, json={'items': [dict(kind='direct', id='dm', accountId='abc'),
                dict(kind='group', id='room', accountId='abc', unreadCount=1)]})
        assert request.url.path == '/v1/accounts/abc/threads/room/messages'
        return httpx.Response(200, json={'items': [dict(msg, direction='outgoing'), msg, dict(msg, id='old')]})
    with httpx.Client(base_url='http://wx.test/', transport=httpx.MockTransport(handler)) as c:
        account, groups = discover(c, 'wechat')
        assert list(groups) == ['room']
        assert list(wx_history(c, account, 'room', 1)) == [('m1', 's', 's', 'hi', '')]

def test_room_rotation_and_page_size(client):
    setup_group(client)
    with Session.begin() as s:
        b = bridge(s, 'qq')
        b.groups = {**b.groups, '89': {'name':'quiet'}}
    selection = dict(platform='qq', version=2, groups=['88','89'], page_sizes={'88':25,'89':5})
    assert client.post('/api/groups', json={**selection, 'page_sizes':{'88':0}}).status_code == 422
    client.post('/api/groups', json=selection).raise_for_status()
    worker.ingest('qq','123','88',3,[(str(i),'s','s','消息','') for i in range(100)],None)
    worker.ingest('qq','123','89',3,[('q','s','s','求 API','')],None)
    with Session.begin() as s:
        assert {m.room for m in worker.eligible(s,'pending',2)} == {'88','89'}
    source = client.get('/api/groups').json()['sources']['qq']
    assert source['page_sizes'] == selection['page_sizes']
    assert source['stats']['88']['pending'] == 100


def test_truncated_batch_requeues_and_splits(client, monkeypatch):
    setup_group(client)
    worker.ingest('qq','123','88',2,[(str(i),'s','s','需要购买 API','') for i in range(4)],None)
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
