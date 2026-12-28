# 2026-12-29 P1 本人通知通道评估与工作台待确认计数

## 官方能力核对

只查阅官方文档/官方社区，未使用第三方 SDK 文档作为依据；没有申请新账号、登录个人 QQ/微信或实现自动发送。

- QQ 机器人官方文档：机器人在 QQ 单聊/群聊/频道收发消息；单聊目标是机器人场景的用户 `openid`，主动消息受用户开关和频控限制。该能力是独立 QQ Bot 账号通道，不是用户个人 QQ 账号向「我的电脑」自聊。
  - https://bot.q.qq.com/wiki/develop/api-v2/server-inter/message/overview.html
- 微信服务号模板消息：仅用于认证服务号向用户发送符合场景的服务通知，有认证、类目、模板和频控限制；不是个人微信账号消息接口。
  - https://developers.weixin.qq.com/doc/service/guide/product/template_message/Template_Message_Interface
- 企业微信应用消息：`touser` 为企业成员 ID；官方社区答复也说明不能将外部联系人 ID 作为该接口接收人。它不是个人微信「文件传输助手」。
  - https://developer.work.weixin.qq.com/document/path/90372
  - https://developer.work.weixin.qq.com/community/question/detail?content_id=16808471926115455893
- 在上述官方开放能力中未找到向个人 QQ「我的电脑」/微信「文件传输助手」仅发给本人、可验证且符合不自动发送个人账号要求的接口。个人微信/QQ 非官方协议、输入框写入、键鼠自动化或自聊代发均未采用。

## 结论与实现

- QQ「我的电脑」、微信「文件传输助手」：**未启用**，不提供模拟适配器，不以 QQ Bot、微信服务号、Telegram 或其他通道替代计数。
- 若所有者以后明确选择官方 QQ Bot 私聊或服务号模板/订阅通知，那是需另行授权、认证、目标绑定与用途约束的独立通道；本轮不实现。
- 工作台新增 `待本人确认` 计数：仅统计 `kind=lead`、状态 `sent`（有 `accepted_at`）且 `confirmed_at` 为空的通知；API `notifications.unconfirmed` 与 GroupInbox 显示已接通。它只是平台已接受但本人未确认的工作台计数，不代表本人已读或确认收到。
- 工作台显示 QQ/微信自聊未启用和桌面提醒未启用的说明；采集器仍保持零发送。
- Telegram Bot 官方私聊是 P0 独立通道，未因 P1 评估改变；Telethon 个人会话群读取仍未启用，不能作为通知替代。

## 验证

- 后端 `test_groups.py`：**30 passed**，包含待确认计数在发送后为 1、确认后为 0 的断言。
- 后端全量：**248 passed, 1 skipped**。
- 前端生产构建通过。
- Chromium fixture 在 Vite `/huoke/` + Chrome 的 1440/390 通过，校验 `待本人确认 1`、QQ 自聊禁用说明并保持无错误/无写入；dev server 已停止。
- 未改变真实通知发送、模型或采集逻辑；无生产变更。

## 仍未完成

- 真实 Telegram Bot 私聊投递、平台接受与本人确认 E2E 未做；工作台确认按钮仅在 fixture 验收。
- 无真实 QQ/微信官方自聊通道；没有桌面提醒实现。
- 真实群聊读取、真实 provider 评估、生产发布和 24 小时观察仍未完成。