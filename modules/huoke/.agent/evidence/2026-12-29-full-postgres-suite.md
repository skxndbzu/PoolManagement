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

## 提交 b66c283 的复跑与六表迁移验证（2026-12-29）

- 在隔离 PostgreSQL 17.12 上对提交 `b66c283` 运行完整后端 pytest：**261 passed, 5 skipped, 0 failed, 0 errors**（266 collected；81.67s；JUnit 与结果一致）。5 个跳过全部是 `test_group_e2e.py` 的 Windows-DPAPI-only 五项；这 5 项随后在 Windows 对同一临时 PG 通过（5 passed，1061s，慢仅因 SSH 隧道），因此该提交的 266 项均有 PG 环境通过证据，但不是单次运行。
- 提交 `b66c283` 的凭证 advisory-lock 路径在 PG 上实际执行：旋转/环境 token/在途复核等 committed tests 全部通过；临时 PG 开启语句日志后观察到 `SELECT pg_advisory_xact_lock(2026122901)`；`test_concurrent_retries_commit_once` 和 `test_concurrent_dispatch_claims_only_once` 也在全量中通过。
- 在当前工作树另外出现了未包含于 `b66c283` 的原子重置轮换新测试（`test_reset_and_inflight_ingest_serialize_on_credential_lock`、`test_rotation_and_inflight_ingest_serialize_on_credential_lock`）；这些将在最终提交后重新验证，不能算入本段 b66c283 结果。
- 同一范围内重建三个新鲜 PG 数据库并验证更新后的迁移：
  - `huoke-group-schema-v1.sql` up 第一次/第二次均成功，六张表存在，第二次 12 个 already-exists 提示、不改数据；
  - 空库 down 成功，剩余 0 张 public 表；
  - 向每张新表分别放非空哨兵行后执行 down 均返回 3 并报 `refusing to drop non-empty table ...`，六表与哨兵保留；
  - 新 `group_device_credentials` 列/主键与 ORM 完全一致（id INTEGER PK、token_hash VARCHAR(64)、version INTEGER、rotated_at VARCHAR）；六表整体 ORM 结构对比全部 equal。
- 临时 PG/Python 容器、网络、镜像、目录和 SSH 隧道均已清理；没有访问或修改生产数据/容器/日志/环境变量，未在生产应用迁移。
- 当前原子重置轮换后的工作树尚未再跑 PG；需要在最终提交后重跑（至少全量 PG 与新增并发测试）。

## 最终提交 152897c 的 PostgreSQL 验证（2026-12-30 +08）

- 隔离 PG 17.12 上对 `152897c` 运行完整后端：**271 collected / 266 passed / 5 skipped / 0 failed / 0 errors**，JUnit 一致，pytest 78.98s。5 个跳过仍全部是 `test_group_e2e.py` 的 Windows-DPAPI-only 五项；本轮按指示未再走 Windows+PG 的 17 分钟补跑（它们在当前 Windows SQLite 全量中通过，且同一五项在 b66c283 的 Windows+PG 补跑中通过）。
- `test_reset_and_inflight_ingest_serialize_on_credential_lock` 和 `test_rotation_and_inflight_ingest_serialize_on_credential_lock` 在 PG 上实际运行并通过；开启临时 PG 语句日志后观察到 `SELECT pg_advisory_xact_lock(2026122901)`。
- migration SQL 在 `152897c` 与 `b66c283` 字节一致（up/down blob hash 一致），故此前六表 up-twice/down/逐表非空 guard/ORM 对比结果仍适用；未对生产应用迁移。
- 临时 PG/Python 容器、网络、镜像、目录和本地快照均已清理；未触碰生产数据库/容器/日志/环境变量。该提交就是本轮最终代码版本 HEAD。