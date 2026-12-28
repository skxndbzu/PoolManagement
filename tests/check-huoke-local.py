"""Only for the dedicated local preview. Never follows external browser requests."""
import os
from pathlib import Path
import subprocess
import sys

import httpx
from playwright.sync_api import sync_playwright, expect

base = "http://127.0.0.1:19090"
preview = Path(__file__).resolve().parents[1] / "deploy/huoke-local.py"
owner = os.environ["REVIEWER_TOKEN"]
client = httpx.Client(base_url=base + "/huoke/api/", headers={"Authorization": "Bearer " + owner}, trust_env=False)
rooms = {"qq": "demo-qq", "wechat": "demo-wechat", "telegram_reader": "-1001234567890"}


def demo():
    subprocess.run([sys.executable, preview, "demo"], check=True)


def dashboard():
    return client.get("groups").raise_for_status().json()


assert client.get("overview").raise_for_status().json()["real_send_enabled"] is False
assert client.post("groups/ingest", json={}).status_code == 403
for legacy in ("qq-login", "wechat-login"):
    assert client.post("groups/" + legacy, json={}).status_code == 404
assert not set(rooms).intersection(item["platform"] for item in client.get("social/channels").json())
for k, room in rooms.items():
    src = dashboard()["sources"][k]
    assert src["device_id"] in ("", "windows-preview") and set(src["groups"]) <= {room}
demo()
with sync_playwright() as p:
    browser = p.chromium.launch(executable_path=os.environ.get("CHROME", "C:/Program Files/Google/Chrome/Application/chrome.exe"))
    page = browser.new_page(viewport={"width": 1440, "height": 900})
    page.route("**/*", lambda r: r.continue_() if r.request.url.startswith(base + "/") else r.abort())
    errors = []
    page.on("pageerror", lambda e: errors.append(str(e)))
    page.goto(base + "/#huoke")
    page.locator("#login-user").fill("admin")
    page.locator("#login-password").fill(os.environ["POOLGUARD_ADMIN_PASSWORD"])
    page.locator("#login-form button[type=submit]").click()
    frame = page.frame_locator('iframe[title="获客工作台"]')
    frame.locator("input[placeholder='输入运维或人工审核令牌']").fill(owner, timeout=15000)
    frame.get_by_role("button", name="进入工作台").click()
    frame.get_by_role("button", name="群聊获客").click(timeout=10000)
    expect(frame.locator(".reader-dot.online")).to_have_count(3)
    expect(frame.locator(".group-inbox img")).to_have_count(0)
    expect(frame.get_by_text("Telegram Bot 通知", exact=True)).to_be_visible()
    for index, (key, room) in enumerate(rooms.items()):
        page.set_viewport_size({"width": 390 if index == 1 else 1440, "height": 900})
        frame.get_by_role("button", name="选择群聊").nth(index).click()
        checkbox = frame.locator('.group-choice input[type="checkbox"]')
        checkbox.check()
        assert frame.locator("html").evaluate("el=>el.scrollWidth<=innerWidth+1"), key
        frame.get_by_role("button", name="保存 1 个群").click()
        expect(checkbox).to_have_count(0)
        assert dashboard()["sources"][key]["selected"] == [room]
    assert not errors, errors
    browser.close()
demo()
before = dashboard()["counts"]
demo()
assert before == dashboard()["counts"] == {"pending": 3}, before
print("OK: local Java login, independent owner login, desktop/mobile selection, TLS, three demo messages, repeat upload")
