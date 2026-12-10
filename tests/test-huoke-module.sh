#!/usr/bin/env bash
# Loopback-only smoke test. Never reads production credentials.
set -euo pipefail
url=${1:-http://127.0.0.1:19090}
[[ "$url" =~ ^http://127\.0\.0\.1:[0-9]+$ ]] || exit 2
: "${TOWER_DEMO_PASSWORD:?set the disposable Tower test password}"
curl -fsS "$url/app.js" | python3 -c 'import sys; body=sys.stdin.read(); assert "acquisitionView()" in body and "/huoke/embed" in body and "href=\"/huoke/\"" not in body'
curl -fsS -D - -o /dev/null "$url/huoke/embed" | grep -Fi "frame-ancestors 'self'" >/dev/null
curl -fsS -D - -o /dev/null "$url/huoke/" | grep -Fi "frame-ancestors 'none'" >/dev/null
curl -fsS "$url/actuator/health" >/dev/null
curl -fsS "$url/huoke/healthz" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["status"]=="ok" and d["real_send_enabled"] is False'
page=$(curl -fsS "$url/huoke/")
asset=$(printf '%s' "$page" | python3 -c 'import re,sys; print(re.search(r"src=\"(/huoke/assets/[^\"]+\.js)\"",sys.stdin.read())[1])')
curl -fsS "$url$asset" | python3 -c 'import sys; assert "/huoke/" in sys.stdin.read()'
python3 - "$url" <<'PY'
import json, os, sys, urllib.error, urllib.request

base, = sys.argv[1:]

def request(path, code=200, data=None, headers=None):
    outbound = urllib.request.Request(base + path,
        data=None if data is None else json.dumps(data).encode(),
        headers={'Content-Type': 'application/json', **(headers or {})})
    try:
        with urllib.request.urlopen(outbound, timeout=10) as response:
            assert response.status == code, (path, code, response.status)
            body = response.read()
            return json.loads(body) if body else None
    except urllib.error.HTTPError as error:
        assert error.code == code, (path, code, error.code)

request('/api/auth/session', 401)
request('/huoke/api/overview', 401, headers={'Cookie': 'huoke_session=old', 'X-Huoke-Role': 'reviewer'})
request('/huoke/api/overview', 401, headers={'Authorization': 'Bearer old-huoke-token'})
assert request('/huoke/api/auth/mode') == {'tower': True}
request('/huoke/api/auth/status', 404)
for action in ('setup', 'login', 'logout'):
    request(f'/huoke/api/auth/{action}', 404, data={})
session = request('/api/auth/login', data={'username': 'admin', 'password': os.environ['TOWER_DEMO_PASSWORD']})
auth = {'Authorization': 'Bearer ' + session['token'], 'X-Tower-Identity': 'fake-owner'}
request('/api/auth/session', 204, headers=auth)
assert request('/huoke/api/overview', headers=auth)['role'] == 'operator'
request('/huoke/api/control/pause', 403, data={'paused': False}, headers=auth)
request('/api/auth/logout', data={}, headers=auth)
request('/api/auth/session', 401, headers=auth)
request('/huoke/api/overview', 401, headers=auth)
PY
printf 'Tower session, Huoke role isolation, legacy credential rejection and logout revocation OK\n'
