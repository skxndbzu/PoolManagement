"""Read-only NapCat OneBot v11 and agent-wechat v1 adapters."""
import html
import os
import re
import time
from datetime import datetime, timezone
from urllib.parse import quote

import httpx


def connection(platform):
    prefix = 'ONEBOT' if platform == 'qq' else 'WECHAT'
    url = os.getenv(prefix + '_URL', '').rstrip('/')
    token = os.getenv(prefix + '_TOKEN')
    if not url or not token:
        return None
    return httpx.Client(base_url=url + '/', headers={'Authorization': 'Bearer ' + token},
                        timeout=12, trust_env=False)


def onebot(client, action, **params):
    result = client.post(action, json=params).raise_for_status().json()
    if result.get('retcode') != 0 or result.get('status') != 'ok':
        raise ValueError('OneBot action failed')
    return result['data']


def page_batches(client, path, page_size=100):
    params = {'limit': page_size}
    seen = set()
    while True:
        data = client.get(path, params=params).raise_for_status().json()
        yield data['items']
        if not data.get('nextCursor'):
            return
        cursor = data['nextCursor']
        if cursor in seen:
            raise ValueError('pagination stalled')
        seen.add(cursor)
        params['cursor'] = cursor


def pages(client, path):
    for batch in page_batches(client, path):
        yield from batch


def threads(account):
    return 'v1/accounts/' + quote(account, safe='') + '/threads'


def discover(client, platform):
    if platform == 'qq':
        account = str(onebot(client, 'get_login_info')['user_id'])
        if not account.isdigit() or int(account) <= 0 or not onebot(client, 'get_status')['online']:
            raise ValueError('offline')
        groups = {str(g['group_id']): {'name': g['group_name']}
                  for g in onebot(client, 'get_group_list')}
    else:
        account = os.environ['WECHAT_ACCOUNT']
        groups = {g['id']: {'name': g.get('displayName') or g['id'], 'unread': g.get('unreadCount')}
                  for g in pages(client, threads(account))
                  if g.get('kind') == 'group' and g.get('accountId') == account}
    return account, groups


# Text-only adaptation of qq-live-digest receiver.flatten_message (508526a7).
# MIT, copyright 2026 wc985732-lang. See qq_live_digest.LICENSE.
def qq_text(message):
    content = message.get('message', message.get('raw_message', ''))
    if isinstance(content, str):
        return html.unescape(re.sub(r'\[CQ:[^\]]*]', '', content)).strip()
    parts = []
    for segment in content or []:
        if isinstance(segment, dict) and segment.get('type') == 'text':
            data = segment.get('data') or {}
            parts.append(str(data.get('text') or ''))
    return ''.join(parts).strip()


def qq_record(msg, account, group, since):
    # Common path for qq-live-digest style events and OneBot history replay.
    sender = str(msg.get('user_id') or '')
    stamp = int(msg.get('time') or 0)
    if (msg.get('post_type', 'message') != 'message' or msg.get('message_type') != 'group'
            or str(msg.get('group_id')) != group or str(msg.get('self_id', account)) != account
            or sender in ('', '0', account) or stamp < since or stamp > time.time() + 300
            or msg.get('message_id') in (None, '')):
        return None
    name = msg.get('sender') or {}
    record = (str(msg['message_id']), sender, name.get('card') or name.get('nickname') or sender,
            qq_text(msg), datetime.fromtimestamp(stamp, timezone.utc).isoformat())
    content = msg.get('message', msg.get('raw_message', ''))
    if isinstance(content, str):
        match = re.search(r'\[CQ:reply,id=(-?\d+)[,\]]', content)
        parent = match.group(1) if match else None
    else:
        parent = next((part.get('data', {}).get('id') for part in content or []
                       if isinstance(part, dict) and part.get('type') == 'reply'), None)
    return record + (str(parent),) if parent is not None else record


def qq_batches(client, account, group, since, page_size=100):
    # NapCat history anchors are message IDs, not numeric offsets.
    anchor = ''
    seen = set()
    while True:
        batch = onebot(client, 'get_group_msg_history', group_id=group, count=page_size,
                       message_seq=anchor, disable_get_url=True, parse_mult_msg=False)['messages']
        if not batch:
            return
        batch.sort(key=lambda m: int(m['time']))
        yield [record for msg in batch if (record := qq_record(msg, account, group, since))]
        if int(batch[0]['time']) < since or len(batch) < page_size:
            return
        anchor = str(batch[0]['message_id'])
        if anchor in seen:
            break
        seen.add(anchor)
    raise ValueError('history incomplete')


def wx_batches(client, account, group, unread, page_size=100):
    if unread is None:
        raise ValueError('unread count unavailable')
    if unread <= 0:
        return
    path = threads(account) + '/' + quote(group, safe='') + '/messages'
    for page in page_batches(client, path, page_size):
        records = []
        for msg in page:
            if (msg.get('threadId') != group or msg.get('accountId') != account
                    or msg.get('direction') != 'incoming'):
                continue
            if msg.get('senderId') and msg.get('type') == 1 and not msg.get('recall'):
                records.append((msg['id'], msg['senderId'], msg['senderId'], msg.get('body') or '', msg.get('createdAt') or ''))
            unread -= 1
            if unread <= 0:
                break
        yield records
        if unread <= 0:
            return


def wx_history(client, account, group, unread):
    for records in wx_batches(client, account, group, unread):
        yield from records
