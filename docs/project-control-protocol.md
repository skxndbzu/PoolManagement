# PoolGuard 第三方项目接入标准 v1

适用对象：希望把账号池或渠道池交由 PoolGuard 检测、禁用及恢复的项目。更新日期：2026-10-01。

本协议供受管项目及其 PoolGuard 适配器实现者使用。目标是指定受管对象答题、仅隔离答题未达标的对象、在隔离期间复检，并安全恢复同一次自动隔离。受管对象可以是 CPR 账号，也可以是 New API 渠道；下文沿用 v1 的账号字段名，渠道映射规则见“New API 渠道接入”

协议定义业务语义与 JSON 字段。项目可沿用原生目录和人工启停接口，通过 `ProjectAdapter` 映射；不要求复制 CPR 的 URL、数据库或内部实现。新项目仍需注册适配器，当前配置不会自动发现任意项目

## 接入范围与实施步骤

**当前需要双方适配，不能只在页面填写任意项目地址就完成接入。** PoolGuard 负责题库、模型清单、调度、判分与连续轮数；目标项目负责账号凭据、授权、原生分组／插件路由与实际启停。

1. 目标项目实现目录、定向答题、带回执的自动禁用／恢复、人工启停；按需实现模型目录。
2. 在 PoolGuard 实现并注册一个唯一项目代码的 Spring `ProjectAdapter`，生产实现使用 `@Profile("!demo")`，与模拟实现分开。
3. 在后端配置管理地址、管理凭据、默认模型及启用开关；通过 `GET /api/system` 核对注册与启用状态。凭据只在后端使用。
4. 页面按已注册适配器和受管对象动态生成项目筛选；新增项目同时添加数据库 projects 记录。
5. 同步账号，保存要检测的模型、启用题目和禁用／恢复阈值，完成本文验收清单后再交由自动管控。

**当前支持边界：** CPR 已实现带回执的自动管控；sub2api 当前适配器支持目录和人工启停，但未实现可靠的自定义定向答题。New API 已实现文字渠道适配器及专用 probe/control 扩展；必须运行包含扩展的 New API，并配置管理员个人访问令牌。图片、视频等非文字检测未实现。演示模式仅模拟。`ProjectAdapter` 的无回执默认启停方法是兼容入口，不代表满足生产接入标准，新适配器必须显式实现回执能力。

## 接口清单

| 必需能力 | CPR 路由 | PoolGuard 调用点 |
| --- | --- | --- |
| 完整分页账号目录 | `GET /api/admin/accounts?page=1&pageSize=200&provider=openai` | `listAccounts()` |
| 指定账号自定义答题 | `POST /api/admin/accounts/poolguard/probe` | `ask()` |
| 隔离、恢复及回执查询 | `POST /api/admin/accounts/poolguard/control` | `isolate()`、`restoreIsolation()`、`isolationState()` |
| 可选：指定账号模型目录 | `POST /api/admin/accounts/models/refresh` | `refreshModels()` |
| 人工启停并确认实际状态 | `POST /api/admin/accounts/batch-update`，随后 `GET /api/admin/accounts/detail?accountId=...` | `setSchedulable()` |

自动管控必须同时支持答题和隔离回执。只提供普通启停接口的项目不能宣称支持安全的自动隔离恢复

## 通用约定

