# New API 渠道管控验证记录

验证日期：2026-10-01。New API 基于本地提交 `bfa60933c`，Go 1.26.4（Windows）；PoolGuard 使用 Java 17、Maven 3.6.3。接口和配置说明维护在 [接入标准](../../docs/project-control-protocol.md#new-api-渠道接入)，也可从 PoolGuard 左侧“接入标准”查看。

## 已实现

- New API 新增管理员接口 `POST /api/channel/poolguard/probe` 和 `POST /api/channel/poolguard/control`。
- 按渠道 ID 和渠道配置的模型定向答题，沿用模型映射、协议转换、参数覆盖和原有测试用量记录。停用渠道可通过专用接口复检。
- PoolGuard 新增 `new-api` 适配器，完整分页同步渠道、读取渠道模型、配置多个检测模型，复用现有判分、阈值、调度及逐题记录。
- 禁用阈值为 1 时，一轮无接口异常且有答错就隔离整个渠道；全部配置模型和题目通过，并达到恢复阈值，才恢复。接口异常、拒绝或截断不用于判分。
- 版本、隔离归属、能力表和持久化回执事务提交；重复操作幂等，旧版本和跨渠道操作 ID 被拒绝。人工启停优先，New API 原生自动恢复不能覆盖 PoolGuard 隔离。

## 数据库矩阵

以下均使用真实数据库；MySQL 和 PostgreSQL 使用独立测试库，未操作生产渠道。

| 数据库 | 精确版本 | 专项结果 |
| --- | --- | --- |
| SQLite | 3.50.4 | 2 个测试通过 |
| MySQL | 5.7.37，独立实例 127.0.0.1:3308 | 2 个测试通过 |
| PostgreSQL | 16.15（Ubuntu 16.15-0ubuntu0.24.04.1） | 2 个测试通过 |

三种数据库均验证：新建所需表、从上游发布版 [v1.0.0-rc.41 的 Channel 模式](https://github.com/QuantumNous/new-api/blob/v1.0.0-rc.41/model/channel.go) 升级、重复 `AutoMigrate`、原渠道 Key／状态／已用配额保留、Name／Tag 索引保留、新字段默认值、重复操作回执唯一性和失败事务回滚。回执保存在主数据库；此次没有增加日志库字段。

同一专项还覆盖真实 New API 处理链向可控 HTTP 上游发起 Chat Completions 和 Responses 请求、模型映射、停用后探测、原生自动检测跳过、原生恢复被拒绝、人工／标签启停和配置编辑使回执失效。关闭并重新打开数据库连接后仍可查询隔离回执；这验证持久化，不等同于进程崩溃测试。

在 `D:\Project\new-api` 执行（凭据占位符需替换成测试库凭据）：

```powershell
# SQLite：未设置 TEST_CHANNEL_SQL_DSN 时使用临时文件
$env:TEST_CHANNEL_SQL_DSN = ''
go test ./controller -run TestPoolGuard -count=1 -v

# 独立 MySQL 测试实例
$env:TEST_CHANNEL_SQL_DSN = 'root@tcp(127.0.0.1:3308)/poolguard_test?charset=utf8mb4&parseTime=True&loc=Local'
go test ./controller -run TestPoolGuard -count=1 -v

# 独立 PostgreSQL 测试库；密码需要 URI 编码
$env:TEST_CHANNEL_SQL_DSN = 'postgresql://poolguard:<URI编码后的密码>@127.0.0.1:5432/new_api_poolguard_test?sslmode=disable'
go test ./controller -run TestPoolGuard -count=1 -v
```

日志位于 New API 的 `.local-tests/poolguard-sqlite-test.log`、`poolguard-mysql-test.log` 和 `poolguard-postgres-test.log`。

## 回归、构建和界面

| 检查 | 命令／方式 | 结果 |
| --- | --- | --- |
| PoolGuard 全部测试 | `mvn test` | 19 项通过 |
| PoolGuard 最终打包 | `mvn -Dtest=NewApiDetectionLifecycleTest,AdapterContractTest package` | 5 项通过，构建成功 |
| New API 专项及相关启停路由／多 Key 回归 | 见下方命令 | 通过 |
| New API 扩大回归 | `go test ./model ./controller ./router -count=1` | model、router 通过；controller 未全通过，见下文 |
| New API 构建 | `go build -o .local-tests/new-api-poolguard.exe .` | 成功 |
| 前端语法 | `node --check app.js`、`node --check integration-standard.js` | 通过 |
| PoolGuard 实际 PostgreSQL 启动 | 独立库 poolguard_newapi_integration、临时端口 8091，禁用调度和真实适配器 | V1 至 V10 迁移成功，模型字段宽度 200，包含 new-api 项目 |
| 页面检查 | 浏览器登录临时实例，使用明确标记的界面测试渠道 | new-api 筛选、多模型弹窗、左侧接入标准及 New API 配置／协议章节正常 |

```powershell
go test ./model ./controller ./router -run 'TestPoolGuard|TestChannelStatusRoutes|Test.*MultiKey' -count=1
```

New API 扩大回归中有 97 个顶层 controller 测试失败，日志主要为 Windows 的 `TempDir RemoveAll cleanup` 无法删除仍被占用的 `audit.db`（237 条清理错误）；未将此结果记为全量通过。没有为本功能改动这些认证／审计测试夹具。完整日志：New API `.local-tests/poolguard-backend-tests.log`。

PoolGuard 测试通过实际 `NewApiAdapter` 连接可控 HTTP 服务，覆盖失败隔离、第二个模型仍失败时不恢复、全部模型通过恢复、异常时不启停、身份／完成标志校验和 Bearer 凭据发送。日志：`backend/.runtime/new-api-full-tests.log`、`backend/.runtime/new-api-package.log`。界面截图：`backend/.runtime/new-api-channels.png`（独立测试数据）。

## 权限检查

新接口复用 New API 的 `AdminAuth` 和 `ChannelOperate` 权限，未新增认证方案。验证了无凭据／错误凭据返回 401、普通用户返回 403、管理员请求进入参数校验；路由权限断言通过。控制响应不包含渠道 Key 或上游错误正文。评审参考 [OWASP Authentication Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Authentication_Cheat_Sheet.html)、[Session Management Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Session_Management_Cheat_Sheet.html) 和 [ASVS](https://owasp.org/www-project-application-security-verification-standard/)；这不是整站安全认证。

## 交付与实际启用

构建产物：

- `D:\Project\new-api\.local-tests\new-api-poolguard.exe`（Windows）
- `D:\Project\poolManagement\backend\target\poolguard-control-plane-0.1.0-SNAPSHOT.jar`

实际接入时，启动更新后的 New API，在 PoolGuard `application.yml` 的 `poolguard.adapters.new-api` 中填写部署根地址和管理员个人访问令牌，重启 PoolGuard，点击“同步账号与渠道”，筛选 `new-api`，拉取模型并保存要检测的文字模型。管理员个人访问令牌不是 `/v1` 调用用的普通模型 Key。

尚未对用户真实供应商渠道发起请求或启停；测试不证明题库对所有模型的降智识别准确性。图片、视频等非文字检测未实现。多 Key 渠道按整个渠道管控，每次由 New API 选取可用 Key，不保证逐 Key 覆盖。当前端点类型配置作用于整个 New API 适配器；默认 auto，纯 Responses 模型可显式选择 openai-response。
