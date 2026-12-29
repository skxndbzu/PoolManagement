# 2026-12-12 群聊获客

线上获客工作台已发布 group-inbox-v4，保留原有塔台网关认证。独立采集进程通过 PostgreSQL 单实例锁运行。已备份数据库，在隔离 PostgreSQL 实例恢复并重复演练建表。外联保持关闭。

QQ 使用固定摘要的 NapCat 社区归档和 qq-live-digest 文本处理逻辑。OneBot 不返回手机端未读计数，首轮读取最近 24 小时，实时上报与按群增量补采共用去重键。已从 NapCat 网络环境验证签名心跳返回 204、无签名返回 403，心跳没有写入群消息。微信使用 agent-wechat 4.6.2 的账号只读授权及未读计数。已核验两个二维码生成、机器人身份、四项服务心跳和匿名接口拒绝访问。

原有测试 189 通过、1 跳过。群聊专项 5 项通过，使用模拟模型和模拟发送。前端构建通过，1440 和 390 像素模拟选群保存成功。

12 月 13 日已上线 QQ 主动取码。线上复现二维码文件过期后接口返回空，验证所有者取码请求触发 NapCat 生成新的 PNG 并由工作台接口返回。扫码登录待本人确认。

New API 固定渠道选择已上线，实查 12 个已启用渠道、90 个渠道模型组合。配置与切换测试已通过，尚待所有者选定模型、配置推理令牌及预算单价后验证真实推理。

模型设置 v8 已允许在启用时从公开价目读取按 Token 计价模型的预算估价，管理员推理令牌仍需首次配置。已对线上固定 Token 单价条目验证读取成功。

v9 已部署到工作台与群聊分析进程。获客模型免填价格，停止预算预占、费用估算和费用统计。后端 194 项通过，1 项跳过。

v10 已上线所有者提示词编辑，群聊与公开来源分别版本化，修改后下次分析读取。17 项相关测试通过，两个线上服务均可用。

待所有者登录 QQ 和微信、选择群、配置模型、绑定 Telegram 私聊。尚无真实群消息、模型推理、费用或推送成功的验证记录。
2026-12-13 核对生产样本：12 个 QQ 群已选择，387 条入库。调整本地审核批次至最多 20 段不同正文，按字节分批，同批重复原文共享判断并保留逐条归属。7 项专项测试通过，尚未发布。
v11 已部署。群独立页长、轮转补采和审核、约 10 万输入 Token、截断缩批和群统计。9 项专项测试通过，工作台资源与 worker 心跳已验证。QQ 待连接、微信待扫码、Telegram 待绑定，真实流量识别率尚未验证。
v12 已上线。Telegram 私聊支持个人数字 ID 与一次性绑定码；有活动时按小时汇报。模拟绑定和汇报测试通过，真实收件待所有者绑定。
v13 已上线。群消息 AI 扫描和私聊汇总间隔均为 30 分钟；保留实时入库。网关验证塔台会话时碰到上游 502，页面只读请求现在退避重试，轮询恢复后清除错误。9 项群聊测试通过。
v14 前端已上线，塔台内嵌入口直接显示工作台导航与当前页面，后台随数据请求校验会话。
v15 已发布，全量待汇报线索合并一条 Telegram 消息或文本附件，群聊列表支持历史翻页。9 项群聊测试通过。

## 2026-12-27 本机只读采集器与旧链路退役

本轮状态取代上面的历史部署步骤。禁止重启旧网关。线上移除 QQ、微信、旧群 worker 容器及专用会话卷，清除旧网关凭据、禁用 QQ 刷码任务，工作台仅更新退役部分，保留原认证。工作台匿名请求拒绝访问，旧二维码入口移除，历史 Inbox 切换前后均为 5,370 条。Telegram 私聊绑定保留，未启动通知或 AI 群任务。线上 web 镜像摘要 607a9e9006a935534f342728caac2ae3589180eae5dbb06561037f74d68a8914。

Windows 本地部署 Java demo 与隔离 huoke，HTTPS 设备接收端仅监听回环地址。Java 演示包 SHA-256 为 882C336C2FDEDDCEBF630993282196A8D906E6BB11D3DC36F7F7A7CFFAB14475。模拟选群后 QQ、微信、Telegram 各入库一条，重复执行无新增。SQLite 后端 208 通过，跳过的行锁测试在隔离 PostgreSQL 17 连同群聊、设备接入共 20 项通过。采集器 10 项通过。Chromium 桌面、窄屏及登录选群通过。全程无真实聊天读取、推送或外联。未核验手机安全中心、真实群采集、真实模型、SMTP、收件箱或转化接口，实际费用未知。设备 API 仅在本机部署，真实读取默认关闭。

## 2026-12-27 真实单群只读验证

在所有者明确同意后，用官方客户端对两个指定群做了单群只读验证；只计数，未保存或上传消息正文，未发送消息。

- QQ 9.9.37-54395：通过 UIA 读取指定群，首次 9 条入站文本，间隔 8 秒再次读取 9 条，无新增、画面重叠成立。真实控件树需要 ControlView，且消息正文当前类名为 `msg-content-container`；已修复只读 reader 及对应回归测试。
- 微信 4.2.1.57：浅色模式读取指定带红色圆形标记的群，首次 3 行 OCR 候选入站文本，间隔 8 秒再次读取 3 行，无新增、画面重叠成立。已补红色标记像素校验、OCR 乘号归一化、DPI 感知，并将这些逻辑接入正式 reader。
- 采集器相关测试 18 项通过；没有启用真实入库、AI、Telegram 或旧网关。当前采集器仍只读取当前前台的单个群；真实入库还需要非预览环境与独立设备凭据，全部群自动覆盖也没有实现。
- 另起临时非预览本机实例（HTTPS ingest + SQLite）：设备发现、两目标群选群、双平台首轮前台只读基线均成功，状态为只读就绪；测试窗口内没有新增消息，因此尚无 Inbox 增量。该实例未接入 Java 塔台入口，也未启动 AI/Telegram。

## 2026-12-27 前台采集边界

- 用户反馈本机做其他工作时 QQ/微信被反复切到前台；已停止前台联调辅助操作和临时真实服务。生产 `collector.py`/`readers.py` 不包含窗口激活或置顶调用，只有目标群窗口已经在前台时才读取，否则等待。
- 工作台的方法标签和说明、采集器 README 已明确“需前台、不自动切换/置顶/抢焦点”；采集器回归测试新增禁止窗口激活 API 的断言（19 项通过），前端已重新构建。
- 实测最小化微信的 PrintWindow 和隐藏 QQ 的 UIA 均不可用：窗口最小化后当前 UI 只读方案无法后台采集。全群后台只读仍需另行评估独立 Windows 环境或本地数据读取方案；当前安全边界未变，未实施后台读取。
- 非预览真实本机实例的后台联调（未激活任何窗口）已补前端验证：临时 HTTPS 工作台用 headless Chromium 完成令牌登录，群聊获客页显示 2 个采集器在线、2 个目标群已选，前台限制提示可见，无页面错误。采集器仅发送心跳和等待状态，未读取新增消息；测试服务随后关闭。

## 2026-12-28 多群采集目标启动与基线核对

