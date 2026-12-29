# 青鸟获客模块

> 当前验收状态和外部条件见 [验收状态与发布清单](huoke-acceptance-status.md)。截至 2026-12-30，P0 的真机读取、生产 SSO/发布、真实 Telegram 投递和 24 小时观察仍未验收。

青鸟塔台仓库是获客代码的维护入口。Java 塔台保留原有号池功能；获客源码和测试位于 `modules/huoke/`，运行在独立 Python 进程，不与塔台共用数据库。导入来源为 `skxndbzu/huoke` 的 `c9d16e445dc3a9117f5b64850ccee3528645496a`，导入前与旧 staging 的后端和前端及测试源码对照。

## 运营增长与群聊获客

Windows 单机安装、模拟联调和账号安全检查见[采集器说明](../integrations/windows-collector/README.md)。Windows 采集器提供显式安装、升级、配置、启停、状态、登录启动项和卸载脚本；必须在该用户交互桌面会话运行，token 使用当前用户 DPAPI，安装默认不会自动启动。Windows 本地待传消息、状态检查点、gap detail、窗口绑定文件也使用当前用户 DPAPI；spool 有默认 5000 条队列+缺口上限，达到后停止新增读取并报错。config、collector-settings 和 SQLite 房间/消息 ID 列仍未额外加密；安装/启动/配置脚本对 token/settings/config/manifest、相关日志及默认 spool/bindings 目录设置当前用户、SYSTEM、Administrators 的显式 ACL（禁用继承），但自定义绑定目录或非默认 BaseDir 下的实际数据路径需额外核查。默认不开任何真实读取。旧协议网关、二维码登录、接收线程、旧社交适配和选群权限已停用。不能将旧网关或旧 worker 作为回退方案。告警期间保持账号自动操作暂停。

设备通过 HTTPS POST `/huoke/api/groups/ingest` 上报，Bearer 设备令牌与工作台权限相互隔离。当前每个服务实例配置一个设备，每个平台一个活动账号。空消息批次更新状态与群目录，返回已选群及服务端游标。只有项目所有者能在工作台选群。非空批次按设备、平台和账号推进游标，平台、账号、群、消息 ID 生成幂等键。只有本机允许且工作台选中的群可以入库。设备更换、账号变化和群改名后需要重新核对。消息、回复关系与游标同事务写入，审计中记录数量，不包含消息正文。

心跳响应还会下发有限授权租约 `lease_seconds`（默认 3600 秒，环境变量 `COLLECTOR_AUTH_LEASE_SECONDS` 可设为 60–604800 秒）。采集器把到期点写入 DPAPI 保护的本地状态；每次成功心跳续期，网络中断超过租约后停止读屏和入队，直到再次收到有效心跳。缺失或非法租约按失败关闭处理，不读屏；因此新采集器需要配套新服务端，升级期间不能继续让旧采集器在长时间离线时无界读取。

新环境先用 `python -m app.db` 创建检查点表。生产环境须保留已有塔台 SSO，单独为 ingest 配置 HTTPS 入口，保留设备 Authorization，禁止信任客户端传入的塔台身份头。原始 Compose 仅提供本机 HTTP 隔离预览，真实采集不要发往该 HTTP 地址。不要用仓库的演示鉴权覆盖线上 SSO。未配置设备凭据时 API 拒绝上传。AI 与官方 Telegram Bot 在独立的 huoke-groups 进程中运行，未配置 TG_TOKEN 时不会发送通知。个人账号读取使用 telegram_reader，Bot 绑定使用 telegram。群聊只手动跟进。

2026-12-29 只读生产核对显示现有 retired-gateways 数据库存在旧 group_bridges/group_inbox/group_reply_links，但缺少 group_collector_checkpoints、group_gaps、group_notifications、group_switches、prompt_revisions 五张表；后来新增的 group_device_credentials 在生产再次只读核对时也仍不存在（public 表共 25 张）。增量迁移脚本 `deploy/huoke-group-schema-v1.sql` 现在创建这六张表；SQLite 连续执行/ORM 列索引核对、临时隔离 PostgreSQL 17 的两次迁移、空库 down、非空 guard 和两个并发测试已通过，提交 `aab6685` 快照的完整后端套件在隔离 PostgreSQL 17 上 254 passed/0 skipped（集成后仍需重跑）。合成库的 custom-format `pg_dump`/`pg_restore` 也验证了 schema、行哈希和序列一致；生产备份/还原仍未完成。受控发布/备份/暗部署/回滚顺序见 `deploy/huoke-production-upgrade.md`。旧 qq 遗留 selection 和旧 Inbox 不会被新 ingest/worker 重扫；生产发布授权和旧网关退役状态未改变。

