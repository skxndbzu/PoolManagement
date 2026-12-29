# 青鸟塔台群聊获客上线任务清单与证据索引

- 最后更新：2026-12-29
- 目标来源：用户提供的《DeepSeek 目标模式任务书｜青鸟塔台 QQ、微信群聊获客》
- 基线提交：`af467b5`（分支 `feature/huoke-readonly-ingest`）
- 本轮独立工作树：`D:/Project/poolManagement-multiwindow`
- 本轮工作分支：`feature/huoke-multiwindow-collector`
- 本轮基线证据：[2026-12-28-baseline.md](evidence/2026-12-28-baseline.md)
- 本轮持锁：`modules/huoke/scripts/iteration_lock.py`（退出时释放）

> 本文件是持续更新的验收台账，不是完成声明。旧日期的单群测试（QQ 9 条、微信 3 行）不自动计入当前验收；状态必须与最新证据一致。

## 状态图例

- **已实现**：代码/配置已存在，但尚未完成对照验收。
- **模拟通过**：已用隔离数据/合成夹具验证，可用于当前结论。
- **真机通过**：已用授权真实账号、真实客户端和真实群消息验证。
- **灰度中**：已在受控线上范围运行并处于观察期。
- **生产已验收**：生产范围达到验收门槛并有证据。
- **受阻**：缺少外部条件（授权、登录、测试号、测试群、测试成员、窗口环境等），本阶段无法继续。
- **未启用**：代码/能力尚未实现，或明确处于关闭状态。

## 当前已核对的基线事实

- 官方 QQ：9.9.37.54395，Authenticode 有效。
- 官方微信：4.2.2.14，Authenticode 有效；高于历史验证版本 4.2.1.57，旧 OCR 校准与结果需重新验证。
- Windows 11，build 10.0.26300；1920×1080；DPI 120（125%）；console 交互会话。
- 当前 QQ 有 1 个可见大型窗口（约 900×800），微信有 1 个可见大型窗口（约 1118×809）；没有已确认的多群并排窗口。
- 没有已授权、非告警的测试账号/测试群；告警主号按任务书禁止用于测试，本轮没有读取或操作其群内容。
- 本地预览和真实联调端口当前未监听；没有运行中的 collector 或 group worker。
- 线上 huoke Web 仍为 `retired-gateways`，容器内缺少 `app.group_ingest`，没有设备凭据，群分析 worker 未运行；旧 QQ/微信网关未运行。
- 线上约 5,370 条历史群 Inbox 保留；历史数字不作为当前验收结果。
- 生产 provider 曾核对为已启用，但真实群分析未验证；本轮未触发模型调用。
- `proxy_reader.py` 只被其自身测试引用；当前 collector 主循环不加载，requirements 不含旧协议依赖。
- 本地存在名为 `Huoke Public Collector Recovery` 的计划任务（Ready），属于公开来源采集恢复，未在群聊链路中使用，本轮没有改动。

## 验收任务与证据索引

