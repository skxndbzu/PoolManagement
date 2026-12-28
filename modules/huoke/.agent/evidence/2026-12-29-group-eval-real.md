# 2026-12-29 实际 provider 100 条受控评估

## 执行环境与边界

- 使用生产主机上的临时容器执行，镜像来自现有 `bluebird-huoke:retired-gateways`，容器内只挂载当前分支的 `backend/app`、`backend/evaluation`（只读）、输出目录和现有生产 provider secret volume（只读）；不连接生产业务数据库、不写入生产数据、不修改生产容器或配置。
- Provider：现有 active `New API` channel，base URL `https://bluebirdapi.com/v1`，模型 `deepseek-v4.1-flash`；该 provider 的 `analysis_verified=false`、价格字段为 0 且 `price_source` 为空。评估没有更换 provider 或模型。
- 输入：冻结的 100 条合成集 `groups-v1.jsonl`（SHA-256 `7f8f0591…`），全部为脱敏合成文本。
- Prompt：当前分支新的窄口径**默认**提示词及 worker 后缀（完整系统 prompt SHA-256 `0d9e72b5…`）。评估没有使用生产 `source_policies` 中现存的 v6 自定义宽口径提示词。
- API key 只在临时容器内从 secret volume 读取并通过环境变量传给子进程；未写入仓库、命令行参数、日志或报告。评估后临时容器和主机临时目录已清理。

## 结果

先执行 3 条 pilot（3/3 命中、无错误、0 fabricated），随后执行完整 100 条单条调用。完整报告见：

`modules/huoke/.agent/evidence/2026-12-29-group-eval-real.json`

| 指标 | 实际值 |
| --- | ---: |
| 样本数 / 完成 | 100 / 是 |
| 模型 | `deepseek-v4.1-flash` |
| 调用次数（完整评估） | 100 |
| 完成耗时 | 184,825 ms |
| 输入 token | 65,262 |
| 输出 token | 17,023 |
| 非法/错误输出 | 0 |
| 伪造引文 | 0 |
| 明确命中精确率 | 100% |
| 明确命中召回率 | 100% |
| 总体准确率 | 99% |
| 混淆矩阵 | 实际 hit 29 → 29 hit；实际 review 31 → 30 review + 1 exclude；实际 exclude 40 → 40 exclude |
| 失败样本 | `g076`（期望 review，预测 exclude；ChatGPT 会员/API 区别问题） |

pilot 额外用量：3 次调用、1,980 输入 token、765 输出 token。连同 pilot 共 103 次请求、67,242 输入 token、17,788 输出 token。

- `cost_usd` 为 null：provider 的 `input_price`/`output_price` 均为 0 且 `price_source` 为空，生产环境没有计价来源；生产容器中未设置 `AI_ROUND_BUDGET`/`AI_DAILY_BUDGET`/`AI_MONTHLY_BUDGET` 环境变量，使用代码默认上限的约束未被这次直接评估消耗/确认。因此不能把本次美元费用记为零。
- 阈值（建议 ≥95% 精确率、≥85% 召回率、0 伪造引文）在该合成集上达到；但标签为本任务编写者预先标注的合成标签，不是第三方独立标注，不能作为真实群流量或线上质量结论。
- 评估没有调用真实 QQ/微信账号、没写生产 DB、没改生产提示词/开关/镜像；生产 group worker 仍未启用。

## 关键发现：生产自定义 group prompt 与新默认不一致

生产只读查询显示 `source_policies.prompt:groups` 仍为：

- 版本 6，enabled=true，正文 333 字符，MD5 `33ba3de1cc403b5cc223212ab8a92500`。
- 内容仍是旧的宽口径（同时寻找 GPT 与 Claude、面向用户和团队、只输出 `matches`），不是当前任务要求的个人自用、GPT 系列 API 窄口径。
- 新分支默认 group prompt 为 539 字符、MD5 `9b4f4f904ec80373f13facc163e49893`。`current_prompt` 会优先使用数据库中的 v6；如果直接部署新代码而不迁移，worker 仍使用旧宽口径并再附加新的 decisions schema。因此这是启用生产 AI 前的阻塞项。

在生产发布获得授权后，必须在不丢失 v6 的前提下处理：先打开 prompt history（会保存当前 v6 快照）或执行等效备份，然后用工作台“载入默认提示词”并保存生成新版本（预计 v7），核对版本/哈希后再开启 AI 开关。本次实际评估使用的是新默认 prompt，不对应生产当前 v6。

## 清理与未完成

- 临时容器、临时目录和本地 staging 已清理；未修改生产数据库、配置、镜像和 secret volume。
- 实际美元费用/剩余 provider 预算未知；未做真实 Telegram 投递 E2E、真实账号/群读取、生产发布或 24 小时观察。
- 下次重跑评估必须使用新确认的 prompt 版本/哈希；不能把本次结果当作旧 v6 或未来修改提示词后的保证。