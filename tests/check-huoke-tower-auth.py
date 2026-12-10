"""Real browser login, workbench navigation and logout against disposable Compose."""
import os
import re
import sys
from urllib.parse import urlsplit
from playwright.sync_api import expect, sync_playwright

base = sys.argv[1].rstrip('/')
assert re.fullmatch(r'http://127\.0\.0\.1:\d+', base)
with sync_playwright() as p:
    browser = p.chromium.launch(executable_path=os.environ.get('CHROME', '/usr/bin/google-chrome'))
    page = browser.new_page()
    attempted = []
    page.on('request', lambda req: attempted.append(urlsplit(req.url).path))
    page.goto(base + '/huoke/embed')
    expect(page.get_by_text('塔台会话已失效', exact=False)).to_be_visible()
    expect(page.locator('input[type=password]')).to_have_count(0)
    page.get_by_role('link', name='返回青鸟塔台').click()
    page.locator('#login-user').fill('admin')
    page.locator('#login-password').fill(os.environ['TOWER_DEMO_PASSWORD'])
    page.locator('#login-form button[type=submit]').click()
    nav = page.get_by_role('button', name='获客工作台')
    expect(nav).to_be_visible()
    nav.click()
    frame = page.frame_locator('iframe[src="/huoke/embed"]')
    expect(frame.get_by_role('heading', name='今日待办', exact=True)).to_be_visible()
    expect(frame.get_by_text('运维权限', exact=True)).to_be_visible()
    frame.get_by_role('button', name='工作台设置').click()
    expect(frame.get_by_text('由青鸟塔台统一登录和退出。')).to_be_visible()
    page.locator('#logout').click()
    expect(page.locator('#login-password')).to_be_visible()
    page.goto(base + '/huoke/embed')
    expect(page.get_by_text('塔台会话已失效', exact=False)).to_be_visible()
    assert not any(path.startswith('/huoke/api/auth/') and path != '/huoke/api/auth/mode' for path in attempted), attempted
    print('Chromium: single Tower login, real embedded Huoke access, and logout passed')
