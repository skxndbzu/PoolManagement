from types import SimpleNamespace
import httpx
from app import providers


def test_selection_pins_channel_and_preserves_active_on_failure(client, monkeypatch, tmp_path):
    channels = [{'id': 75, 'name': 'A', 'models': ['chat']}, {'id': 8, 'name': 'B', 'models': ['chat']}]
    monkeypatch.setattr(providers, 'channel_catalog', lambda: channels)
    monkeypatch.setattr(providers.settings(), 'secret_store_path', str(tmp_path))
    headers = []
    def get(self, url, **kwargs):
        headers.append(kwargs['headers']['Authorization'])
        return httpx.Response(200, request=httpx.Request('GET', url), json={'data': [{'id':'chat'}]})
    monkeypatch.setattr(httpx.Client, 'get', get)
    payload = dict(channel_id=75, model='chat', api_key='sk-fixture', version=0)
    assert client.post('/api/providers/newapi', json=payload).status_code == 200
    assert providers.model_settings().llm_api_key == 'sk-fixture-75'
    payload.update(channel_id=8, api_key='', version=1)
    assert client.post('/api/providers/newapi', json=payload).status_code == 200
    assert providers.model_settings().llm_api_key == 'sk-fixture-8'
    assert headers == ['Bearer sk-fixture-75','Bearer sk-fixture-8']
    assert client.post('/api/providers/newapi', json=dict(payload, model='missing')).status_code == 409
    assert providers.model_settings().llm_model == 'chat'
    assert client.post('/api/providers/newapi', json=payload).status_code == 409