| 需求 ID | 环境 / 前置条件 | 实现位置 | 验证命令 / 方法 | 期望 / 实测 | 状态 | 证据位置 | 阻塞 | 下一步 |
|---|---|---|---|---|---|---|---|---|
| ENV-01 | 独立工作树、工作分支、iteration lock | 本工作树 `.agent` | `git -C D:/Project/poolManagement-multiwindow status`；锁进程检查 | 工作树从 af467b5 建立，锁已持有 | 已实现 | 本文件、baseline 证据 | 无 | 本阶段完成后释放锁并提交 |
| ENV-02 | 本机官方客户端、Windows、Python | `integrations/windows-collector/requirements.txt` | 客户端文件版本/Authenticode/窗口元数据检查 | QQ 9.9.37.54395、微信 4.2.2.14；Windows 26300/DPI 120 | 已实现 | [baseline 证据](evidence/2026-12-28-baseline.md) | 微信版本与历史验证版本不同 | 重新校准微信 OCR |
| ENV-03 | 线上只读检查权限 | `/root/poolGuard/huoke`（由远程只读核对，未改） | 容器状态、导入 `app.group_ingest`、环境变量名、bridge/Inbox 计数 | 生产仍为 retired-gateways；group_ingest 缺失；worker 未运行 | 已实现 | 本文件、baseline 证据 | 新版本尚未部署 | 完成差异核对与发布设计 |
| OPS-01 | Windows 11 交互桌面、临时目录、假采集器 | `integrations/windows-collector/collector.ps1`、`test_ops.ps1`、README | PowerShell 语法解析；`test_ops.ps1`；真实源码临时 venv 安装与依赖 import | install/config/start/status/重复 start/upgrade/stop/启动项/uninstall 均通过；token 仅 DPAPI；不复制 proxy_reader；真实源码临时安装 venv 成功 | 模拟通过 | [运维脚本证据](evidence/2026-12-29-collector-ops.md)、[本地保护证据](evidence/2026-12-29-local-protection.md) | 未用真实账号启动真实采集器；未实际注销/登录测试 Startup；-PurgeData 未做破坏测试；config/settings/ID 列仍明文 | 用授权测试账号做真实本人交互会话验证并记录容量 |
| QA-A1 | 独立工作树、隔离数据 | `integrations/windows-collector/test_*.py` | `python -B -m unittest discover -s integrations/windows-collector -p "test_*.py"` | 期望全部通过；实测 63 项通过 | 模拟通过 | 本轮终端运行；baseline/window-targets/delta-gap/windowed-readers/gap-transport/backoff/window-bindings/local-protection/wechat-bubbles/group-health/selection-epochs 证据 | 无 | 后续每次改动回归 |
| QA-A2 | 独立工作树、隔离 SQLite | `modules/huoke/backend/tests/test_group_ingest.py`、`test_groups.py`、`test_social.py` | `python -m pytest tests/test_group_ingest.py tests/test_groups.py tests/test_social.py -q` | 期望通过；实测 77 项通过 | 模拟通过 | 本轮终端运行；baseline/gap-transport/group-triage/notification-outbox/switches/identity/device-binding/selection-epochs 证据 | 无 | 后续全量 pytest/PostgreSQL |
| QA-A3 | 干净工作树、Node/npm、PostgreSQL | 全仓库 | `npm ci`、`HUOKE_UI_BASE=/huoke/ npm run build`、全量 pytest、PostgreSQL 并发/迁移、`tests/check-huoke-ui.py`、`deploy/huoke-local.ps1 check` | 前端 build 通过（前轮）；SQLite 全量 247 passed/1 skipped；临时 PostgreSQL 17 的迁移两次/down 空库/非空 guard 及两个并发测试通过；隔离合成库 `pg_dump`/`pg_restore` 30 表/225 列/51 索引/15 序列和行哈希一致；Chromium fixture 检查通过；本地预览 check 受阻于基线缺失 workspace.js/workspace.css；完整 PostgreSQL 套件和生产备份还原未跑 | 受阻 | [隔离 PostgreSQL 证据](evidence/2026-12-29-isolated-postgres.md)、[备份还原证据](evidence/2026-12-29-pg-backup-restore.md)、[通知/UI 证据](evidence/2026-12-29-notification-ui-check.md) | 基线未跟踪前端资源；完整 PostgreSQL、真实 iframe SSO、生产备份/还原未完成 | 先解决基线 workspace 资源与最小 demo iframe 差异，再补完整 PostgreSQL/SQL 套件并准备生产备份演练 |
| READ-01 | 非告警测试 QQ、授权测试群、官方客户端、编号新消息 | `integrations/windows-collector/readers.py`（现有前台单群 reader） | 两台授权窗口分别发送/核对编号消息；目前只能先复测单群 | 期望真机增量；当前未执行 | 受阻 | baseline 证据 | 没有测试账号/测试群；告警主号禁用 | 等待用户提供测试条件后复测当前版本 |
| READ-02 | 非告警测试 QQ、2 个授权群、可并排的独立窗口 | 计划拆分窗口绑定/采样组件 | 连续 60 分钟，每群至少 20 条已知编号新消息；真值表对照 | 目标 2 群、无串群/误报/重复；当前未执行 | 未启用 | baseline 证据 | 多窗口能力未实现；测试账号缺失 | 实现按 HWND 的 QQ UIA 多窗口读取并做 PoC |
| READ-03 | 非告警测试微信、授权测试群、浅色固定布局 | `integrations/windows-collector/readers.py`（现有 OCR reader） | 在当前微信 4.2.2.14 上重新校准并读取编号消息 | 期望单群真机增量；当前未执行 | 受阻 | baseline 证据 | 没有测试账号/测试群；客户端版本已变化 | 用授权测试号重新校准并验证 4.2.2.14 |
| READ-04 | 非告警测试微信、2 个授权群、可并排的独立窗口 | 计划窗口绑定/独立取帧组件 | 连续 60 分钟，每群至少 20 条编号消息；核对真值 | 目标 2 群、无串群/漏读；当前未执行 | 未启用 | baseline 证据 | 多窗口方案未实现；测试账号缺失 | 验证 PrintWindow/Windows.Graphics.Capture 的窗口级取帧并做 PoC |
| READ-05 | 授权测试窗口、固定布局、前后核对 | `window_bindings.py`、`window_bind.py`、`readers.read_bound_windows`、`WindowTarget.pid` | collector 52 项；绑定文件/身份校验/逐群绑定读取合成测试 | 已有人工确认绑定文件、进程/窗口身份校验、失败关闭、逐群绑定读取；真实双窗口未验证 | 模拟通过 | [窗口绑定证据](evidence/2026-12-29-window-bindings.md) | 无测试账号/测试群/两个真实窗口；绑定工具为控制台；账号身份和群特征需人工确认；无真实标题匹配验证 | 等授权测试账号后按 README 真实绑定并做双窗口测试；后续做 GUI/安装器 |
| READ-05A | Windows、目标进程路径 | `integrations/windows-collector/window_targets.py`、`test_window_targets.py` | 采集器离线测试；只读窗口元数据 CLI smoke | 23 项测试通过；路径/尺寸/状态过滤；当前两个官方客户端各发现 1 个可用大型窗口 | 模拟通过 | [window targets 证据](evidence/2026-12-28-window-targets.md) | 仅发现有元数据；无测试账号做双窗口/消息更新 PoC | 接入显式绑定和逐窗口采样；真实 PoC 等待测试环境 |
| READ-05B | 合成的已确认窗口目标；QQ UIA/微信可见帧 | `readers.py` 的 `read_qq_target`/`read_wechat_target`/`read_window_target`、`test_window_readers.py` | 采集器离线测试（36 项通过）；合成 QQ/微信各两个窗口轮询 | 两窗口各自路由、无前台调用、未列群/错标题不读正文、元数据变化丢弃样本 | 模拟通过 | [windowed readers 证据](evidence/2026-12-28-windowed-readers.md) | 无真实账号/客户端验证；无绑定持久化；新的多窗口路径未接入默认 `read()` | 做人工确认绑定与多窗口编排；等待授权测试号进行 60 分钟真机验证 |
| READ-06 | 脱敏合成 UIA/帧样本、无真实账号 | 计划新增 replay 测试夹具 | 窗口回放驱动窗口绑定、解析、增量、上传链路 | 无真实账号也能回归离线组件 | 未启用 | — | 测试拆分尚未开始 | 先拆出窗口/采样/解析/差分接口并建合成夹具 |
| READ-07 | 合成/脱敏帧序列 | `readers.py desktop_delta`、`collector.py Spool.gaps` | 采集器离线测试；序列覆盖首次、重复、裁剪、OCR 差异、撤回/回滚、无重叠 | 无可靠重叠写本地 gap 并恢复基线；重复发言不合并；真实客户端与重绘未验证；基线检查点已由 SEC-01 加密 | 模拟通过 | [delta/gap 证据](evidence/2026-12-28-delta-gap.md)、[本地保护证据](evidence/2026-12-29-local-protection.md) | 真实 UIA/OCR 未验证 | 真实双窗口测试后复核；已接入心跳上传与工作台计数，见 HEALTH-01 |
| HEALTH-01 | 已选群的本地 gap、设备心跳、服务端接收 | `collector.py` 的 `Spool.batch_gaps`/`push_gaps`、`group_ingest.py` 的 `Gap`/`append_gaps`、`group_inbox.py` 的 `GroupGap`/dashboard、`GroupInbox.tsx` | 采集器 38 项、后端定向 53 项、后端全套 210 passed/1 skipped、`npm ci` + `HUOKE_UI_BASE=/huoke/ npm run build` | 本地 gap 随空消息心跳上传，服务端只接受已选群并按设备/平台/账号/群/ID 幂等；确认后删本地；页面显示每群累计缺口与最近时间 | 模拟通过 | [gap transport 证据](evidence/2026-12-28-gap-transport.md) | 未部署生产，未在 PostgreSQL 演练，真实账号/窗口未验证；无告警阈值与推送；UI 仅计数 | 运行真机/灰度 E2E，再补告警阈值与控制 |
| HEALTH-02 | 合成采集器心跳、隔离后端与浏览器 fixture | `collector.py health_payload`、`group_ingest.DeviceHealth`/`RoomHealth`、`group_inbox.reader_status`、`GroupInbox.tsx`、`test_window_bindings.py` | 采集器 71 项；后端全量 248 passed/1 skipped；前端 build；Chromium fixture 1440/390 | 每群最近尝试、读取状态、故障码、最近读屏、最近新消息、基线、本机待传、绑定模式/房间由心跳上报；绑定多窗口按房间隔离，缺绑定/不可用/异常不阻塞健康房间；异常不记录正文；服务端校验状态/故障枚举，来源变化清除；工作台显示 | 模拟通过 | [群级健康证据](evidence/2026-12-29-group-health.md)、[每群故障证据](evidence/2026-12-29-room-health.md) | 健康最多晚一个心跳；无真实窗口行为/耗时/帧新鲜度独立指标；真实账号/客户端未验证 | 真实窗口运行时核对每群故障与耗时，并做 60 分钟多群稳定性验证 |
| READ-08 | 脱敏微信画面/本地 OCR | `readers.py` 气泡连通区域/昵称提取 | 合成浅色气泡、多行、昵称、本人气泡、时间/系统行、背景与气泡明暗两类；采集器 60 项 | 气泡内多行合并并换行；气泡上方左对齐 OCR 昵称作为未核实发言人；本人/时间/系统不进入正文；无可识别气泡时退回未知发言人逐行模式 | 模拟通过 | [微信气泡证据](evidence/2026-12-29-wechat-bubbles.md) | 4.2.2.14 未真机复校；引用块未独立标注；系统行识别仅依赖位置、无真实样例；无多群 | 用授权 4.2.2.14 窗口抓帧复核并标注误读 |
| READ-09 | 当前可见窗口（只读元数据） | 计划采集器探针 | 记录前台单群、同桌面并排多窗口、系统选择器单窗口捕获比较 | 每窗必须拿到编号新消息，静态首帧不算 | 未启用 | baseline 证据 | 无授权测试号/测试群；当前每平台只有 1 个可见大窗 | 做窗口级 PoC，失败则降级并评估官方事件接口 |
| READ-10 | 专用 Windows 会话/测试窗口 | 计划测试矩阵 | 最小化、遮挡、锁屏、DPI 改变、RDP 断开/恢复 | 逐项记录可用性；不自动解锁 | 未启用 | — | 缺少专用交互测试环境 | 准备测试环境后执行 |
| DEV-01 | 生产 SSO、Nginx、设备入口设计/备份 | `modules/huoke/backend/app/group_ingest.py` 等 | 生产镜像/SSO/精确路径、4MiB、鉴权、限流审计；仅暗部署 | 当前生产缺 group_ingest，未部署 | 未启用 | baseline 证据 | 发布需要完整差异审计和授权 | 核对生产登录/代理/迁移后做暗部署 |
| DEV-01A | 线上 Tower SSO 实际配置（只读核对） | `main.py`、`config.py`、`deploy/nginx-huoke-tower.conf.template`、`tests/test_tower_auth.py` | `pytest tests/test_tower_auth.py -q`；全量 219 passed；Nginx 模板静态断言 | 分支已支持塔台网关身份/证明、角色映射、禁用本地登录；设备精确入口模板清头、4MiB、限流、超时且不走 SSO；线上未应用 | 模拟通过 | [tower SSO 证据](evidence/2026-12-28-tower-sso-ingress.md) | 未部署；未在真实 Nginx 和真实塔台会话上验证；429 退避已在采集器模拟通过，但真实网关未联调 | 先备份并在隔离/灰度环境应用模板，验证真实 SSO 后受控发布 |
| DEV-02 | 设备/账号/来源隔离 | `group_ingest.py`、`group_inbox.py`、DB 约束 | 多设备冲突、旧设备心跳、令牌轮换、平台/账号隔离测试 | 单设备排他已实现并见 AUTH-02；Bridge 仍按平台一行，多设备独立凭据/来源隔离未实现 | 未启用 | 本轮 AUTH-02 证据；设计评审第 4 节 | 需扩展数据模型/约束；解除后凭据轮换需运维流程 | 设计单设备凭据轮换与多设备隔离 |
| DEV-03 | 断网/崩溃/重试测试设施 | `collector.py`、`Spool`、HTTPS 上传 | 丢回执、崩溃、并发、乱序、429/5xx、磁盘满、撤权在途 | 期望零重复、已持久化授权有效事件最终入库 100% | 未启用 | `test_collector.py` 现有模拟测试 | 现有实现未满足授权代次/撤权绑定/保护细节 | 补失败测试并改造暂存/授权状态 |
| DEV-04 | 设备令牌/身份/越权测试集 | `modules/huoke/backend/tests/` | 匿名、错误设备/账号、过期令牌、伪造身份、未选群、撤权 | 期望零越权、零串群、零泄密 | 未启用 | 现有群测试仅覆盖部分；选择 epoch 已另见 AUTH-01 | 缺少完整测试与生产 SSO 目标 | 扩充授权/隔离测试 |
| AUTH-01 | 合成采集器/服务端选择变更 | `group_inbox.ensure_selection_epochs/choose`、`group_ingest.Message.epoch`/persist 拒绝回执、`collector.py` 心跳与 Spool 入队、`push` | 采集器 68 项；后端全量覆盖旧/缺失 epoch 与持续选中用例 | 每房间服务端 token；旧批次/缺失 epoch 不入库并返回 rejected；客户端确认清理；部分拒绝仍幂等推进游标；持续选中房间 token 保留；缺口代次见 AUTH-03，有限离线授权期见 AUTH-04 | 模拟通过 | [选择代次证据](evidence/2026-12-29-selection-epochs.md)、[缺口 epoch 证据](evidence/2026-12-29-gap-epochs.md) | 旧采集器不兼容；409 在途路径未特化；无真实长断网/生产演练 | 完成隔离 PostgreSQL 与恢复测试 |
| MIG-01 | 生产只读 schema/聚合计数；SQLite 与临时 PostgreSQL 17 迁移验证 | `deploy/huoke-group-schema-v1.sql`、`deploy/huoke-group-schema-v1-down.sql`、`deploy/huoke-production-upgrade.md`、`backend/tests/test_group_schema_migration.py` | 只读 SSH `docker ps`/`psql`；`pytest tests/test_group_schema_migration.py -q`；隔离 PostgreSQL 17 两次迁移、空库 down、非空 guard；`test_group_ingest.py::test_concurrent_retries_commit_once`、`test_safety.py::test_concurrent_dispatch_claims_only_once` | 生产缺 5 张新表，现有表列集合匹配；迁移 SQL 在 SQLite 和 PostgreSQL 17 均可重复执行，5 张表及 ORM 列/索引覆盖；非空 down 拒删；两个并发测试通过 | 模拟通过 | [隔离 PostgreSQL 证据](evidence/2026-12-29-isolated-postgres.md)、[生产迁移证据](evidence/2026-12-29-production-migration.md) | 完整 PostgreSQL 套件未完成；未获发布授权；测试容器已销毁，生产未变更 | 在获批的隔离环境补完整 PG 套件后再申请暗部署 |
| BAK-01 | 临时隔离 PostgreSQL 17 容器和合成库 | `huoke_backup_test` → `huoke_restore_test`；当前分支 `init_db` schema + 合成代表行 | `pg_dump -Fc`、SHA-256、`pg_restore --exit-on-error --no-owner`；逐表行文本哈希、列/索引/序列对比 | 30 表、225 列、51 索引、15 序列一致；10 张非空表行哈希一致；dump SHA-256 `3df34db1…`；容器已销毁 | 模拟通过 | [备份还原证据](evidence/2026-12-29-pg-backup-restore.md) | 仅为合成隔离库，不等于生产可还原；未在生产做备份/离线副本/还原演练；无发布授权 | 生产发布前按发布清单做真实备份、保护性离线保存和隔离还原演练 |
| AUTH-02 | 隔离后端、模拟设备心跳 | `group_ingest.persist` 绑定校验、`group_inbox.reset_device`、`GroupInbox.tsx` 更新 | 后端全套 238 passed/1 skipped；前端 build | 已有绑定时其他设备/账号全部 409 且不改状态；owner reset 需 reviewer 和匹配 version，清空绑定/目录/选群/epoch/健康并写审计；新设备可绑定、旧设备后续 409 | 模拟通过 | [设备绑定证据](evidence/2026-12-29-device-binding.md) | 解除后旧进程仍可能凭有效凭据先绑定，需轮换令牌；无多设备凭据；409 冲突未持久化告警/本地队列清理 | 轮换凭据的运维流程与多设备独立凭据设计 |
| AUTH-03 | 合成采集器/隔离后端选择变更 | `collector.py` gaps.epoch/DB 迁移、`group_ingest.Gap.epoch`/`gaps_rejected`、`test_collector.py`、`test_group_ingest.py` | 采集器 68 项；`pytest tests/test_group_ingest.py -q`（17 项）；后端全量 248 passed/1 skipped | 缺口在本地生成时写入当时房间 epoch；服务端按当前 epoch 校验，旧/缺失 epoch 进入 `gaps_rejected`，客户端确认后删除对应本地行；旧版无 epoch 本地缺口不放行；持续选中的房间保留 epoch | 模拟通过 | [缺口 epoch 证据](evidence/2026-12-29-gap-epochs.md) | 旧采集器会因新回执字段反复报未确认，必须和新服务端一起升级；未做真实撤销/重选/生产演练 | 在隔离环境和真机流程中验证撤销—重选—缺口上传，并补 409 在途路径 |
| AUTH-04 | 模拟采集器/隔离后端 | `config.py` 的 `collector_auth_lease_seconds`、`group_ingest.persist` 响应、`collector.py` lease_until、`test_collector.py`、`test_group_ingest.py` | 采集器 71 项；`pytest tests/test_group_ingest.py -q`（18 项）；后端全量 249 passed/1 skipped | 心跳下发有限 lease（默认 3600、60–604800 可配）；采集器 DPAPI 保存到期点并在成功心跳续期；超过期限离线时不读屏/不入队，缺失或非法 lease 失败关闭；不替代 epoch/409/owner 撤权 | 模拟通过 | [授权期证据](evidence/2026-12-29-authorization-lease.md) | 客户端行为限制，服务端不按上传时间拒绝旧批次；无真实长断网/生产验证；新采集器依赖新服务端字段 | 做 10 分钟离线恢复与跨租约故障注入真机验证，评估是否需服务端租约校验 |
| CTRL-01 | 隔离后端、浏览器 fixture | `group_inbox.py` 的 `read` switch/`Switches`、`group_ingest.persist` 空 response/409、`GroupInbox.tsx`、测试 | `test_group_ingest.py` 18 项；`test_groups.py` 30 项；后端全量 249 passed/1 skipped；前端 build；Chromium fixture 1440/390 | `read` 开关缺记录默认 true；关闭后 heartbeat 返回空 selected/epochs、保留源选群与 epoch，消息/缺口返回 409，恢复后原选群/epoch 继续；在线下一心跳停止、离线受 lease 限制、本机 `collector.ps1 stop` 立即停止；UI 有按钮/延迟说明 | 模拟通过 | [读取暂停证据](evidence/2026-12-29-read-pause.md) | 暂停不是撤销，恢复后旧暂存可能按有效 epoch 入库；未做真实停采/离线/真机时延验证 | 真机验证 15 秒内停采、恢复/撤销、离线租约，并测试工作台按钮实际 POST |
| DEV-05 | 本地 429 模拟、采集器 spool | `collector.py` RateLimited/retry_until、`Ingest.post`、`test_collector.py` | 采集器离线测试 42 项 | 429 不清空已选、按 Retry-After（默认 30秒、上限 300秒）退避；期间继续采样；消息/gap 待传保留；退避后重试 | 模拟通过 | [429 退避证据](evidence/2026-12-28-collector-rate-limit.md) | 真实网关未联调；5xx 退避和坏批次隔离未实现；采样/上传仍未彻底分离 | 真实 Nginx/网关 429 联调并补 5xx/坏批次处理 |
| AI-01 | 已确认的模拟模型响应、隔离工作树；100 条冻结标注集与评估器已准备 | `group_worker.py`、`lead_prompts.py`、`evaluation/` | `pytest tests/test_group_eval.py tests/test_groups.py -q`（36 passed）；全量后端 246 passed/1 skipped；评估器 dry-run | 三态严格 schema、每条必须判定、hit 三类证据、逐字子串与归属、漏项/伪造证据转 review 且不清空待核内容；评估器复用同一 compose_prompt/Result，引用不能作证据；100 条标签集已冻结 | 模拟通过 | [group triage 证据](evidence/2026-12-28-group-triage.md)、[评估集 README](backend/evaluation/README.md) | 无真实 provider 评估；标签为本任务合成标注；待核 UI 关联仍需真实数据 | 在授权预算下运行真实 provider 评估并核对混淆矩阵 |
| AI-02 | 已授权模型 provider、预算；100 条冻结集与评估器 | `group_worker.py`、`lead_prompts.py`、`evaluation/evaluate_groups.py`、provider 设置 | 真实 provider 调用（100 条）；`AnalysisCall.result` 记录模型、prompt_revision、schema、elapsed；评估器 dry-run | 默认群口径已改为个人自用 GPT API；运行时强制附加输出 schema；公开来源提示词/模型配置未改；2026-12-29 用既有 active provider `deepseek-v4.1-flash` 评估 100 条；生产 prompt v6 仍是旧宽口径，美元费用/预算未知 | 未启用 | [实际评估证据](evidence/2026-12-29-group-eval-real.md)、[评估集 README](backend/evaluation/README.md) | 真实生产 worker 未启用；提示词 v6 未迁移；费用/预算与生产端到端未验收；提示词历史/回滚见 AI-02A | 获授权后先迁移 prompt 并重跑/核对 100 条评估，再按发布顺序开启 AI |
| AI-03 | 小批次调度、单实例锁 | `group_worker.py` 的 `scheduled_scan`、outbox | 15–30 秒等待、高置信及时、普通摘要 30 分钟、跨群公平 | 已改为 AI 线程 15 秒扫描、仅处理满 15 秒 pending；高置信线索入队列、摘要 30 分钟窗口；跨群公平沿用原排序；AI 独立开关默认关闭，工作台可开关；仍无真实 provider | 模拟通过 | [通知队列证据](evidence/2026-12-29-notification-outbox.md)、[开关/确认证据](evidence/2026-12-29-switches-notification-ui.md) | 真实 provider、UI 浏览器验收未完成 | 补真实 provider 受控调用和 UI 验收 |
| AI-02A | 模拟保存、隔离 SQLite | `db.py` PromptRevision、`lead_prompts.py` history/rollback、`PromptSettings.tsx` | `pytest tests/test_lead_prompts.py -q`（2 项）；全量 234 项；前端构建 | 保存追加历史版本，工作台可查看与回滚；回滚生成新版本不删历史；陈旧版本 409、缺失目标 404；公开来源隔离 | 模拟通过 | [提示词历史证据](evidence/2026-12-29-prompt-history.md) | 部署前已有旧版本无历史文本；无真实 provider 效果对比；历史列表无浏览器验收和生产迁移演练 | 在生产前制定保留策略、做数据库迁移/并发验证并接入真实评估 |
| PROMPT-01 | 生产只读 DB；新默认 prompt 与冻结集；隔离后端 | `prompt_migration.py`、`test_prompt_migration.py`、`lead_prompts.py`、`deploy/huoke-production-upgrade.md` | 只读 `source_policies`；实际 provider 评估；`pytest tests/test_prompt_migration.py -q`（3 项）；全量后端 252 passed/1 skipped | 生产 `prompt:groups` v6 enabled、333 字符、MD5 `33ba3de1…`，仍是 GPT+Claude/团队宽口径；新默认 539 字符 MD5 `9b4f4f90…`；新增 dry-run/`--apply` 迁移工具，只有匹配 v6/MD5 才写，先保存 v6 快照再写 v7，拒绝未知自定义和历史冲突 | 模拟通过 | [Prompt 迁移证据](evidence/2026-12-29-prompt-migration-helper.md)、[实际评估证据](evidence/2026-12-29-group-eval-real.md) | 尚未在生产执行迁移；生产旧 v6 仍需发布授权后处理；新工具未见真实 PG 执行 | 授权后在备份和生产 DB 上运行只读检查/迁移，核对 v7 与哈希，再重跑评估并开启 AI |
| QA-E | 合成脱敏 100 条标签集；临时容器 + 生产当前 active provider | `backend/evaluation/groups-v1.jsonl`、`evaluate_groups.py`、`README.md`、`tests/test_group_eval.py`、`evidence/2026-12-29-group-eval-real.json` | dry-run 36 项相关测试；实际 provider 100 条 + 3 条 pilot；全量后端 249 passed/1 skipped | 完整 100/100 有效：hit 精确率/召回率 100%、伪造引文 0、准确率 99%，`g076` review→exclude；完整用量 65,262 输入 + 17,023 输出 token，pilot 另 1,980/765；cost_usd=null；默认窄 prompt 被评估，生产 v6 旧宽 prompt 未迁移 | 模拟通过 | [实际评估证据](evidence/2026-12-29-group-eval-real.md)、[实际报告](evidence/2026-12-29-group-eval-real.json)、[评估集 README](backend/evaluation/README.md) | 标签为编写者自标，非第三方独立标注；美元费用/预算未知；生产仍为 v6 旧 prompt；不代表线上真实群质量 | 生产迁移 v6->新窄 prompt 后，对生效版本重跑/核对 100 条并记录费用预算 |
| NOTIF-01 | 服务端已验证的本人 Telegram 绑定、TG_TOKEN | `group_worker.py`、`group_inbox.py` 的 `GroupNotification`/`GroupSwitch` | 后端全套 239 项通过、1 项跳过；`test_groups.py` 30 项；前端构建通过 | 线索与通知同事务、唯一 key、blocked 不补发、429 按 retry_after、4xx 明确拒绝、5xx/超时 unknown 不重发、摘要固定成员、启动恢复；通知开关默认关闭并接工作台；平台接受与本人确认分开，确认接口仅 reviewer 可调用 | 模拟通过 | [通知队列证据](evidence/2026-12-29-notification-outbox.md)、[开关/确认证据](evidence/2026-12-29-switches-notification-ui.md)、[通知/UI 证据](evidence/2026-12-29-notification-ui-check.md) | 真实 Telegram 私聊 E2E 未做；确认按钮未在真实 iframe 验收；5xx 仅假返回验证 | 真实 Bot 隔离验证、真实 iframe 验收 |
| NOTIF-02 | 官方公开能力文档；无个人账号登录/发送 | 评估与实现说明 `docs/huoke-p1-notification-channels.md`、`GroupInbox.tsx`、`group_inbox.py` | 官方文档核对；后端全量 248 passed/1 skipped；前端 build；Chromium fixture 1440/390 | QQ 官方 Bot 是独立机器人账号能力；微信服务号模板消息/企业微信应用消息面向不同产品与成员；未找到个人账号向「我的电脑」/「文件传输助手」程序化发送的官方接口，两通道保持未启用，不做模拟/替代抵算；工作台新增平台已接受但未确认线索计数，桌面提醒未启用 | 未启用 | [P1 评估证据](evidence/2026-12-29-p1-notification-assessment.md) | 个人账号自动发送当前暂停；QQ Bot/服务号若要启用需另行确认主体、认证、目标绑定和授权；无真实 Telegram 投递确认 | 保留关闭；只有所有者另行授权官方 Bot/服务号通道时才单独评估，不与 P0 个人账号混算 |
| TELE-01 | 已预先授权的 Telethon 会话、API ID/Hash | `readers.py read_telegram`、`collector.py` | 独立真机会话验证群读取，与控制台通知分离 | 缺会话时保持关闭，不阻塞 QQ/微信 | 未启用 | baseline 证据 | 缺会话、未实测 | 等待个人会话和测试条件 |
| IDENT-01 | 模拟 Inbox/Lead，无真实账号 | `group_inbox.py` 的 `STABLE_SENDER_PLATFORMS`/dashboard、`group_worker.pack_messages`、`GroupInbox.tsx` | `pytest tests/test_groups.py -q`；API 统计；模型打包 speaker 测试 | QQ/WeChat 昵称和 OCR 文本不计为稳定客户，lead 带 `sender_verified`，未核实消息按消息隔离，不因同名合并；稳定客户仅 Telegram 群读 | 模拟通过 | [身份统计证据](evidence/2026-12-29-identity-counting.md) | 真实 QQ/WeChat 发言人识别仍未实现；稳定客户在 QQ/微信为 0；无真实账号验证 | 做 WeChat 气泡/昵称解析并继续真机验证 |
| SEC-01 | Windows 当前用户、临时 spool/绑定 | `local_protection.py`、Spool、`window_bindings.py`、运维脚本运行时清单 | 采集器测试 58 项；`test_ops.ps1`；加密原始列断言 | state/queue/gap detail 与窗口绑定使用当前用户 DPAPI；旧 spool 自动迁移并 VACUUM；默认队列+缺口配额 5000；旧绑定自动转加密 | 模拟通过 | [本地保护证据](evidence/2026-12-29-local-protection.md) | 房间/消息 ID、config、settings 仍明文；目录 ACL 依赖 profile；无字节配额；无真实账号/真实 spool | 加显式 ACL/配额验证并用真实测试账号复测 |
| UI-01 | 现有 React 工作台、真实/模拟状态 | `GroupInbox.tsx`、样式和后端 API | 1440/390 像素：设备、每群读数、缺口、积压、AI、通知、读取暂停恢复 | 展示缺口计数、采集读取/AI/通知独立开关、读取暂停说明、通知队列、平台接受与待本人确认计数、本人确认按钮、未核实身份、每群绑定模式/最近尝试/读取状态与故障/最近读屏/最近新消息/本机待传/基线；显示 QQ/微信自聊通道未启用与桌面提醒未启用说明；Chromium fixture 1440/390 通过；真实数据尚未验收 | 模拟通过 | [开关/确认证据](evidence/2026-12-29-switches-notification-ui.md)、[身份统计证据](evidence/2026-12-29-identity-counting.md)、[群级健康证据](evidence/2026-12-29-group-health.md)、[每群故障证据](evidence/2026-12-29-room-health.md)、[P1 评估证据](evidence/2026-12-29-p1-notification-assessment.md)、[读取暂停证据](evidence/2026-12-29-read-pause.md)、[UI fixtures 证据](evidence/2026-12-29-notification-ui-check.md) | 真实 iframe/真实群数据未验收；暂停仅全局控制，未实测停采时延 | 修复预览基线后验收真实 iframe、选群冲突/停采/恢复与真实数据 |
| UI-02 | Vite dev server + Playwright Chromium fixtures | `tests/check-huoke-ui.py` | `HUOKE_UI_BASE=/huoke/ vite --host 127.0.0.1 --port 5173 --strictPort`；`CHROME=... python tests/check-huoke-ui.py .../huoke/` | 原工作台导航/队列/审核/来源/设置与新增群聊获客 1440/390 检查均通过；无写入、无页面错误；群页面显示设备/账号、绑定、最近读屏/新消息、本机积压、解除按钮与选群面板 | 模拟通过 | [通知/UI 证据](evidence/2026-12-29-notification-ui-check.md) | 仅 API fixtures；未验证真实 Java iframe、POST 冲突或真实数据；当前若通过真实 Java 根页运行被基线资源阻塞 | 修复预览基线后做真实 iframe/账号选择浏览器验收 |
| QA-B | 授权隔离与 SSO 测试环境 | 后端/网关测试 | 匿名、错误设备/账号、过期令牌、伪造身份、越权选群、旧凭据、未选群、撤权在途 | 局部模拟通过：test_tower_auth 4 项、群测试覆盖部分；真实 SSO 登录/退出、生产 Nginx 与完整越权矩阵未执行 | 未启用 | 现有 58 项群测试与 tower SSO 证据覆盖部分 | 需生产 SSO/设备入口与完整矩阵 | 作为 DEV-04 的验收汇总 |
| QA-C | 授权测试号、每平台 2 群、独立窗口、人工编号消息 | 采集器 + 测试真值表 | 连续 60 分钟，每群 ≥20 条；连续相同、跨群重复、换行、引用、滚动 | 逐群报告正确/误报/重复/错误归属/未读/最长中断 | 未启用 | — | 测试条件缺失；当前版本不可复用旧结果 | 用户提供测试号/群/窗口后执行 |
| QA-D | 断网、崩溃、配额、撤权测试设施 | collector/server | 断网 10 分钟、丢回执、重启进程、DB 暂不可用、轮换凭据、解除并重选 | 授权有效事件最终入库 100%；重复/重复线索 0；撤权零补传 | 未启用 | 现有 spool/ingest 单元测试为局部 | 需要新的授权期/队列设计 | 实现后搭建恢复测试 |
| QA-F | 真机正例/反例、模型、通知绑定 | 全链路 | 脱敏 trace：观察→spool→HTTPS→Inbox→AI→Lead→通知→本人确认 | 每平台≥1正例+1反例；P95 时延按门槛核对 | 未启用 | — | 受 READ/AI/NOTIF 前置阻塞 | 阶段打通后执行 |
| QA-G | Chrome/Playwright、1440/390 | 工作台前端 | 选群、冲突、停采、恢复、翻页、待核、深链、健康状态；旧公开来源/审核/设置回归 | `tests/check-huoke-ui.py` 的 fixtures 在 1440/390 验证了群页与既有导航；真实 Java iframe/选群冲突/停采/恢复/翻页/深链未验收，本地预览被基线 workspace 资源阻塞 | 受阻 | [通知/UI 证据](evidence/2026-12-29-notification-ui-check.md) | 基线未跟踪 workspace.js/css；真实 iframe 与 POST 冲突未验证 | 修复预览基线后执行本地预览与真实浏览器验收 |
| QA-H | 生产灰度、遥测、24 小时观察 | 线上部署 | 备份恢复、迁移幂等、回退/重复部署；观察覆盖/CPU/内存/磁盘/积压/失败/模型用量 | 至少一个完整业务日；无人活动只证明存活 | 未启用 | — | 未发布新版本，未进入灰度 | 先完成本地/测试号和隔离验收 |
| PUB-01 | 生产权限、备份、迁移、灰度授权 | 生产部署与回滚脚本 | 阶段顺序：差异核对→备份→兼容迁移→暗部署→心跳→单群→AI 记录→本人通知→灰度→逐群放量 | 每阶段有可复查结果；不重扫历史/重发旧通知/并行 worker | 未启用 | baseline 中未核对项 | 未获具体发布许可与完整测试证据 | 先准备发布清单，在授权后执行 |

