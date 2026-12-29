# Huoke 群聊获客生产增量迁移与发布准备

> 当前生产发布策略未确认；本文件是已准备好的可审阅脚本与受控发布清单，不表示已执行或已授权发布。所有生产命令须在所有者明确批准、备份可还原、暗部署/灰度步骤通过后执行；不得重启或恢复已退役的 NapCat、agent-wechat、OneBot、LLBot、旧扫码或旧网关，不得运行两套 worker。

> 2026-12-30 候选构建（仅在隔离环境验证，未推送/未部署；临时镜像已删除）：代码提交 `152897c`，Dockerfile `modules/huoke/Dockerfile`，`HUOKE_UI_BASE=/huoke/`，镜像摘要 `sha256:32104ac2e849693781b8bc0759ead0a21f6dc85e16d6cea517e81cb37412ba3f`；容器默认启动、`/api/auth/mode`、`/healthz` 和静态资源烟测通过。生产 Nginx 现有 `/huoke/`、`/huoke/embed` 路由会剥离前缀再转发，与镜像内挂载 `/` 的契约一致。当前验收状态见 `docs/huoke-acceptance-status.md`，结构化摘要见 `deploy/huoke-release-manifest.json`。

## 2026-12-29 只读核对现状

只读检查生产主机容器和 `tower-huoke-db-1` 的 schema/聚合计数，未读取或导出消息正文、账号、密钥或群名：

- 运行容器：`tower-huoke-web-1`（`bluebird-huoke:retired-gateways`，healthy）、`tower-huoke-db-1`（PostgreSQL 17）、`nginx`、`cpr-redis`、`cpr-postgres`。没有群分析 worker 容器，也没有旧协议网关容器。
- 生产数据库 public schema 共 25 张表。与当前分支 SQLAlchemy metadata 相比：
  - 当前分支有、生产没有的 6 张表：`group_collector_checkpoints`、`group_gaps`、`group_notifications`、`group_switches`、`prompt_revisions`、`group_device_credentials`。
  - 生产有其他表均存在；逐列集合比较未发现缺列或多列。
- `group_bridges`：
  - `ai`、`qq`、`telegram`、`wechat` 四行存在。
  - 所有行的 `cursors` 都没有 `_device`；没有版本化的设备绑定。
  - `qq` 仍保存 12 个旧网关遗留的 selected 条目；新 ingest/worker 只认带 `_device` 的活动来源，旧选择不是有效授权。新设备首次上报会建立新来源目录，所有者仍需重新选择。
  - `telegram` 行已绑定 Bot 私聊；`wechat` 没有有效 selection。
- `group_inbox` 共 5370 行，状态分布：`ignored` 5022、`review` 296、`sent` 51、`unknown` 1。没有 `pending`/`analyzing` 行；不应重扫这些历史行，也不应修改其状态。
- `group_notifications`、`group_switches`、`group_gaps`、`prompt_revisions`、`group_collector_checkpoints` 均不存在。
- `source_policies.prompt:groups` 为 **版本 6、enabled=true、333 字符、MD5 `33ba3de1cc403b5cc223212ab8a92500`**；它仍是旧的 GPT+Claude、面向用户和团队、只输出 `matches` 的宽口径提示词。当前分支的新默认是 539 字符的个人自用 GPT API 窄口径（MD5 `9b4f4f904ec80373f13facc163e49893`），`current_prompt` 会优先使用数据库中的 v6。**仅部署新代码不会切换到新窄口径。**
- 活跃模型 provider 为现有 New API 通道、模型 `deepseek-v4.1-flash`（`analysis_verified=false`，价格字段为 0 且 `price_source` 为空）；2026-12-29 已用它对新默认 prompt 做 100 条合成评估，100/100 有效、hit 精确率/召回率 100%、伪造引文 0、准确率 99%，详见 `modules/huoke/.agent/evidence/2026-12-29-group-eval-real.md`。该结果不适用于仍生效的旧 v6 prompt，费用/余额未确认。
- 以上只读检查没有改变生产数据、镜像、路由、环境变量或容器。

## 迁移脚本