生产塔台模式由 `TOWER_AUTH_MODE=true` 开启：`GET /api/auth/mode` 返回 `{"tower": true}`，其他 `/api/auth/*` 返回 404；人用 API 只接受网关注入的 `X-Tower-Identity` 与 `X-Huoke-Gateway`，拒绝携带 Bearer 的请求，本地token/密码会话在该模式下不使用。`TOWER_GATEWAY_SECRET` 至少 32 字符，`TOWER_REVIEWER_USERNAME` 对应 reviewer，其余塔台身份为 operator；`lifespan` 在启动时校验这些配置。非塔台模式保留本机预览的 token 与密码登录。

生产网关须按 `deploy/nginx-huoke-tower.conf.template` 为精确路径 `POST /huoke/api/groups/ingest` 提供不经 SSO 的独立设备入口，清除 Cookie、代理凭据和外来身份头，只保留设备 Bearer 与 Content-Type；该路径限 4 MiB、限速并有超时，其它 `/huoke/api/` 仍走 `auth_request` 和网关证明头。模板中的 `@HUOKE_GATEWAY_SECRET@` 必须在部署时从受保护配置渲染，不能提交实际值。该模板尚未应用到线上，须先备份、隔离验证并取得发布授权。

空消息心跳可附带有限的读取缺口（`gaps`）：设备、平台、账号、群和缺口 ID 构成幂等键，仅接受当前已选群，缺口元数据写入 `group_gaps`、不进入 Inbox 或模型输入；消息批次不得夹带缺口。缺口在本地生成时带上该房间当时的选择 epoch；上传时服务端校验当前 epoch，过期或缺失的缺口通过 `gaps_rejected` 返回并由采集器确认清理。状态、检查点和缺口 detail/epoch 使用当前用户 DPAPI 封装。工作台群聊响应返回每群累计缺口数与最近时间，供页面显示和后续告警阈值使用。

群分析 worker 对每条打包消息输出 `hit`、`review`、`exclude` 三态判定；命中必须带 personal、model、intent 三类原文证据，证据必须是该消息正文的连续子串，引用上下文不能充当本人证据。漏项、错位、伪造引文、截断或模型异常会把本批转待核并保留正文，不误标为忽略。合法待核保留原文，合法排除才进入忽略；群提示词默认采用个人自用 GPT API 的窄口径，worker 会附加固定输出约束。公开来源提示词、模型配置、人工审核和 SMTP 路径未改。AI 线程每 15 秒处理已到达 15 秒的待分析消息，不再等待 30 分钟；高置信线索和 30 分钟摘要进入 `group_notifications` outbox。通知只发给服务端验证过的本人 Telegram 私聊，文本只含平台/计数等脱敏摘要与工作台链接，不包含群名、昵称或原文。429 按 `retry_after` 重试，4xx 记平台拒绝，5xx、超时和不确定结果记 unknown 不重发；未绑定 owner 时通知记 blocked，后续不会自动补发。群分析和通知开关默认关闭，需所有者在工作台分别开启；关闭 AI 保留 pending 消息，关闭通知时新线索记 blocked，已入队项保留，重新开启后继续。另有采集读取开关（无记录时默认启用）：关闭后设备心跳仍保留绑定和健康，但服务端返回空选群并拒绝新消息/缺口批次；在线采集器在下一个心跳停止读取，owner 选群和 epoch 保留。离线或网络中断时，本机最多读到授权租约到期；本机可运行 `collector.ps1 stop` 立即停止。暂停不是撤销：恢复后仍可能上传已暂存且 epoch 有效的批次；要真正撤销需取消选群、重置设备或轮换凭据。工作台提供开关、通知队列计数、每条线索的平台接受/本人确认状态，并统计平台已接受但本人未确认的线索提醒（待本人确认）；它不是本人已读证明。P1 结论：未找到向个人 QQ「我的电脑」或微信「文件传输助手」发送的官方程序化接口，两者保持未启用；工作台已显示禁用说明，可选独立桌面提醒未启用。详见 [P1 通知通道评估](huoke-p1-notification-channels.md)。采集器心跳还会上报每个允许群的最近尝试、读取状态（ready/waiting/error/unknown）、故障码、最近成功读屏、最近新消息、基线、本机待传数和窗口绑定模式；服务端仅在设备和账号稳定、群目录未变时保存，工作台各群进度显示这些本机健康字段。绑定多窗口按房间隔离：单个窗口缺绑定、不可用或读取异常只影响该房间，其他健康窗口继续读取；整体 reader_status 在任一房间 error 时仍为 error，页面同时展示每群状态和故障。Telegram/Telethon reader 也已接入逐群健康上报与单群容错（合成测试），但因缺个人会话未真机验证并保持关闭。真实 provider 已对 100 条合成集做受控评估（见证据 `2026-12-29-group-eval-real.json`：hit 精确率/召回率 100%、伪造引文 0、准确率 99%，1 条 review 误判为 exclude）；该评估使用的是新默认 prompt，不是生产现存 v6 自定义 prompt。生产 prompt 迁移、真实 Telegram 投递、本人收件确认的端到端记录、真实账号读屏时间和真实窗口故障场景尚未验收。

