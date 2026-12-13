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