- 所有接口只对管理员或专用服务身份开放；CPR 使用现有 `x-api-key` 管理员鉴权，也接受管理员会话
- 同服务器优先使用环回或容器私网地址，跨服务器使用 TLS；普通模型调用 Key 不得获得管理权限
- 本文路径是 CPR 已实现接口的参考，不是任意第三方项目实现后就能被自动发现的固定接入入口。示例中的 ID、模型和密钥均为占位值。
- 当前 `AbstractHttpProjectAdapter` 默认发送 `x-api-key`、成功业务码为 `0`；CPR 覆盖为 `200`。不同项目的鉴权、成功码与原生字段必须由其适配器映射。
- JSON 使用 UTF-8。CPR 成功响应为 HTTP 200、`{"code":200,"data":{...}}`，其他项目由适配器归一化
- `accountId` 是目标项目稳定、唯一的受管对象 ID，不是邮箱、模型名或可轮换的 Client Key；渠道项目映射为渠道 ID。PoolGuard 按 `projectCode + externalId` 区分对象，不同项目的相同数字 ID 不冲突
- 不把上游账号 Token、Cookie、代理密码返回 PoolGuard；模型请求继续由目标项目负责授权、刷新、代理和传输
- 非成功响应必须可区分输入错误、鉴权、控制冲突和上游异常；响应及日志不得回显凭据或任意上游原始正文

## 1. 账号目录

目录至少包含账号 ID、脱敏展示名、项目及当前 `enabled` 状态；须提供明确的分页结束依据

CPR 适配器读取 `data.items[].id/email/enabled` 和 `data.page.totalPages`，目标模型来自 PoolGuard 项目配置。目录返回所有受管账号，包括停用账号；不能只返回可调度账号

参考分页响应：

```json
{
  "code": 200,
  "data": {
    "items": [
      {"id": "acct_example", "email": "a***@example.test", "enabled": true},
      {"id": "acct_disabled", "email": "b***@example.test", "enabled": false}
    ],
    "page": {"totalPages": 1}
  }
}
```

`id` 为非空唯一字符串，`enabled` 为布尔值；邮箱仅用于展示，可映射其他展示字段。建议稳定排序或快照分页，避免目录变化时漏号。CPR 适配器每页 200 条，最多 10000 页，其他实现也应设置合理上限。

适配器必须完整读完目录后才能把缺失账号标记为已移除。分页失败、重复 ID、响应格式错误都应放弃本轮目录更新，不得把部分目录当作完整结果

## 2. 指定账号答题

```http
POST /api/admin/accounts/poolguard/probe
Content-Type: application/json
x-api-key: <管理员Key>
```

```json
{"accountId":"acct_example","model":"目标上游模型ID","prompt":"计算17乘24，只输出整数"}
```

成功返回：

```json
{"code":200,"data":{"accountId":"acct_example","model":"目标上游模型ID","text":"408","completed":true,"controlVersion":"12"}}
```

| 字段 | 方向／类型 | 校验要求 |
| --- | --- | --- |
| `accountId` | 请求和响应 / string | 回传值与请求一致，禁止换号 |
| `model` | 请求和响应 / string | 指定目标模型，回传值与请求一致 |
| `prompt` | 请求 / string | 原样传给上游，不能替换成固定连通题 |
| `text` | 响应 / string | 完整、有序、非空的最终回答 |
| `completed` | 响应 / boolean | 仅正常完整结束返回 true |
| `controlVersion` | 响应 / 十进制 string | 答题开始前读取的账号控制版本 |

- 必须使用指定账号，不得轮换或回退到其他账号
- `prompt` 必须真实传给上游，不得替换为固定连通题；请求不包含标准答案
- 停用账号仍可探测，探测不得将其启用或清除隔离归属，不得修改其分组、权重或授权归属；允许沿用目标项目正常的 Token 刷新机制
- 使用目标项目现有的账号授权、出站代理和上游协议实现；停用状态不等于 Token 被撤销，授权失效仍应返回错误
- `text` 为完整、按顺序拼接的最终文本回答；连接成功、响应头成功、半截流和推理过程不能替代最终答案
- `completed=true` 只在上游请求正常完成时返回。超时、上游错误、空回答、截断或超限均为异常，不是答错
- CPR 必须保留并检查 Provider 规范化结束原因：只有 `Stop` 接受为正常完成；长度截断、内容过滤、工具调用、其他或缺失结束原因返回 HTTP 502，不得仅凭获得非空文本设置 `completed=true`
- `model` 表示请求目标，不证明上游实际运行的模型身份
- `controlVersion` 为答题开始前读取的账号启停版本，按十进制字符串传递；人工启停必须使它失效
- CPR 限制：题目最多 16 KiB，回答最多 64 KiB，探测执行超时 180 秒。PoolGuard HTTP 读取超时为 200 秒，为目标项目返回结果留出余量；目标项目不得无限执行