- 已读用户任务书和两份设计资料；本轮在独立工作树和分支 `feature/huoke-multiwindow-collector` 上开展，基线为 `af467b5`，持 iteration lock 修改。主工作树中未提交的财务、质量、渠道、前端重构未引用或打包。
- 环境核对：Windows 11 build 10.0.26300、1920×1080、DPI 120（125%）、console 交互会话；QQ 9.9.37.54395、微信 4.2.2.14，两者 Authenticode 有效。微信版本高于历史验证的 4.2.1.57，旧 OCR 校准必须重做。
- 当前每平台有 1 个可见大型窗口，没有可证明的多群并排窗口；没有获得非告警授权测试账号/测试群。按任务书未触碰告警主号，也未读取任何群正文。
- 独立工作树的基线测试：采集器 19 项通过；huoke 群聊定向后端测试 51 项通过。全量 pytest、PostgreSQL、前端构建和 UI/预览脚本尚未在干净工作树执行。
- 线上只读核对：镜像仍为 `retired-gateways`，Web 容器缺 `app.group_ingest`，没有采集设备凭据，群分析 worker 未运行；旧 QQ/微信网关未运行，约 5,370 条历史 Inbox 保留，Telegram Bot 绑定保留。模型 provider 之前核对为已启用，真实群分析未验证。
- 已确认 `proxy_reader.py` 只被自身测试引用，collector 主循环不加载，requirements 无旧协议依赖；本地存在 `Huoke Public Collector Recovery` 计划任务，属于公开来源采集恢复，不是群聊旧网关。
- 新增持续验收台账 `modules/huoke/.agent/acquisition-tasks.md` 和基线证据 `modules/huoke/.agent/evidence/2026-12-28-baseline.md`。真实多群、真机增量、AI 和 QQ/微信本人通知尚无新验收证据；多窗口真机验证等待非告警测试账号、授权测试群和独立窗口环境。下一步先做窗口发现/绑定、逐窗口采样与合成回放测试，不启用真实账号。

## 2026-12-28 多窗口元数据发现组件

- 新增只读组件 `integrations/windows-collector/window_targets.py`：按进程映像路径枚举顶层窗口，读取 HWND、类名、矩形、DPI、visible/minimized/DWM cloaked 元数据；提供 `process_windows` 与 `usable_windows` 和只输出元数据的诊断 CLI。
- 组件不读取窗口标题或消息正文，不激活/置顶/移动/点击/输入；采集器安全测试已扩展到该文件。新增离线测试覆盖路径匹配、消失窗口、可见/最小化/遮挡/尺寸过滤。
- 采集器离线测试更新为 23 项通过；本机元数据 smoke 在当前 QQ、微信客户端各发现 1 个可见大窗口，未读取内容。
- 证据 `modules/huoke/.agent/evidence/2026-12-28-window-targets.md`。这仅是窗口发现基础，不是群绑定或多窗口读取验证；真实双窗口仍缺非告警测试号、授权测试群和独立窗口环境。

## 2026-12-28 desktop_delta 对齐与本地 gap

- 重写 `desktop_delta` 的基线/重叠处理：首次只建基线，按位置保留重复发言，归一化 OCR 空白/全宽/大小写差异，长文本允许高相似度锚点；无可靠重叠时不再静默替换基线，而是写入本地 gap 并重置。
- `Spool` 新增本地 `gaps` 表、`Spool.gaps()`，消息、基线、时间和 gap 在同事务提交；旧签名基线可兼容一次。诊断 `CountOnly` 继续保持不保留正文，只保存哈希。
- 采集器测试 31 项通过；huoke 群聊定向测试 51 项通过。新增测试覆盖首次、同文重复、OCR 差异、裁剪、撤回/回滚、旧基线、单行短模糊拒绝。
- 证据 `modules/huoke/.agent/evidence/2026-12-28-delta-gap.md`。gap 尚未接入设备协议/服务端/工作台；基线新格式会在本地保留归一化后的上一屏文本，DPAPI/ACL/清理仍未实施。没有真实客户端的抖动或重绘验证。

## 2026-12-28 按窗口读取组件

- 新增 `read_qq_target`、`read_wechat_target`、`read_window_target`：按显式传入的窗口目标读取，不要求前台、不激活窗口；读取前后核对进程、类名、矩形、DPI、可见/最小化/遮挡状态。QQ 逐目标使用 UIA ControlView；微信逐目标只取可见窗口像素。
- 抽取共用的微信帧解析函数，前台旧路径语义保持不变。新增合成双 QQ 窗口/双微信窗口测试，验证内容分别路由到正确 room、未列群不读消息 pane、错标题不读正文、窗口变化时丢弃样本、新路径不调用 foreground。
- 采集器测试更新为 36 项通过。证据 `modules/huoke/.agent/evidence/2026-12-28-windowed-readers.md`。
- 这些按窗口函数尚未接入默认 `read()`；人工确认窗口绑定、多窗口编排、账号核验、窗口重建处理和真实客户端测试仍未完成。微信目前只支持可见且无遮挡的屏幕区域，尚未做 PrintWindow/Windows.Graphics.Capture、最小化、DPI 变化和 RDP 测试。

## 2026-12-28 gap 上传、服务端存储与工作台计数

- 采集器新增 `Spool.batch_gaps`/`ack_gaps` 和 `push_gaps`：在心跳确认选择后，用空消息心跳上传已选群 gap；只有回执确认的条数匹配后才删除本地记录，支持丢回执重试。
- 设备协议 `Batch` 新增可选 `gaps`，服务端要求只随空消息心跳提交、只在当前已选群内接收、当前设备/账号必须匹配；同缺口 ID 不同内容拒绝，幂等键按设备/平台/账号/群/ID 去重。
- 新增 `group_gaps` 表和 `collector_gap` 审计事件；`/api/groups` 返回每个已选群的缺口累计与最近时间；`GroupInbox.tsx` 显示读取缺口计数。
- 验证：采集器 38 项通过；后端定向 53 项通过；完整后端 210 项通过、1 项跳过（需 PostgreSQL 行锁）；`npm ci` 和 `HUOKE_UI_BASE=/huoke/ npm run build` 通过。证据 `modules/huoke/.agent/evidence/2026-12-28-gap-transport.md`。
- 尚未生产部署或在隔离 PostgreSQL 上验证新表/并发；没有真实 gap 端到端证据；没有阈值告警/推送；本地 gap 仍未做 DPAPI/ACL/授权代次隔离。

## 2026-12-28 群分析三态判定与严格证据校验

- 群分析结果从仅 `matches` 改为每条消息一条 `decisions`（hit/review/exclude）。hit 必须带 personal/model/intent 三类原文连续子串证据；evidence 与该 index 的正文核对，quoted_context 不能作为证据。
- 新增严格 schema：每条输入必须覆盖、index 不重复/不越界；漏项、错位、伪造引文、无效 JSON、截断、模型或网络异常会把本批转 review，并不清空待核正文。合法 review 保留正文；合法 exclude 记录原因/证据后才清空正文、标签和发送人。
- 群聊默认提示词改为“个人自用且明确寻求 GPT 系列 API 服务”的窄口径，包含任务书示例；运行时追加固定判定输出约束，旧自定义群提示词也不能改变输出契约。公开来源提示词未改。
- AnalysisCall.result 记录命中/待核/排除数量、prompt revision、schema 版本和耗时；模型/用量记录沿用。通知队列、短延迟扫描、开关和提示词历史版本未改。
- 验证：test_groups 15 项、定向群聊 58 项、完整后端 215 项通过（1 项 PostgreSQL 行锁跳过）。证据 `modules/huoke/.agent/evidence/2026-12-28-group-triage.md`。
- 尚未用真实 provider 或 100 条冻结标注集评估，不能声称线上精确率/召回率达标；旧保存的群提示词内容未检查，业务口径可能仍受其影响。

