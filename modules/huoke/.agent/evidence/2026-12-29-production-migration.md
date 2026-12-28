# 2026-12-29 生产增量迁移准备（只读核对待发布）

## 生产只读核对

- 通过已授权的 SSH 只读检查：`docker ps` 与 `docker exec ... psql` 聚合查询；未 dump 数据、未修改容器、数据库、环境或发布。
- 当前生产容器：
  - `tower-huoke-web-1`：`bluebird-huoke:retired-gateways`，healthy。
  - `tower-huoke-db-1`：`postgres:17`，healthy。
  - `nginx`、`cpr-redis`、`cpr-postgres`；无 group worker 容器和旧协议网关容器。
- 生产数据库 public schema 共 25 张表。与分支 SQLAlchemy metadata 比较：
  - 缺：`group_collector_checkpoints`、`group_gaps`、`group_notifications`、`group_switches`、`prompt_revisions`。
  - 其他表和逐列集合没有缺失或多余。
  - `group_bridges`、`group_inbox`、`group_reply_links` 列类型/可空与当前模型核对一致。
- 聚合状态（2026-12-29）：
  - `group_inbox` 5370 行：ignored 5022、review 296、sent 51、unknown 1；无 pending/analyzing。历史状态不改。
  - `group_bridges`：ai/qq/telegram/wechat 四行；所有 `cursors` 均无 `_device`。qq 保留 12 个旧 selection；telegram Bot 账号已绑定；wechat selection 为 0。旧 qq selection 在新 ingest/worker 下无 `_device`、不构成授权；新设备首次绑定会重建目录，需所有者重新选群。
- 无数据库迁移执行、无备份写入、无生产发布；发布策略和授权仍未确认。

## 增量迁移与回滚产物

- `deploy/huoke-group-schema-v1.sql`：只创建上述 5 张新表和索引；事务包装、`IF NOT EXISTS` 幂等；不改现有 group 表和旧 Inbox。
- `deploy/huoke-group-schema-v1-down.sql`：仅用于隔离空库清理；任何新表非空即抛异常拒绝删除，正常生产回滚不执行。
- `deploy/huoke-production-upgrade.md`：备份/还原、预检、迁移、暗部署、灰度和回滚清单；明确保留旧镜像/旧 Inbox、不重扫历史、不重新启用旧网关、通知故障可单独暂停。
- 新增 `backend/tests/test_group_schema_migration.py`：在 SQLite 事务 engine 上连续执行迁移两次，验证 5 张表和 ORM 全部列/索引；这只是 SQLite 语法/幂等 smoke，不是 PostgreSQL 17 实测。

## 验证

- 迁移脚本 SQLite 连续执行两次成功；`pytest tests/test_group_schema_migration.py -q`：1 passed。
- 全量后端：**240 passed, 1 skipped**（PostgreSQL 行锁测试跳过，待隔离 PostgreSQL 后补验）。
- 采集器本轮未改（63 项通过）；前端本轮未改。
- 未执行：PostgreSQL 17 隔离迁移/回滚、pg_dump/restore 还原演练、真实 SSO、真实设备心跳、AI provider 评估、真实 Telegram 和真实双群 60 分钟观察。

## 未完成 / 风险

- 迁移已在后续轮次用临时隔离 PostgreSQL 17 验证两次执行、空库 down、非空 guard 和两个并发测试（见 `2026-12-29-isolated-postgres.md`）；生产迁移前仍需完整 PostgreSQL 套件和隔离环境备份可还原演练，且生产未获发布授权。
- 迁移脚本依赖已有的 `group_bridges`/`group_inbox`/`group_reply_links` 结构；若生产 schema 在发布前变化，须重新比较。
- 没有生产发布授权、镜像基线 digest、Nginx 配置渲染或备份落地；生产环境未改变。
- 旧 `qq` selection=12 需所有者在新设备绑定后重新选群；不自动继承。
- 新的多表数据保留/清理、生产 worker 单实例与 24 小时观察仍待执行。