PoolGuard 校验返回账号、模型、完整结束和控制版本，再由本地 `AnswerEvaluator` 判分。每道题通过 `matchMode` 选择 `FUZZY`（默认，包含标准答案）或 `EXACT`（整段一致），均先归一化全半角、大小写和空白。模糊匹配允许解释，纯数字答案要求匹配完整数值文本（`21` 不匹配 `121`、`21.5` 或 `-21`），不判断推理正确性或否定语义；兼容旧的 `keywords:` 多关键词规则。已有题目迁移为模糊匹配，改变匹配方式会重新累计连续检测次数；历史结果不重新判分。目标项目不参与判分

**分组／插件路由：** 探测应沿用指定账号在目标项目中的实际分组和插件规则。CPR + BPS 要同时命中账号真实所属组及插件模型列表才走 BPS，否则走原生链路。PoolGuard 无须传 BPS 私有字段，也不能根据客户端 Key 的允许组猜测账号归属；其他项目的插件由各自宿主管理。

## 3. 自动隔离、恢复和回执

以下三个动作都发送到 `POST /api/admin/accounts/poolguard/control`，使用相同的管理员鉴权。响应必须回传匹配的账号与操作 ID，并包含布尔 `enabled`、十进制字符串 `controlVersion` 和明确 `state`。

禁用请求：

```json
{"accountId":"acct_example","operationId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","action":"disable","expectedControlVersion":"12"}
```

回执查询／恢复请求：

```json
{"accountId":"acct_example","operationId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","action":"inspect"}
```

```json
{"accountId":"acct_example","operationId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","action":"restore"}
```

成功响应：

```json
{"code":200,"data":{"accountId":"acct_example","operationId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","enabled":false,"controlVersion":"13","state":"isolated"}}
```

| state | 含义 | PoolGuard 行为 |
| --- | --- | --- |
| `none` | 没有该操作回执，账号当前启用 | 不认定隔离成功；重新检测后才可发起隔离 |
| `isolated` | 当前停用仍归属于此 operationId | 保持复检，达标后可恢复 |
| `restored` | 此次隔离已经恢复，当前账号启用 | 确认完成，清除本地隔离标记 |
| `conflict` | 状态被其他操作覆盖、回执失效或归属不可确认 | 暂停自动管控，等待人工确认 |

必须满足以下语义：

1. PoolGuard 在发出禁用前持久化非零 UUID `operationId`；同一次隔离的重试、查询、恢复使用相同 ID，新一轮隔离使用新 ID
2. 禁用只在账号启用且 `expectedControlVersion` 仍有效时提交；版本检查和状态修改必须在同一事务或等价原子操作中执行
3. 禁用状态与归属回执必须原子保存；不能先禁用，再在另一个独立事务记录归属
4. 重复相同禁用或恢复不得重复产生副作用；同一个 ID 不能绑定另一个账号。相同已成功操作的重试应确认其已有回执，不能仅因自身操作推进了版本就当作新冲突。回执必须持久化，进程重启后仍可查询
5. 恢复只能解除该 ID 当前拥有的隔离。人工启停、其他控制器覆盖或回执不可确认时，不得强制启用
6. 提交后应同步目标项目运行时调度视图。超时或连接中断后允许用 `inspect` 对账，调用方不得把 HTTP 超时直接视为未执行
7. `inspect` 不改变启停状态；`restore` 与 `inspect` 不携带 `expectedControlVersion`

CPR 使用现有审计表保存回执，不新增 CPR 表。回执受审计保留期影响；记录过期时，停用账号保守地返回冲突。同 Provider 的原生批量启停审计粒度较粗，可能使其他账号的隔离回执失效。长期隔离应确保审计保留期覆盖复检周期，或接受人工确认后恢复

