# 2026-12-29 完整后端测试套件在隔离 PostgreSQL 17 通过

## 基线与范围

- 基线：`feature/huoke-multiwindow-collector`，提交 `aab668512883f1acff85320c001d8f07a04afb61`（快照时工作树干净）。
- 仅使用提交树快照 `git archive HEAD modules/huoke/backend deploy`（73 个条目；tar.gz SHA-256 `31e6587f…`），不含 `.env` 或密钥。
- 临时环境在远端主机内部 Docker 网络中运行：
  - PostgreSQL **17.12**，`postgres:17`，专用数据库 `huoke_test`、用户 `huoke`、trust auth；
  - Python 3.12 临时容器，按提交的 `requirements.lock` 安装依赖（FastAPI 0.162.0、SQLAlchemy 2.0.55、psycopg 3.3.6、pytest 8.4.2）；
  - PostgreSQL 没有发布宿主端口，容器网络为 `--internal`，无外部连接；临时数据目录不是生产卷；
  - 仅测试临时实例使用 `fsync=off`、`synchronous_commit=off`、`full_page_writes=off`，不作为生产配置或崩溃持久性证明。
- 未修改仓库文件、未 commit/push、未操作 production 容器/数据库/日志/环境变量、未接触生产数据。

## 结果

- 隔离 PostgreSQL 17 上完整 `pytest`（无 `--maxfail`）：**254 passed, 0 failed, 0 skipped, 0 errors**。
- 耗时 73.62s；JUnit XML：`tests=254 failures=0 errors=0 skipped=0 time=73.614`。
- 两个依赖 PostgreSQL 锁的并发测试均在真实临时 PG 上运行并通过：
  - `tests/test_safety.py::test_concurrent_dispatch_claims_only_once` — 0.268s；
  - `tests/test_group_ingest.py::test_concurrent_retries_commit_once` — 0.26s。
- 唯一警告为 Starlette/httpx deprecation，与本任务无关。
- 这说明后端完整套件在 PostgreSQL 17 上可运行并通过；相比之前只跑定向并发/迁移测试，验收 A 中的 PostgreSQL 缺口已补齐到该提交快照。

## 清理与限制

- 临时 PostgreSQL、Python 测试容器、网络、测试目录和临时构建镜像均已删除；清理后无 `huoke-qa-*` 容器/网络/镜像、临时目录不存在。拉取的 `python:3.12-slim` 基础镜像也已删除（仅宿主 Docker 层缓存保留）。
- 本次快照是 `aab6685`，不包含并行工作树中后来由 agent 修改的未提交代码；最终集成后仍需再跑后端全套（并视需要重复 PG 验证）。
- `test_group_schema_migration.py` 中的迁移脚本断言按测试设计使用 SQLite；此运行不等同于生产迁移、生产备份或还原演练。
- 仍无生产发布、真实 SSO、真实账号/群或 24 小时观察证据。