## 2026-12-28 生产塔台 SSO 兼容与设备入口模板

- 只读核对生产：线上 `/huoke/api/auth/mode` 已是 `tower=true`，生产 Web 镜像包含未进入本分支的 `TOWER_AUTH_MODE`/网关证明补丁；线上 Nginx 目前没有精确设备入口。生产未配置设备凭据，镜像仍为 `retired-gateways`。
- 分支补齐 `tower_auth_mode`、`tower_gateway_secret`、`tower_reviewer_username` 配置，以及网关身份/证明校验、reviewer/operator 映射、塔台模式禁用本地登录和 auth 端点。
- 新增 `deploy/nginx-huoke-tower.conf.template`：精确 `POST /huoke/api/groups/ingest` 设备入口不走 SSO，关闭原始请求头转发并清除用户身份头/Cookie/代理凭据，保留设备 Authorization，4 MiB、限流、超时；其它 `/huoke/api/` 保持 Tower SSO。模板使用 `@HUOKE_GATEWAY_SECRET@` 占位符，未包含生产密钥。
- 验证：`test_tower_auth.py` 4 项通过；完整后端 **219 项通过、1 项跳过**。证据 `modules/huoke/.agent/evidence/2026-12-28-tower-sso-ingress.md`。
- 尚未部署/应用模板，未用真实 Nginx 和真实 Tower 会话验证登录/退出/角色；采集器对网关 429 的 `Retry-After` 退避尚未实现，生产仍无设备凭据。

## 2026-12-28 采集器 429 退避与采样连续性

- 采集器新增 `RateLimited` 和 `retry_after_seconds`：HTTP 429 单独处理，解析 `Retry-After`（1–300 秒，缺失或非数字默认 30 秒），不再和 4xx/5xx 混为同步权限失败。
- 每个 spool 持久化 `retry_until`：初次心跳 429 时不清空已确认选择；退避期间跳过 HTTPS 请求但继续用已确认选择在本机只读采样和暂存；到期后重试；消息/gap 上传 429 时保留待传、不前进游标，退避后重发。
- 采集器测试更新为 **42 项通过**，其中新增 4 项覆盖 `Retry-After` 解析、HTTP 429 映射、心跳 429 时继续采样、消息上传 429 时保留待传。证据 `modules/huoke/.agent/evidence/2026-12-28-collector-rate-limit.md`。
- 仍未与真实 Nginx/网关做 429 联调；5xx 退避、坏批次隔离、完全采样/上传解耦、本地 DPAPI/ACL 和授权代次仍未完成。本轮未改后端/前端。

## 2026-12-29 人工窗口绑定与绑定窗口读取编排

- 新增本机人工绑定工具和绑定文件：只列出目标官方客户端可见窗口的标题/类名/尺寸/PID，操作者逐个选择允许群并确认当前账号；文件不保存窗口标题或正文，采用原子写入。
- `WindowTarget` 增加 PID；绑定器和读取路径校验可执行文件、PID、HWND、类名、位置/大小、DPI；绑定文件损坏、选中群缺少绑定或身份变化时失败关闭，不回退前台读取。
- `read()` 现在在对应平台/账号存在确认绑定时按群并行调用目标 reader；没有绑定文件时才回到原前台单窗口模式。该路径尚未用真实授权账号和两个真实窗口验证。
- 采集器测试 **52 项通过**（新增 10 项绑定/身份/编排测试），覆盖不保存标题正文、重复窗口/未知群/未确认拒绝、身份变化失效、损坏文件不回退、无文件回退前台。证据 `modules/huoke/.agent/evidence/2026-12-29-window-bindings.md`。
- 绑定工具仍为控制台交互，账号身份靠本人确认；群特征标题/人数只在读取时校验；绑定文件仍未加 DPAPI/ACL。多设备排他、授权代次、按群健康状态和真实双窗口/RDP/DPI 验证未完成。

## 2026-12-29 群线索通知队列与短间隔分析

- 新增 `group_notifications` outbox：高置信线索在 Lead 同事务入队，只投递到服务端验证过的 Telegram 本人私聊；未绑定 owner 时记 blocked，绑定后不补发。文本只有平台、线索编号和工作台链接，没有昵称、群名或原文。
- 30 分钟摘要通过同一队列冻结周期、计数和成员指纹；无变化不入队；首次绑定先建立时间边界，不补发历史摘要。摘要只发计数、渠道状态和工作台链接。
- 投递仅在事务间逐条领取；429 按 retry_after 记 pending/retry_at，超时和发送后结果不明记 unknown 且不自动重发，明确拒绝记 rejected；启动把遗留 sending 转为 unknown。平台接受时间与本人确认时间分别保存，但当前没有本人确认流程。
- AI 线程从 30 分钟冷却改为每 15 秒扫描，只处理到达满 15 秒的 pending 消息；高置信线索随后由通知线程每 10 秒投递。旧 UI 通过 Inbox.state 镜像显示单通道状态，`group_notifications` 才是通道级真值。
- 验证：`test_groups.py` 24 项通过；后端定向 **67 项通过**；完整后端 **228 项通过、1 项跳过**。新增 429/unknown/拒绝/blocked 不补发/摘要无变化/幂等/启动恢复/15 秒调度测试。证据 `modules/huoke/.agent/evidence/2026-12-29-notification-outbox.md`。
- 仍未改独立分析/通知开关、通知队列 UI、本人确认流程、真实模型与真实 Telegram E2E；没有生产部署。只改了后端与模块文档，未改前端。

## 2026-12-29 独立开关与通知确认 API/工作台

- 新增 `group_switches` 持久开关 `ai`、`notify`，默认关闭；`POST /api/groups/switches` 仅 reviewer 可设置，严格校验并写审计事件。AI 线程关闭时返回“分析已暂停”，通知线程关闭时不再生成摘要或投递，但可完成 Telegram 绑定设置。
- 通知关闭期间新线索写 blocked（`notify_paused`/`owner_unbound`），重新开启不补发；已入队的 pending 保留，重新开启后继续。该暂停/恢复语义已写进工作台说明。
- `/api/groups` 增加开关、通知按状态计数以及每条线索的通知队列状态、平台接受时间、本人确认时间。新增只有平台已接受（sent）通知才能确认的 reviewer 接口。
- `GroupInbox.tsx` 增加 AI/通知开关、通知队列计数、平台接受/本人确认状态、“确认本人已收到”按钮，并更新绑定窗口/前台限制和 Telegram 汇总说明。
- 验证：`test_groups.py` **27 项通过**；后端定向 **70 项通过**；后端全套 **231 项通过、1 项跳过**；`HUOKE_UI_BASE=/huoke/ npm run build` 通过。证据 `modules/huoke/.agent/evidence/2026-12-29-switches-notification-ui.md`。
- 未做真实 Telegram/provider 投递、浏览器级 1440/390 验收、真实双窗口/生产发布。按群绑定、心跳、上次成功读屏、最近新消息等更细健康 UI 仍未实现。

## 2026-12-29 未核实发言者与客户统计纠正

