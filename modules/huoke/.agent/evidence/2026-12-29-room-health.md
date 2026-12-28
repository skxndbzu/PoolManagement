# 2026-12-29 逐房间读取健康与故障隔离

## 实现

- 采集器 reader：
  - 每个已选房间记录 `room_health:<room>`（DPAPI 状态）：`status`（ready/waiting/error）、`fault` 受限短码、`at` 最近尝试时间。
  - 绑定多窗口按房间读取：某房间缺绑定、目标窗口不可用或读取异常时，不阻塞其他健康房间；整体状态在任一房间 error 时仍为 error。
  - 修复了绑定模式的一个窗口故障会让整个 reader 立即停止的问题；每个窗口自己校验目标元数据和读取异常。
  - 异常日志只写平台、房间 ID 和异常类型，不写异常消息；没有记录正文或截图。
  - 前台单群模式也写入每群状态：非前台房间标记 `waiting/not_foreground`，当前窗口按结果标记；未看到消息行时使用 `no_visible_rows`。
- 心跳 health：
  - 每群新增 `last_attempt`、`status`、`fault`；服务端 `RoomHealth` 校验状态枚举和故障码格式。
  - 缺失旧字段时默认 unknown/空故障，旧采集器的 health 仍可解析。
- 工作台：
  - 每群显示读取状态、故障和最近尝试；映射 `binding_missing`、`window_unavailable`、`reader_exception`、`reader_error`、`not_ready`、`not_foreground`、`no_visible_rows`、`invalid_reader_status`。
  - Chromium fixture 新增一个健康房间（可读）和一个故障房间（读取异常/窗口未绑定），1440/390 均验证且无横向溢出。

## 验证

- 采集器全套：**71 passed**。
  - 新增：缺绑定不阻塞健康房间、不可用窗口不阻塞健康房间、单房间 reader 异常被隔离且日志不含异常消息。
  - 健康负载断言包含 `last_attempt/status/fault`。
- 后端 `pytest tests/test_group_ingest.py -q`：**17 passed**；全量 **248 passed, 1 skipped**。
  - 新增 health 状态/故障码非法值拒绝与字段透传断言。
- 前端生产构建通过。
- `tests/check-huoke-ui.py` 在 Vite base `/huoke/` + Chrome 通过（1440/390 fixtures），输出包含 group inbox 检查；dev server 已停止。
- 未改 AI/通知开关、epoch 或泄漏相关逻辑。

## 限制

- 当前状态和故障是合成窗口/合成 UIA/OCR fixture 测试，无真实 QQ/微信账号、真实窗口或 60 分钟多群观察；读取耗时、帧新鲜度和实际故障率仍需真机数据。
- `status=ready` 仅表示该次 reader 返回可用，不等于收到新消息；最近新消息另有时间字段。
- 整体 reader_status 为 error 时仍可能已有其他房间成功读取；服务端仍按原状态上报。页面区分显示但不声称全局成功。
- 不能解决当前基线缺少 `workspace.js`/`workspace.css` 导致的 Java 本地预览阻塞。