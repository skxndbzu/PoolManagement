# 2026-12-28 按窗口读取组件与合成双窗口验证

## 实现

- `readers.py` 新增：
  - `read_qq_target(target, source, spool, rooms)`：按调用方提供的已确认 QQ HWND 读取，不要求前台窗口，不在读取前切换窗口。读取前后核对目标窗口元数据（进程路径、类名、矩形、DPI、visible/minimized/cloaked）以及群标题。
  - `read_wechat_target(target, source, spool, rooms)`：按已确认微信 HWND 截取该窗口当前可见区域的像素，不要求前台；不调用 PrintWindow 或 Windows.Graphics.Capture。标题、正文、遮挡保护来自同一帧；读取前后复核目标窗口与遮挡状态。
  - `read_window_target(source, spool, selected, target)`：QQ/微信按目标的只读分派。
  - 抽出 `_wechat_frame_parse` 供现有前台路径和新窗口路径共用，未改变前台路径语义。
  - `_target_current` 只核对窗口元数据，不读取正文；`_qq_window_root` 仅按 HWND 取 UIA 根。
- 新增 `test_window_readers.py`，使用合成的 QQ UIA 根、微信截图帧和 OCR 结果；未访问真实客户端或桌面像素。

## 验证

- 采集器离线测试：**36 项通过**（退出码 0）。
- 新增测试覆盖：
  - 合成 QQ、微信各 2 个授权窗口，先后各读两轮，新增内容分别落到不同 room，未串群；
  - 新路径不调用 `foreground`；
  - QQ 未列入 allowlist 的标题不打开消息 pane；
  - QQ 读取期间窗口矩形变化时不提交任何事件；
  - 微信错误标题不读取正文；
  - 目标窗口尺寸、标题、元数据与截图/OCR 失败时按等待处理。

## 尚未完成

- 没有真实账号、真实客户端或真实窗口验证；合成测试不能证明 QQ 后台 UIA 或微信后台帧获取在实际版本上可更新。
- 没有“人工确认窗口绑定”的持久化记录、窗口重建/重登识别、账号核验和同名冲突处理；低层函数严格依赖上层只传入已确认目标。
- `read()` 默认仍走原来前台单窗路径，新的多窗口路径尚未启用，也未改变设备协议。
- 微信当前只抓取可见且无遮挡的屏幕区域；最小化/被遮挡时不抓取。PrintWindow、Windows.Graphics.Capture、DPI 变化、RDP 断开和恢复尚未评估/实测。
- 微信气泡分组、昵称/引用/本人气泡分离尚未开始。