## 本轮未完成的核对项（只记录，不冒充已完成）

- 生产 SSO 当前实际配置、Nginx 精确路由、设备入口设计、数据库 schema/migration 的完整差异比对尚未做完。
- 线上 AI provider 本轮未重新调用；之前的“已启用”只作为背景。
- UI、模型、通知、测试夹具、生产备份/迁移均未在本轮执行。
- `app.js` 未提交的 demo 嵌入改动已读取为差异，还没有移植到干净工作树；不可把财务/质量/前端重构一起带入。

## 等待用户提供的最小测试条件

1. **非告警测试账号**：一个测试 QQ 和一个测试微信（或确认现有哪个账号是未告警测试号）。
2. **授权测试群**：QQ、微信各至少 2 个授权群；每群至少有一个可人工发送编号测试消息的其他成员/测试设施。测试消息不得由被托管账号自动发送。
3. **独立 Windows 交互环境**：专用设备、虚拟机或当前 Windows 上受控的测试会话；在两个平台各打开至少两个独立群窗口，固定布局并保持可见、互不遮挡。若客户端不支持同一账号同时打开多个独立群窗口，请直接说明，我们据此评估容量/降级。
4. **测试时间窗**：可连续运行/观察 60 分钟以上，并允许测试成员发送编号消息；登录、扫码、异常验证均由用户在官方界面完成，不需要提供密码、二维码、验证码或会话文件。
5. **边界确认**：当前告警主号不作为测试号；不恢复旧协议网关/OneBot/agent-wechat/本机读取内存或数据库密钥。

