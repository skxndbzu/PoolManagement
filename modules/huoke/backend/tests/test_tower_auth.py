import secrets

import pytest
from fastapi.testclient import TestClient
from app.config import settings
from app import main


@pytest.mark.parametrize(('identity', 'verified', 'legacy', 'role'), [
    ('owner', True, False, 'reviewer'),
    ('operator', True, False, 'operator'),
    ('owner', False, False, None),
    ('', True, False, None),
    ('owner', True, True, None),
])
def test_tower_requires_gateway_and_maps_only_named_owner(monkeypatch, identity, verified, legacy, role):
    proof = secrets.token_hex(32)
    cfg = settings().model_copy(update={'tower_auth_mode': True,
                                        'tower_gateway_secret': proof,
                                        'tower_reviewer_username': 'owner'})
    monkeypatch.setattr(main, 'settings', lambda: cfg)
    with TestClient(main.app) as client:
        assert client.get('/api/auth/mode').json() == {'tower': True}
        assert client.get('/api/auth/status').status_code == 404
        assert client.post('/api/auth/login', json={}).status_code == 404
        headers = {'X-Tower-Identity': identity, 'X-Huoke-Gateway': proof if verified else 'wrong'}
        if legacy:
            headers['Authorization'] = 'Bearer ' + cfg.reviewer_token
        response = client.get('/api/overview', headers=headers)
        assert response.status_code == (200 if role else 401)
        if role:
            assert response.json()['role'] == role
            expected = 200 if role == 'reviewer' else 403
            assert client.post('/api/control/pause', json={'paused': False}, headers=headers).status_code == expected
