# 2026-12-28 窗口元数据组件验证

## 实现

- 新增 `integrations/windows-collector/window_targets.py`。
- 模块只通过 Win32 API 读取顶层窗口元数据：
  - HWND、进程映像路径、窗口类名、矩形、DPI；
  - visible / minimized / DWM cloaked 状态。
- 不读取窗口标题、消息正文或客户端内部数据，不激活、不置顶、不移动、不点击、不输入。
- 提供 `process_windows(executable)`（包含隐藏窗口）和 `usable_windows(executable, min_size)`（可见、非最小化、非 cloaked、达到最小尺寸）。
- 提供只打印元数据的诊断 CLI；命令行输出不含窗口标题。

## 验证

- 采集器离线测试（含新模块测试）：`Ran 23 tests ... OK`。
- 新测试覆盖：
  - 按进程路径匹配并忽略路径大小写；
  - 跳过已消失的窗口；
  - visible / minimized / cloaked / 最小尺寸过滤；
  - 元数据模块不包含 `GetWindowText*`、焦点激活或输入 API。
- 现有“collector 不激活窗口”测试已扩展到 `window_targets.py`。
- 本轮仅在实际桌面做了元数据级 smoke：
  - 当前 QQ 客户端：1 个可见、非最小化、非 cloaked 的匹配窗口；
  - 当前微信客户端：1 个可见、非最小化、非 cloaked 的匹配窗口；
  - 两者路径、类名、矩形和 DPI 可读；没有读取标题或正文内容。

## 尚未证明

- 这只是窗口元数据发现组件，不是群目录枚举或群绑定。
- 没有证明同一账号可以同时打开两个独立群窗口，也没有证明后台 UIA 或窗口级取帧能获得新的编号消息。
- 未使用告警主号进行真实内容或窗口交互测试；真实多窗口 PoC 仍等待授权测试号、2 个测试群及独立窗口环境。
- 下一阶段：在元数据组件上增加显式授权绑定、每窗口独立采样和合成回放；随后做真实双窗口 PoC。
