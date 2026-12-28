# 2026-12-29 Windows 采集器安装与运维脚本

## 实现

- 新增 `integrations/windows-collector/collector.ps1`，面向当前登录用户交互桌面会话：
  - `install`：显式复制运行时文件（不包含 `proxy_reader.py` 和测试）、创建独立 Python 3.12 venv 并安装 requirements、写入 `collector.install.json`（文件 SHA-256、源码提交、Python 路径）。
  - `upgrade`：从新源码目录运行，停止正在运行的采集器、替换运行时、保留 config/凭据/绑定/暂存；若原来在运行则重启。
  - `configure`：隐藏输入 token，用当前用户 DPAPI 加密写入 `collector-token.dpapi`；设备 ID、HTTPS ingest 地址和可选 CA 文件写入 `collector-settings.json`。token 不进入命令行、日志或仓库。
  - `start`：拒绝无 enabled 源的配置，检查已有匹配进程防重，设置子进程环境变量后启动，token 不进入进程命令行；启动后检查进程是否存活并写入 PID 文件。
  - `stop`：通过 PID 文件与命令行匹配均查找采集器，停止所有匹配 Python 进程，保留登录启动项。
  - `status`：显示安装、config、settings、DPAPI token 是否存在、启动项、运行 PID/会话以及日志尾部；不读取或输出 token。
  - `install-startup`/`remove-startup`：使用当前用户 Startup 文件夹快捷方式显式启用/移除登录启动；固定文件名避免重复入口；启动前要求 config、settings、token 存在。
  - `uninstall`：停止、移除启动项、删除运行时和 venv；默认保留 config、凭据、spool、bindings，只有 `-PurgeData` 才删除全部用户数据。
  - 强制拒绝 Session 0/非交互桌面执行安装、配置、启动和启动项操作。脚本本身不打开入站端口。
  - 未复制退休 `proxy_reader.py`；安装时还会清除已有副本。
- 新增 `test_ops.ps1`：使用临时目录、假采集器源码和假凭据验证安装、DPAPI 配置、启动、状态、重复启动、升级替换与重启、登录启动项、停止、卸载和 token 不泄漏；不会读写真实账号、真实 Startup 目录或生产凭证。
- README 增加本机安装/运行章节、配置和卸载数据保留说明。

## 验证

- `collector.ps1` 和 `test_ops.ps1` 均通过 PowerShell 语法解析。
- `test_ops.ps1`：`COLLECTOR_OPS_TEST_OK`。
  - 安装假源码后确认运行时存在、`proxy_reader.py` 未复制、config 和 manifest 存在；
  - configure 通过隐藏 `Read-Host` mock 验证 DPAPI 存储、settings 内容和 token 不落盘明文；
  - start 后检查子进程收到 device/endpoint/token 长度，重复 start 不改变 PID；
  - 升级替换 README、保留 config、自动重启；
  - install-startup 参数与去重、remove-startup、stop 后无残留匹配进程、从已安装脚本自卸载并保留用户数据。
- 真实源码安装到临时目录（非生产、非默认 BaseDir）：创建 Python 3.12 venv、安装 requirements、import Pillow/uiautomation/Telethon/winrt OCR 成功；未复制 `proxy_reader.py`。
- 原有 Python 测试未改：采集器 52 项、后端全套 234 项通过、1 项 PostgreSQL 行锁跳过；前端构建沿用上一轮。
- 没有真实设备凭据、真实账号、真实 QQ/微信窗口或真实启动登录会话注册。

## 未完成 / 风险

- 没有在真实测试账号上启动真实采集器；start/stop 测试使用假采集器，真实环境仍需本人登录后验证。
- 登录 Startup 快捷方式只验证了创建/参数/去重，没有实际注销/登录周期测试；启动失败时的隐藏 PowerShell 错误没有写入独立 startup 日志。
- token 使用当前用户 DPAPI；后续轮次已为 spool 队列/检查点/gap detail 和窗口绑定文件补上 DPAPI、旧纯文本迁移和队列+缺口配额（见 `2026-12-29-local-protection.md`）。config、collector-settings 仍是文本，目录 ACL 依赖用户 profile。
- 未验证升级时采集器被真实读取/上传阻塞时的中断恢复；`-PurgeData` 不可逆路径未做破坏性测试。
- 没有生产部署或 Java/后端变更；脚本尚未与工作台开关/通知队列进行真实联调。
- 自动启动不是默认行为；仍需在本人交互桌面手动验证后显式启用。