QQ/微信的昵称与 OCR 文本不作为稳定身份。`/api/groups` 只把具有真实账号 ID 的来源计入稳定客户（当前仅 Telegram 群读），其他线索计入“身份未核实”；AI 打包时这些未核实发言按单条消息区分，不因同名昵称合并为一个发言者。WeChat 读取已增加基于可见气泡连通区域的合成测试分组、多行合并和气泡上方 OCR 昵称提取，浅色模式下可由气泡填色与页面背景差异识别；旧像素参数来自 4.2.1.57，4.2.2.14 真机复校、引用块分离和真实双窗口读取仍待完成。设备消息和读取缺口还使用服务端按房间签发的选择 epoch：心跳下发、消息/缺口在本地生成时写入、上传时校验；重新选群、来源/账号切换后旧或缺失 epoch 的消息被拒收并返回 `rejected`，旧或缺失 epoch 的缺口通过 `gaps_rejected` 返回，拒绝计数写入 `collector_gap` 审计事件；采集器确认后清理对应本地行，持续选中的房间保留 epoch。旧版采集器与旧选择代次不兼容该检查；旧版本本地缺口没有 epoch，会被拒绝并清理。单设备绑定按来源排他：已有绑定时其它设备或账号的请求一律 409；所有者可在工作台解除绑定（清空设备、账号、目录、选群与 epoch）。解除设备绑定时会在同一事务自动轮换全局采集设备令牌：初始环境令牌只在首次轮换前有效，新令牌只显示一次，服务端只存 SHA-256 摘要，旧令牌立即对所有来源失效；其他仍在运行的采集器必须更新令牌后重启。也可单独通过工作台按钮轮换令牌，只替换密钥、不清除绑定/选择；先手动轮换再解除会再次轮换，前一个新令牌随之失效。更换设备建议直接解除对应来源绑定并取得新令牌，再用新令牌配置新设备。设备 ID 与账号排他性不变；多设备独立凭据仍未实现。

提示词保存会追加版本快照；工作台可以查看历史并回滚，回滚会创建新版本而不是删除历史。首次读取历史时才会把当前版本存入历史表，因此部署前已有的更早版本没有历史文本，无法恢复。冻结的 100 条脱敏合成评估集与离线评估器位于 `modules/huoke/backend/evaluation/`：覆盖 22 条明确个人正例、18 条个人属性不明、卖家/机构/技术闲聊、ChatGPT 会员、OCR 错字、提示注入和引用上下文；评估器复用 worker 的 `compose_prompt`、严格 `decisions` schema 和原文子串校验，默认只做无网络校验，`--run` 才调用 provider，报告记录混淆矩阵、失败 ID、模型、提示词/数据集哈希、实际用量与未知费用。该评估集为本任务编写的合成标签；2026-12-29 已用生产当前 active provider（`deepseek-v4.1-flash`）完成 100 条真实调用：100/100 有效，hit 精确率 100%、召回率 100%、伪造引文 0、准确率 99%，唯一失败样本 `g076`（期望 review，预测 exclude）；pilot 3 条另计。token 用量为完整评估 65,262 输入 + 17,023 输出，另 pilot 1,980 输入 + 765 输出。结果使用新默认 prompt，不使用生产现存 v6 自定义 prompt；标签为编写者合成标注、不是第三方标注，美元费用/剩余预算未知（`cost_usd=null`）。详见 [实际评估证据](../modules/huoke/.agent/evidence/2026-12-29-group-eval-real.md)。

2026-12-29 生产只读核对还发现 `source_policies.prompt:groups` 为 v6、enabled=true、333 字符、MD5 `33ba3de1…`；它是旧的 GPT+Claude/团队宽口径、只输出 `matches` 的提示词。当前分支的新默认是 539 字符的个人自用 GPT API 窄口径（MD5 `9b4f4f90…`），而 `current_prompt` 会优先使用数据库中的 v6。生产发布前必须先保存 v6 历史快照，再用工作台载入/保存新默认（生成新版本），核对版本和哈希后才能开启 AI 开关；仅部署新代码不会自动替换 v6。已提供 `python -m app.prompt_migration`：默认只读检查；`--apply` 仅在数据库当前内容精确匹配已知 v6/MD5 时执行，先保存 v6 快照再写入窄口径新版本，拒绝覆盖未知自定义提示词；须先执行新增表迁移。

