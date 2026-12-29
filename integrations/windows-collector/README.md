# Windows 只读群聊采集器

告警期间保持所有真实来源关闭。先从手机 QQ 和微信的账号安全页面核对登录设备、第三方授权和异常提醒，移除不认识的会话，验证只在官方客户端完成。不要恢复旧网关。不要向他人提供验证码、会话文件或令牌。

## 已安装的隔离预览

在仓库根目录的 PowerShell 中运行。凭据由 Windows DPAPI 绑定到当前用户，复制命令会覆盖剪贴板，用完后请清空。

```powershell
.\deploy\huoke-local.ps1 copy-admin
# 打开 http://127.0.0.1:19090/#huoke ，账号 admin，粘贴密码
.\deploy\huoke-local.ps1 copy-owner
# 在获客工作台选择「首次使用 / 令牌登录」，粘贴工作台令牌
.\deploy\huoke-local.ps1 demo
# 如需复测，在隔离库执行三平台模拟选群、入库、重复运行校验
.\deploy\huoke-local.ps1 check
```

另有 `stop` 和 `start` 命令。预览没有自启动项。Java 演示端口 18090、工作台网关 19090 和只接收 HTTPS 的 19443 均只监听 127.0.0.1。设备仅信任预览专用证书，不修改系统证书库。模拟器单次运行后退出，120 秒无心跳会显示离线。演示库在 `%LOCALAPPDATA%\PoolGuardCollector\preview`，不启动 AI 或通知进程，不连接生产数据库。演示凭据不能开启真实读取。预览命令只用于测试数据。

## 重建本机预览

需要 Python 3.12、Node、JDK 17、Maven、Chrome。可用 PREVIEW_JAVA 指定 java.exe。先按项目构建 Java 塔台前端和 JAR，再执行以下命令。

```powershell
$dir = "$env:LOCALAPPDATA\PoolGuardCollector"
py -3.12 -m venv "$dir\venv"
& "$dir\venv\Scripts\python.exe" -m pip install -r integrations/windows-collector/requirements.txt -r modules/huoke/backend/requirements.lock pywin32==312 cryptography==51.0.1 playwright==1.66.1
Push-Location modules/huoke/frontend
$env:HUOKE_UI_BASE='/huoke/'
npm ci
npm run build
Pop-Location
.\deploy\huoke-local.ps1 start
.\deploy\huoke-local.ps1 check
```

## 本机安装与运行（真实采集）

仅在当前 Windows 用户已登录的交互桌面会话中运行，不使用服务或 Session 0。安装、配置和启动脚本都在 `integrations/windows-collector/collector.ps1`；脚本会创建一个独立的 Python 3.12 虚拟环境，只复制显式运行时文件，不复制 `proxy_reader.py`、测试文件或旧网关。

```powershell
.\integrations\windows-collector\collector.ps1 install
# 按提示输入设备 ID、HTTPS ingest 地址、可选 CA 文件和隐藏输入的 COLLECTOR_TOKEN
.\integrations\windows-collector\collector.ps1 configure
```

- 尚未提供测试账号时，不要执行 `start`。`install` 只安装代码；`configure` 把 token 用当前用户 DPAPI 加密保存到 `%LOCALAPPDATA%\PoolGuardCollector\collector-token.dpapi`，不在命令行、仓库或日志中保存 token。
- 安装后的脚本位于 `%LOCALAPPDATA%\PoolGuardCollector\collector\collector.ps1`。在仓库外复制并编辑 `%LOCALAPPDATA%\PoolGuardCollector\collector.json`，只把获准测试源设为 enabled，再按上面的绑定流程用安装目录里的 `window_bind.py` 和该 config 绑定窗口。
- 以下命令使用安装后的脚本。`start` 会拒绝没有 enabled 源的配置，会先检查已有进程，不重复启动；`stop` 停止读写进程，但不会删除登录启动项。
```powershell
$ops = "$env:LOCALAPPDATA\PoolGuardCollector\collector\collector.ps1"
& $ops status
& $ops start
& $ops stop
```
- 日志位于 `%LOCALAPPDATA%\PoolGuardCollector\collector.log` 和 `collector.err.log`；安装摘要（文件 SHA-256 和源码提交）位于 `collector.install.json`。
- 升级从新的源码目录运行 `.\integrations\windows-collector\collector.ps1 upgrade`：会停止正在运行的采集器、替换代码、保留 config/凭据/绑定/暂存，并在原来运行时重新启动。
- 卸载使用安装目录的 `collector.ps1 uninstall`：移除代码、venv 和登录启动项，但保留 config、凭据、spool 和 bindings；只有明确加 `-PurgeData` 才删除这些数据。该开关是不可逆操作，先做好独立备份。
- 自动启动必须显式执行 `& $ops install-startup`（当前用户 Startup 快捷方式，只在交互登录会话中运行）；`& $ops remove-startup` 关闭。重复执行不会创建多个入口；建议在配置、绑定和手工 `start` 验证后再启用。
- 离线脚本测试：`powershell -NoProfile -ExecutionPolicy Bypass -File .\integrations\windows-collector\test_ops.ps1`。它只使用临时目录、假采集器和假凭据，不连接网络、不读取真实账号、不修改用户 Startup 目录。
- `-PythonPath`/`-SkipDependencies` 仅用于开发测试；`-BaseDir`/`-StartupDir` 可覆盖路径做隔离测试。不要用预览设备 ID 或 HTTP 预览地址配置真实采集。
- token、窗口绑定文件，以及 SQLite 中的待传消息、检查点、gap detail 和 gap epoch 使用当前用户 DPAPI 封装；旧版纯文本绑定在通过校验后会自动改写为 DPAPI 封装，旧 spool 首次打开时会加密迁移并 VACUUM。config（群允许名单）和 collector-settings 仍是当前用户目录下文本，目录访问依赖 Windows 用户 profile ACL；不要把 spool、绑定文件、配置或 token 文件复制到仓库。