- `/api/groups` 只把具有稳定账号 ID 的 `telegram_reader` 计入稳定客户数；QQ/WeChat 的昵称和 OCR 文本改用 `unverified_leads` 计数，每条线索增加 `sender_verified`。
- AI 打包不再按未核实昵称合并 speaker：QQ/WeChat 消息按消息 key 隔离，Telegram 群读仍按真实 sender ID 分组，避免把同名昵称或统一未知标签当成同一客户。
- 工作台标题改为“全部候选发言”，显示稳定身份人数、身份未核实条数和“身份未核实”标记，并在页脚说明昵称/OCR 文本不作为唯一客户身份。
- 验证：`test_groups.py` **29 项通过**；后端定向 **72 项通过**；全套 **233 项通过、1 项跳过**；前端生产构建通过。证据 `modules/huoke/.agent/evidence/2026-12-29-identity-counting.md`。
- 仍未实现 WeChat 气泡/昵称解析和真实 QQ/微信身份识别；QQ/WeChat 的稳定客户数为 0 是当前预期。未做真实账号、浏览器或生产验收。

## 2026-12-29 提示词历史与回滚

- 新增 `prompt_revisions` 表，按 scope+version 保存提示词快照和动作（default/snapshot/save/rollback），不覆盖旧版本。
- 新增 reviewer 接口：`GET /api/lead-prompts/{scope}/history` 返回历史版本；`POST /api/lead-prompts/{scope}/rollback` 用当前 version 做乐观锁，回滚会创建新版本并记录 `lead_prompt_rolled_back` 事件；陈旧版本 409、目标不存在 404。
- 保存时先记录旧版本，再追加新版本；内容未变化不新增版本；首次读取历史时对当前版本和默认版本建立快照。部署前更早的版本因无历史文本而无法恢复。
- `PromptSettings.tsx` 新增历史版本列表、动作/时间显示和带确认的“回滚到此版本”按钮，切换分析场景重新读取对应历史。
- 验证：`test_lead_prompts.py` 2 项通过；后端全套 **234 项通过、1 项跳过**；前端生产构建通过。证据 `modules/huoke/.agent/evidence/2026-12-29-prompt-history.md`。
- 未做真实模型效果对比、100 条冻结样本、生产 PostgreSQL 并发/迁移演练和浏览器级 UI 验收。公开来源提示词内容未改。

## 2026-12-29 Windows 采集器安装与运维脚本

- 新增 `collector.ps1`：`install`、`upgrade`、`configure`、`start`、`stop`、`status`、`install-startup`、`remove-startup`、`uninstall`；拒绝 Session 0/非交互会话执行安装与启动操作。
- token 通过隐藏输入并用当前用户 DPAPI 保存；start 只通过子进程环境变量传递，命令行和日志不包含 token；status 不输出 token。
- install/upgrade 从显式运行时清单复制，不复制 `proxy_reader.py`、测试或旧网关；写入含文件 SHA-256、源码提交和 Python 路径的安装摘要。升级保留 config/凭据/绑定/暂存并在原先运行时重启；卸载默认保留数据，只有 `-PurgeData` 才删除。
- `install-startup` 只在显式调用时创建当前用户 Startup 快捷方式，固定文件名避免重复；`stop` 会提示启动项仍在，需用 `remove-startup` 关闭。
- 验证：`test_ops.ps1` 使用假源码/假凭据通过 install/configure/start/status/重复 start/upgrade/启动项/stop/从安装副本卸载；token 文件不含明文，子进程收到正确 device/endpoint 与 token 长度；真实源码临时安装创建 Python 3.12 venv 并成功 import Pillow/uiautomation/Telethon/winrt OCR。
- 未用真实测试账号或真实窗口启动真实采集器；Startup 快捷方式只验证创建和参数，未实际注销/登录；spool/绑定仍为本地明文文件，尚未做 DPAPI/配额/ACL 强化。
- 本轮未改后端/前端业务逻辑；上一轮后端 234 项通过、前端构建通过。

## 2026-12-29 采集器本地 DPAPI 与待传配额

- 新增 `local_protection.py`（Windows 当前用户 DPAPI + 应用 entropy），用于保护本地敏感数据。
- Spool 的 queue payload、state 检查点（含 `last:<room>` 原文）和 gap detail 写入前 DPAPI 封装；旧明文行首次打开时迁移加密并 VACUUM。已确认上传的数据继续删除，SQLite `secure_delete=ON`。
- 队列+缺口默认共同上限 5000（`COLLECTOR_MAX_PENDING` 1–100000）；达到配额时抛出的安全 `LocalError` 只含配额提示，GIL 采集器停止新增读取并上报错误，上传清空后恢复。
- 窗口绑定文件整文件 DPAPI 封装，旧纯文本绑定通过校验后自动改写加密；失败会返回 BindingError，不静默回退。
- `collector.ps1` 和 `test_ops.ps1` 运行时清单加入 `local_protection.py`。
- 验证：采集器 **58 项通过**（新增 DPAPI、篡改、旧 spool 迁移、配额和绑定加密测试）；`test_ops.ps1` 通过；真实源码临时安装确认新模块被复制且不复制 proxy_reader/测试。后端 234 项结果与前轮一致。
- 未解决：房间/消息 ID、config、collector-settings 仍明文；目录 ACL 依赖用户 profile；无按磁盘字节配额、真实账号 spool 迁移或生产联调。

## 2026-12-29 微信气泡分组与 OCR 昵称（合成）

- `readers.py` 新增基于页面背景与气泡填色差异的掩码、OCR 行左内边距种子和连通区域标记；同一气泡的多行 OCR 合并为一条正文，尝试从气泡上方左对齐 OCR 行提取昵称，否则保持未知发言人。
- 颜色掩码为近中性且与页面亮度有差异，支持白色气泡和较暗灰色气泡；通过 `incoming_x_max` 与绿色非中性排除本人右侧气泡；时间和系统行不在气泡中，不进入正文。
- 无可识别气泡时退回原有逐行白底模式（未知发言人）；没有静默丢弃。引用块尚未独立标注；昵称只作显示标签。
- 验证：采集器 **60 项通过**（新增浅灰页面/白气泡、白页面/灰气泡两组合成测试）；README/模块文档和任务表更新说明；后端与前端未改。
- 未解决：真实微信 4.2.2.14 未复校；系统提示/昵称边界仅靠几何；引用分离、真实多群、遮挡/滚动和性能均未验证。

## 2026-12-29 群级心跳健康与工作台进度

- 采集器成功读群后写 `last_read:<room>`，Spool 追加新事件时写 `last_new:<room>`；窗口绑定报告 `binding` 模式及房间列表。心跳（首次、状态变化、gap）附带每群最近读屏、最近新消息、基线、本机待传、绑定模式和绑定房间，不包含正文。
- 服务端新增严格可选 `health` 协议；只接受当前目录子集、同批不得带消息、不允许重复房间；仅在设备/账号和群目录稳定时保存，来源或用群目录变化会清除。`/api/groups` 返回 `health`、`binding_mode`、`bound_rooms`。
- 工作台来源卡显示绑定模式和已绑定数量；各群进度显示人工绑定/前台/异常、最近读屏、最近新消息、本机待传、基线，并保留今日采集、待审、线索、缺口、最久等待。
- 验证：采集器 **62 项通过**；后端全套 **235 passed, 1 skipped**；前端 `HUOKE_UI_BASE=/huoke/ npm run build` 通过。证据见 `2026-12-29-group-health.md`。
- 未解决：健康最多晚一个心跳，无每群故障/耗时/帧新鲜度；AI 状态、待核、暂停仍全局；真实窗口/账号、真实浏览器、PostgreSQL 与 60 分钟测试未完成。

## 2026-12-29 房间级选择代次与旧批次拒绝

