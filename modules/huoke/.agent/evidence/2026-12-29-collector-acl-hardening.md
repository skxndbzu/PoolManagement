# 2026-12-29 Windows 采集器目录 ACL 加固

## 问题

采集器的待传消息、状态检查点、gap 和窗口绑定已经使用当前用户 DPAPI 封装，但目录只依赖用户 profile 继承 ACL；凭证、设置、配置和默认 spool/bindings 目录没有由安装/启动脚本显式限制访问。任意同机其他本地用户如果通过 ACL 获得目录访问，仍可能读取这些文件。

## 实现

- `integrations/windows-collector/collector.ps1` 新增 `Set-CollectorAcl` 和 `Protect-CollectorAcl`：
  - 对文件禁用 ACL 继承，仅保留当前用户、`SYSTEM`（S-1-5-18）和本机 Administrators（S-1-5-32-544）的 FullControl。
  - 对目录使用 `(OI)(CI)` 当前用户/SYSTEM/Administrators ACE 并禁用继承，递归逐个处理现有目录和文件；避免同一个 `(OI)(CI)` 参数误用于文件的非预期结果。
  - 保护的敏感文件：collector.json（或自定义 ConfigPath）、collector-settings.json、collector-token.dpapi、collector.pid、install manifest、collector 日志及 `.prev` 日志。
  - 在 install / start 时保护默认 BaseDir 下的 `spool` 和 `bindings` 目录（不存在时创建）；在 configure 时只保护凭证/设置等文件，避免在运行中修改数据目录。
  - 自定义 BaseDir 下若已存在 `spool`/`bindings` 也会被保护；但 Python 当前固定使用 `%LOCALAPPDATA%\PoolGuardCollector` 作为实际数据根，因此非默认 BaseDir、自定义 `COLLECTOR_BINDINGS_DIR` 的实际路径不在自动覆盖内，需额外核查。
  - ACL 命令失败会使 install/configure/start 直接失败，避免装作已加固。
- DPAPI 仍保持：token 文件为当前用户 DPAPI；spool 正文、状态、gap detail 和绑定文件仍按原方式封装。
- `integrations/windows-collector/test_ops.ps1` 增加 ACL 断言：创建临时 BaseDir/spool sentinel，安装后验证 collector.json、manifest、spool 内哨兵文件禁用继承且保留当前用户 ACE；configure 后验证 token/settings。测试使用自定义临时 BaseDir，不修改真实默认数据目录。

## 验证

- `powershell -NoProfile -File integrations\windows-collector\test_ops.ps1 -PythonExe <venv python>`：**COLLECTOR_OPS_TEST_OK**（exit 0）。
- 先用独立临时树验证了 icacls 两阶段策略：目录递归使用 `(OI)(CI)`，文件单独使用 `F`；之前只按 `/T` 对文件套 `(OI)(CI)` 的尝试会造成当前用户无法读取，已纠正并验证当前用户仍可读取/删除。
- 本轮未改 DPAPI 或配额；未改真实 spool/bindings/config，生产未变更。

## 边界

- 房间/消息 ID 列与 config/settings 内容仍为明文（由 ACL 和 DPAPI 的边界保护，不是内容加密）。
- 自定义绑定目录、非默认 BaseDir 下 Python 默认数据路径没有自动 ACL 覆盖。
- 未做真实多用户登录测试；当前验证为本机当前用户下的离线 ACL 断言。
