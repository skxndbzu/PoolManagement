# 2026-12-29 隔离 PostgreSQL 17 验证

## 环境

- 使用生产主机上临时、独立的 `postgres:17` Docker 容器（容器名 `huoke-pgtest-r22`、独立数据层、`--rm`），不连接也不复用生产 `tower-huoke-db-1` 数据库/卷。
- 容器只绑定主机 `127.0.0.1:55432`，通过 SSH 本地端口转发访问；使用临时数据库 `huoke_test` 和 `huoke_migration_test`，无生产数据。测试结束后容器、SSH 转发和临时文件均已删除。
- 未在生产数据库执行 DDL、测试或备份还原；未改变生产容器、配置或镜像。

## 迁移与回滚

- 在 `huoke_migration_test` 上把 `deploy/huoke-group-schema-v1.sql` 连续应用两次：
  - 第一次：`BEGIN; CREATE TABLE ...; CREATE INDEX ...; COMMIT;` 成功，产生五张新表。
  - 第二次：`IF NOT EXISTS` 提示对象已存在，退出码 0，表/数据未重复创建。
- 空库执行 `deploy/huoke-group-schema-v1-down.sql`：成功删除五张新表，退出码 0。
- 再应用迁移并插入一条 `group_switches` 记录后执行 down：脚本以 `refusing to drop non-empty table group_switches` 抛异常（psql exit 3），表和记录保留。guard 生效。

## 并发测试

通过 `TEST_DATABASE_URL=postgresql+psycopg://huoke@127.0.0.1:55432/huoke_test` 在临时 PostgreSQL 17 上运行：

- `tests/test_group_ingest.py::test_concurrent_retries_commit_once`：**passed**（63.97s）。两个并发请求对同一游标/消息批次，最终一个 accepted、一个 duplicates，游标只前进一次。
- `tests/test_safety.py::test_concurrent_dispatch_claims_only_once`：**passed**（79.60s）；在 SQLite 上被跳过的 PostgreSQL 行锁测试实际运行，4 个并发处理器中仅一个获得消息。

## 验证范围与限制

- 尝试运行 group/ingest/safety 的更大范围 PostgreSQL 套件，但每个测试的 `drop_all`/`create_all` 在远程临时库上非常慢，运行超过 20 分钟仍未完成，已停止；因此没有声称完整 PostgreSQL 套件通过。SQLite 全量仍为 **240 passed, 1 skipped**（其中 skip 仅因未配置 PostgreSQL）。
- 未执行 pg_dump/restore 演练、生产 PostgreSQL 迁移、真实账号/群流量或 24 小时观察。
- 临时容器在测试后已销毁；无生产数据库变更，无迁移/备份/发布授权变更。
- 证据：测试输出为终端运行；迁移 SQL 见 `deploy/huoke-group-schema-v1.sql`，回滚脚本见 `deploy/huoke-group-schema-v1-down.sql`。