## 4. 人工启停

CPR 请求：

```json
{"accountIds":["acct_example"],"enabled":false}
```

启用将 `enabled` 改为 `true`。只提交需要修改的字段，不覆盖并发、分组、权重等其他配置；查询详情确认实际状态后才更新 PoolGuard 页面

人工操作具有优先权，必须推进控制版本并使旧自动隔离回执失效；即使最终启停布尔值未变，也不能让自动恢复覆盖人工意图。人工恢复后 PoolGuard 清除旧操作 ID 和连续计数；人工停用后不继续自动恢复

## 错误与判定

| 状况 | 推荐 HTTP | 自动启停行为 |
| --- | --- | --- |
| 字段不合法 | 400 | 不执行 |
| 管理凭据无效／权限不足 | 401 / 403 | 不执行，报配置异常 |
| 账号不存在／未部署接口 | 404 | 不执行，标记接口或目录异常 |
| 版本或归属冲突 | 409，或 inspect 返回 conflict | 暂停该账号自动管控 |
| 上游限流、超时、鉴权、空回答、截断 | 429 / 502 / 503 / 504 | 记录 ERROR，不按答错禁用，不按答对恢复 |
| 完整回答与标准答案不符 | probe 本身成功，PoolGuard 记录 FAIL | 达到失败阈值后隔离 |

定时／全量检测按账号的一整轮计数，模型数乘以启用题目数为一轮答题量，逐账号、逐模型、逐题串行；不是每错一道题累计一次失败。不同轮可以是不同模型答错。禁用与恢复轮数均可在系统设置调整（1–20）；禁用设为 1 时，一轮无异常且有答错就禁用。未保存禁用阈值时使用服务端配置，正式模式默认 2、演示模式默认 1；恢复默认 1 轮。保存新阈值后从下一轮生效，已有连续失败次数保留。一轮包含接口异常时不执行启停，即使其他题答错也不自动隔离；人工停用账号不会自动恢复。题目、答案或目标模型改变后重新累计；接口异常清零连续计数。支持协议不等于保证题库能够判断真实模型或所谓“智商”

HTTP 409 在当前 HTTP 基类中会映射成控制冲突，不应拿它表示普通上游限流或繁忙。需要细分错误码的项目应明确映射为 `AdapterException` 或 `ControlConflictException`，不得将上游错误正文当作模型回答。

## PoolGuard 适配器实现清单

| 方法 | 实现要求 |
| --- | --- |
| `projectCode()` | 唯一稳定的项目标识，不与已有适配器重复 |
| `enabled()` | 地址与凭据已配置且启用开关允许时才启用 |
| `capability()` | 如实描述已实现能力与缺口 |
| `listAccounts()` | 完整映射为 `ExternalAccount(id, email, model, schedulable)`；默认模型仅作未配置检测清单时的回退 |
| `ask(id, model, question)` | 校验完整结束及返回归属，构造 `Answer(text, latencyMs, controlVersion)` |
| `supportsIsolationReceipts()` | 生产接入返回 true，并实现以下回执方法 |
| `isolate(id, operationId, controlVersion)` | 原子比较版本禁用，确认本操作 ISOLATED 回执 |
| `isolationState(id, operationId)` | 查询并校验回执，映射 NONE / ISOLATED / RESTORED / CONFLICT |
| `restoreIsolation(id, operationId)` | 只恢复本操作拥有的隔离，确认 RESTORED |
| `setSchedulable(id, enabled)` | 人工启停，确认实际状态 |
| `refreshModels(id)` | 可选：查询真实模型目录；不支持时明确报错 |

参考源文件：`backend/src/main/java/com/poolguard/adapter/ProjectAdapter.java`、`CodexProxyAdapter.java`、`ProjectAdapterRegistry.java`。现有 HTTP 基类是包内类，复用时放在同一包，也可自行实现客户端。

