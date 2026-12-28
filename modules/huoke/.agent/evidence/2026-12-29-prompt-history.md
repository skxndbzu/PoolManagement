# 2026-12-29 提示词历史与回滚

## 实现

- 新增 `prompt_revisions` 表（`db.py`）：
  - `scope` + `version` 唯一约束，保存 `text`、`action`（default/snapshot/save/rollback）和 `created_at`。
  - 不覆盖历史版本；只追加。
- `lead_prompts.py`：
  - 新增 `GET /api/lead-prompts/{scope}/history`：返回当前版本及最近 50 个历史版本；首次读取会为当前版本建立快照，未保存时建立 version=0 的默认提示词快照。
  - 新增 `POST /api/lead-prompts/{scope}/rollback`：按当前 `version` 做乐观锁，要求目标版本；回滚会创建新版本并标记 `rollback`，不删除历史。允许回滚到默认 version 0；不存在目标返回 404，版本冲突返回 409。
  - 保存时在版本递增前记录旧版本快照，并记录新版本；内容未变化时不会增加版本。
  - history/rollback 都只有 reviewer 可调用，operator 返回 403；写入 `Event` 审计（回滚为 `lead_prompt_rolled_back`）。
- `PromptSettings.tsx`：
  - 新增当前场景的历史版本列表（含版本、动作、时间、文本摘要和当前标记）。
  - 提供“回滚到此版本”按钮，带浏览器确认提示；回滚后显示新版本并刷新历史。
  - 默认提示词、原保存流程和公开来源提示词继续保留；切换场景会重新读取对应历史。
  - 未修改提示词内容、默认群提示词或公开来源分析提示词。
- 新表由现有 `init_db` 创建；三个 scope 的提示词分别隔离。

## 验证

- `tests/test_lead_prompts.py`：**2 项通过**，新增提示词历史/回滚测试。
- 覆盖：初始默认历史、保存生成 v1/v2、历史顺序、operator 403、回滚生成新版本、陈旧版本 409、目标不存在 404、无变化保存不新增版本、回滚当前版本无变化、回滚到默认 v0、公开来源历史隔离。
- 后端完整 pytest：**234 项通过，1 项跳过**（PostgreSQL 行锁）。
- 前端 `tsc --noEmit && vite build`（`HUOKE_UI_BASE=/huoke/`）：通过。

## 未完成 / 风险

- 该历史只从新表启用后记录；生产上线前已存在的更早版本没有历史文本，无法从数据库恢复。
- 历史记录保留全部版本、目前无自动清理/配额；真实生产需制定保留策略并做迁移演练。
- 没有真实模型的提示词效果对比或 100 条冻结样本评估；历史 UI 没有浏览器级 1440/390 验收。
- 未在 PostgreSQL 上执行提示词回滚并发实测；`get history` 在缺少 Control 行的极端情况下可能产生并发快照竞争。
- 未修改公开来源提示词实际内容，但公开来源历史接口也已可用；仍需在生产部署前核对权限与审计。
