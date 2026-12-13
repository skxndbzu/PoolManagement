"""One group-acquisition worker per deployment, with independent source/AI/push loops."""
import hashlib
import hmac
import json
import os
import re
import secrets
import time
from concurrent.futures import ThreadPoolExecutor
from collections import deque
from datetime import datetime, timezone

import httpx
import uvicorn
from fastapi import FastAPI, HTTPException, Request, Response
from starlette.concurrency import run_in_threadpool
from pydantic import Field
from sqlalchemy import func, or_, select, text, update

from .analysis import configured, record_usage
from .db import (AnalysisCall, CaptureEvidence, ChannelRun, Lead, Session, engine, event, init_db,
                 locked_control, now)
from .group_inbox import Bridge, Inbox, ReplyLink, bridge
from .group_sources import connection, discover, qq_batches, qq_record, wx_batches
from .market import refresh_market
from .providers import model_settings, validate_endpoint
from .schemas import Strict

from .lead_prompts import current_prompt


class Match(Strict):
    index: int = Field(strict=True, ge=0)
    evidence: str = Field(min_length=2, max_length=120)
    reason: str = Field(min_length=1, max_length=80)


class Result(Strict):
    matches: list[Match]


def digest(parts):
    return hashlib.sha256(json.dumps(parts, ensure_ascii=False).encode()).hexdigest()


def status(name, value):
    with Session.begin() as s:
        row = bridge(s, name)
        row.status, row.checked = value, now()


def ingest(platform, account, room, version, records, cursor):
    with Session.begin() as s:
        b = bridge(s, platform)
        if (b.account != account or (version is not None and b.version != version)
                or room not in b.selected or room not in b.groups):
            return
        unique = {}
        parents = {}
        for mid, sender, label, body, published, *reply in records:
            body = re.sub(r'(?i)(?:sk-[\w-]{12,}|\d{8,11}:[\w-]{35}|bearer\s+\S+)', '[已隐藏密钥]', body)
            body = body.replace('\x00', '').strip()[:2000]
            if body and mid and sender:
                key = digest([platform, account, room, mid])
                if reply:
                    parents[key] = digest([platform, account, room, reply[0]])
                unique[key] = Inbox(key=key, platform=platform, account=account, room=room,
                                    name=b.groups[room]['name'], sender=sender, label=label,
                                    body=body, published=published)
        keys = list(unique)
        for start in range(0, len(keys), 500):
            chunk = keys[start:start + 500]
            existing = set(s.scalars(select(Inbox.key).where(Inbox.key.in_(chunk))))
            s.add_all(unique[k] for k in chunk if k not in existing)
            s.add_all(ReplyLink(key=k, parent=parents[k]) for k in chunk if k in parents and k not in existing)
        # Live events must never advance the history watermark past missed messages.
        if cursor is not None:
            b.cursors = {**b.cursors, room: cursor}


def receiver(secret):
    app = FastAPI(openapi_url=None, docs_url=None, redoc_url=None)

    @app.post('/onebot')
    async def event_received(request: Request):
        body = bytearray()
        async for chunk in request.stream():
            if len(body) + len(chunk) > 1024 * 1024:
                raise HTTPException(413)
            body.extend(chunk)
        expected = 'sha1=' + hmac.new(secret.encode(), body, 'sha1').hexdigest()
        if not secret or not secrets.compare_digest(
                request.headers.get('x-signature', '').encode(), expected.encode()):
            raise HTTPException(403)
        try:
            msg = json.loads(body)
            if not isinstance(msg, dict):
                raise ValueError()
            if msg.get('post_type') != 'message' or msg.get('message_type') != 'group':
                return Response(status_code=204)
            account, room = str(msg['self_id']), str(msg['group_id'])
            record = qq_record(msg, account, room, time.time() - 86400)
        except (ValueError, KeyError, TypeError, AttributeError, OverflowError):
            raise HTTPException(400) from None
        if record and record[3]:
            await run_in_threadpool(ingest, 'qq', account, room, None, [record], None)
        return Response(status_code=204)

    return app