- 服务端为每个选中群保存不透明 selection epoch：取消后重选生成新 epoch，持续选中保留；群目录变化只保留同名且仍选中房间的 epoch，来源设备/账号变化清空。心跳响应返回 epochs。
- 消息协议增加可选 `epoch`。服务端强制校验当前 token；旧/伪造/缺失 epoch 的消息记为 rejected，不入 Inbox/回复关联/线索。批次即使部分拒绝也推进游标和 fingerprint，响应 accepted/duplicates/rejected 之和覆盖整批。
- 采集器心跳保存 epochs，Spool 在事件入队时写入当前 token；旧队列保留旧 token。`push` 收到 rejected 后按整批回执确认并清除本地行，不反复重试。新增假服务端 token 重选测试。
- 验证：采集器 **63 项通过**；后端全套 **237 passed, 1 skipped**；新增旧/缺失 epoch、持续选中保留、取消重选等服务端测试。前端本轮未改，沿用上一轮 build 通过结果。
- 未解决：旧采集器与服务端需一起升级；设备/账号排他绑定、在途 409 清理、gap epoch、真实断网/生产/PostgreSQL 演练仍未实现。

## 2026-12-29 单设备排他绑定与所有者解除

- 服务端已有 `_device` 绑定时，设备 ID 或账号不一致的所有 ingest 请求返回 409，不再覆盖旧来源、选群、游标、epoch 或健康。
- 新增 reviewer-only `POST /api/groups/device/reset`：校验当前 version，清空该来源设备/账号/群目录/选群/epoch/健康，写审计事件；无绑定或版本过期返回 409。
- 工作台来源卡显示绑定账号，并提供二次确认的解除按钮；文案要求同时轮换采集令牌。
- 验证：后端全量 **238 passed, 1 skipped**；前端 `HUOKE_UI_BASE=/huoke/ npm run build` 通过；新增旧/新设备绑定、错版本、无绑定、改账号拒绝和重置后重新绑定测试。采集器本轮未改，仍 63 项通过。
- 未解决：解除后若旧设备和 token 未轮换可能先占用空位；没有多设备独立凭据；409 被拒未单独持久化告警，采集器 409 本地队列清理未实现。

## 2026-12-29 Telegram 5xx 与 Chromium UI fixture

- Telegram 返回 JSON `ok:false` 且错误码为 5xx 时，通知改记 `unknown`（`telegram_<code>`），不再当成明确拒绝；4xx 仍 rejected，429 仍按 retry_after 重试；新增假 5xx 测试，确认不自动重放。
- 扩展 `tests/check-huoke-ui.py`：加入 `/groups` fixture，在 1440/390 下检查设备/账号、绑定模式、解除按钮、选择群聊面板、最近读屏/最近新消息/本机积压/基线以及无横向溢出；原工作台导航/队列/审核/来源/设置检查保持通过。
- 运行 Vite dev server（base `/huoke/`）并以 Chrome 执行 fixture 检查，退出码 0，无页面错误/writes。全量后端 **239 passed, 1 skipped**；定向群/社交测试 77 passed。
- 本地预览检查尝试失败：`deploy/huoke-local.ps1 start` 成功（使用 JDK17 构建 jar），但 `check` 等待 `#login-user` 超时。干净工作树 Java 根页的 `app.js` 导入 `./workspace.js`、HTML 引用 `workspace.css`，两文件仅存在于主工作树未跟踪状态，jar/干净工作树缺失；并非本次 huoke 改动。未合并主工作树中无关的财务/渠道/巡检/前端重构。预览已停止。
- 未解决：`deploy/huoke-local.ps1 check` 与真实 Java iframe SSO 仍受阻；需先处理基线 workspace 资源和 demo iframe 最小差异。真实 Telegram 5xx/投递、PostgreSQL、真实双群与生产观察仍缺。

## 2026-12-29 生产只读 schema 核对与增量迁移准备

- 通过已授权 SSH 只读核对生产容器和 public schema：`tower-huoke-web-1` 仍为 `bluebird-huoke:retired-gateways`，DB 为 postgres:17，无 worker/旧网关容器；25 张 public 表，缺 `group_collector_checkpoints`、`group_gaps`、`group_notifications`、`group_switches`、`prompt_revisions`，其余表逐列与当前 ORM 一致。
- 生产聚合计数：`group_inbox` 5370 行（ignored 5022/review 296/sent 51/unknown 1）；`group_bridges` 四来源均无 `_device`，qq 保留 12 个旧网关 selected 条目，telegram Bot 私聊已绑定。未导出消息正文、账号、密钥或群名。
- 新增 `deploy/huoke-group-schema-v1.sql`（只创建五张新表与索引，事务/IF NOT EXISTS 幂等）、`deploy/huoke-group-schema-v1-down.sql`（仅空库清理，任一表非空即拒绝删除）和 `deploy/huoke-production-upgrade.md`（备份/还原、预检、迁移、暗部署、灰度、回滚）。
- 新增 `tests/test_group_schema_migration.py`：SQLite 上连续执行迁移两次并验证五张表及 ORM 列/索引；全量后端 **240 passed, 1 skipped**。这只是 SQLite smoke，尚未在隔离 PostgreSQL 17 执行，也未实际做 pg_dump/restore 演练或生产发布。
- 未解决：生产发布未授权；只读 qq 遗留 12 个选择需新设备绑定后重新选群；迁移前的备份与还原验证、Nginx secret 渲染、现有 SSO 验证、worker/通知灰度均待执行。

## 2026-12-29 隔离 PostgreSQL 17 迁移与并发验证

- 在生产主机启动临时独立 `postgres:17` 容器和两个测试库，仅绑定主机 loopback 端口并通过 SSH 转发；未连接生产 `tower-huoke-db-1` 数据库、卷或数据。测试结束后容器/转发/临时文件销毁。
- 在 `huoke_migration_test` 连续执行增量迁移两次成功，五张新表正确出现；空库执行 guarded down 成功；再应用迁移并插入一条 `group_switches` 后执行 down 被 `refusing to drop non-empty table group_switches` 拒绝，数据保留。
- PostgreSQL 并发：
  - `test_group_ingest.py::test_concurrent_retries_commit_once` 通过（63.97s）。
  - `test_safety.py::test_concurrent_dispatch_claims_only_once`（SQLite 下跳过的行锁测试）通过（79.60s）。
- 尝试更大范围 PostgreSQL 套件时，每测 `drop_all`/`create_all` 在远程库上极慢；运行超过 20 分钟仍无结果，已停止并记录。SQLite 全量仍为 240 passed/1 skipped；未声称完整 PostgreSQL 套件通过。
- 未做 pg_dump/restore、生产迁移/发布、真实账号/群、真实 SSO 或 24 小时观察。测试容器已销毁，生产数据库未变更。

## 2026-12-29 群聊 AI 冻结评估集与评估器

- 新增 100 条脱敏合成评估集 `backend/evaluation/groups-v1.jsonl`：hit 29、review 31、exclude 40；覆盖明确个人正例、个人属性不明、卖家/机构、技术闲聊、ChatGPT 会员、OCR 错字、提示注入和引用上下文。6 条引用上下文的证据不能从 `quoted_context` 取值。
- 新增默认无网络评估器 `evaluation.evaluate_groups`：复用 worker 的 `compose_prompt`/`Result`，校验索引覆盖、严格 schema、hit 三类证据和原文连续子串；默认 validate-only，`--run` 才调用 provider；记录混淆矩阵、准确率、hit 精确率/召回率、失败 ID、用量、耗时和费用未知标记。报告不保存消息正文和 API key。
- `group_worker.py` 抽出 `compose_prompt`，worker 与评估器使用同一提示词后缀，行为回归通过。
- 验证：`python -m evaluation.evaluate_groups` dry-run（100 条；数据集 SHA-256 `7f8f0591…`，prompt SHA-256 `0d9e72b5…`）；`pytest tests/test_group_eval.py tests/test_groups.py -q` 36 passed；全量后端 246 passed、1 skipped。
- 未运行实际 provider、未产生模型费用，也没有真实混淆矩阵/精确率/召回率/预算记录；标签为本任务编写者的合成标注，不能当作线上质量证据。无生产变更。

