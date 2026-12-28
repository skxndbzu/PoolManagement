import json
import time
from types import SimpleNamespace

import httpx
import pytest
from fastapi import HTTPException
from pydantic import ValidationError
from sqlalchemy import func, select

from app import group_worker as worker
from app.config import settings
from app.db import Session, AnalysisCall, Lead
from app.group_inbox import Inbox, bridge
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


def upload(platform='qq', room='88', count=0, body='求推荐稳定的 API', cursor=1, bodies=None):
    values = list(bodies) if bodies is not None else [body] * count
    return persist(Batch(device_id='laptop', platform=platform, account='123', cursor=cursor,
                         groups=[dict(id='88', name='测试群'), dict(id='89', name='安静群')],
                         messages=[dict(id=str(i), sender=str(i + 4), label='测试昵称', room=room, body=value,
                                        published='2026-01-01T12:34:56Z') for i, value in enumerate(values)]))


def setup_group(client, platform='qq'):
    result = upload(platform)
    source = 'telegram_reader' if platform == 'telegram' else platform
    selection = dict(platform=source, version=result['version'], groups=['88'])
    chosen = client.post('/api/groups', json=selection)
    assert chosen.status_code == 200
    assert client.post('/api/groups', json=selection).status_code == 409
    assert client.get('/api/groups', headers={'Authorization': 'Bearer test-operator'}).status_code == 403
    return chosen.json()['version']


def hit(entry, quote=None, reason='正在找稳定的模型接口'):
    text = entry['text'] if quote is None else quote
    return dict(index=entry['index'], decision='hit', reason=reason,
                evidence=[dict(kind=kind, text=text) for kind in ('personal', 'model', 'intent')])


def model(monkeypatch, make, seen=None):
    config = settings().model_copy(update=dict(llm_model='test', llm_base_url='https://model.test/v1',
                                  llm_api_key='mock', llm_input_per_million=1, llm_output_per_million=1))
    monkeypatch.setattr(worker, 'configured', lambda: True)
    monkeypatch.setattr(worker, 'model_settings', lambda: config)

    def post(url, **kwargs):
        prompt = kwargs['json']['messages'][0]['content']
        if seen is not None:
            seen.append(prompt)
        payload = kwargs['json']['messages'][1]['content']
        assert '测试群' not in payload and '测试昵称' not in payload
        entries = json.loads(payload)
        decisions = make(entries)
        return httpx.Response(200, request=httpx.Request('POST', url), json={
            'usage': {'prompt_tokens': 80, 'completion_tokens': 20},
            'choices': [{'finish_reason': 'stop',
                         'message': {'content': json.dumps({'decisions': decisions})}}]})
    monkeypatch.setattr(httpx, 'post', post)
    return config


def all_hits(entries):
    return [hit(entry) for entry in entries]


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
    cfg = model(monkeypatch, all_hits)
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


def test_custom_group_prompt_still_gets_output_schema(client, monkeypatch):
    setup_group(client)
    upload(count=1, body='需要购买 API')
    seen = []
    model(monkeypatch, all_hits, seen=seen)
    monkeypatch.setattr(worker, 'current_prompt', lambda s, scope: ('旧提示词只输出 matches', 9))
    assert '识别 1' in worker.analyze_batch()
    assert len(seen) == 1 and '【严格判定输出】' in seen[0] and '"decisions"' in seen[0]


def test_group_prompt_has_narrow_triage_examples_and_schema_suffix():
    from app.lead_prompts import PROMPT
    for phrase in ('个人自用', 'GPT-4.1 API', '哪里有便宜的 GPT API',
                   '公司采购 GPT API', '我出低价 GPT API', '怎么调 GPT 温度'):
        assert phrase in PROMPT
    assert '"decisions"' in worker.TRIAGE_SUFFIX
    assert 'quoted_context' in worker.TRIAGE_SUFFIX
    assert 'personal' in worker.TRIAGE_SUFFIX and 'intent' in worker.TRIAGE_SUFFIX


