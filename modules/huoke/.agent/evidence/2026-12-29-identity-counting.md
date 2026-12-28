# 2026-12-29 未核实发言者与客户统计纠正

## 实现

- `/api/groups` 只在具有稳定账号 ID 的平台上统计稳定客户；当前稳定平台集合为 `telegram_reader`，QQ/WeChat 的昵称和 OCR 文本不计入客户数。
- 新增 `unverified_leads` 计数；每条线索增加 `sender_verified` 布尔值。
- `pack_messages` 对未核实平台使用消息 key 作为发言者边界，避免同一昵称或统一未知标签的消息被模型合并为同一个发言者；Telegram 群读仍使用真实 sender ID。
- 工作台：
  - 标题从“全部候选客户”改为“全部候选发言”，显示稳定身份人数和身份未核实条数。
  - 未核实来源不显示伪稳定身份哈希，改为“身份未核实”。
  - 说明 QQ 昵称和 WeChat OCR 文本不作为唯一客户身份。
- 没有修改已有 Inbox/Lead 数据；本次只改变统计和提示词打包的语义。

## 验证

- `tests/test_groups.py`：**29 项通过**。
  - 新增：QQ 相同昵称的两条消息在模型打包中使用不同 speaker，Telegram 相同稳定 sender 仍合并为同一 speaker；
  - 新增：QQ/WeChat 线索不计入稳定客户，Telegram 真实 sender 去重计入；`unverified_leads` 与 `sender_verified` 正确。
- 后端定向测试：**72 项通过**。
- 后端完整测试：**233 项通过，1 项 PostgreSQL 行锁测试跳过**。
- 前端 `tsc --noEmit && vite build`（`HUOKE_UI_BASE=/huoke/`）通过。

## 未完成 / 风险

- 这不等于解决了 QQ/微信真实发言人识别：当前 WeChat 仍按 OCR 行输出、不识别群成员昵称，QQ 仍只有显示昵称；真实身份需要气泡分组、头像/昵称关联和更多群特征。
- 未核实消息在 AI 打包中逐条作为独立 speaker，因此同一真实用户的多条消息不会被模型当作同一人上下文；这是为避免错误合并而做的保守取舍。
- 没有真实测试账号、真实群聊或真机验证；没有浏览器 1440/390 截图证据。
- 稳定客户数在 QQ/WeChat 主链上会为 0，直到有可验证的用户标识来源，这是预期行为，但需要工作台继续明确说明。
- 未实现每群绑定/读屏健康、WeChat 气泡解析、提示词历史和真实 provider/Telegram 端到端。
