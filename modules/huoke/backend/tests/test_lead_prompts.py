from app.db import Session
from app.lead_prompts import current_prompt


def test_prompt_isolation_conflict_and_restore(client):
    path = '/api/lead-prompts'
    original = client.get(path).json()
    for scope in ('groups', 'public'):
        assert original[scope]['text'] == original[scope]['default']
    change = {'text':'只识别寻找 API 的明确需求', 'version':0}
    assert client.put(path+'/groups', json=change, headers={'Authorization':'Bearer test-operator'}).status_code == 403
    assert client.put(path+'/groups', json=change).json()['version'] == 1
    assert client.put(path+'/groups', json=change).status_code == 409
    with Session() as s:
        assert current_prompt(s,'groups') == (change['text'], 1)
        assert current_prompt(s,'public')[0] == original['public']['text']
    assert client.put(path+'/groups', json={'text':original['groups']['default'], 'version':1}).json()['version'] == 2


def test_prompt_history_and_rollback_are_versioned(client):
    path = '/api/lead-prompts/groups'
    original = client.get('/api/lead-prompts').json()
    first = client.get(path + '/history').json()
    assert first['current'] == 0
    assert (first['items'][0]['version'], first['items'][0]['action'], first['items'][0]['current']) == (0, 'default', True)
    assert client.get(path + '/history', headers={'Authorization': 'Bearer test-operator'}).status_code == 403

    one = client.put(path, json={'text': '第一版群提示词', 'version': 0}).json()
    two = client.put(path, json={'text': '第二版群提示词', 'version': 1}).json()
    assert (one['version'], two['version']) == (1, 2)
    history = client.get(path + '/history').json()
    assert [row['version'] for row in history['items']] == [2, 1, 0]
    assert [row['action'] for row in history['items']] == ['save', 'save', 'default']
    assert history['items'][0]['text'] == '第二版群提示词'

    assert client.post(path + '/rollback', json={'version': 2, 'target_version': 1},
                       headers={'Authorization': 'Bearer test-operator'}).status_code == 403
    rolled = client.post(path + '/rollback', json={'version': 2, 'target_version': 1})
    assert rolled.status_code == 200 and rolled.json()['version'] == 3
    assert rolled.json()['text'] == '第一版群提示词'
    with Session() as s:
        assert current_prompt(s, 'groups') == ('第一版群提示词', 3)
    history = client.get(path + '/history').json()
    assert [row['action'] for row in history['items'][:2]] == ['rollback', 'save']

    assert client.post(path + '/rollback', json={'version': 2, 'target_version': 1}).status_code == 409
    assert client.post(path + '/rollback', json={'version': 3, 'target_version': 999}).status_code == 404
    unchanged = client.put(path, json={'text': '第一版群提示词', 'version': 3})
    assert unchanged.json()['version'] == 3
    assert client.get(path + '/history').json()['items'][0]['version'] == 3
    assert client.post(path + '/rollback', json={'version': 3, 'target_version': 3}).json()['version'] == 3
    assert client.get(path + '/history').json()['items'][0]['version'] == 3

    restored = client.post(path + '/rollback', json={'version': 3, 'target_version': 0})
    assert restored.status_code == 200 and restored.json()['version'] == 4
    assert restored.json()['text'] == original['groups']['default']

    public = client.get('/api/lead-prompts').json()['public']
    assert public['text'] == public['default'] and public['version'] == 0
    assert client.get('/api/lead-prompts/public/history').json()['current'] == 0
