# 2026-12-30 采集器坏批次隔离（本地队列）

## 问题

HTTP 400/413/422 是请求级拒绝，但此前采集器只在非 200 时抛 `PermissionError`；同一批坏消息会留在队首，每 15 秒周期重复提交，长期阻塞该来源后续上传，违反“坏批次隔离、禁止无界重试”。

## 实现

- 采集器 `Ingest.post` 将 400/413/422 映射为新的 `BadBatch`；401/403/404 仍是权限/配置错误，409 仍走冲突分类，429 仍按 Retry-After，5xx 仍按瞬时错误处理。
- 本地 `Spool` 的 `queue`、`gaps` 表增加 `quarantined` 与 `quarantine_reason` 两列；旧数据库在打开时用 `ALTER TABLE` 迁移。隔离行保留原 DPAPI 密文，不删除。
- 收到 `BadBatch` 时：当前周期停止继续发送（避免在服务器游标未推进时使用本地递增游标），把本批消息或缺口的行标记为隔离，并打印仅含类型、数量、HTTP 状态和 pending 的日志；后续周期查询只选取 `quarantined=0` 的行，下一心跳重新同步服务器游标。
- 隔离行仍计入本机 `pending`，对应房间的下一次心跳上报状态 `error`、故障码 `upload_rejected`；如果该房间同时有读取故障码，读取故障优先，隔离仍可从积压和采集器日志看到。后端健康字段只接受现有受限故障码，无需 schema/接口变更。
- 恢复：需人工排查后清除 spool 中的隔离标记后再重试。现提供停止采集器后的本地命令 `python collector.py --config <路径> --requeue-quarantine`，只把 `queue`/`gaps` 的 `quarantined` 标记清零，不清空队列或 payload；没有工作台远端命令（设备端不接受远程执行），也没有逐条选择恢复。隔离不等于数据已入库。

## 测试

- `test_collector` 新增并通过：
  - 批量 51 条：第一批 50 条在 400 后隔离，下一周期后续 1 条正常上传，隔离行仍保留，房间健康报 `upload_rejected`；
  - 隔离状态跨 spool 重启持久化，且 `batch` 不再选中隔离行；
  - 缺口批量 400 同样隔离，原 gap 行保留；
  - `Ingest.post` 把 HTTP 400 映射为 `BadBatch`；
  - 旧 spool schema 打开时会补上隔离列；
  - 本地 `requeue_quarantine()` 恢复测试：消息和缺口隔离标记清除后重新进入批次。
- 采集器全量：**96 passed**（`python -B -m unittest discover -s integrations\windows-collector -p "test_*.py"`）；后端、前端与隔离 PostgreSQL 结果不受影响（未修改这些代码）。

## 仍有限制

- 5xx/断网退避随后由 `2026-12-30-collector-transient-backoff.md` 补齐；真实网关联调仍未做。
- 隔离行没有工作台一键恢复，只有本机 CLI 全量清除标记；不能逐条选择恢复，也不能在采集器运行时并发执行。
- 413 被当作整批拒绝，不自动拆批；较大批次如需继续需要人工处理后重试。
- 隔离故障在读取故障同时存在时不会覆盖读取故障码；`upload_rejected` 当前没有中文 UI 标签，页面回退显示代码。