"""Chromium UI regression check using read-only fixtures; no live sign-in or writes."""
import os
import re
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
    '/groups': {
        'sources': {
            'qq': {
                'device_id': 'test-pc', 'account': 'qq-test', 'online': True,
                'checked': '2026-12-29T04:30:00+08:00', 'status': '只读就绪',
                'groups': {'88': {'name': '测试群'}, '89': {'name': '安静群'}},
                'selected': ['88', '89'], 'version': 3,
                'health': {
                    '88': {
                        'last_read': '2026-12-29T04:29:00+08:00',
                        'last_new': '2026-12-29T04:28:00+08:00',
                        'last_attempt': '2026-12-29T04:29:30+08:00',
                        'status': 'ready', 'fault': '',
                        'baseline': True, 'pending': 0},
                    '89': {
                        'last_read': None, 'last_new': None,
                        'last_attempt': '2026-12-29T04:29:20+08:00',
                        'status': 'error', 'fault': 'binding_missing',
                        'baseline': False, 'pending': 0},
                },
                'binding_mode': 'bound', 'bound_rooms': ['88'],
                'stats': {'88': {'today': 3, 'pending': 1,
                                 'oldest': '2026-12-29T03:00:00+08:00', 'leads': 2}},
                'gaps': {'88': {'count': 1, 'last': '2026-12-29T03:30:00+08:00'}},
            },
            'wechat': {
                'device_id': 'test-pc', 'account': 'wx-test', 'online': True,
                'checked': '2026-12-29T04:30:00+08:00', 'status': '只读就绪',
                'groups': {'w88': {'name': '微信测试群'}}, 'selected': ['w88'],
                'version': 2, 'binding_mode': 'foreground', 'bound_rooms': [],
                'stats': {}, 'gaps': {},
            },
            'telegram_reader': {
                'device_id': 'test-pc', 'account': '123456', 'online': True,
                'checked': '2026-12-29T04:30:00+08:00', 'status': '只读就绪',
                'groups': {'-1001234567890': {'name': 'Telegram 测试群'}},
                'selected': [], 'version': 1, 'stats': {}, 'gaps': {},
            },
            'ai': {'status': '等待消息', 'checked': '2026-12-29T04:30:00+08:00'},
            'telegram': {'status': '已绑定', 'checked': '2026-12-29T04:30:00+08:00',
                         'bound': True, 'report': '汇总平台已接受'},
        },
        'counts': {'pending': 1, 'ready': 1}, 'leads': [], 'page': 1, 'total': 0,
        'customers': 0, 'unverified_leads': 0,
        'notifications': {'pending': 0, 'sent': 1, 'unconfirmed': 1, 'unknown': 0, 'blocked': 0},
        'switches': {'ai': True, 'notify': False, 'read': True},
        'collector': {'mode': 'environment', 'rotated': False, 'version': 0,
                      'rotated_at': '', 'device_id': 'test-pc', 'configured': True},
    },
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
    # Group inbox at the documented desktop/mobile widths, using API fixtures.
    for width in (1440, 390):
        page.set_viewport_size({'width': width, 'height': 900})
        nav.get_by_role('button', name='群聊获客').click()
        expect(page.get_by_role('heading', name='群聊获客运行开关')).to_be_visible()
        expect(page.get_by_text('设备 test-pc · 账号 qq-test', exact=False)).to_be_visible()
        expect(page.get_by_text('人工绑定窗口 · 已绑定 1 个窗口', exact=True)).to_be_visible()
        expect(page.get_by_role('button', name='解除设备/账号绑定').first).to_be_visible()
        details = page.locator('details').filter(has_text='各群采集与审核进度')
        if details.get_attribute('open') is None:
            details.locator('summary').click()
        expect(page.get_by_text('最近读屏', exact=False).first).to_be_visible()
        expect(page.get_by_text('最近新消息', exact=False).first).to_be_visible()
        expect(page.get_by_text('本机积压', exact=False).first).to_be_visible()
        expect(page.get_by_text('最近尝试', exact=False).first).to_be_visible()
        expect(page.get_by_text('读取状态 可读', exact=False).first).to_be_visible()
        expect(page.get_by_text('读取状态 读取异常（窗口未绑定）', exact=False).first).to_be_visible()
        expect(page.get_by_role('button', name='采集读取：已启用')).to_be_visible()
        expect(page.get_by_text('暂停不是撤销', exact=False).first).to_be_visible()
        expect(page.get_by_role('heading', name='采集设备凭据')).to_be_visible()
        expect(page.get_by_role('button', name='轮换采集设备令牌')).to_be_visible()
        expect(page.get_by_text('当前使用环境变量中的初始采集令牌', exact=False)).to_be_visible()
        expect(page.get_by_text('解除任一来源绑定也会自动轮换该全局令牌', exact=False).first).to_be_visible()
        expect(page.get_by_text('待本人确认 1', exact=False).first).to_be_visible()
        expect(page.get_by_text('我的电脑', exact=False).first).to_be_visible()
        page.get_by_role('button', name=re.compile(r'^选择群聊')).first.click()
        expect(page.get_by_text('仅接收本机允许且在此选中的群消息。')).to_be_visible()
        page.get_by_role('button', name='取消').click()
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
    print('Chromium: workspace navigation, lead queue/filter, review, sources/logs, settings, '
          'group inbox 1440/390 and responsive layout passed (fixtures)')
