# 2026-12-29 单设备采集令牌轮换

## 实现

- 新 `app/group_credentials.py`：
  - `group_device_credentials` 单行表只保存随机 256-bit 令牌的 SHA-256（`token_hash`）、版本和轮换时间；不存明文。
  - 首次轮换前继续使用环境变量 `COLLECTOR_TOKEN` + `COLLECTOR_DEVICE_ID`（兼容现有部署）；首次轮换后环境令牌被忽略，只接受 DB 中的新令牌。
  - 所有者接口 `POST /api/groups/device/rotate`（reviewer 权限）使用乐观版本；成功时返回新令牌一次并设置 `Cache-Control: no-store`。旧令牌立即 401；错误设备 ID 仍 403；来源绑定其他设备/账号仍 409。
  - 轮换与 ingress 共用凭证事务锁（SQLite `BEGIN IMMEDIATE`，PostgreSQL advisory transaction lock），`persist` 在写入前再次校验 token hash + device ID，防止已鉴权但在途的请求穿过轮换。
  - 审计只记录版本、前版本、actor、设备 ID，不记录令牌/摘要/正文；`/api/groups` 只返回 credential 元数据，从不返回 token 或 hash。
- 工作台 `GroupInbox.tsx` 新增“采集设备凭据”面板、确认后轮换按钮、一次性令牌只读显示、明确“仅显示这一次”、关闭按钮及 `pagehide` 清理；令牌只在 React 临时状态/DOM 中，不写入 localStorage/sessionStorage/localStorage 或任何读 API。设备更换顺序提示为“先轮换、再解除绑定”。
- 迁移 `deploy/huoke-group-schema-v1.sql` 新增第 6 张表 `group_device_credentials`；down script 的非空 guard 和 drop 列表已纳入。生产只读再次确认仍为 25 张表、该表不存在；未对生产应用迁移。
- 设备 ID 仍由服务端/采集器 `COLLECTOR_DEVICE_ID` 保持一致；不实现多设备/分平台凭据。

## 验证

- 后端 focused：`pytest tests/test_group_ingest.py tests/test_group_schema_migration.py -q` → 26 passed（agent 运行）。
- 当前集成树全量 SQLite：**265 passed, 1 skipped**；核心组/社会/提示词相关 targeted：86 passed。
- 覆盖：环境令牌回退、所有者/非所有者轮换权限、旧令牌在心跳/消息/缺口/重绑全部被 401、轮换 in-transaction re-check、错误设备 403/错误账号 409 且不改变状态、重置后旧令牌不能重绑、新令牌可绑定、token/hash 不出现在审计/`/api/groups`/`/api/activity`/日志和 SQLite 文件。
- 前端 `tsc --noEmit` 和本分支生产构建通过；UI fixture 已断言轮换面板和按钮可见。

## 剩余限制

- 设备 ID 仍由环境配置；多设备/分平台独立凭据、过期、失败尝试审计未实现。
- 轮换与解除绑定是两个操作：只解除绑定而不轮换时旧令牌仍有效，界面会警告；推荐顺序为先轮换再解除。
- 新 PostgreSQL advisory lock/迁移路径尚未在集成后真实 PostgreSQL 重跑（aab6685 快照 PG 全量已通过，但不包含本改动）；最终提交后必须重跑隔离 PG 套件。
- 工作台一次性令牌可见性已做 UI 代码和基础 fixture 检查，尚未用真实浏览器点击完整轮换流程；真实生产 SSO 未验证。