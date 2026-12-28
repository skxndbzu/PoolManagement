# 2026-12-29 群分析/通知开关工作台与通知确认

## 实现

- 新增 `group_switches` 表，`ai` 和 `notify` 默认关闭；缺少记录时按关闭处理。
- 新增 `POST /api/groups/switches`：
  - 仅 owner/reviewer 可调用；operator 返回 403。
  - 请求必须至少包含一个严格布尔字段；非法或空请求返回 422。
  - 返回当前两个开关状态，写入 `Event(kind=group_switch)` 审计记录。
- 工作线程执行开关：
  - `scheduled_scan` 在 AI 关闭时返回“分析已暂停”，不取 pending、不调用模型；重新开启后继续处理积压 pending。
  - `notify` 在配对完成后检查通知开关；关闭时返回“通知已暂停”，不生成摘要、不投递队列，但允许完成 Telegram 本人绑定设置。
  - 新线索生成时若通知关闭，通知记录为 blocked，`last_error=notify_paused`；未绑定 owner 时 `owner_unbound`。重新开启后不会自动补发这些 blocked 通知；已入队的 pending 保留，重新开启后继续。
- `/api/groups` 增加：
  - `switches`: 当前 AI/通知开关状态；
  - `notifications`: blocked/pending/sending/sent/unknown/rejected 计数；
  - 每条线索的 `notification` 对象：状态、尝试次数、平台接受时间、本人确认时间和重试时间（不含收件人 ID）。
- 新增 `POST /api/groups/notifications/{id}/confirm`：
  - 仅 reviewer 可调用；只有平台已接受（sent）的通知可确认本人收到，其他状态返回 409；重复确认幂等。
  - 平台接受时间 `accepted_at` 与本人确认时间 `confirmed_at` 分开保存。
- 工作台 `GroupInbox.tsx`：
  - 顶部新增 AI 分析/自动通知两个独立开关按钮，显示当前启用/暂停状态；开关默认关闭，操作后刷新。
  - 新增通知队列计数行（待发、平台接受、未知、未入待发）。
  - 每条线索优先显示通知队列状态、平台接受时间和本人确认时间；平台已接受但未确认时提供“确认本人已收到”按钮。
  - 更新前台/绑定窗口说明、QQ/微信读取方式说明和 Telegram 通知说明，去除旧的“只有前台单群”和“仅半小时汇总”过时描述。
- 本轮未引入新依赖；`group_switches` 新表由现有 `init_db` 自动创建。默认关闭意味着部署后须由所有者在工作台显式开启 AI/通知。

## 验证

- `tests/test_groups.py`：**27 项通过**。
  - 新增/更新：默认开关关闭与 reviewer 权限/非法请求、AI 开关阻止扫描并可在开启后处理、通知关闭时新线索为 blocked 且 notify 不发送、平台接受与本人确认字段/确认接口及越权测试。
- 后端定向 `test_group_ingest.py`、`test_groups.py`、`test_social.py`：**70 项通过**。
- 后端完整 pytest：**231 项通过，1 项跳过**（PostgreSQL 行锁）。
- 前端 `tsc --noEmit && vite build`（`HUOKE_UI_BASE=/huoke/`）：通过。
- 本轮没有运行浏览器级 UI 自动化或真实 Telegram/provider E2E。

## 未完成 / 风险

- 没有真实模型调用、真实 Telegram 私聊投递、真实 owner 确认端到端记录；确认按钮是人工操作，不是 Telegram 读回执。
- 没有浏览器自动化/1440 和 390 像素验收；开关/通知状态 UI 仅通过类型检查和生产构建。
- 每群绑定进度、最近成功读屏、最近新消息、AI 状态、每群积压/最老等待等完整健康显示仍未实现；现有缺口计数和今日统计保留。
- 通知开关关闭时已入队的 pending 会在重新开启后发送；所有者应理解这一暂停/恢复语义。blocked 通知不补发。
- 独立开关目前只有 API 和执行层，按平台/设备/账号细分开关和操作员界面权限策略尚未实现。
- 通知 5xx 仍按 rejected 处理；未实现有限重试/人工处置 UI；生产部署、PostgreSQL 迁移演练和真实限流未验证。
- 真实双窗口、真实群、Windows 绑定工具 GUI 和本地安装/升级脚本仍未完成。
