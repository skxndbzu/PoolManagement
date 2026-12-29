# 2026-12-29 单设备采集令牌轮换（含解除绑定自动轮换）

## 实现

- 新 `app/group_credentials.py`：
  - `group_device_credentials` 单行表只保存随机 256-bit 令牌的 SHA-256、版本和轮换时间；不存明文。
  - 首次轮换前继续使用环境变量 `COLLECTOR_TOKEN` + `COLLECTOR_DEVICE_ID`（兼容现有部署）；首次轮换后环境令牌被忽略，只接受 DB 中新令牌。
  - 所有者手动接口 `POST /api/groups/device/rotate`（reviewer 权限、乐观版本）与 `POST /api/groups/device/reset` 共用 `rotate_credential`：生成新令牌、存 hash、递增 version、写 rotated_at 和审计事件。重置设备时在同一事务自动轮换全局令牌并清空该来源绑定；两者都返回新令牌一次并设置 `Cache-Control: no-store`。
  - 轮换/重置与 ingress 共用凭证事务锁（SQLite `BEGIN IMMEDIATE`，PostgreSQL advisory transaction lock），`persist` 在写入前再次校验 token hash + device ID；已鉴权但在途的旧令牌请求不能在轮换/重置后提交。
  - 错误设备 ID 仍 403，错误账号/已有来源绑定仍 409；guard 失败时不生成凭据、不写轮换审计。审计只记录版本、前版本、actor、设备 ID/绑定，不含 token 或摘要；`/api/groups` 只返回 credential 元数据。
  - 令牌是**全局单设备凭据**：解除任意一个来源绑定后，旧令牌对所有来源立即失效；其他仍在采集的来源必须更新采集器配置并重启后才能上报。重置来源只清除该来源的绑定/选群/目录/健康，其他来源绑定保留。
- 工作台 `GroupInbox.tsx`：
  - 新增“采集设备凭据”面板、手动轮换按钮、重置确认和一次性令牌只读显示；重置返回的 token 也在同一一次性面板显示。
  - 提示明确重置会自动轮换全局令牌且一次只显示，关闭或刷新后不可再次查看；`pagehide` 清理 token 状态；token 不写入浏览器存储。UI 推荐更换设备直接解除来源绑定再配置新令牌；“先手动轮换再解除”会二次轮换并使前一个新令牌失效。
- 迁移 `deploy/huoke-group-schema-v1.sql` 新增第 6 张表 `group_device_credentials`；down script 已把该表纳入非空 guard/drop。生产只读再次确认仍为 25 张表、该表不存在；未对生产应用迁移。
- 设备 ID 仍由服务端/采集器 `COLLECTOR_DEVICE_ID` 保持一致；不实现多设备/分平台凭据。

## 验证

- focused：`pytest tests/test_group_ingest.py tests/test_group_schema_migration.py -q` → 29 passed（最后一次 agent 运行）。
- 当前本地全量 SQLite：**270 passed, 1 skipped**；核心组/社会测试 targeted：**91 passed**。
- 重置/轮换与在途 ingest 并发用例各重复 3 次通过；覆盖原子重置轮换、旧令牌在心跳/消息/缺口/重绑全部 401、新令牌可绑定、错误设备 403/错误账号 409 不改状态、guard 失败不轮换、重置一个来源后其他来源旧令牌失效而新令牌继续、token 不进入审计/`/api/groups`/`/api/activity`/日志/SQLite 文件。
- 前端 `tsc --noEmit`、生产构建、Chromium UI fixture 和真实 Chrome iframe 测试通过；UI fixture 断言凭据面板和重置会轮换全局令牌的警告可见。
- 最终提交 `152897c` 的隔离 PostgreSQL 17 全量：271 collected / 266 passed / 5 Windows-DPAPI e2e 平台跳过、0 failed；新增 reset/rotation 与在途 ingest 的凭据锁并发用例在 PG 上通过，并观察到 advisory-lock SQL；六表迁移 SQL 与 b66c283 字节一致且已验证。

## 剩余限制

- 令牌仍是全局单设备凭据；多设备/分平台独立凭据、过期、限速、失败尝试审计未实现。
- 重置一个来源会让所有采集器旧令牌失效，需要统一更新；工作台和文档已提示，但还没有自动下发配置。
- 提交 `b66c283` 的 PG advisory-lock 路径已实际执行、六表迁移/ORM 已验证；但原子重置轮换后的最终提交仍需重跑隔离 PG。
- 真实 Java SSO、生产环境、真实采集器和浏览器完整轮换流程未验收。