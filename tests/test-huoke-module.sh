#!/usr/bin/env bash
# Loopback-only smoke test. Never reads production credentials.
set -euo pipefail
url=${1:-http://127.0.0.1:19090}
[[ "$url" =~ ^http://127\.0\.0\.1:[0-9]+$ ]] || exit 2
: "${REVIEWER_TOKEN:?set the disposable test reviewer token}"
curl -fsS "$url/app.js" | python3 -c 'import sys; body=sys.stdin.read(); assert "acquisitionView()" in body and "/huoke/embed" in body and "href=\"/huoke/\"" not in body'
curl -fsS -D - -o /dev/null "$url/huoke/embed" | grep -Fi "frame-ancestors 'self'" >/dev/null
curl -fsS -D - -o /dev/null "$url/huoke/" | grep -Fi "frame-ancestors 'none'" >/dev/null
curl -fsS "$url/actuator/health" >/dev/null
curl -fsS "$url/huoke/healthz" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["status"]=="ok" and d["real_send_enabled"] is False'
page=$(curl -fsS "$url/huoke/")
asset=$(printf '%s' "$page" | python3 -c 'import re,sys; print(re.search(r"src=\"(/huoke/assets/[^\"]+\.js)\"",sys.stdin.read())[1])')
curl -fsS "$url$asset" | python3 -c 'import sys; assert "/huoke/" in sys.stdin.read()'
[[ $(curl -sS -o /dev/null -w '%{http_code}' "$url/huoke/api/overview") == 401 ]]
curl -fsS -H "Authorization: Bearer $REVIEWER_TOKEN" "$url/huoke/api/overview" | python3 -c 'import json,sys; assert json.load(sys.stdin)["role"]=="reviewer"'
[[ $(curl -sS -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $REVIEWER_TOKEN" "$url/api/accounts") == 401 ]]
python3 - "$url" <<'PY'
import http.cookiejar, json, os, secrets, sys, urllib.error, urllib.request

base, = sys.argv[1:]
jar = http.cookiejar.CookieJar()
client = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))

def request(path, code=200, data=None, headers=None):
    outbound = urllib.request.Request(base + path,
        data=None if data is None else json.dumps(data).encode(),
        headers={'Content-Type': 'application/json', **(headers or {})})
    try:
        with client.open(outbound, timeout=10) as response:
            assert response.status == code
            return json.load(response) if response.length != 0 else None
    except urllib.error.HTTPError as error:
        assert error.code == code, (path, code, error.code)

creds = {'username': 'smoke-owner', 'password': secrets.token_hex(20)}
request('/huoke/api/auth/setup', data=creds,
        headers={'Authorization': 'Bearer ' + os.environ['REVIEWER_TOKEN']})
request('/huoke/api/auth/login', data=creds)
assert [(cookie.name, cookie.path) for cookie in jar] == [('huoke_session', '/huoke/')]
assert request('/huoke/api/overview')['role'] == 'reviewer'
request('/huoke/api/control/pause', 403, data={'paused': True}, headers={'Origin': 'https://not-the-tower.invalid'})
request('/huoke/api/control/pause', data={'paused': True}, headers={'Origin': base})
request('/huoke/api/auth/logout', data={}, headers={'Origin': base})
assert not list(jar)
request('/huoke/api/overview', 401)
PY
printf 'Tower, module static assets, authenticated API, and role isolation OK\n'