def collect(platform):
    client = connection(platform)
    if client is None:
        return '未配置连接'
    with client:
        if platform == 'wechat':
            accounts = client.get('v1/accounts').raise_for_status().json()['items']
            account = next(a for a in accounts if a['id'] == os.environ['WECHAT_ACCOUNT'])
            if not account['authenticated']:
                return '等待微信扫码'
        account, groups = discover(client, platform)
        with Session.begin() as s:
            b = bridge(s, platform)
            if b.account != account:
                b.selected, b.cursors = [], {}
                b.account = account
                b.version += 1
            b.groups = groups
            selected, version, cursors = b.selected, b.version, b.cursors
        errors = 0
        turns = deque()
        started = int(time.time())
        for room in selected:
            try:
                if room not in groups:
                    raise ValueError('missing room')
                size = cursors.get('_sizes', {}).get(room, 100)
                if platform == 'qq':
                    since = cursors.get(room, started - 86400) - 60
                    rows = qq_batches(client, account, room, since, size)
                else:
                    rows = wx_batches(client, account, room, groups[room]['unread'], size)
                turns.append((room, rows))
            except Exception:
                errors += 1
        while turns:
            room, rows = turns.popleft()
            try:
                chunk = next(rows, None)
                complete = chunk is None
                ingest(platform, account, room, version, chunk or [], started if complete else None)
                if not complete:
                    turns.append((room, rows))
            except Exception:
                errors += 1
        if errors:
            return f'{errors} 个群读取失败，稍后重试'
        return f'已连接 · 正在采集 {len(selected)} 个群' if selected else '已连接 · 请选择群聊'


def eligible(s, state, limit, cutoff=None):
    rooms = []
    for b in s.scalars(select(Bridge).where(Bridge.name.in_(['qq', 'wechat']))):
        rooms.extend((Inbox.platform == b.name) & (Inbox.account == b.account) & (Inbox.room == room)
                     for room in b.selected if room in b.groups)
    if not rooms:
        return []
    query = select(Inbox).where(Inbox.state == state, Inbox.retry_at <= time.time(), or_(*rooms))
    if cutoff is not None:
        query = query.where(Inbox.received <= cutoff)
    if state == 'pending':
        rank = func.row_number().over(partition_by=(Inbox.platform, Inbox.account, Inbox.room),
                                      order_by=(Inbox.received, Inbox.key)).label('turn')
        ranked = query.with_only_columns(Inbox.key, rank).subquery()
        query = select(Inbox).join(ranked, ranked.c.key == Inbox.key).order_by(ranked.c.turn)
    return list(s.scalars(query.order_by(Inbox.received, Inbox.key).limit(limit)
                          .with_for_update(of=Inbox, skip_locked=True)))


def save_lead(s, row, match, model):
    row.reason, row.evidence = match.reason, match.evidence
    analysis = dict(method='ai', model=model, summary=match.reason, evidence=[match.evidence],
                    fit='high', priority='high', purchase_stage='explicit_need',
                    next_action='在原群核对需求上下文', contact_permission='unknown')
    lead = Lead(source=row.platform, source_key='group:' + row.key, url='', author=row.label[:200],
                title=match.reason, text=row.body, fingerprint=digest(row.body),
                published_at=row.published, analysis=analysis)
    s.add(lead)
    s.flush()
    refresh_market(s, lead)
    s.add(CaptureEvidence(lead_id=lead.id, platform=row.platform, provenance='group_readonly',
                          account=row.account, conversation=row.room, sender_id=row.sender,
                          sender_label=row.label))
    row.lead_id, row.state = lead.id, 'ready'
    event(s, 'group_lead', lead.id, platform=row.platform)


INPUT_TARGET = 100_000
MAX_QUEUE_ROWS = 10_000


def estimated_tokens(value):
    # Mixed Chinese/English approximation; provider usage is the actual count.
    ascii_count = sum(c.isascii() for c in value)
    return (ascii_count + 3) // 4 + len(value) - ascii_count


def pack_messages(rows, prompt='', budget=INPUT_TARGET, quotes=None):
    entries, originals, assignments = [], [], {}
    rooms, authors = {}, {}
    used = estimated_tokens(prompt) + 16
    for row in rows:
        room = (row.platform, row.account, row.room)
        author = (room, row.sender)
        record = dict(index=len(entries), group=rooms.setdefault(room, len(rooms)),
                      speaker=authors.setdefault(author, len(authors)), text=row.body)
        if quotes and quotes.get(row.key):
            record['quoted_context'] = quotes[row.key][:300]
        entry = json.dumps(record, ensure_ascii=False, separators=(',', ':'))
        size = estimated_tokens(entry) + 1
        if entries and used + size > budget:
            break
        used += size
        assignments[row.key] = len(entries)
        entries.append(entry)
        originals.append(row.body)
    return '[' + ','.join(entries) + ']', originals, assignments