`GET/PATCH /api/settings`、`POST /api/accounts/{id}/actions`、`POST /api/accounts/{id}/models/sync` 是 PoolGuard 提供给前端的接口，第三方项目不需要实现它们。

## 接入验收

- 鉴权：无凭据、错误凭据及普通模型 Key 不可调用管理接口；响应及日志无凭据泄露
- 目录：验证多页、空目录和停用账号，分页失败与重复 ID 不会误判目录移除
- 指定两个不同账号、两个不同模型分别答题，确认没有发生跨账号回退
- 路由：分组／插件匹配与不匹配请求走预期链路，隔离期间复检保持路由规则
- 自定义算术题与标准答案获得 PASS，故意设置不匹配答案获得 FAIL
- 禁用阈值设为 1 时一轮失败禁用，设为 2 时第二轮才禁用；一轮多模型答错只计一轮
- 禁用后继续探测且保持停用；满足恢复次数后自动启用，部分模型通过不能恢复
- 一轮中同时有答错和接口异常不自动禁用；隔离中遇到异常不自动恢复
- 人工停用与并发人工启停不能被自动恢复覆盖
- 模拟上游异常、流截断、禁用／恢复响应丢失、进程重启，确认不误判且能够对账
- 重复 operationId、跨账号复用 ID、过期 controlVersion 和回执过期均按合同处理
- 文档注明实际测试版本和缺口，模拟测试不能替代目标服务真实答题验收

账号池的“复检”通过 `POST /api/accounts/{id}/actions`、`action=retest` 执行：本轮有答错且无异常时立即自动禁用，不受批量检测的连续失败阈值限制；已自动禁用的账号保持隔离并继续监测。接口异常不执行启停，通过后按系统设置的恢复次数恢复。

同一账号可配置多个检测模型。PoolGuard 对每个模型单独调用 probe，以 `accountId + model` 定向检测，并保存实际模型到逐题记录。账号控制接口仍作用于整个账号：只有全部配置模型完成全部启用题目且通过，才可累计恢复轮次；手动指定某一个模型通过不能提前恢复多模型账号。任一模型答错且本轮无接口异常时，按现有规则隔离整个账号。无需目标项目新增模型级启停接口。

## 可选：账号模型目录

适配器可实现 `ProjectAdapter.refreshModels(externalId)`，返回该账号上游公布的模型 ID 清单。没有此能力的项目应明确报错，不把默认模型伪装成已同步目录。CPR 已有 `POST /api/admin/accounts/models/refresh`，管理员认证，请求 `{"accountId":"acct_xxx"}`，成功响应为 `{"code":200,"data":{"models":[{"id":"模型ID","label":"显示名"}]}}`。

PoolGuard 通过 `POST /api/accounts/{id}/models/sync` 保存候选清单及拉取时间，模型按 ID 去重，失败保留上次目录；成功的空清单清除候选。候选模型可直接用于单模型复检，选中并保存到检测配置后才参与定时检测。目录只表明上游公布该模型，不构成成功答题或可自动恢复的证据。

模型目录约束：当前 PoolGuard 最多接受 500 个候选模型，ID 非空、至多 200 字符且无空白／控制字符；插件可能有更小的模型名长度上限，需分别满足。

## New API 渠道接入

**已实现文字 API 渠道的定向答题、自动隔离、停用复检及回执恢复。** 禁用与恢复沿用 PoolGuard 当前规则；每个渠道作为一个独立受管对象。图片、视频、Embedding、Rerank 等非文字检测不在此次实现范围内。

实现基于本地 New API 提交 bfa60933c，新增后端扩展；PoolGuard 的 NewApiAdapter 将渠道原生字段映射到 v1，无需改动 CPR 接口。真实部署需要重新编译并重启 New API 与 PoolGuard，仅配置未扩展的原版 New API 不会获得这些能力。

### 配置与使用

编辑 PoolGuard 的 backend/src/main/resources/application.yml 即可；也可以使用已有占位符对应的环境变量。