## 2026-12-29 读取缺口 epoch 校验

- 采集器 spool 的 `gaps` 表增加 sealed `epoch` 列，旧库打开时自动 `ALTER TABLE` 迁移；缺口在生成时写入当前房间 epoch，上传携带 epoch，旧本地无 epoch 缺口返回 None。
- 服务端 `Gap.epoch` 校验当前选择 epoch；未选房间仍 409，旧/缺失 epoch 缺口通过新响应字段 `gaps_rejected` 返回，客户端确认回执后删除对应本地缺口；未确认仍保留本地行。
- 新增/扩展测试：旧/无 epoch 缺口拒绝并本地清理、重选后旧缺口拒绝、旧 spool 缺 epoch 列的兼容迁移、后端缺口 epoch 测试；采集器 **66 passed**；`test_group_ingest.py` **16 passed**；SQLite 全量 **247 passed, 1 skipped**。
- 本轮未改消息 epoch 或 409 行为；旧版采集器必须和服务器一起升级，否则新增 `gaps_rejected` 会导致其缺口回执判断失败。无真实撤销/重选/生产验证，无生产变更。

## 2026-12-29 隔离 PostgreSQL 17 合成库备份/还原

- 在生产主机启动临时、独立 `postgres:17` 容器（`huoke-pgbackup-r25`，独立库 `huoke_backup_test`/`huoke_restore_test`），未连接生产数据库；用当前分支 `init_db` 建库并写入合成代表行。
- custom-format `pg_dump` 成功，dump SHA-256 `3df34db1…`；`pg_restore --exit-on-error --no-owner` 成功。
- 对比：30 张表、225 个列定义、51 个索引定义、15 个序列状态及每表行哈希全部一致（10 张非空表）。容器、SSH 转发和临时文件已清理。
- 仅为合成隔离库验证；生产真实备份/离线副本/还原、完整 PostgreSQL 套件、真实 SSO/群/AI/Telegram 仍未完成，无生产变更。

## 2026-12-29 采集器有限离线授权租约

- 服务端配置 `collector_auth_lease_seconds` 默认 3600、范围 60–604800（`COLLECTOR_AUTH_LEASE_SECONDS`）；`/api/groups/ingest` 成功响应新增 `lease_seconds`。
- 采集器把 `lease_until` 保存在 DPAPI 保护状态中：成功心跳续期；离线达到期限后不再读屏/入队，成功心跳恢复后继续；缺失或非法 lease 失败关闭。现有 epoch、缺口、409、绑定和窗口读取逻辑未改。
- 新增测试：离线租约内仍读、到期后停读、缺失租约失败关闭、服务端返回配置租约；采集器 **68 passed**；后端定向 `test_group_ingest.py` **17 passed**；SQLite 全量 **248 passed, 1 skipped**。
- 租约为客户端捕获限制，不替代服务端撤权/选群 epoch/409；新采集器依赖新服务端 `lease_seconds`，不支持旧服务端无字段运行；未做真实 10 分钟断网/跨租约/生产验证，无生产变更。

## 2026-12-29 逐房间读取健康与故障隔离

- 采集器为每群保存 DPAPI 封装的 `room_health:<room>`（status、受限 fault 码、last_attempt），心跳新增 `last_attempt/status/fault`；服务端模型校验状态枚举和故障码，UI 展示“读取状态/故障/最近尝试”。
- 绑定多窗口改为逐房间隔离：某群缺绑定、窗口不可用或 reader 异常不再阻止其他健康窗口读取；异常日志只写平台/房间 ID/类型，不写异常消息。前台单群模式也标记非前台房间等待状态。
- 验证：采集器 **71 passed**；后端 `test_group_ingest.py` **17 passed**；SQLite 全量 **248 passed, 1 skipped**；前端生产构建通过；Chromium fixture 在 Vite `/huoke/` + Chrome 的 1440/390 通过（fixture 含可读与窗口未绑定故障房间）。
- 未改 AI/通知、epoch 或 409 行为；无真实账号/窗口、耗时、帧新鲜度或 60 分钟多群观察，无生产变更。

## 2026-12-29 P1 本人通知通道评估与工作台待确认计数

- 核对官方文档：QQ 机器人单聊是独立 Bot 账号的官方能力，不等同个人 QQ「我的电脑」；微信服务号模板消息面向认证服务号粉丝的服务通知，企业微信应用消息面向企业成员；未找到个人账号向「我的电脑」/「文件传输助手」程序化发送的官方接口。两通道保持未启用，不用模拟/其他通道抵算；Telegram Bot 仍为独立 P0 本人通道，Telethon 仍关闭。
- 工作台新增 `待本人确认` 计数：后端统计 `kind=lead`、`status=sent`、有 `accepted_at` 且 `confirmed_at` 为空的通知；UI 显示该计数，并明确标注 QQ/微信自聊未启用、桌面提醒未启用。平台接受仍不等于本人已读/确认。
- 验证：`test_groups.py` 30 passed；后端全量 248 passed/1 skipped；前端生产构建通过；Chromium fixture 在 Vite `/huoke/` + Chrome 的 1440/390 通过，校验待本人确认计数与禁用说明；dev server 已停止。
- 无真实 Telegram E2E、真实 QQ/微信自聊通道、桌面提醒或生产变更。

## 2026-12-29 工作台采集读取暂停开关

- 新增 `read` 群开关（缺记录默认 true）：关闭后服务端心跳返回空 selected/epochs，保留 owner 选群和 epoch，消息/缺口批次返回 409；恢复后原选群/epoch 继续。在线采集器在下一个心跳停止读取，离线时受授权租约限制；本机仍可 `collector.ps1 stop` 立即停止。AI/通知开关仍独立且默认关闭。
- 工作台加“采集读取”按钮和说明；无新表/迁移。
- 验证：`test_group_ingest.py` 18 passed、`test_groups.py` 30 passed、后端全量 249 passed/1 skipped、采集器 71 passed（未改）、前端 build 和 Chromium fixture 1440/390 通过。
- 暂停不是撤销；恢复后已暂存且 epoch 有效的旧批次可入库。无真实停采时延/离线/生产验证，无生产变更。

## 2026-12-29 真实 provider 100 条评估与生产 prompt 差异