def test_triage_hit_review_exclude_and_evidence(client, monkeypatch):
    setup_group(client)
    bodies = [
        "我个人写插件，想买稳定的 GPT-4.1 API，按量付费，有推荐吗",
        "哪里有便宜的 GPT API",
        "我出低价 GPT API",
    ]
    upload(bodies=bodies)

    def make(entries):
        decisions = []
        for entry in entries:
            if entry['text'].startswith('我个人'):
                decisions.append(dict(
                    index=entry['index'], decision='hit', reason='个人明确求购 GPT API',
                    evidence=[dict(kind='personal', text='我个人写插件'),
                              dict(kind='model', text='GPT-4.1 API'),
                              dict(kind='intent', text='想买稳定的 GPT-4.1 API，按量付费')]))
            elif '哪里有便宜' in entry['text']:
                decisions.append(dict(index=entry['index'], decision='review', reason='缺少个人自用证据'))
            else:
                decisions.append(dict(index=entry['index'], decision='exclude', reason='卖家报价广告',
                                      evidence=[dict(kind='intent', text='我出低价 GPT API')]))
        return decisions

    model(monkeypatch, make)
    result = worker.analyze_batch()
    assert '识别 1' in result and '待核 1' in result and '排除 1' in result
    assert client.get('/api/groups').json()['counts'] == {'ready': 1, 'review': 1, 'ignored': 1}
    with Session() as s:
        rows = {row.state: row for row in s.scalars(select(Inbox).where(Inbox.room == '88'))}
        assert set(rows) == {'ready', 'review', 'ignored'}
        hit_row, review_row, ignored = rows['ready'], rows['review'], rows['ignored']
        assert review_row.body == '哪里有便宜的 GPT API'
        assert review_row.label == '测试昵称' and review_row.reason == '缺少个人自用证据'
        lead = s.get(Lead, hit_row.lead_id)
        assert lead.author == '测试昵称' and lead.text.startswith('我个人写插件')
        assert {(item['kind'], item['text']) for item in lead.analysis['evidence_items']} == {
            ('personal', '我个人写插件'), ('model', 'GPT-4.1 API'),
            ('intent', '想买稳定的 GPT-4.1 API，按量付费')}
        assert ignored.body == '' and ignored.label == '' and ignored.sender == ''
        assert ignored.reason == '卖家报价广告'
        call = s.scalar(select(AnalysisCall))
        assert call.result['hits'] == 1 and call.result['review'] == 1 and call.result['exclude'] == 1
        assert call.result['schema'] == worker.TRIAGE_SCHEMA_VERSION and call.result['elapsed_ms'] >= 0


def test_triage_missing_decision_goes_to_review_without_clearing(client, monkeypatch):
    setup_group(client)
    upload(bodies=['第一条普通消息', '第二条普通消息'])
    model(monkeypatch, lambda entries: [hit(entries[0])])
    assert '核查' in worker.analyze_batch()
    with Session() as s:
        rows = list(s.scalars(select(Inbox).where(Inbox.room == '88')))
        assert {row.state for row in rows} == {'review'}
        assert {row.body for row in rows} == {'第一条普通消息', '第二条普通消息'}
        assert all(row.label == '测试昵称' for row in rows)
        assert s.scalar(select(func.count()).select_from(Lead)) == 1


def test_hit_requires_all_three_evidence_kinds():
    payload = dict(decisions=[dict(index=0, decision='hit', reason='需求', evidence=[
        dict(kind='personal', text='我个人')])])
    with pytest.raises(ValidationError):
        worker.Result.model_validate_json(json.dumps(payload))
    bad_decision = dict(decisions=[dict(index=0, decision='maybe', reason='需求', evidence=[])])
    with pytest.raises(ValidationError):
        worker.Result.model_validate_json(json.dumps(bad_decision))


def test_fabricated_evidence_and_deselection(client, monkeypatch):
    version = setup_group(client)
    upload(count=1, body='你好')
    model(monkeypatch, lambda entries: [hit(entry, quote='采购 API') for entry in entries])
    assert '核查' in worker.analyze_batch()
    assert client.get('/api/groups').json()['counts'] == {'review': 1}
    with Session() as s:
        row = s.scalar(select(Inbox).where(Inbox.room == '88'))
        assert row.state == 'review' and row.body == '你好' and row.label == '测试昵称'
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
    model(monkeypatch, all_hits)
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
    model(monkeypatch, all_hits)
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
