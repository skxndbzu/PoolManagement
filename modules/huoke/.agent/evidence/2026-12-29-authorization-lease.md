# 2026-12-29 采集器有限离线授权租约

## 实现

- 服务端：
  - `Settings.collector_auth_lease_seconds` 默认 3600，允许 60–604800 秒，环境变量 `COLLECTOR_AUTH_LEASE_SECONDS`。
  - `POST /api/groups/ingest` 的成功响应（心跳及消息回执）新增 `lease_seconds`。
- 采集器：
  - 每次成功心跳按服务器 `lease_seconds` 设置 `lease_until = 本地时间 + lease_seconds`，用既有 DPAPI 状态封装持久化；下一次成功心跳续期。
  - 读屏前检查租约：当前时间达到/超过 `lease_until` 时不调用 reader，不生成新消息或缺口；离线期间保留选中状态但停止读取，成功心跳恢复后继续。
  - `lease_seconds` 缺失、非整数或超出 60–604800 范围时按失败关闭：到期点设为 0，不读屏；不会用本地默认值绕过服务端确认。
  - 该租约限制客户端离线捕获时长，不替代服务端的 owner 撤权、选群 epoch 或 `rejected`/`gaps_rejected` 校验。
- 配置和文档：`.env.example`、`docs/huoke-module.md`、采集器 README 和发布清单已加入变量、默认值、范围与兼容要求。

## 测试

- 采集器全套：**68 passed**。
  - 新增：授权租约到期前离线仍读、到期后不读；缺失租约失败关闭。
  - 既有 epoch、缺口、DPAPI、重试、窗口读取测试均通过。
- 后端定向 `pytest tests/test_group_ingest.py -q`：**17 passed**，包含心跳返回配置租约值的测试。
- 后端全量：**248 passed, 1 skipped**（SQLite；跳过的是需要 PostgreSQL 的行锁测试）。
- 本轮未改变消息/缺口的 epoch 契约，未改变已确认/已拒绝回执语义。

## 限制

- 租约是采集器本地行为；服务端不按消息上传时间或租约到期时间再次拒收旧批次，服务端授权仍由设备绑定、所有者选群、epoch 和 409 控制。
- 租约到期依赖采集器本地时钟；客户端系统时间被篡改不在当前信任模型内。
- 新采集器缺少服务端 `lease_seconds` 时会停止读屏；不支持只升级采集器或继续使用旧服务端。
- 尚未做 10 分钟断网恢复、跨租约故障注入或真实生产验证；无生产部署或生产变更。
- 本轮没有改动真实账号、真实群、AI provider、Telegram 或发布状态。