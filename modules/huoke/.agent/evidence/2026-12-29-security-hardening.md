# 2026-12-29 三 agent 审查与安全加固

## 审查来源

按目标要求并行运行三个只读 agent：

1. Java 预览阻塞调查（见 `2026-12-29-java-preview-baseline.md`）。
2. 安全/正确性审查：群读取开关、逐群健康/隔离、有限租约、选择/缺口 epoch、提示词迁移、通知 unknown 处理。
3. 验收审计：对 `acquisition-tasks.md`、`state.json`、`docs/huoke-module.md`、发布清单与证据索引逐项核对。

本轮没有删除测试、降低门槛、调用新 provider 或修改生产配置。

## 安全审查发现与处理

| 级别 | 发现 | 处理 |
| --- | --- | --- |
| 中 | 采集器只在读取周期开始前检查租约；长 UIA/OCR 或多房间循环可在租约到期后继续读取并写入本地队列 | 已修复。`cycle` 把本轮不可变截止点放在 spool 上；读取器在 `read()` 入口、每房间开始前和每个检查点/队列写入前检查；`desktop_delta` 拒绝到期后的基线、缺口和消息写入；绑定窗口循环在到期时停止并返回 waiting。 |
| 中 | Telegram/Telethon reader 没有逐群健康上报与单群异常隔离，单个群失败会阻断后续群 | 本轮未实现远端 Telethon 读取增强（当前缺会话、保持关闭）；已在主文档和采集器 README 明确该限制，避免把它算作已完成的逐群能力。 |
| 低 | 提示词迁移工具只捕获 `OperationalError`，PostgreSQL 缺 `prompt_revisions` 时可能裸异常；dry-run 不检查表 | 已修复。迁移 CLI 在任何模式都检查 `prompt_revisions` 表；捕获 SQLAlchemy `OperationalError`/`ProgrammingError`；缺表时返回 2；新增测试覆盖缺表 dry-run/apply。 |
| 低 | 消息/缺口回执中的 `rejected`/`gaps_rejected` 未要求唯一，重复 ID 可在总数算术成立时让客户端确认并删除未实际识别的本地行 | 已修复。回执中的 ID 必须属于本批、唯一且类型正确；重复拒绝 ID 不再通过确认。新增消息与缺口的重复拒绝回执测试。 |
| 说明 | 采集阅读“暂停”不是撤销；恢复后有效 epoch 的本地待传仍可上传 | 已在 docs、采集器 README 和工作台说明中写明；真正撤权需取消选择、重置设备或轮换凭据。 |
| 说明 | 租约是客户端控件；服务端未按观察时间拒绝上传 | 保留为设计限制；服务端仍依赖 owner 的选群/epoch/设备绑定与 409。未假装租约等同服务端撤权。 |

安全审查同时确认：服务端 `read` 门禁、epoch 拒绝、v6→v7 迁移的锁/哈希/历史保护、通知 5xx/timeout unknown 不重发、采集器只记录异常类型不记录正文等路径基本正确。

## 本轮验证

- 采集器离线测试：**76 passed**（新增租约、回执等回归）。
- 后端全套：**253 passed, 1 skipped**（SQLite；PostgreSQL row-lock 用例因未设置测试库跳过）。
- `pytest tests/test_prompt_migration.py -q`：4 passed。
- 前端：`HUOKE_UI_BASE=/huoke/ npm run build` 通过；Chromium fixtures 在 1440、390 像素通过，包含“暂停不是撤销”断言。
- Nginx 烟测：见 `2026-12-29-nginx-route-smoke.md`（隔离 `nginx:1.22.1` + mock 上游；不是实际生产 SSO 验收）。
- 生产环境未修改；本轮未重新调用 provider，也未发送 Telegram/微信/QQ 外发。

## 仍未做

- Telegram 读取的逐群健康/单群隔离与 Telethon 真机验证；缺会话，保持关闭。
- 409 在途请求清理/告警、凭据轮换自动化、坏批次/5xx 待裁路径、真实长时间断网/租约和真实窗口耗时。
- 真实 Java/Tower SSO、生产 Nginx 应用、生产备份/迁移/还原、prompt v7 生产迁移、真实 Telegram 投递与本人确认、真实双窗口 60 分钟、24 小时观察。
