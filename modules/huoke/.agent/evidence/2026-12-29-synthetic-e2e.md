# 2026-12-29 合成端到端测试夹具

新增 `modules/huoke/backend/tests/test_group_e2e.py`（5 个测试，约 633 行）。所有回归完全离线，不调用真实 provider、Telegram、QQ/微信、生产或外部网络。

## 使用真实产品代码的部分

设备 ingest 鉴权、选择 version/epoch/read 开关、collector `Spool`/`cycle`/`push`（当前用户 DPAPI 封装的 SQLite）、cursor/checkpoint 去重、Inbox 持久化、`group_worker.analyze_batch` 的 schema/证据校验与事务、Lead 与 GroupNotification outbox、通知 claim/accept/unknown/confirm 状态机，以及 owner confirm API。collector `Ingest.post` 的状态映射被保留。

## 明确 mocked 的边界

- LLM provider：`httpx.post` 由内存确定性 chat completion 代替，base URL 为测试域名；不联网。
- Telegram Bot API：`group_worker.telegram` 由记录器代替；owner pairing 仍走真实 challenge/confirm 路由。
- Collector HTTPS hop：用 FastAPI `TestClient` 承载同样 payload，而非真实 socket。
- 进程边界：同一 pytest 进程内重新打开 spool、重建 engine/TestClient 和 `recover_startup()` 模拟重启；不启动独立操作系统进程。

## 覆盖

1. collector spool → 发现/选群 → epoch-tagged ingest（重复 ID 被 spool 折叠）→ fake triage（hit/review/exclude）→ Lead/outbox → fake Telegram accept → owner confirm；区分 accepted_at/confirmed_at，不重复通知，confirm 幂等。
2. 后端提交后丢回执、重开 spool、重建 engine/app 后重放：复用 cursor+1 与同消息 ID，后端计为 duplicate，Inbox 只有一行。
3. worker 在 claim/send 后、记录结果前退出；`recover_startup()` 将通知/Inbox 记 unknown，不重发，confirm 返回 409。
4. read 暂停后 heartbeat 返回空 selection/epoch；消息批次 409；恢复后旧 epoch 队列可入库；取消/重选颁发新 epoch 并拒绝旧批次。
5. 真实后端签发 lease_seconds 的离线读：租约内读取，到期停止，重新心跳后续读。

## 结果与边界

- `pytest tests/test_group_e2e.py -q`（本机 venv）：**5 passed**，3.7s。
- 相关群/迁移/评估测试 70 passed；当时完整后端 264 passed, 1 skipped，无产品 bug。该完整计数是并行 agent 工作树的一次中间运行，最终集成后仍需重跑。
- 这是 **D/F 的合成证据**，不等同于真实账号/真实消息/真实 Telegram 的端到端验收；生产历史 Inbox 未被触碰，未使用真实模型或外发。