# 2026-12-29 生产 group prompt 受保护迁移工具

## 背景

生产 `source_policies.prompt:groups` 为 v6（enabled=true、333 字符、MD5 `33ba3de1cc403b5cc223212ab8a92500`），是旧的 GPT+Claude/团队宽口径、只输出 `matches` 的自定义提示词；新默认是 539 字符的个人自用 GPT API 窄口径（MD5 `9b4f4f904ec80373f13facc163e49893`）。`current_prompt` 会优先使用数据库 v6；如果只部署新代码，群 worker 仍会使用旧口径并附加新的 decisions schema。因此提供受保护的迁移工具，不自动运行。

## 工具

- `app/prompt_migration.py`，在应用容器内以 `python -m app.prompt_migration` 运行：
  - 默认只读检查并输出当前版本、当前 MD5、目标 MD5/字符数、状态；不输出提示词正文。
  - `--apply` 仅当当前 `prompt:groups` 精确等于已知 v6 版本和 MD5 时执行。
  - 执行前调用 `locked_control`；调用 `keep_revision` 把 v6 正文保存为历史快照；写入新窄口径为版本 7 并新增 save revision 和 `lead_prompt_migrated` 审计事件。
  - 目标 revision 已存在、当前旧快照与正文不一致、或当前不是已知 v6/目标文本时拒绝覆盖；不修改其他来源提示词、公开提示词、provider 或 AI 开关。
  - 需要已有 schema 迁移 `prompt_revisions` 表；CLI 在 dry-run 和 apply 前都检查该表，缺失或 PostgreSQL `ProgrammingError` 会输出 schema error 退出码 2。
- 使用步骤写入 `deploy/huoke-production-upgrade.md` 的受控开流前置步骤：备份 → 只读检查 → apply → 在工作台核对版本 7/MD5 → 再开启 AI。也可通过工作台提示词历史/载入默认实现同样效果。
- 未改变生产的旧 v6 prompt，也未开启生产 AI。

## 验证

- 新增 `tests/test_prompt_migration.py` 4 项：
  - legacy v6 检测、执行、v6 snapshot/v7 save 创建、v7 生效、重复执行幂等；
  - 当前不是期望的 legacy 版本/哈希时拒绝且不写入；
  - 旧历史快照与当前正文冲突时拒绝；
  - 缺少 `prompt_revisions` 表时 dry-run 和 apply 均返回 2。
- `pytest tests/test_prompt_migration.py -q`：4 passed。
- 全量后端：**253 passed, 1 skipped**。
- 采集器 71 项（未改）；前端本轮未改。
- 本轮无生产变更、未执行 `--apply`；工具只在 SQLite 隔离测试中验证，未在 PostgreSQL/生产执行。

## 限制

- 迁移后必须重新确认生产 v7 的版本/哈希并重跑/核对评估；此前的 100 条实际评估使用同一新默认 prompt，但测试时尚未在 production DB 写入 v7。
- 若所有者对 v6 做过额外修改，工具会拒绝覆盖，需人工评审；不会擅自替换自定义提示词。
- 生产发布授权、真实 Telegram 投递、真实账号/群读取和 24 小时观察仍未完成。