- 增量：`deploy/huoke-group-schema-v1.sql`
  - 只创建上述 6 张新表及其索引，不修改 `group_bridges`、`group_inbox`、`group_reply_links` 或其他表。
  - 使用 `CREATE TABLE IF NOT EXISTS` / `CREATE INDEX IF NOT EXISTS`，带事务块，可重复执行。
  - 列定义由当前分支 SQLAlchemy metadata 的 PostgreSQL DDL 生成并逐项校对。
  - SQLite 事务级 smoke test 验证脚本可连续执行两次、表与 ORM 列/索引一致（`backend/tests/test_group_schema_migration.py`）。
  - 另在临时隔离 PostgreSQL 17 上验证了迁移连续执行两次、空库 down、非空 guard 拒删；两个 PostgreSQL 行锁/并发测试通过（`test_group_ingest.py::test_concurrent_retries_commit_once`、`test_safety.py::test_concurrent_dispatch_claims_only_once`）。另用合成 schema/数据验证了 custom-format `pg_dump` 和 `pg_restore`：30 张表、225 列、51 索引、15 序列与逐表行哈希均一致（dump SHA-256 `3df34db1…`）。这些运行使用临时容器/测试库，已销毁，未触碰生产库；完整 PostgreSQL 套件和生产备份/还原仍未执行。
- 回滚：`deploy/huoke-group-schema-v1-down.sql`
  - 仅供隔离/测试空数据库清理：除非 6 张新表全部为空，否则以异常拒绝删除。
  - 正常生产回滚不应运行它；旧 `retired-gateways` 镜像会忽略新增表，保留新数据，不得用数据库还原覆盖新写入。

## 受控发布顺序（待授权后执行）

1. **冻结与记录**
   - 记录当前 `tower-huoke-web-1` 镜像 digest、nginx/compose/环境配置（只存受保护位置，不入库）、`group_inbox` 行数与状态分布、`group_bridges` 计数和 shadow 状态。
   - 确认没有旧网关/worker/定时采集恢复任务，确认本次只启用新 Web 与受控 worker，始终让旧协议线路保持退役。
2. **备份及还原验证**
   - 在数据库所在主机执行 custom-format 逻辑备份，例如：
     ```bash
     docker exec tower-huoke-db-1 pg_dump -U huoke -d huoke -Fc \
       > /root/huoke-backup-$(date +%Y%m%d-%H%M%S).dump
     ```
     记录 SHA-256，复制到获批的受保护位置，并验证能在**隔离 PostgreSQL**（不是生产库）还原；不得把生产 dump 放入仓库或报告。
   - 保存现有 nginx/compose 与环境配置的安全副本；只记录版本摘要，不记录密钥。
3. **预检**
   - 用只读 SQL 确认 `group_bridges`/`group_inbox`/`group_reply_links` 存在、六张新表（含 `group_device_credentials`）不存在、当前行数与本文件一致。
   - 确认设备令牌、`COLLECTOR_DEVICE_ID`、`TOWER_GATEWAY_SECRET`、Nginx 设备精确路由和 `/huoke/api` SSO 配置仍在受保护配置中；未确认前不配置真实设备。确认 `COLLECTOR_AUTH_LEASE_SECONDS`（缺省 3600，允许 60–604800）符合授权期；新采集器依赖该心跳字段，升级时不能让旧采集器在新服务端上线后的长时间离线下继续读取。
4. **迁移**
   - 将 SQL 放进数据库容器临时目录（或通过标准输入），用 `psql -v ON_ERROR_STOP=1` 执行。执行前后核对旧表行数不变：
     ```bash
     docker cp deploy/huoke-group-schema-v1.sql tower-huoke-db-1:/tmp/huoke-group-schema-v1.sql
     docker exec tower-huoke-db-1 psql -U huoke -d huoke -v ON_ERROR_STOP=1 \
       -f /tmp/huoke-group-schema-v1.sql
     ```
   - 复查六张表、索引、`group_inbox` 总数/状态分布未变；重跑迁移只应产生已存在提示。
