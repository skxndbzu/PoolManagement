"""Production Tower-SSO mode and the exact device-ingress boundary."""
from pathlib import Path
import re

import pytest
from fastapi.testclient import TestClient
from pydantic import SecretStr

from app.config import settings
from app.main import app

SECRET = 'test-gateway-secret-' + 'x' * 40
IDENTITY = 'tower-single-owner'
DEVICE_TOKEN = 'device-token-' + 'd' * 40


@pytest.fixture
def tower(monkeypatch):
    cfg = settings()
    monkeypatch.setattr(cfg, 'tower_auth_mode', True)
    monkeypatch.setattr(cfg, 'tower_gateway_secret', SecretStr(SECRET))
    monkeypatch.setattr(cfg, 'tower_reviewer_username', IDENTITY)
    return cfg


def test_tower_sso_proof_and_local_auth_blocked(tower):
    with TestClient(app) as client:
        assert client.get('/api/auth/mode').json() == {'tower': True}
        assert client.post('/api/auth/login', json={'username': 'owner', 'password': 'x' * 20}).status_code == 404
        assert client.get('/api/auth/status').status_code == 404
        assert client.get('/api/overview').status_code == 401
        assert client.get('/api/overview', headers={'X-Tower-Identity': IDENTITY}).status_code == 401
        assert client.get('/api/overview', headers={
            'X-Tower-Identity': IDENTITY, 'X-Huoke-Gateway': 'wrong'}).status_code == 401
        reviewer = {'X-Tower-Identity': IDENTITY, 'X-Huoke-Gateway': SECRET}
        assert client.get('/api/overview', headers=reviewer).json()['role'] == 'reviewer'
        operator = {'X-Tower-Identity': 'another-tower-user', 'X-Huoke-Gateway': SECRET}
        assert client.get('/api/overview', headers=operator).json()['role'] == 'operator'
        assert client.get('/api/groups', headers=operator).status_code == 403
        assert client.get('/api/groups', headers=reviewer).status_code == 200
        token_plus_tower = dict(reviewer, Authorization='Bearer test-reviewer')
        assert client.get('/api/overview', headers=token_plus_tower).status_code == 401


def test_tower_mode_keeps_device_ingest_separate(tower, monkeypatch):
    monkeypatch.setattr(settings(), 'collector_token', SecretStr(DEVICE_TOKEN))
    monkeypatch.setattr(settings(), 'collector_device_id', 'tower-device')
    payload = dict(device_id='tower-device', platform='qq', account='tower-device',
                   groups=[dict(id='g', name='测试群')], reader_status='waiting', cursor=0,
                   messages=[], gaps=[])
    headers = {'Authorization': 'Bearer ' + DEVICE_TOKEN}
    with TestClient(app) as client:
        response = client.post('/api/groups/ingest', json=payload, headers=headers)
        assert response.status_code == 200
        assert client.post('/api/groups/ingest', json=payload,
                           headers={'Authorization': 'Bearer test-reviewer'}).status_code == 401
        assert client.get('/api/overview', headers=headers).status_code == 401
        assert client.get('/api/overview', headers={
            'Authorization': 'Bearer test-reviewer',
            'X-Tower-Identity': IDENTITY,
            'X-Huoke-Gateway': SECRET}).status_code == 401


def test_tower_startup_requires_gateway_secret_and_owner(monkeypatch):
    cfg = settings()
    monkeypatch.setattr(cfg, 'tower_auth_mode', True)
    monkeypatch.setattr(cfg, 'tower_gateway_secret', SecretStr('short'))
    monkeypatch.setattr(cfg, 'tower_reviewer_username', IDENTITY)
    with pytest.raises(RuntimeError, match='塔台网关密钥'):
        with TestClient(app):
            pass
    monkeypatch.setattr(cfg, 'tower_gateway_secret', SecretStr(SECRET))
    monkeypatch.setattr(cfg, 'tower_reviewer_username', '')
    with pytest.raises(RuntimeError, match='塔台所有者身份'):
        with TestClient(app):
            pass


def _location(text, signature):
    start = text.index(signature)
    end = text.index('\n}', start) + 2
    return text[start:end]


def test_nginx_device_route_clears_human_headers_and_keeps_sso():
    path = Path(__file__).resolve().parents[4] / 'deploy' / 'nginx-huoke-tower.conf.template'
    text = path.read_text('utf-8')
    dev = _location(text, 'location = /huoke/api/groups/ingest {')
    assert 'if ($request_method != POST)' in dev and 'return 405;' in dev
    assert 'auth_request' not in dev and 'proxy_pass http://127.0.0.1:18091/api/groups/ingest;' in dev
    assert 'proxy_pass_request_headers off;' in dev
    assert 'proxy_set_header Authorization $http_authorization;' in dev
    assert 'client_max_body_size 4m;' in dev and 'limit_req zone=huoke_ingest' in dev
    assert 'proxy_read_timeout 15s;' in dev
    for header in ('X-Tower-Identity', 'X-Huoke-Gateway', 'Cookie', 'Proxy-Authorization'):
        assert f'proxy_set_header {header} "";' in dev
    api = _location(text, 'location ^~ /huoke/api/ {')
    assert 'auth_request /_huoke_tower_session;' in api
    assert 'X-Tower-Identity tower-single-owner;' in api
    assert 'X-Huoke-Gateway "@HUOKE_GATEWAY_SECRET@";' in api
    assert 'Authorization $http_authorization' not in api
    assert '@HUOKE_GATEWAY_SECRET@' in text and not re.search(r'\b[0-9a-fA-F]{64}\b', text)
    assert 'location ^~ /huoke/api/auth/ {' in text and 'return 404;' in text
    assert 'location = /huoke/api/auth/mode {' in text