```yaml
poolguard:
  adapters:
    new-api:
      base-url: http://127.0.0.1:3000
      internal-token: "<New API 管理员个人访问令牌>"
      enabled: true
      model: gpt-4o-mini
      endpoint-type: auto
```

base-url 指向 New API 根地址，不附加 /api 或 /v1；环境变量为 NEW_API_BASE_URL 和 NEW_API_ADMIN_TOKEN。空令牌时适配器不启用。鉴权使用 Authorization: Bearer，令牌必须属于有渠道读取与操作权限的管理员，普通模型调用 Key 不适用；凭据仅保存在后端。跨服务器连接使用 HTTPS。

model 是回退值：目录优先使用该默认模型（若渠道已配置），否则采用渠道配置的第一个模型。同步后，在“账号与渠道”中筛选 new-api，拉取该渠道的配置模型并保存实际要检测的文字模型；保存的检测清单优先于回退值。

endpoint-type 支持 auto、openai、openai-response、anthropic、gemini。auto 对 Codex 渠道及名称包含 codex 的模型使用 Responses，其余使用 Chat Completions，再交给 New API 原有适配器转换为上游协议；并不是按上游错误自动尝试其他渠道。只有 Responses 的文字模型若无法按名称识别，可将此配置设为 openai-response。当前此配置作用于该 New API 实例的所有探测，不提供逐渠道端点选择。

### 对象与接口映射

| PoolGuard 概念 | New API 实现 | 说明 |
| --- | --- | --- |
| 项目代码 | new-api | 一个项目代码对应一个部署实例 |
| externalId / v1 accountId | 渠道数字 id 转为字符串 | 渠道名称只用于展示；重复名称不合并 |
| listAccounts | GET /api/channel/ | p、page_size 分页，不过滤停用渠道，不按标签聚合；总数变化、重复 ID、缺页均中止同步 |
| refreshModels | GET /api/channel/:id 的 models | 返回渠道对外配置模型，不调用全局模型目录，也不读取渠道 Key |
| ask | POST /api/channel/poolguard/probe | 管理员认证 + channel operate 权限，限文字端点 |
| isolate / inspect / restore | POST /api/channel/poolguard/control | 管理员认证 + channel operate 权限 |
| setSchedulable | POST /api/channel/:id/status | 1 为启用、2 为人工禁用；操作后读取详情确认 |

状态 1 映射为可调度；状态 2、3 都映射为停用。仅有状态 3 不足以证明渠道由 PoolGuard 禁用，自动恢复必须验证 operationId 对应的持久化回执。初次同步时已停用的渠道会展示，但不会取得自动恢复归属。

探测请求与响应：

```json
{"channelId":123,"model":"渠道对外模型ID","prompt":"计算17乘24，只输出整数","endpointType":"auto"}
```

```json
{"success":true,"data":{"channelId":123,"model":"渠道对外模型ID","text":"408","completed":true,"controlVersion":"12"}}
```

endpointType 可以省略。渠道 ID 与模型必须匹配当前渠道配置；题目最多 16 KiB，执行限时 180 秒，协议响应累计上限 4 MiB，最终答案最多 64 KiB。探测使用 4096 输出 token 的请求上限，并沿用渠道的参数覆盖、模型映射、凭据、代理与测试用量记录。渠道自身规则仍可能调整请求，因此必须以最终完整结束标志为准，不能把截断答案用于判分。

Chat Completions 只接受单个 stop 结束的文字答案；Responses 要求 completed；Anthropic 要求 end_turn；Gemini 要求 STOP。工具调用、拒绝、空回答、截断、异常及不支持的协议均不会得到 completed=true。Codex 渠道沿用流式 Responses，读取最终完成事件中的文字，忽略推理文本；其他当前文字探测采用非流式响应。

禁用、回执查询、恢复：

```json
{"channelId":123,"operationId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","action":"disable","expectedControlVersion":"12"}
```

```json
{"channelId":123,"operationId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","action":"inspect"}
```

