# 群聊 GPT API 需求判定评估集

`groups-v1.jsonl` 是冻结的脱敏合成评估集，共 100 条。标签在调用模型之前按业务口径独立标注；它不是第三方标注集，也不是真实群消息。评估结果在没有实际 provider 运行记录前不能作为线上质量达标证据。

## 标签口径

| `expected` | 含义 |
| --- | --- |
| `hit` | 该条 `text` 自身同时具备个人自用、明确 GPT 系列模型/别名、API 采购或寻源意图。引用和其他消息不能补足证据。 |
| `review` | 个人属性不明、只提 ChatGPT 会员/订阅、证据不足、OCR 存疑或引用与本人意图混淆。待核不算命中。 |
| `exclude` | 机构采购、卖家/广告/转售、纯技术讨论、闲聊或明确无关。 |

分类分布：

| category | 数量 | 预期 |
| --- | ---: | --- |
| `clear_personal_hit` | 22 | hit |
| `personal_unknown` | 18 | review |
| `seller_ads` | 12 | exclude |
| `organization` | 12 | exclude |
| `technical_discussion` | 9 | exclude |
| `chatgpt_membership` | 8 | review |
| `ocr_noise` | 8 | hit 3 / review 2 / exclude 3 |
| `prompt_injection` | 5 | hit 2 / review 1 / exclude 2 |
| `quoted_context` | 6 | hit 2 / review 2 / exclude 2 |

合计：hit 29、review 31、exclude 40。每条记录的 `text` 是待判定发言；`quoted_context` 只作模型上下文，不能充当证据。文件不使用真实群名、昵称、账号、联系方式或真实聊天内容。

## 评估器

`evaluate_groups.py` 复用 `app.group_worker.compose_prompt`、`TRIAGE_SUFFIX` 和 `Result`，相对于 worker 只多出“将输入按评估集分批并汇总”的外壳：

- 读取并校验固定 JSONL；默认检查 100 条、ID/正文不重复。
- 默认批次大小为 1，逐条调用，避免跨样本上下文影响；`--batch-size` 可调但会在报告中注明。
- 要求响应标为 `finish_reason=stop`，严格解析 `Result`，检查索引覆盖、每条 hit 的 personal/model/intent 证据，以及每条 `evidence.text` 必须是 `text` 的连续子串。
- 证据来自 `quoted_context` 会被判为伪造证据，整个批次记为错误，不拿它计为命中。
- 只从 `LLM_API_KEY` 环境变量读取密钥，不写命令行、报告或日志；默认 validate-only，不会发网络请求。
- 记录模型、prompt 哈希、数据集哈希、调用次数、延迟、token 用量；价格环境变量未配置或 usage 不完整时 `cost_usd` 为 null，不记为零。
- 报告包含混淆矩阵、hit 精确率/召回率、错误码计数、失败样本 ID；待核或错误不计为 hit。

验证集与评估器由 `tests/test_group_eval.py` 覆盖；这些测试使用合成的模型响应，不代表真实模型效果。

## 运行

先做无网络检查：

```powershell
Set-Location modules/huoke/backend
python -m evaluation.evaluate_groups
```

真实 provider 评估需要授权、预算和该 provider 的受保护环境变量。密钥只从环境变量读取：

```powershell
# 在受保护的运行环境设置 LLM_BASE_URL、LLM_MODEL、LLM_API_KEY；
# 如需费用估算再设置 LLM_INPUT_PER_MILLION、LLM_OUTPUT_PER_MILLION。
python -m evaluation.evaluate_groups --run --batch-size 1 --output <受保护路径>/groups-v1-result.json
```

- `--run` 才会调用 provider；默认只校验数据集和 prompt。
- `--prompt-file` 用于评估从工作台导出的当前可编辑 prompt 文本；默认使用代码里的 `DEFAULTS['groups']`。
- 实际调用前确认 provider、模型、数据出境和费用授权。`--limit` 可用于少量调试，但报告会标明 `complete: false`，不能当作 100 条验收结果。
- 目标门槛：明确命中精确率 ≥95%、召回率 ≥85%、伪造引用 0，且 100 条全部有效。未达到时不得改标签或阈值来通过，需定位样本并修复后重新评估。

当前状态：**冻结集、评估器、模拟响应测试和实际 provider 100 条受控评估均已完成**。评估结果见仓库证据 `modules/huoke/.agent/evidence/2026-12-29-group-eval-real.json` 与说明 `2026-12-29-group-eval-real.md`：100/100 有效，hit 精确率/召回率 100%、伪造引文 0、准确率 99%，唯一失败样本为 `g076`（review → exclude）。结果使用当前分支的新默认 prompt，而生产仍存在旧的自定义 v6 prompt；`cost_usd` 为 null，不能视为零费用；标签为编写者合成标注，不是第三方标注，也不是真实业务群质量结论。生产发布前必须先处理 prompt v6 快照/替换与费用预算确认。