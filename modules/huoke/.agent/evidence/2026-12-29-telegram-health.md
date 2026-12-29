# 2026-12-29 Telegram 逐群健康与单群隔离

- 修改 `integrations/windows-collector/readers.py` 的 `read_telegram`：每个房间独立 `try/except`，一个群 ID 格式错误、实体不可访问、类型不符、peer 不符或读取异常不再阻断后续群。
- 每群通过 `_record_room_health` 写入 `ready` 或 `error`，错误 fault 受限为 `malformed_room`、`group_inaccessible`、`wrong_group_type`、`wrong_peer`、`reader_exception`；异常日志只写平台、房间 ID 和异常类型，不写异常文本或消息正文。
- 保留有限租约：入口、每个房间前、实体查询后、消息读取后及健康写入前检查截止点；到期停止，不写数据/健康。
- 新增 `test_telegram_reader.py` 6 项离线测试，使用伪造 Telethon 模块/会话；覆盖首群失败仍有后续群成功、逐群健康与 `last_attempt`、异常文本不泄露、租约到期与跨群租约停止。
- 结果：采集器完整离线套件 **89 tests OK**（Python 3.12 venv，本机）。Telethon 未安装，未验证真实会话/网络/群消息；Telethon 保持关闭。
- 已知文档/UI 跟进：README 与主文档的“Telegram 尚未接入逐群健康”需要更新；工作台 `roomFaultLabel` 需要映射新增 fault 码（由总体集成处理）。