## 当前下一步

1. 在上述最小测试条件准备期间，先在离线层拆分窗口发现/绑定、逐窗口采样、解析、增量和上传，补合成 UIA 树与合成帧。
2. 已完成只读窗口元数据、本地 `desktop_delta` gap/重复回归、按窗口读取组件、gap 心跳上传/服务端存储/工作台缺口计数、缺口生成时选择代次绑定与服务端/客户端拒绝清理、群分析三态严格判定、生产塔台 SSO 兼容代码与独立设备入口 Nginx 模板、采集器 429 退避、人工确认窗口绑定与逐群绑定读取编排、群线索通知 outbox 和 15 秒等待/短间隔扫描、AI/通知独立开关、通知确认接口与工作台开关/回执显示、采集读取独立暂停/恢复开关与空选群/409 行为、未核实昵称/OCR 发言者与客户统计纠正、提示词历史/回滚与工作台历史列表、Windows 安装/配置/启停/升级/登录启动项/卸载运维脚本、本地 spool/绑定 DPAPI 与待传配额、微信气泡分组/多行合并/OCR 昵称提取、每群最近尝试/读取状态/故障/最近读屏/最近新消息/基线/本机待传/绑定模式心跳和工作台进度显示、绑定多窗口逐房间故障隔离、有限离线授权租约与到期停读、房间级选择代次与旧批次拒绝清理、单设备排他绑定与所有者解除接口/工作台按钮、Telegram 5xx 进入 unknown 不重发、Chromium fixture（含群聊获客 1440/390）检查、P1 自聊通知官方能力评估与工作台待本人确认计数、生产只读 schema 核对和五张新表的增量迁移/回滚 SQL 与发布清单、临时隔离 PostgreSQL 17 的迁移 twice/down/guard、两个并发测试和合成库备份/还原，以及 100 条冻结合成评估集/复用 worker prompt 与 schema 的默认无网络评估器，并用现有 active provider 完成 100 条实际评估（hit 精确率/召回率 100%、伪造引文 0、准确率 99%，1 条 review→exclude；美元费用未知），以及受保护的 v6 group prompt 迁移工具（dry-run、精确版本/哈希校验、历史快照）；采集器 71 项、SQLite 全量 252 passed/1 skipped、PostgreSQL 目标并发测试通过、前端生产构建及 1440/390 浏览器 fixture 通过。下一步解决干净工作树缺失 workspace.js/workspace.css 导致的本地预览阻塞和 demo iframe 最小嵌入差异，补完整 PostgreSQL 套件，用受保护的 prompt 迁移工具处理生产 v6→新窄口径并重跑评估/核对费用预算，再做凭据轮换/409 在途清理、读取耗时、真实 Telegram 隔离投递和真实双窗口验证准备；生产入口仍需备份/隔离验证/真实 SSO 后受控发布。真机 60 分钟测试仍等待授权测试账号、测试群和窗口环境。
3. 测试条件到位后，按 QQ、微信各 2 群执行 60 分钟真机 PoC，分别报告覆盖、误报、重复、串群和最长中断。
4. 真实多窗口失败时按任务书降级并给出准确容量，不得宣称全自动多群完成。