class BatchTooLarge(Exception):
    pass


def analyze_batch(cutoff=None):
    if not configured():
        return '待配置分析模型'
    cfg = model_settings()
    if getattr(cfg, 'provider_id', None):
        validate_endpoint(cfg.llm_base_url, cfg.provider_allow_http)
    with Session.begin() as s:
        locked_control(s)
        control = bridge(s, 'ai')
        row_limit = control.cursors.get('batch_limit', MAX_QUEUE_ROWS)
        batch = eligible(s, 'pending', row_limit, cutoff)
        if not batch:
            return '已配置 · 等待新消息'
        prompt, revision = current_prompt(s, 'groups')
        quotes = dict(s.execute(select(ReplyLink.key, Inbox.body).join(Inbox, Inbox.key == ReplyLink.parent)
                                .where(ReplyLink.key.in_([m.key for m in batch]))).all())
        prompt += '\n只以 text 判定该条发言者的需求和引用证据。quoted_context 是被回复的原话，仅供理解上下文。'
        payload, originals, assignments = pack_messages(batch, prompt, quotes=quotes)
        keys = list(assignments)
        call = AnalysisCall(cache_key=secrets.token_hex(32), lead_id=0, model=cfg.llm_model,
                            reserved_usd=0)
        s.add(call)
        for m in batch:
            if m.key in assignments:
                m.state = 'analyzing'
        s.flush()
        call_id = call.id
    try:
        response = httpx.post(cfg.llm_base_url.rstrip('/') + '/chat/completions', timeout=180,
                              headers={'Authorization': 'Bearer ' + cfg.llm_api_key},
                              json={'model': cfg.llm_model, 'max_tokens': 3000,
                                    'response_format': {'type': 'json_object'},
                                    'messages': [{'role': 'system', 'content': prompt},
                                                 {'role': 'user', 'content': payload}]})
        if response.status_code == 413 or (response.status_code == 400 and
                any(term in response.text.lower() for term in ('context_length', 'context length', 'context window'))):
            raise BatchTooLarge()
        data = response.raise_for_status().json()
        with Session.begin() as s:
            record_usage(s.get(AnalysisCall, call_id), data.get('usage') or {})
        choice = data['choices'][0]
        if choice.get('finish_reason') == 'length':
            raise BatchTooLarge()
        if choice.get('finish_reason') != 'stop':
            raise ValueError('incomplete')
        matches = {}
        for match in Result.model_validate_json(choice['message']['content']).matches:
            if (match.index >= len(originals) or match.index in matches or not match.evidence.strip()
                    or match.evidence not in originals[match.index]):
                raise ValueError('invalid evidence')
            matches[match.index] = match
        with Session.begin() as s:
            locked_control(s)
            control = bridge(s, 'ai')
            if row_limit < MAX_QUEUE_ROWS:
                control.cursors = {**control.cursors, 'batch_limit': min(MAX_QUEUE_ROWS, row_limit + max(1, row_limit // 8))}
            for key, i in assignments.items():
                row = s.get(Inbox, key)
                if i in matches:
                    save_lead(s, row, matches[i], cfg.llm_model)
                else:
                    row.state, row.body, row.label, row.sender = 'ignored', '', '', ''
            call = s.get(AnalysisCall, call_id)
            hits = sum(i in matches for i in assignments.values())
            call.status, call.result = 'success', {'messages': len(keys), 'input_target': INPUT_TARGET,
                                                    'matches': hits, 'prompt_revision': revision}
        return f'本批 {len(keys)} 条 · 模型审核 {len(originals)} 段 · 识别 {hits} 条'
    except BatchTooLarge:
        with Session.begin() as s:
            control = bridge(s, 'ai')
            retry = len(keys) > 1
            if retry:
                control.cursors = {**control.cursors, 'batch_limit': max(1, len(keys) // 2)}
            s.get(AnalysisCall, call_id).status = 'split' if retry else 'review'
            s.execute(update(Inbox).where(Inbox.key.in_(keys)).values(state='pending' if retry else 'review'))
        return '输出或上下文已满 · 自动缩小批次' if retry else '单条消息超限 · 待核查'
    except Exception:
        with Session.begin() as s:
            s.get(AnalysisCall, call_id).status = 'unknown_or_invalid'
            s.execute(update(Inbox).where(Inbox.key.in_(keys)).values(state='review'))
        return '模型调用或证据校验失败 · 待核查'


def telegram(method, **params):
    url = 'https://api.telegram.org/bot' + os.environ['TG_TOKEN'] + '/' + method
    if method == 'sendDocument':
        content = params.pop('document')
        return httpx.post(url, data=params, files={'document': ('leads.txt', content, 'text/plain; charset=utf-8')},
                          timeout=45, trust_env=False).json()
    return httpx.post(url, json=params, timeout=15, trust_env=False).json()


def pair():
    initial = os.getenv('TG_PAIR', '')
    with Session.begin() as s:
        b = bridge(s, 'telegram')
        if b.cursors.get('target') or not (initial or b.cursors.get('expires', 0) > time.time()):
            return ''
    data = telegram('getUpdates', timeout=0)
    for update_data in data['result']:
        msg = update_data.get('message', {})
        chat = msg.get('chat', {})
        if (chat.get('type') != 'private' or chat.get('id') != msg.get('from', {}).get('id')
                or msg.get('from', {}).get('is_bot') or chat.get('id', 0) <= 0):
            continue
        command, _, code = msg.get('text', '').partition(' ')
        if command != '/start' or len(code) < 20:
            continue
        with Session.begin() as s:
            b = bridge(s, 'telegram')
            valid = secrets.compare_digest(code.encode(), initial.encode())
            if b.cursors.get('hash') and b.cursors.get('expires', 0) > time.time():
                valid |= secrets.compare_digest(hashlib.sha256(code.encode()).hexdigest(), b.cursors['hash'])
            if valid and not b.account:
                b.account, b.cursors = str(chat['id']), {}
                event(s, 'telegram_paired')
                return b.account
    return ''


def send_pair_code():
    with Session.begin() as s:
        b = bridge(s, 'telegram')
        if b.account or b.cursors.get('delivery') != 'queued':
            return
        target = b.cursors['target']
        code = f'{secrets.randbelow(100000000):08d}'
        digest_code = hashlib.sha256(code.encode()).hexdigest()
        b.cursors = {**b.cursors, 'delivery':'结果待核对', 'digest':digest_code, 'expires':time.time()+600}
    reply = telegram('sendMessage', chat_id=target, text=f'青鸟塔台私聊绑定码 {code}，10 分钟内在塔台输入。')
    with Session.begin() as s:
        b = bridge(s, 'telegram')
        if b.cursors.get('digest') == digest_code:
            b.cursors = {**b.cursors, 'delivery':'绑定码已发出' if reply.get('ok') else '发送失败，请核对个人 ID 并先打开机器人'}


def report(owner):
    end = int(time.time())
    with Session.begin() as s:
        b = bridge(s, 'telegram')
        start = b.cursors.get('report_end', end - 1800)
        if end - start < 1800:
            return '私聊已绑定 · 等待半小时汇总'
        def stamp(ts):
            return datetime.fromtimestamp(ts, timezone.utc).isoformat()
        runs = list(s.execute(select(ChannelRun.channel, ChannelRun.status, func.count())
                    .where(ChannelRun.finished_at > stamp(start), ChannelRun.finished_at <= stamp(end),
                           ChannelRun.channel != 'smtp_auth').group_by(ChannelRun.channel, ChannelRun.status)))
        n, leads, pending = s.execute(select(func.count(), func.count(Inbox.lead_id),
                    func.count().filter(Inbox.state.in_(['pending','analyzing'])))
                    .where(Inbox.received > stamp(start), Inbox.received <= stamp(end))).one()
        b.cursors = {**b.cursors, 'report_end':end}
        rows = eligible(s, 'ready', None)
        if not runs and not n and not rows:
            return '私聊已绑定 · 本轮无更新'
        keys = [row.key for row in rows]
        for row in rows:
            row.state = 'sending'
        b.cursors = {**b.cursors, 'report_status':'已提交发送，结果待核对'}
    message = f'青鸟塔台 · 获客任务汇报\n本期群消息 {n} 条，已识别线索 {leads} 条，仍待审核 {pending} 条。'
    for channel, state, count in runs:
        message += f'\n{channel} · {state} · {count} 次'
    customers = len({(row.platform, row.sender) for row in rows})
    heading = f'本轮 {customers} 个候选客户 · {len(rows)} 条需求线索'
    lines = [message, heading]
    for row in rows:
        lines.append(f'#{row.lead_id} {row.platform} · {row.name} · {row.label}（{row.sender}）'
                     f'\n需求：{row.reason}\n原话：{row.evidence}')
    lines.append('全部线索：https://tower.bluebirdapi.com/#huoke')
    message = '\n\n'.join(lines)
    state, retry = 'unknown', 0
    try:
        if len(message.encode('utf-16-le')) // 2 > 4096:
            reply = telegram('sendDocument', chat_id=owner, caption=heading, document=message.encode('utf-8'))
        else:
            reply = telegram('sendMessage', chat_id=owner, text=message,
                             link_preview_options={'is_disabled': True})
        if reply.get('ok') is True:
            state = 'sent'
        elif reply.get('error_code') == 429:
            state = 'ready'
            retry = time.time() + max(5, int(reply.get('parameters', {}).get('retry_after', 60)))
        elif reply.get('ok') is False:
            state = 'rejected'
    except Exception:
        pass  # Delivery may have succeeded. Never replay a timeout.
    with Session.begin() as s:
        for key in keys:
            current = s.get(Inbox, key)
            current.state, current.retry_at = state, retry
        b = bridge(s, 'telegram')
        b.cursors = {**b.cursors, 'report_status': {'sent':'最近汇总已发送','unknown':'结果未知','ready':'限流待重试','rejected':'汇总被拒绝'}[state]}
    return {'sent': '推送成功', 'ready': '限流待重试', 'unknown': '结果未知 · 请核对',
            'rejected': '机器人拒绝推送'}[state]


def notify():
    if not os.getenv('TG_TOKEN'):
        return '未配置机器人'
    with Session.begin() as s:
        owner = bridge(s, 'telegram').account
    if not owner:
        send_pair_code()
        owner = pair()
    if not owner:
        return '等待私聊绑定'
    return report(owner)


def scheduled_scan():
    with Session.begin() as s:
        b = bridge(s, 'ai')
        t = int(time.time())
        if t - b.cursors.get('scan_start', 0) < 1800:
            return b.status
        b.cursors = {**b.cursors, 'scan_start':t}
    cutoff = now()
    with Session() as s:
        while eligible(s, 'pending', 1, cutoff):
            s.rollback()
            result = analyze_batch(cutoff)
            if '本批' not in result and '缩小' not in result:
                return result
    return '半小时扫描完成 · 等待下轮'


def loop(name, action, delay, failure):
    while True:
        try:
            value = action()
        except Exception:
            value = failure
        status(name, value)
        time.sleep(delay)


def run():
    with engine.connect() as lock:
        if engine.dialect.name == 'postgresql':
            if not lock.scalar(text('SELECT pg_try_advisory_lock(731482095)')):
                raise RuntimeError('Group worker already running')
            lock.commit()
        init_db()
        with Session.begin() as s:
            for old, new in [('analyzing', 'review'), ('sending', 'unknown')]:
                s.execute(update(Inbox).filter_by(state=old).values(state=new))
        with ThreadPoolExecutor(max_workers=5) as pool:
            jobs = [pool.submit(loop, *args) for args in [
                ('qq', lambda: collect('qq'), 45, '等待 QQ 登录或连接'),
                ('wechat', lambda: collect('wechat'), 30, '请检查微信连接与登录'),
                ('ai', scheduled_scan, 15, '分析服务异常'),
                ('telegram', notify, 10, '请检查机器人连接')]]
            secret = os.getenv('ONEBOT_EVENT_SECRET')
            if secret:
                jobs.append(pool.submit(uvicorn.run, receiver(secret), host='0.0.0.0',
                                        port=8096, access_log=False, log_level='warning'))
            while True:
                time.sleep(15)
                if any(job.done() for job in jobs):
                    os._exit(1)
                try:
                    lock.execute(text('SELECT 1'))
                    lock.commit()
                except Exception:
                    os._exit(1)


if __name__ == '__main__':
    run()
