# 2026-12-29 Telegram 5xx 通知与 UI 验证

## Telegram 通知 5xx

- 修改 `group_worker.deliver_notifications`：Telegram 返回 JSON `ok:false` 且 `error_code` 为 5xx 时，通知状态改为 `unknown`，`last_error` 保留 `telegram_<code>`，不再计作平台明确拒绝；不会自动重发。4xx（除 429）仍为 `rejected`；429 仍按 `retry_after` 进入 pending；异常/超时仍为 unknown。
- 对应 Inbox 状态映射保持不变：unknown → unknown，rejected → rejected；通知尝试次数增加一次。
- 新增 `test_owner_alert_telegram_5xx_is_unknown_without_retry`，验证 unknown 状态、`telegram_500`、无自动重试。
- 验证：
  - `pytest tests/test_group_ingest.py tests/test_groups.py tests/test_social.py -q`：77 passed。
  - 全量 `pytest -q`：**239 passed, 1 skipped**（PostgreSQL 行锁测试跳过）。
- 未做真实 Telegram Bot/5xx E2E；未实际向 Telegram 发送。

## Chromium fixture UI 检查

- 扩展 `tests/check-huoke-ui.py`：
  - 补充 `/groups` fixture，覆盖 QQ/微信/Telegram 群读来源、AI、Bot 状态、健康字段、窗口绑定模式与设备账号。
  - 在现有 fixture 全页检查之外，新增 1440 和 390 像素的群聊获客页面检查：运行开关、设备+账号、绑定模式、解除按钮、选择群聊面板开关、各群采集/审核进度中的最近读屏/最近新消息/本机积压、横向溢出。
- 使用 Vite dev server（`HUOKE_UI_BASE=/huoke/`）与 Chrome 130+ / Playwright 运行：
  - `Chromium: workspace navigation, lead queue/filter, review, sources/logs, settings, group inbox 1440/390 and responsive layout passed (fixtures)`，退出码 0。
  - 测试使用只读 API fixtures；无 sign-in、无 POST，无真实群数据。

## `deploy/huoke-local.ps1 check`（未通过）

- 为运行本地预览，使用 JDK17/Maven 构建了 Java 后端 jar，`deploy/huoke-local.ps1 start` 成功启动 Java/web/ingest；`deploy/huoke-local.ps1 check` 在等待 `#login-user` 时超时。
- 根因不是本次 huoke 改动：干净工作树中的 Java 根页 `app.js` 导入 `./workspace.js?v=1`，`index.html` 引用 `workspace.css`，但这两个文件在干净工作树（以及构建出的 jar）中不存在；它们只在主工作树处于未跟踪状态。预览页控制台出现 `/workspace.css` MIME 错误与 `workspace.js` 404，根页面未渲染登录表单。
- 主工作树 `app.js` 的未提交差异包含大量无关的财务、渠道、巡检和前端重构；其中与 demo iframe 相关的最小差异是 `acquisitionView` 在 DEMO 模式下使用 `/huoke/embed?auth=local`。本分支未合并这些差异，也没有为通过检查而改动根 JS/CSS；即使只改这一行也无法绕过 workspace.js 缺失。
- 预览服务已停止；该检查项仍受阻，需先处理基线前端未跟踪资源和 demo iframe 最小嵌入差异，再在干净工作树运行。

## 未完成

- `deploy/huoke-local.ps1 check` / `tests/check-huoke-local.py` 未通过；`tests/check-huoke-ui.py` 只验证 fixtures，不替代真实 Java SSO iframe 验收。
- PostgreSQL 并发/迁移、真实双群 60 分钟、真实账号、真实模型/Telegram、生产部署和 24 小时观察均未执行。
- Chromium fixture 检查未覆盖真实 POST 的选择冲突、通知回执写入、群历史翻页和后端错误状态；这些仍需真实/预览集成测试。
- 真实 Telegram 5xx/超时未验证；本地仅用假返回值和断言。