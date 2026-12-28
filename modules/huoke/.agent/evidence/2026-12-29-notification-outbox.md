# 2026-12-29 群线索通知队列与短间隔分析

## 实现

- 新增 `group_notifications` 通知 outbox 表：
  - 字段含唯一 key、类型（`lead`/`summary`）、关联线索、通道、收件人快照、状态、尝试次数、重试时间、平台接受时间、确认时间、最后错误和最小 payload。
  - 通知只保存平台/计数/成员指纹等脱敏数据，不保存正文；唯一 key 覆盖通知类型、目标、收件人和通道。
- 高置信线索：
  - `save_lead` 与 Lead 在同一事务创建通知记录；已绑定且通过私聊配对校验的 owner 才进入 `pending`，未绑定记录为 `blocked`，之后绑定不会自动补发。
  - 当前只实现 Telegram 通道；owner ID 从服务端配对存储读取并校验为数字私聊 ID，不使用群消息提供的收件人。
- 通知投递：
  - 每次只领取一条，先在事务内置为 `sending`，事务外调用 Telegram，再写回状态，避免长事务锁。
  - `ok:true` 记为 `sent` 并记录 `accepted_at`（平台接受）；429 按 `retry_after` 记 `pending` + `retry_at`；超时/不确定结果记 `unknown`，不自动重发；明确平台拒绝记 `rejected`。
  - 进程重启时把遗留 `sending` 转 `unknown`；只领取 `pending`，不会重发历史 `unknown`。
  - 线索通知文本仅包含平台、线索编号和登录工作台链接，不包含昵称、群名或消息正文。
  - 兼容现有工作台：线索对应 Inbox 的 `state` 同步为 ready/sending/sent/unknown/rejected，供旧 UI 展示；`group_notifications` 才是通道级真值。
- 30 分钟摘要：
  - 通过同一 outbox 入队；查询周期内消息、线索、待审和 ChannelRun 计数，并固定成员指纹。
  - 无新消息/任务变化时不生成通知；把周期边界推进到当前时间；首次绑定后先建立边界，不补发历史摘要。
  - 摘要只含计数、渠道状态计数和工作台链接，不包含群名、昵称、原文或证据。
- 短间隔分析：
  - 去掉 `scheduled_scan` 的 30 分钟冷却；AI 线程每 15 秒运行，只处理收到满 15 秒的 pending 消息，并按原有跨群公平/批次逻辑分析。高置信线索随后进入通知队列，由 Telegram 线程每 10 秒投递。
- 新增 `GroupNotification` 数据表由现有 `init_db` 自动创建；本轮未改生产配置或发送真实消息。

## 验证

- `tests/test_groups.py`：24 项通过。
- 后端定向 `test_group_ingest.py`、`test_groups.py`、`test_social.py`：**67 项通过**。
- 后端完整 pytest：**228 项通过，1 项跳过**（需要 PostgreSQL 行锁）。
- 新增测试覆盖：
  - 未绑定 owner 的线索通知为 blocked，绑定后不补发；
  - 429 限流进入 retry_at 并保留待发，退避后成功或进入 unknown；
  - 超时进入 unknown 且不自动重发；明确拒绝进入 rejected；
  - 摘要按周期入队、无变化不入队、成员指纹固定、无原文/昵称；
  - 线索通知入队幂等；
  - 启动把 sending 通知转 unknown；
  - 短间隔扫描只处理达到 15 秒等待时间的消息。
- 原有 owner 配对、授权选群、triage 三态、入站/出站隔离测试继续通过；真实模型与真实 Telegram 仍未验证。

## 未完成 / 风险

- 独立群分析和通知开关尚未实现；目前由 worker 进程/模型配置/TG_TOKEN 控制。
- 没有真实 AI provider 的 100 条冻结样本评估，没有真实 Telegram 私聊投递 E2E；所有结果均为模拟。
- 平台接受与本人确认仍分开存储（`accepted_at`/`confirmed_at`），但还没有 UI 让本人确认收到；当前 `confirmed_at` 始终为空。
- 工作台尚未展示新的通知队列状态、尝试次数、429/unknown 细节和 blocked；旧 UI 只通过 Inbox 镜像显示单一状态。
- 摘要成员只存指纹和计数，未存成员明细表；周期窗口首次绑定不补发，worker 中断超过一个周期时按最近窗口处理。
- 通知模型未按设备/账号代次隔离，也没有通道级独立开关、手动重发/作废流程；生产历史表未被修改，新表由 `create_all` 创建。
- 没有生产部署、PostgreSQL 迁移实测、真实限流场景验证或 owner 真实收件回执。