## 仅在获准使用测试号之后

> **前台与绑定窗口：** 未创建人工窗口绑定时，QQ 和微信 reader 只读取当前前台的群窗口。存在通过 `window_bind.py` 人工确认的绑定文件后，采集器按窗口目标读取：QQ 按绑定 HWND 的 UIA，微信按绑定窗口的可见区域；不激活、不切换窗口。绑定模式目前只有合成测试，尚未用真实两个窗口验证；窗口最小化、被遮挡或切到其他会话时仍可能等待或漏读。真实采集联调时也不要留下会定时激活窗口的辅助脚本。

### 人工绑定多个窗口（尚未真机验证）

在专用 Windows 交互会话中打开已授权群窗口，然后在采集器目录运行：

```powershell
python window_bind.py --config <仓库外配置文件> --platform qq
python window_bind.py --config <仓库外配置文件> --platform wechat
```

- 工具会列出该官方客户端可见、未最小化窗口的标题、类名、尺寸和 PID；不会读取或保存群消息正文。
- 按提示为每个允许群输入窗口编号，并明确确认当前官方客户端登录账号。一个窗口只能绑定一个群；未绑定的群会被跳过。
- 确认后写入 `%LOCALAPPDATA%\PoolGuardCollector\bindings\<platform>-<账号哈希>.json`；文件内容用当前用户 DPAPI 封装，窗口标题不写入。可用 `COLLECTOR_BINDINGS_DIR` 改绑定目录。
- 采集器在下一轮自动使用该绑定文件；被选中的群缺少绑定、绑定文件损坏，或窗口进程/PID、类名、位置、大小、DPI 变化时返回读取错误，不会静默回退到前台读取。删除绑定文件才回到前台单窗口模式。
- 当前登录账号无法由程序自动核实，账号确认和窗口归属由本人在绑定时确认；重登、换号、窗口重建或群改名后必须重新运行绑定工具。
- 绑定窗口需要保持原位置和大小、可见且不被遮挡。真实双群并发、最小化/遮挡/DPI 变化和 RDP 场景尚未验证。

