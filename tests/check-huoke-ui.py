"""Chromium UI regression check using read-only fixtures; no live sign-in or writes."""
import os
import sys
from urllib.parse import urlsplit
from playwright.sync_api import expect, sync_playwright

URL = sys.argv[1]
METRICS = {'counts': {'review': 2, 'contact': 0, 'reply': 0, 'followup': 0},
           'outreach': {}, 'acquisition': {'total': 2}, 'channels': []}
CHANNELS = [dict(platform=key, name=name, mode=mode, enabled=False, status='disabled',
                 queries=[], exclude=[], conversations=[], stats={}, routes=[])
            for key, name, mode in [('qq', 'QQ', 'executor'), ('linuxdo', 'Linux.do', 'feed')]]
DATA = {
    '/overview': {'role': 'reviewer', 'paused': True, 'real_send_enabled': False,
                  'cost': {'estimated_usd': 0, 'unresolved_reserved_usd': 0},
                  'product': {'unknown': []}, 'integrations': {}},
    '/auth/mode': {'tower': True},
    '/providers': [], '/providers/newapi': {'selection': {}, 'channels': [], 'version': 1},
    '/auth/status': {'password_configured': True}, '/leads': [], '/messages': [],
    '/activity': {'runs': [], 'events': []}, '/workspace/metrics': METRICS,
    '/workspace/leads': {'items': [], 'total': 0, 'sources': []},
    '/workspace/market-policy': {'threshold': 70},
    '/social/channels': CHANNELS, '/social/screening-history': {'items': [], 'counts': []},
    '/discovery/sources': [],
}

with sync_playwright() as p:
    browser = p.chromium.launch(executable_path=os.environ.get('CHROME', '/usr/bin/google-chrome'))
    page = browser.new_page(viewport={'width': 1100, 'height': 820})
    errors, writes = [], []
    page.on('pageerror', lambda error: errors.append(str(error)))

    def api(route):
        if route.request.method != 'GET':
            writes.append(route.request.url)
            return route.abort()
        path = urlsplit(route.request.url).path.split('/api', 1)[1]
        if path != '/auth/mode' and route.request.headers.get('authorization') != 'Bearer fixture':
            return route.fulfill(status=401, content_type='text/html', body='<html>Unauthorized</html>')
        route.fulfill(json=DATA.get(path, []))

    page.route('**/huoke/api/**', api)
    page.goto(URL, wait_until='domcontentloaded')
    expect(page.get_by_role('link', name='返回塔台登录')).to_have_attribute('href', '/?from=huoke#huoke')
    page.evaluate("sessionStorage.setItem('poolguard-token', 'fixture')")
    page.reload()
    expect(page.get_by_role('heading', name='今日待办', exact=True)).to_be_visible()
    expect(page.locator('aside')).to_have_count(0)
    expect(page.get_by_role('button', name='恢复已审核队列')).not_to_be_visible()
    nav = page.get_by_role('navigation', name='获客工作台')
    for width in (1100, 390):
        page.set_viewport_size({'width': width, 'height': 820})
        nav.get_by_role('button', name='今日待办').click()
        expect(page.get_by_text('待核实线索', exact=True)).to_be_visible()
        expect(page.locator('.task-list button')).to_have_count(4)
        assert page.locator('.task-list').evaluate('(list) => getComputedStyle(list).gridTemplateColumns.split(" ").length') == (4 if width == 1100 else 2)
        assert page.locator('.workbench').evaluate('(app) => getComputedStyle(app).backgroundColor') == 'rgb(244, 246, 250)'
        expect(page.locator('.task-list button').first).to_have_css('background-color', 'rgb(255, 255, 255)')
        expect(nav.get_by_role('button', name='今日待办')).to_have_css('background-color', 'rgb(238, 234, 255)')
        if width == 1100 and os.environ.get('HUOKE_UI_SCREENSHOT'):
            page.screenshot(path=os.environ['HUOKE_UI_SCREENSHOT'])
        page.get_by_role('button', name='待核实线索').click()
        expect(page.get_by_role('combobox', name='待办分类')).to_have_value('review')
        expect(page.get_by_role('combobox', name='阶段筛选')).not_to_be_visible()
        page.get_by_text('更多筛选', exact=True).click()
        expect(page.get_by_role('combobox', name='阶段筛选')).to_be_visible()
        nav.get_by_role('button', name='消息审核').click()
        expect(page.get_by_role('button', name='恢复已审核队列')).to_be_visible()
        nav.get_by_role('button', name='采集渠道').click()
        expect(page.get_by_role('heading', name='Hacker News · Ask')).to_be_visible()
        expect(page.get_by_role('heading', name='Linux.do')).to_be_visible()
        expect(page.get_by_role('heading', name='QQ', exact=True)).not_to_be_visible()
        page.get_by_role('button', name='社交与导入').click()
        expect(page.get_by_role('heading', name='QQ · 旧版执行器', exact=True)).not_to_be_visible()
        expect(page.get_by_role('heading', name='Linux.do')).not_to_be_visible()
        page.get_by_role('button', name='运行记录').click()
        expect(page.get_by_text('暂无采集运行记录')).to_be_visible()
        nav.get_by_role('button', name='工作台设置').click()
        page.get_by_role('button', name='产品信息').click()
        expect(page.get_by_role('heading', name='已确认产品事实')).to_be_visible()
        expect(page.get_by_role('heading', name='接入状态')).to_be_visible()
        page.get_by_role('button', name='效果统计').click()
        expect(page.get_by_role('heading', name='渠道质量与转化')).to_be_visible()
        assert page.evaluate('document.documentElement.scrollWidth <= innerWidth'), width
    # Isolate the email-detail action styles without submitting a suppression.
    page.locator('.workbench').evaluate('''app => {
        const fixture = document.createElement('div');
        fixture.innerHTML = '<button class="text danger-text">加入拒收名单</button><button class="text">生成邮件草稿</button>';
        app.append(fixture);
    }''')
    expect(page.get_by_role('button', name='加入拒收名单')).to_have_css('color', 'rgb(189, 93, 84)')
    expect(page.get_by_role('button', name='生成邮件草稿')).to_have_css('color', 'rgb(103, 69, 219)')
    assert not errors and not writes, (errors, writes)
    print('Chromium: workspace navigation, lead queue/filter, review, sources/logs, settings and responsive layout passed (fixtures)')