## 本地验收

此 Compose **仅用于隔离预览**。塔台用 demo 数据，获客用独立的新 PostgreSQL 和 Redis 卷，网关只绑定 `127.0.0.1`。需要 Docker Compose v2 和 OpenSSL。在仓库根目录执行：

```bash
export TOWER_DEMO_PASSWORD=$(openssl rand -hex 24)
export HUOKE_DB_PASSWORD=$(openssl rand -hex 24)
export HUOKE_OPERATOR_TOKEN=$(openssl rand -hex 24)
export HUOKE_REVIEWER_TOKEN=$(openssl rand -hex 24)
docker compose -f compose.huoke.yml up --build -d --wait
REVIEWER_TOKEN="$HUOKE_REVIEWER_TOKEN" bash tests/test-huoke-module.sh
```

访问 `http://127.0.0.1:19090/`，塔台账号 `admin`，密码是本次生成的 `TOWER_DEMO_PASSWORD`。从侧栏选择「获客工作台」可在塔台内容区打开，不离开塔台。仅 `/huoke/embed` 允许同源嵌入，独立入口 `/huoke/` 保持禁止嵌入。预览可以用对应的临时获客 token 登录；生产塔台模式由配置的所有者身份映射 reviewer，其余塔台身份只映射 operator，不把任意塔台管理员自动升级为审核员。登录 Cookie 限制在 `/huoke/` 路径。单独启动 Java 不包含获客代理，完整预览用上述 Compose。

## 工作台界面

获客工作台与「检测策略」「检测记录」同级，沿用塔台的浅灰底、白色卡片和紫色交互色，不在嵌入页重复绘制侧栏。页面重排不改变后端业务规则或权限。

- **今日待办**：四张可点击的统计卡片直达待核实、待联系、待回复和到期跟进队列；窄屏两列显示，其他队列和概况默认折叠。
- **线索库**：按需求、待办和来源查找，再打开档案；市场阈值和其他高级条件在「更多筛选」。
- **消息审核**：查看草稿、核对联系依据、逐条确认；全局发送队列控制只在本页显示。
- **采集渠道**：公开来源、社交与导入、运行记录、审计事件分别查看。渠道出现在这里，不代表采集已启用。
- **工作台设置**：账号与权限、分析模型、成本与限额、效果统计。首次使用审核令牌登录后，到「账号与权限」设置独立账号密码。

安装 Playwright 和 Chromium 后，可运行 `python tests/check-huoke-ui.py http://127.0.0.1:19090/huoke/embed` 验证桌面和窄屏的页面分区与交互。测试会拦截模块 API 并使用夹具，不登录或写入后端；Chromium 路径可通过 `CHROME` 指定。

默认不启动获客 worker 或 beat，并强制关闭真实发送及定时来源采集。只有在隔离试验中才选择 `--profile huoke-jobs` 验证后台。该项目内所有容器共享一个发布入口，但不共用业务表或会话。停止预览使用 `docker compose -f compose.huoke.yml down`，不带 `--volumes` 可保留预览数据。

## 上线前的检查

1. 以仓库中的塔台和获客源码构建测试包，检查现有塔台配置、数据库迁移和获客代理路由后再安排切换。
2. 独立备份并在隔离环境还原获客 PostgreSQL、私密配置和相关卷；核对线索、审核、队列、暂停状态及数据行数。不把生产资料复制到 GitHub。给获客子路径保留正确的公开 Host 和 HTTPS scheme；实测密码登录、Cookie、登出、越权和回滚；同域下两应用都属于可信前端。
3. 先用既有塔台功能和备份恢复数据进行演练，再单独切换入口。保留真实发送关闭，不同时运行两套 worker/beat；如仍需外部只读采集器，单独核对 `/huoke/api` 新入口和授权。旧 `huoke` 仓库、服务器和数据保留作回退，不因源码导入而删除或关闭。

`modules/huoke/docs/deployment.md` 记录的是旧独立部署，不是本集成的上线命令。

`deploy/render-live-huoke-navigation.py` 为旧 JAR 生成侧栏注入配置。部署包含获客导航的新版 JAR 时，应移除旧侧栏注入，保留并验证 `/huoke/embed` 代理和嵌入 CSP。