1. 将 `config.example.json` 复制到仓库外的配置文件。每平台仅一个账号，明确填写长期唯一账号别名、群标识与精确群名。不要跨群复用 ID。QQ 和微信不会自动核实当前登录账号，切换账号、群改名或遇同名联系人时先停采，再更换对应配置并核对。不要启用告警账号。
2. 在独立测试环境的 huoke web 和采集进程环境配置相同的 `COLLECTOR_DEVICE_ID` 和独立强随机 `COLLECTOR_TOKEN`，至少 32 字符。只给采集器配置 `COLLECTOR_ENDPOINT=https://你的测试域名/huoke/api/groups/ingest`。私有 CA 可指定 `COLLECTOR_CA_FILE`。禁止把运维、审核或机器人令牌给采集器。撤销设备时清除或轮换 web 端凭据并重启 web。采集器不监听端口。
3. 仅对拟测试的平台设置 enabled 为 true。执行 `collector.py --config <本机配置路径> --once` 报告本机允许的群目录，在工作台「群聊获客」勾选并保存。去掉 --once 将每 15 秒轮询，Ctrl+C 停止。工作台显示的是本机允许名单，不是对客户端全部会话的枚举。选群之前不读取消息。网络中断时按最后一次成功确认的选择暂存，紧急停采请直接退出本机进程。取消选择后未确认的消息留在本机，重新选择可能补传。
4. QQNT 9.9.37 仅使用 UIA。用户自行退出并以 `--force-renderer-accessibility` 启动官方 QQ，手动打开测试群；未绑定窗口时需保持前台，绑定后窗口需保持可见且不被遮挡。仅识别匹配控件的非本人文本，不控制窗口、不点按钮。客户端布局变化可能导致读取失败。
5. 微信 4.2.2.14 只用本机 Windows 中文 OCR；本机当前客户端版本与历史 4.2.1.57 像素校准不同，4.2.2.14 尚未真机复校。固定窗口大小，按像素校准 window_size、chat_box（窗口内左、上、右、下，排除会话列表与输入区）、title_height 和 incoming_x_max。仅处理标题精确匹配且带人数的群窗口。当前浅色主题下按可见气泡连通区域分组多行，尝试从气泡上方左对齐的 OCR 行提取昵称；页面背景与气泡填色相近或主题变化、遮挡、缩放、换屏、滚动时可能退回逐行未知发言人模式或漏读。引用块尚未独立标注，本人气泡由中性颜色遮罩与 incoming_x_max 排除。图像不落盘，不提取密钥，不读取进程内存。QQ 和微信首次观察只记录基线，后续仅抓取与旧内容重叠后的新增行。时间是观察时间，昵称、OCR 文本及发送人不能作为身份或联系授权凭证。
6. Telegram 需要本人在本机预先授权的 Telethon 会话，环境变量为 TELEGRAM_SESSION_FILE（绝对路径的 .session 文件）、TELEGRAM_API_ID 和 TELEGRAM_API_HASH。account 填本人数字 ID，群用负数 ID。首次仅记录最新位置。通知由独立服务端 Bot 负责。不要上传个人会话文件。
7. SQLite 暂存位于 `%LOCALAPPDATA%\PoolGuardCollector\spool`，模拟数据位于同级 demo 目录。待传消息、状态检查点、gap detail 和 gap epoch 现在用当前用户 DPAPI 封装，只有收到服务端确认才删除待传行；删除使用 SQLite `secure_delete`，旧纯文本行在首次打开时加密迁移并 VACUUM。安装/升级/配置/启动脚本会对 token/settings/config/manifest、相关日志和默认 BaseDir 下的 spool/bindings 目录设置当前用户、SYSTEM、Administrators 的显式 ACL 并禁用继承；自定义 `COLLECTOR_BINDINGS_DIR`、非默认 BaseDir 下实际 Python 默认数据路径不在自动覆盖内，需要额外核查。房间/消息 ID 列、config 与 settings 内容仍为明文（由 ACL/DPAPI 保护边界）；不要把库、日志或会话上传到仓库。已入库记录仍按工作台规则保留。
8. 默认队列+缺口上限为 5000（可由 `COLLECTOR_MAX_PENDING` 调整，范围 1–100000）。达到配额时采集器报告读取错误并暂停新增读取，等待上传清空后恢复；确认后的队列项会删除。尚未实现按磁盘字节数或失败类型自动淘汰。
9. 收到 HTTP 429 时，采集器不清空本地选择或待传数据；按 `Retry-After`（缺失或非数字时 30 秒，封顶 300 秒）暂停上传，期间仍继续本机只读采样和本地暂存。初始心跳、读取后快状态心跳和消息/缺口上传遇到连接错误、超时、HTTP 5xx 或提交后丢回执时，都会保留队列/选择并按 `retry_until` 做同一指数退避（30→60→120→240→300 秒）；429 仍优先按 `Retry-After`。批量消息/缺口收到 400/413/422 时，采集器把该批在本地 SQLite 中标记为隔离：保留 DPAPI 加密行、不删除、不自动重试，本周期停止继续上传，后续周期继续处理未隔离批次；下一次心跳把对应房间上报为 `error` 和故障码 `upload_rejected`，隔离行仍计入本机积压。隔离只防止坏批阻塞队列，不代表数据已入库；需人工排查后备份并停止采集器，用相同配置和环境执行 `python collector.py --config <本机配置路径> --requeue-quarantine` 清除标记后再启动才会重排（该命令不清空队列）。当前没有工作台远端命令或一键恢复；沙箱内可用 `--demo --requeue-quarantine` 验证本地流程。长期限流和 5xx 仍应人工核查。
10. 采集器心跳附带每个允许群的最近尝试、读取状态（ready/waiting/error/unknown）、故障码、最近成功读屏、最近新消息、基线是否建立、本机待传数和窗口绑定模式（人工绑定/前台/异常）。故障码只使用受限短枚举（如 `binding_missing`、`window_unavailable`、`reader_exception`、`reader_error`、`not_foreground`、`no_visible_rows`、`upload_rejected`），不记录正文或异常消息；读取故障与隔离同时存在时优先上报读取故障，隔离仍保留在本机积压与日志中。服务端只保存与当前来源稳定、群目录匹配的状态，在设备或账号变化、群目录变化时清除；没有启动读取的群显示未上报。逐群健康与单群容错覆盖 QQ/微信绑定窗口读取及 Telegram/Telethon reader；Telegram 单群错误码为 `malformed_room`、`group_inaccessible`、`wrong_group_type`、`wrong_peer`、`reader_exception`。Telethon 因缺个人会话未做真机验证，当前保持关闭。
11. 服务端为选中房间签发不透明的选择代次（epoch），心跳返回；采集器存入本地状态并在新消息和读取缺口生成时写入，上传时随消息/缺口提交。房间被取消后再选、设备/账号切换或群目录变化后，旧 epoch 及缺失 epoch 的消息会被服务端拒绝（响应 `rejected`），旧或缺失 epoch 的缺口由 `gaps_rejected` 返回；采集器确认后删除对应本地行，不进入 Inbox。持续选中的房间保留原 epoch；无关加选不会使在读房间的待传批次失效。旧版本地缺口没有 epoch，会被拒绝并清理。该检查要求采集器与新服务端一起升级；旧版采集器/旧选择代次可能被拒收。
12. 单设备排他绑定：一个来源只接受当前绑定的设备 ID 和账号；其他设备/账号的心跳、消息和缺口请求返回 409，且不改变现有选群。所有者可在工作台解除设备/账号绑定；解除会在同一事务自动轮换全局采集设备令牌，清空该来源的设备、账号、群目录、选群、epoch 和健康状态并递增 version，新令牌只显示一次，旧令牌立即对所有来源失效。令牌是全局的：即使其他来源仍在采集，也必须把新令牌更新到所有采集器并重启后才能继续上报。也可单独使用“轮换采集设备令牌”按钮（不清除绑定/选择）；先手动轮换再解除会二次轮换，前一个新令牌随之失效。更换设备建议直接解除对应来源绑定，取得新令牌后用新令牌配置新设备。服务端与采集器的 `COLLECTOR_DEVICE_ID` 仍必须一致，多设备独立凭据未实现。
13. 心跳响应包含有限授权租约 `lease_seconds`（服务端默认 3600 秒，可由 `COLLECTOR_AUTH_LEASE_SECONDS` 设为 60–604800 秒）。采集器保存 DPAPI 保护的到期点，每次成功心跳续期；网络中断超过租约后停止读屏/入队，直到再次收到有效心跳。读取器在每个房间开始前和每次写入检查点/队列前检查同一截止点，单次长 OCR/UIA 读取跨过截止点时不会把新行入队。缺失或非法租约按失败关闭处理。因此采集器和新服务端需配套升级；租约限制离线捕获时长，不替代服务端的 owner 撤权、选群变更和 409 校验。
14. 绑定多窗口读取按房间隔离：某个已选群缺绑定、窗口不可用或读取抛异常时，其他健康房间继续读取；每群上报 `last_attempt`、`status` 和 `fault`，工作台显示状态和最近尝试。Telegram/Telethon reader 也按群隔离并记录同一健康结构；其断网/会话错误只记录类型，不写正文。整体 `reader_status` 在任一房间 error 时仍为 error，页面同时保留各房间状态；这还不能替代真实窗口环境下的稳定性与容量验收。
15. 所有者工作台的采集读取开关只暂停新读取，不是撤销：服务和设备保留已选群与授权代次，恢复后本地已暂存且代次仍有效的消息/缺口仍可能上传。要撤销授权，必须取消该群选择、重置设备或轮换凭据。
16. 设备入口的 409 不能一概视为凭据失效：当前服务端在设备/账号绑定冲突、采集读取暂停、未选群、游标/批次冲突等情况下都可能返回 409。采集器仅在初始心跳（无消息、无缺口）收到 409 时锁存 `source_binding_conflict`，停止读取和上传并保留本地队列，需要轮换 `COLLECTOR_TOKEN` 后重启；消息/缺口上传收到 409 时保留队列和选择、30 秒退避，由下一个心跳确认（读取暂停可恢复，游标/批次冲突需人工核查）。
