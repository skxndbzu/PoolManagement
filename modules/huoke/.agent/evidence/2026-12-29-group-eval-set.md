# 2026-12-29 群聊 AI 判定冻结评估集与评估器

## 交付

- `modules/huoke/backend/evaluation/groups-v1.jsonl`：100 条脱敏合成样本，标签在模型调用前确定。
  - hit 29、review 31、exclude 40。
  - 分类：明确个人正例 22、个人属性不明 18、卖家广告 12、机构采购 12、技术讨论 9、ChatGPT 会员 8、OCR/错字 8、提示注入 5、引用上下文 6。
  - 6 条带 `quoted_context`；引用不能作为 `text` 的证据。
  - 文件不含真实群名、昵称、账号、联系方式或真实聊天内容。
- `evaluation/evaluate_groups.py`：评估器复用 `group_worker.compose_prompt`、`TRIAGE_SUFFIX` 和严格 `Result`。
  - 默认 validate-only；验证 100 条、ID/正文唯一、标签分布并输出数据集/prompt 哈希。
  - 只有显式 `--run` 才调用 provider；密钥只从环境变量读取，不写入报告。
  - 每批检查 finish_reason、严格 schema、索引恰好覆盖、hit 三类证据，以及 evidence 是 text 的连续子串。来自 quoted_context 的证据记为伪造并拒绝该批。
  - 报告包含混淆矩阵、hit 精确率/召回率、错误码、失败样本 ID、调用数、token 用量和耗时；价格或 usage 未知时 `cost_usd=null`，不记为零。
  - 默认 `batch_size=1`，避免样本间上下文影响；`limit` 会标记不完整。
- `evaluation/README.md`：标签口径、分布、运行方法、门槛和限制说明。
- `group_worker.py` 仅抽出 `compose_prompt(base)`，worker 与评估器共用同一运行时指令和输出 schema；`analyze_batch` 行为不变。
- 新增 `tests/test_group_eval.py`（6 项）：数据集完整性、prompt 复用、引用证据拒绝、合法批次解析/计分、鉴权失败提前终止、混淆矩阵与待核不算命中。

## 验证

- `python -m evaluation.evaluate_groups`：
  - 100 条，hit/review/exclude = 29/31/40；
  - 数据集 SHA-256 `7f8f0591667d164febb13a2ec48ddfc2154952df2988c1def0f4d8fdf5bb88ee`；
  - prompt SHA-256 `0d9e72b5e35b938bb59a32022652af8aca5afae861b5cec7c0c42d62c3c882d0`；
  - validate-only，无网络调用，batch_size=1 时需要 100 次调用。
- `pytest tests/test_group_eval.py tests/test_groups.py -q`：36 passed。
- 全量后端：**246 passed, 1 skipped**（SQLite；skip 为未配置 PostgreSQL 时的行锁测试）。
- 本轮没有实际 provider 调用、没有产生模型费用、没有修改生产环境或生产数据。

## 限制

- 标签由本任务编写者按业务口径标注，不是第三方独立标注；样本为合成数据。不得据此声称线上质量达标。
- 尚无真实 provider 的混淆矩阵、真实 token 用量/费用和精确率/召回率；E 项未验收。
- 评估集当前针对默认可编辑 base prompt；运行生产时若使用已保存的自定义提示词，须用 `--prompt-file` 导出同一版 base prompt 并记录哈希，或后续增加从数据库按版本读取的评估入口。
- 没有 Qt/UI、真实账号/群、生产 SSO、Telegram 或 24 小时观察证据。
- 后续已于 2026-12-29 用临时容器和现有 active provider 运行 100 条（另 3 条 pilot）；完整结果、失败样本和费用限制见 `2026-12-29-group-eval-real.md` 与 `2026-12-29-group-eval-real.json`。该实际运行使用新默认 prompt，而生产仍有旧 v6 prompt，需要发布前迁移。