5. **暗部署新 Web**
   - 使用经审阅的新 Web 镜像，保留现有 Java SSO、数据库/Redis、Nginx 配置；新功能默认关闭，不配置设备令牌，worker 不启动。
   - 核验：`GET /huoke/api/auth/mode` 返回 `{"tower":true}`；匿名/伪造身份被拒；已有 Java 工作台和既有 huoke 页面可用；`POST /huoke/api/groups/ingest` 仅作为精确设备入口并拒绝人用令牌；`group_ingest` 可从容器导入。新 ingress 认证会读取 `group_device_credentials`；必须先完成第 4 步迁移再切镜像。
   - 核验工作台显示旧 `group_inbox` 历史行不变，`group_notifications` 初始为空，AI/通知开关默认关闭，worker 未启动。
6. **受控开流（后续独立授权）**
   - 开启 AI 前先处理 group prompt：确认 `prompt_revisions` 表迁移已完成。可在应用容器内运行 `python -m app.prompt_migration` 只读检查，备份后用 `python -m app.prompt_migration --apply`；它只在当前内容精确匹配 v6/MD5 `33ba3de1…` 时生效，先保存 v6 历史快照，再写入窄口径新版本（v7，MD5 `9b4f4f90…`），拒绝覆盖未知自定义提示词。也可以在工作台查看/保存历史后载入默认提示词。核对新版本与哈希后才能打开 AI；禁止在旧 v6 宽口径下启用群分析。
   - 首次轮换前，现有环境变量采集令牌作为引导凭据。所有者的“解除设备/账号绑定”会在同一事务自动轮换全局采集令牌并只在解除响应中显示一次新令牌；单独的“轮换采集设备令牌”按钮只换令牌、不清除绑定/选择。令牌为全局凭据：解除一个来源会令所有采集器的旧令牌立即失效，更新新令牌并重启前其他来源不能上报。更换设备应直接解除对应来源绑定并取得新令牌后配置新设备；先手动轮换再解除会二次轮换，前一个令牌会失效。
   - 每平台只开一个测试群，确认新收消息入库/缺口/健康；AI 只记录判断并核对原文证据；最后由所有者逐项开启通知和灰度。
   - 任何账号告警、SSO 异常、越权、重复通知、错群或旧网关活跃时立即停止受影响能力并保留新数据。

## 回滚原则

- **代码回滚**：切回已验证的 `retired-gateways`（或当时记录的前一镜像/digest），保持新六张表存在，不回滚数据库。新表与旧表互不依赖，旧镜像不会使用新表。旧协议网关保持退役，不因回滚恢复。
- **数据库还原**：仅在隔离环境演练或所有者明确批准且已隔离/导出新数据后执行；禁止直接用备份覆盖新写入。先停止所有 worker，保留当前 dump 和新表数据证据。
- **通知故障**：可单独关闭通知开关/worker，不应影响已允许的入库。
- **迁移 down**：只有隔离空库才可执行 guarded down；生产正常回滚不执行 down。

## 仍需完成

- 尚未在隔离 PostgreSQL 17 上执行**完整的**测试套件；生产库的真实备份、离线保护和还原演练也未执行。已完成的隔离验证包括两次新增表迁移、空库/非空 guard down、两个并发测试、合成库 `pg_dump`/`pg_restore` 一致性和 SQLite 全量回归。
- 生产发布授权、真实 SSO/匿名拒绝验证、真实设备心跳、AI 生产启用、真实 Telegram 私聊投递、真实 QQ/微信双群 60 分钟、24 小时观察与最终灰度放量均未完成。AI 已做合成 100 条 provider 受控评估，但使用的是新默认 prompt；生产旧 v6 prompt 仍待备份迁移，实际美元费用/预算未确认。
- 当前部署配置/nginx 模板仍需在获得授权后渲染真实网关 secret；本文件不包含 secret。模板已在隔离 `nginx:1.22.1` + mock 上游通过语法、匿名 401、身份注入、Cookie/伪造头清理、设备仅 POST、4MiB/413 与内部 auth 隐藏烟测；真实生产 SSO 登录/退出/角色及生产路由仍未验证；烟测细节见 `modules/huoke/.agent/evidence/2026-12-29-nginx-route-smoke.md`。
