"""Generate the Nginx overlay for the installed Tower artifact without modifying its JAR."""
import sys
from pathlib import Path

NAV = "  { key: 'settings', label: '系统设置', icon: 'sliders' },"
VIEWS = 'integration: integrationStandardView, settings: settingsView,'
FRAME = '<iframe title="获客工作台" src="/huoke/embed" style="display:block;width:100%;height:max(540px,calc(100dvh - 108px));border:0;background:transparent"></iframe>'
REPLACEMENTS = {
    NAV: "  { key: 'huoke', label: '获客工作台', icon: 'users' }, " + NAV,
    VIEWS: VIEWS + f' huoke: () => `{FRAME}`,',
    '    if (request === navigationRequest && state.loggedIn) render();':
        "    if (view !== 'huoke' && request === navigationRequest && state.loggedIn) render();",
    '  const focused = document.activeElement;':
        "  if (state.loggedIn && state.currentView === 'huoke' && renderedView === 'huoke' && document.querySelector('iframe[title=\"获客工作台\"]')) return; const focused = document.activeElement;",
}
OLD = '''            sub_filter '</nav>' '<a class="nav-item" href="/huoke/" title="获客工作台"><span>获客工作台</span></a></nav>';'''
CSP = "default-src 'self'; style-src 'self'; img-src 'self' data:; frame-ancestors 'self'; base-uri 'self'; form-action 'self'"


def quote(s):
    return '"' + s.replace('\\', '\\\\').replace('"', '\\"').replace('$', '\\$') + '"'


def render(conf, upstream):
    assert conf.count(OLD) == 1
    assert 'location = /huoke/embed' not in conf
    for needle in REPLACEMENTS:
        assert upstream.count(needle) == 1, needle
    filters = '\n'.join(f'            sub_filter {quote(a)} {quote(b)};' for a, b in REPLACEMENTS.items())
    start = '        location ^~ /huoke/ {\n'
    assert conf.count(start) == 1
    mobile = conf[conf.index(start):].split('\n        }', 1)[0] + '\n        }\n'
    embed = mobile.replace(start, '        location = /huoke/embed {\n', 1).replace(
        '\n        }',
        '\n            proxy_hide_header Content-Security-Policy;'
        f'\n            add_header Content-Security-Policy "{CSP}" always;'
        '\n            add_header X-Frame-Options SAMEORIGIN always;'
        '\n            add_header Strict-Transport-Security "max-age=31536000; includeSubDomains" always;'
        '\n        }', 1)
    return conf.replace(OLD, filters, 1).replace(start, embed + start, 1)


if __name__ == '__main__':
    conf, upstream, dest = map(Path, sys.argv[1:])
    dest.write_text(render(conf.read_text(), upstream.read_text()))