- 用临时容器（只读挂载当前分支代码、输出目录和生产 provider secret volume，不连接生产业务库/不改生产配置）调用现有 active provider `deepseek-v4.1-flash`，对新默认窄口径 prompt 做 3 条 pilot + 完整 100 条单条评估。
- 完整结果：100/100 有效、hit 精确率/召回率 100%、伪造引文 0、准确率 99%；唯一失败 `g076`（期望 review，预测 exclude）。用量 65,262 输入 + 17,023 输出 token，100 次调用，184.8 秒；pilot 另 1,980/765 tokens。`cost_usd=null`，美元费用/剩余预算未知；标签是编写者自标合成集。
- 生产只读发现 `source_policies.prompt:groups` 仍为 v6（enabled、333 字符、MD5 `33ba3de1…`），是旧的 GPT+Claude/团队宽口径、只输出 matches 的提示词；新默认为 539 字符、MD5 `9b4f4f90…`。当前代码会优先用 DB 的 v6，仅部署新代码不会切换；发布时必须先保存 v6 历史快照，再用工作台载入/保存新默认并核对版本/哈希，之后才能开启 AI。此次评估结果对应新默认 prompt，不对应生产当前 v6。
- 临时容器和临时目录已清理；没有修改生产 DB、配置、镜像或 secret volume。真实 Telegram 投递、真实账号/群读取、生产发布和 24 小时观察仍未完成。

## 2026-12-29 生产 prompt 受保护迁移工具

- 新增 `app.prompt_migration`：默认只读检查；`--apply` 仅在数据库当前 `prompt:groups` 精确匹配 v6/`33ba3de1…` 时执行，先用 `keep_revision` 保存 v6 快照，再写入默认窄口径 v7（`9b4f4f90…`），并写审计事件。未知/已修改提示词、旧快照冲突或目标 revision 已存在时拒绝覆盖。
- 运行方式写入生产发布清单：完成 `prompt_revisions` 表迁移和备份后，先检查，再 apply，核对 v7/哈希后才可开启生产 AI。未对生产执行 apply；本轮仅隔离 SQLite 测试。
- 验证：`pytest tests/test_prompt_migration.py -q` 3 passed；全量后端 **252 passed, 1 skipped**；采集器 71 项未改；前端本轮未改。
- 生产旧 v6 prompt 仍生效，生产 prompt 迁移/发布授权、真实 Telegram 和真实账号/群测试仍未完成。

## 2026-12-29 三 agent 审查、Nginx 隔离烟测与验收台账清理

- 按目标并行运行三个只读 agent：Java 本地预览阻塞调查、安全/正确性审查、P0/证据验收审计。三者均未修改文件、访问生产或调用模型。
- 安全审查未发现高危鉴权绕过，发现中等/低等问题：采集器授权租约只在周期入口检查、可能越过租约继续长读取；Telegram 缺少逐群健康/隔离；prompt 迁移缺 PostgreSQL 缺表路径；回执拒绝 ID 未校验唯一性。已在本轮修复前三项中的采集器租约、回执和迁移错误路径，Telegram 能力缺口在文档中明确标为未实现。
- 新证据：`evidence/2026-12-29-security-hardening.md`、`evidence/2026-12-29-java-preview-baseline.md`、`evidence/2026-12-29-nginx-route-smoke.md`。
- Java 预览：干净分支引用 workspace.js/css，但资源从未进入可达 git 历史；`D:/Project/poolManagement` 实际位于 feature/huoke-readonly-ingest 且带未跟踪前端重构。预览还需要 DEMO 下 huoke iframe 移除占位并加 `?auth=local`；本分支不能安全补齐，需基线负责人提交。
- Nginx：用与生产相同版本的 `nginx:1.22.1` + mock upstream 做隔离烟测，语法、匿名 401、身份注入、Cookie/伪造头清理、设备只接受 POST、4 MiB 接受/超出 413、内部 auth 路径 404 均通过；真实 Tower SSO 和生产 Nginx 未验证。
- 验收审计：当前没有 P0 达到真机通过/灰度中/生产已验收；任务清单和 state 中若干测试计数与状态互相矛盾，已清理本轮涉及的条目。

## 2026-12-29 租约、回执与迁移错误路径加固

- `cycle` 将本轮不可变租约截止点附着到 spool；`readers` 在读入口、每房间开始、每次检查点/队列写入前检查，`desktop_delta` 到期后不写基线/缺口/消息；绑定窗口循环在到期时停止。新增跨房间/跨租约测试。
- 消息和缺口回执要求 `rejected`/`gaps_rejected` ID 属于本批且唯一；重复 ID 不再确认、不再删除本地待传。新增两类重复拒绝测试。
- prompt 迁移 CLI 在任何模式检查 `prompt_revisions` 表，捕获 `OperationalError`/`ProgrammingError`；缺表返回 2。新增缺表测试。
- 文档、采集器 README 和工作台明确“暂停不是撤销”；主文档明确 Telegram/Telethon 尚未接入逐群健康/单机容错。生产未做变更。
- 验证：采集器 **76 passed**；后端 **253 passed, 1 skipped**；prompt 迁移 4 passed；前端 build 通过；Chromium fixture 1440/390 通过。Nginx 烟测见上节。
- 尚未解决：Telegram 逐群健康/隔离、409 在途清理、凭据轮换自动化、完整 PostgreSQL 套件、生产发布与观察。

## 2026-12-29 采集器敏感文件与 spool/bindings ACL 加固

- `collector.ps1` 新增显式 ACL 加固：install/start/configure 对 token、settings、config、manifest、相关日志和默认 BaseDir 下 spool/bindings 目录设置当前用户、SYSTEM、Administrators 的受保护 ACE（禁用继承、目录递归）；自定义路径/自定义绑定目录不自动覆盖并在 README 中标注。
- `test_ops.ps1` 增加 ACL 断言：在临时 BaseDir 创建 spool sentinel，install 后检查 config/manifest/spool 文件 ACL，configure 后检查 token/settings。测试输出 **COLLECTOR_OPS_TEST_OK**。
- 仍使用当前用户 DPAPI 封装；未改真实 spool/config，生产未变更；无多用户登录实测。证据：`evidence/2026-12-29-collector-acl-hardening.md`。

## 2026-12-29 隔离 PostgreSQL 17 全量后端套件

- 使用提交 `aab6685` 的干净快照（`git archive HEAD modules/huoke/backend deploy`），在生产主机临时 `postgres:17`（17.12）和 Python 3.12 容器内运行完整后端 pytest；PG 与测试容器只在 `--internal` 网络、无宿主 PG 端口、专用 `huoke_test` 数据库/trust auth，未触碰生产数据或容器。
- 结果：**254 passed, 0 failed, 0 skipped, 0 errors**；pytest 73.62s，JUnit `tests=254 failures=0 errors=0 skipped=0`。两个 PostgreSQL 锁并发测试均通过（0.268s/0.260s），此前因 SSH 隧道很慢的并发用例已解决。
- 临时容器、网络、数据目录和临时构建/拉取镜像已清理；无 `huoke-qa-*` 残留。快照不含并行 agent 的未提交改动，最终集成后需重跑。证据：`evidence/2026-12-29-full-postgres-suite.md`。
- 仍无生产迁移、生产备份/还原、真实 SSO、真实账号/群或 24 小时观察。

## 2026-12-29 六个并行子 agent 的交付与集成结果

- 六个并行只读/开发 agent 分别完成：Telegram 逐群健康与隔离、单设备凭据轮换、409 冲突处理、合成端到端测试、真实 Chrome `/huoke/embed` iframe 测试、隔离 PostgreSQL 全量基线；另保留前一轮三 agent 的预览基线调查和安全审计结果。
- 合并提交 `b66c283` 时：后端 **265 passed, 1 skipped**；采集器 **89 passed**；前端构建通过；Chromium fixture 1440/390 通过；真实 Chrome iframe 测试 **56 checks passed**；`test_ops.ps1` 含 ACL 断言通过。无真实 provider/Telegram/账号调用。
- 新增证据：`2026-12-29-telegram-health.md`、`2026-12-29-credential-rotation.md`、`2026-12-29-conflict-409.md`、`2026-12-29-synthetic-e2e.md`、`2026-12-29-iframe-browser.md`；全部见 `.agent/evidence/`。
- 仍需：当前树 PostgreSQL 全量重跑（含新 group_device_credentials 迁移及 advisory lock）、真实 QQ/微信 60 分钟、生产 SSO/发布/备份、真实 Telegram、prompt v6 生产迁移与费用确认、Java 工作区基线。
- 用户随后要求将后续工作逐渐收敛到最多 3 个子 agent；本轮六个 agent 已全部结束，后续不再并行超过 3 个。

