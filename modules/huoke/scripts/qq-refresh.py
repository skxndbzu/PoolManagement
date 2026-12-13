import hashlib
import json
from pathlib import Path
import urllib.request

config = json.loads(Path('/app/napcat/config/webui.json').read_text())
base = 'http://127.0.0.1:' + str(config['port']) + '/api/'
def call(path, body, auth=None):
    headers = {'Content-Type': 'application/json'}
    if auth:
        headers['Authorization'] = 'Bearer ' + auth
    request = urllib.request.Request(base + path, data=json.dumps(body).encode(), headers=headers)
    with urllib.request.urlopen(request, timeout=12) as response:
        result = json.load(response)
    if result.get('code') != 0:
        raise RuntimeError('NapCat request rejected: ' + path)
    return result.get('data') or {}
auth = call('auth/login', {'hash': hashlib.sha256((config['token'] + '.napcat').encode()).hexdigest()})
status = call('QQLogin/CheckLoginStatus', {}, auth['Credential'])
if not status['isLogin'] and status.get('loginPhase') != 'qrcode_scanned':
    call('QQLogin/RefreshQRcode', {}, auth['Credential'])