```json
{"channelId":123,"operationId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","action":"restore"}
```

```json
{"success":true,"data":{"channelId":123,"operationId":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","enabled":false,"controlVersion":"13","state":"isolated"}}
```

operationId 必须为规范小写、非零 UUID；控制版本使用非负十进制字符串。inspect、restore 不携带 expectedControlVersion。回执语义沿用通用 v1 的 none / isolated / restored / conflict。版本或归属冲突返回 409，目标不存在返回 404，参数无效返回 400，探测异常返回 502；管理接口业务 success=false 也视为失败，不能仅检查 HTTP 200。

### 隔离归属与人工优先

New API 主数据库新增 channels.control_version、channels.guard_operation 及 channel_guard_receipts 表，由启动时 AutoMigrate 创建／升级。隔离、版本递增、回执及能力表状态在同一事务中提交，并刷新当前进程的渠道缓存；回执不依赖审计日志保留期。

PoolGuard 隔离将渠道标记为自动停用并记录拥有者。原生自动检测跳过这类渠道；原生启停写入也检查拥有者，不能提前解除隔离。专用管理员 probe 可以在不启用渠道的情况下测试，普通模型请求仍受停用限制。禁用接口同时沿用关闭当前进程渠道 WebSocket 的行为；多实例部署仍需遵循 New API 原有的缓存同步机制。

人工单渠道、批量及按标签启停均推进版本并清除旧隔离归属，即使启停值未改变也生效。普通渠道配置或 Key 编辑会使旧回执失效；编辑仍处于 PoolGuard 隔离的渠道时，将其保留为人工停用，等待人工确认开启。发生并发版本变化时拒绝旧写入，不能拿旧快照覆盖新状态。

同一操作重复禁用、重复恢复可以确认已有状态；跨渠道复用操作 ID 被拒绝。禁用／恢复请求超时后使用 inspect 对账，不能把超时视为操作未发生。回执冲突时 PoolGuard 暂停该对象的自动管控。

### 检测规则与范围

禁用阈值为 1 时，一整轮无接口异常且至少一题答错，禁用整个渠道。隔离期间继续逐模型、逐题检测；全部配置模型和题目通过后累计恢复次数，达到恢复阈值才启用。单独复检一个模型通过不能提前恢复多模型渠道。超时、限流、权限不足、模型配置错误、截断等仍记为 ERROR，不计为答错，也不作为恢复依据。

多 Key 渠道每次仍由 New API 选择一个可用 Key，可能轮询或随机；此次实现管控整个渠道，不保证每一个 Key 均被测试，也不把 Key 交给 PoolGuard。若所有 Key 已被禁用，探测会报错，不自动清除 Key 禁用状态。

非文字渠道可以出现在目录里，但只应把文字模型加入检测清单；不支持的探测记为异常。若 New API 渠道上游是 CPR，固定 New API 渠道不等于固定 CPR 内部账号，需要指定 CPR 账号时仍使用 CPR 的账号适配器。

### 验证与维护

验证包括渠道固定路由与模型映射、禁用后答题、失败隔离、多模型全部通过恢复、异常不启停、人工／标签操作优先、旧版本与跨渠道操作 ID 拒绝、回执持久化、事务回滚，以及管理接口的未认证／普通用户拒绝。验证使用可控上游响应；不等同于已经对真实供应商完成降智评估。

数据库兼容验证使用真实 SQLite、MySQL、PostgreSQL，并用上游发布版 v1.0.0-rc.41 的渠道模式验证升级和重复迁移。具体版本、命令与结果见同仓库 integrations/new-api/verification.md。

源码入口：New API 的 controller/channel_poolguard.go、model/channel_poolguard.go、router/channel-router.go；PoolGuard 的 backend/src/main/java/com/poolguard/adapter/NewApiAdapter.java。

本文随 PoolGuard 构建发布，维护源文件为 `docs/project-control-protocol.md`；侧栏页面与下载的 Markdown 使用同一份内容。
