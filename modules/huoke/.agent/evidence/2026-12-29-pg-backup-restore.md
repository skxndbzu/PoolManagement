# 2026-12-29 隔离 PostgreSQL 17 备份/还原验证

## 环境

- 在生产主机启动临时、独立的 `postgres:17` 容器 `huoke-pgbackup-r25`（独立容器层、`--rm`），只绑定 `127.0.0.1:55432`，通过 SSH 转发访问；未连接生产 `tower-huoke-db-1` 数据库或卷。
- 使用两个临时库 `huoke_backup_test`、`huoke_restore_test`，数据全部为合成内容。验证完成后容器、数据库、SSH 转发和临时数据已删除；无生产变更。

## 步骤与结果

1. 用当前分支 SQLAlchemy `init_db()` 在 `huoke_backup_test` 创建完整 schema。
2. 写入合成代表数据：`control`（init_db 生成）、`leads`、`group_inbox`、`group_bridges`、`group_collector_checkpoints`、`group_gaps`、`group_notifications`、`group_reply_links`、`group_switches`、`prompt_revisions`；不写入真实群名/账号/消息。
3. 在容器内执行 `pg_dump -U huoke -d huoke_backup_test -Fc -f /tmp/huoke-backup-test.dump`，退出码 0；dump SHA-256 `3df34db1d9a83d29d3d8d34acf2f19efe295713c1f3432ff6610a7732157630e`。
4. 新建 `huoke_restore_test` 并用 `pg_restore --exit-on-error --no-owner` 还原，退出码 0。
5. 对比备份库与还原库：
   - public 表 30 张，列定义 225 条，索引定义 51 条，完全一致；
   - 每表行计数和按行文本排序计算的 SHA-256 清单完全一致；
   - 15 个序列状态完全一致，避免还原后自增主键冲突。

## 限制

- 这是合成库的隔离备份/还原，不代表生产备份已经做过或可无损回退；正式发布前仍须按 `deploy/huoke-production-upgrade.md` 在生产备份、校验 SHA-256、复制到受保护位置并在隔离环境还原验证。
- 未执行完整 PostgreSQL 测试套件、生产迁移、发布、真实账号/群/SSO/AI/Telegram 或 24 小时观察。
- 备份命令、容器名和数据库名仅为隔离验证；生产命令中不得把真实 dump 或密钥放入仓库或报告。