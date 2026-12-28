# 2026-12-29 采集器本地 DPAPI 与暂存配额

## 实现

- 新增 `local_protection.py`：使用 Windows DPAPI 当前用户作用域封装/解封数据，带应用专用 entropy；不可用时失败，不在 Linux/其他平台静默降级。
- SQLite Spool：
  - `state` 值（包括 `last:<room>` 原文检查点）、`queue.payload`、`gaps.detail` 写入前用当前用户 DPAPI 封装，读取时解封；旧纯文本行在打开时迁移加密，并执行 `VACUUM`。
  - 队列+缺口默认合计上限 5000 条，可用 `COLLECTOR_MAX_PENDING` 设置（1–100000）。达到上限时抛出安全的 `LocalError("local spool queue/gap quota reached")`，采集器停止新增读取、上报读取错误，待上传清空后恢复；`cycle` 只打印受控的本地错误文本，不输出群内容。
  - 已确认的队列项/缺口仍删除；SQLite `secure_delete=ON`；没有活跃上传时保留 spool，不自动删除历史。
  - 房间/消息 ID 列、时间、原因仍为 SQLite 元数据，不在 DPAPI 封装范围内。
- 窗口绑定：
  - 绑定 JSON 整文件使用当前用户 DPAPI 封装；保存仍为原子替换。
  - 旧纯文本绑定文件仍可读取，校验通过后自动改写为 DPAPI 封装；改为失败会返回 BindingError 而不静默降级。
- `collector.ps1` 运行时清单加入 `local_protection.py`；`test_ops.ps1` 的假源码也同步包含该文件。
- README 和模块文档更新了本地保护、旧数据迁移、配额和未覆盖范围，删除了“正文明文暂存”的旧描述。

## 验证

- 采集器离线测试：**58 项通过**（此前 52 项 + 6 项 DPAPI/spool/绑定测试）。
  - DPAPI round-trip、错误 entropy、篡改检测、旧纯文本 envelope。
  - spool 队列/state/gap 原始列均为 DPAPI 封装且不含敏感正文；旧纯文本行重新打开后迁移并解封。
  - 队列配额达到后拒绝新增读取，ack 后可继续。
  - 窗口绑定密封保存、旧明文绑定读取后自动加密。
- `test_ops.ps1`：**COLLECTOR_OPS_TEST_OK**（安装、DPAPI configure、启动、状态、重复启动、升级、启动项、停止、卸载；新增 `local_protection.py` 运行时文件后可安装）。
- 真实源码临时安装（`-PythonPath`、`-SkipDependencies`）确认 `local_protection.py` 被复制、`proxy_reader.py` 和测试文件未被复制。
- 后端测试未改：上一轮后端 234 项通过、1 项 PostgreSQL 行锁跳过；前端本轮未改。

## 未完成 / 风险

- DPAPI 仅覆盖消息队列/检查点/gap detail、窗口绑定和 token；config、collector-settings、SQLite 的房间/消息 ID/时间/原因仍为明文元数据。
- 没有显式设置/验证目录 ACL，依赖 `%LOCALAPPDATA%` 用户 profile 的 Windows ACL；没有针对磁盘字节数的独立配额和失败类型清理策略。
- 不能防止同一 Windows 用户会话内被已授权进程读取；没有密钥轮换、旧绑定删除或全局清空流程。
- 旧绑定迁移失败会阻止该平台读取，需要重新绑定；无 GUI 迁移提示。
- 没有真实账号/真实 spool 数据上的迁移或长时间验证；DPAPI 仅在本机 Windows 用户环境测试。
- 没有存储引擎 WAL/备份恢复测试；没有真实 60 分钟双窗口测试或生产发布。