## 提交 b66c283 后的 PG 复跑与原子重置轮换（已提交 152897c）

- pg-suite 在隔离 PostgreSQL 17.12 上对 `b66c283` 运行完整后端套件：**261 passed, 5 skipped, 0 failed**；5 个跳过均为 Windows-DPAPI-only 的 `test_group_e2e.py` 五项，它们随后在 Windows 对同一临时 PG 通过（5 passed，慢仅因 SSH 隧道），合计 266/266。未在单次运行中跑完这 5 项。
- PG 上凭证 advisory lock 路径实际执行（日志见 `SELECT pg_advisory_xact_lock(2026122901)`）；六表迁移已验证：up twice 幂等、空库 down、六张表逐个非空 guard、最新 `group_device_credentials` 与 ORM 结构一致；临时 PG/Python 容器、镜像、网络、目录和隧道均清理，未触碰生产。
- device-credentials 补齐了“只解除不轮换”的缺口：`POST /api/groups/device/reset` 在同一事务自动轮换全局令牌、清空该来源绑定并一次性返回新令牌；旧令牌立即 401，其他来源也必须更新采集器配置；工作台确认/一次性提示同步更新。旧令牌在途 ingest 在锁内复核后不能提交。
- 最终提交 `152897c` 的 PostgreSQL 全量验证已完成：271 collected、266 passed、5 个 Windows-DPAPI e2e 平台跳过、0 failed（JUnit 一致）；新增的 reset/rotation vs in-flight ingest 凭据锁并发测试在 PG 上通过并观察到 advisory-lock SQL；六表迁移 SQL 与 b66c283 字节一致，已有迁移 up-twice/down/逐表非空 guard/ORM 对比证据继续适用；临时 PG/Python、网络、镜像、目录和隧道已清理。未触碰生产。
- 当前 152897c 本地回归：后端 **270 passed, 1 skipped**；采集器 **89 passed**；focused group/ingest/schema 29 passed；重置/轮换并发测试重复 3 次通过；前端构建、Chromium fixture 1440/390 和真实 Chrome iframe 56 checks 通过。
- 收尾期间并发子 agent 最多 2 个，现已全部结束；后续按最新目标最多 2 个，不再使用六个/九个并行。
- 仍需：真实 QQ/微信 60 分钟、生产 SSO/发布/备份、真实 Telegram、prompt v6 生产迁移与费用确认、Java 工作区基线。

## 2026-12-30 候选镜像构建与验收清单

- 隔离 Docker 构建 `modules/huoke/Dockerfile` 成功（`HUOKE_UI_BASE=/huoke/`），临时镜像摘要 `sha256:32104ac2e849693781b8bc0759ead0a21f6dc85e16d6cea517e81cb37412ba3f`，约 317 MiB；容器以 `huoke` 用户启动，`/api/auth/mode`、`/healthz`、SPA 资源烟测通过。临时容器/镜像/上下文/基础镜像已清理，未推送、未部署；镜像内 `/huoke/` 直接 404 是网关剥离前缀设计。
- 只读核对生产 Nginx：`location ^~ /huoke/` 与精确 `/huoke/embed` 均指向 `127.0.0.1:18091/` 并剥离前缀；公开 `/huoke/`、`/huoke/embed` 返回 200；没有修改生产。候选镜像挂载 `/` 与 `/huoke/assets` 构建契约兼容。
- 新增 [验收状态与发布清单](../../../docs/huoke-acceptance-status.md)、[候选镜像证据](evidence/2026-12-30-huoke-image-build.md) 和 [发布摘要](../../../deploy/huoke-release-manifest.json)。当前验收仍受阻于真机账号/群、生产发布与 SSO、真实 Telegram、AI 费用/生产 prompt、Java 基线等外部条件。
- 此阶段没有新增子 agent；本机测试与构建验证由 root 直接完成。

## 2026-12-30 采集器坏批次隔离（提交 2e9decc）

- `Ingest.post` 将 HTTP 400/413/422 分类为 `BadBatch`；消息/缺口批次失败时在本地 SQLite 将本批标记为隔离（保留 DPAPI 行、不删除、不重试），当前周期停止继续上传以免游标错位，后续周期排除隔离行并继续。行仍计入本机积压。
- 下一次心跳对相应房间上报 `status=error` / `fault=upload_rejected`；读取故障与隔离并存时读取故障优先。旧 spool 打开时自动补 `quarantined`/`quarantine_reason` 列。
- 新增采集器测试覆盖坏消息批、坏缺口批、旧 schema 迁移、重启后隔离保留和 HTTP 400 映射。采集器全量 **93 passed**；后端/PG 未改动，沿用 270/1 与 266/5 的证据。
- 后续已补消息/缺口上传的瞬时错误退避（见下一节）；当时仍需初始心跳退避、隔离行工作台一键重排、`upload_rejected` 本地化 UI 标签和真实网关联调。本机积压包含隔离行，需人工清标记恢复。

## 2026-12-30 上传瞬时错误指数退避（提交 cee266c）

- 消息/缺口上传的连接错误、超时、5xx、丢回执现在保留队列并持久化 `retry_until`，按 30→60→120→240→300 秒退避；完整成功周期清零。读取后快状态心跳的网络错误使用同一退避；初始心跳 5xx 仍只按 15 秒主循环重试。
- 采集器测试更新：丢回执重试（含重启）、指数增长与成功清零；全量 **94 passed**。后端/PG/前端代码未变，沿用 270/1、266/5、iframe 56 和候选镜像证据。
- 当时仍需：初始心跳退避、真实 Nginx/5xx 联调和退避期间的读屏性能验证；初始心跳退避随后已补（见下一节）。

## 2026-12-30 初始心跳与快状态心跳退避（提交 b290ff3）

- 初始心跳的 ConnectionError/Timeout/HTTP 异常/OSError 现在也调用持久化指数退避；退避期间不发送心跳/上传，但仍可在租约内本地读屏。初始心跳/快状态心跳和上传共享 `transient_failures`，完整成功周期清零。
- 采集器全量 **95 passed**：新增初始心跳退避增长/窗口内不发请求/恢复清零测试；原有离线选群、租约、丢回执、坏批次、429/409 测试继续通过。
- 仍需：真实 Nginx/5xx 联调、退避期间真实读屏性能、隔离恢复命令和告警 UI 本地化。

## 2026-12-30 隔离批本地恢复命令（提交 bd43f78）

- 新增 `Spool.requeue_quarantine()` 与 `collector.py --config <path> --requeue-quarantine`：停止采集器后清除消息/缺口的隔离标记，队列和加密内容保留；恢复后由下一周期重新发送。没有工作台远端命令，符合设备不接受远程执行的原则。
- 采集器全量 **96 passed**（新增消息/缺口隔离恢复测试）；无后端/前端/PG 变化。
- 仍需：隔离解析/告警 UI 本地化、413 拆批、真实网关联调；远端命令保持不开放。
