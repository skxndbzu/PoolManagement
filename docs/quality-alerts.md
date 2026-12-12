# 稳定性统计与告警

> V12 更新：告警汇总采用持久化待处理任务，未恢复事件不会因保存配置消失；新增可用性/过期事件和窗口可达性提示，见[当前操作规则](core-operations.md)。仅诊断和试运行题不计入质量统计。

PoolGuard 对所有已接入且可执行文字答题的项目统一统计。维度是项目、账号／渠道、模型；不额外调用上游模型，也不改变原有自动禁用和恢复规则。

## 使用

进入左侧“稳定性与告警”：

1. 在“告警规则与通知”选择全局、项目或账号／渠道范围，填写规则并保存。
2. 勾选邮件通知并填写收件人。配置 SMTP 后，用“发送测试邮件”验证，随后在“事件与发送记录”确认结果。
3. 查看模型稳定性、告警事件、失败证据。支持按对象和模型静音，以及下载最近最多 1000 轮检测证据。

规则优先级为账号／渠道 > 项目 > 全局。专属规则是完整覆盖，不是逐字段继承；删除后重新沿用上级规则。默认开启站内告警，邮件和 Webhook 默认关闭，避免未配置连接时发起通知。

## 默认口径

| 参数 | 默认值 |
| --- | --- |
| 有效样本 X | 20 |
| 失败阈值 Y | 3 |
| 最长统计跨度 | 24 小时 |
| 样本来源 | 定时检测，包含自动隔离期间的定时复检 |
| 手动检测 | 默认不计入；打开选项后包含参与管控的立即检测和全量单对象复检，排除仅诊断 |
| 重复提醒 | 至少间隔 60 分钟，且出现尚未提醒过的新失败 |
| 告警恢复 | 窗口仍满 X 次、失败次数 ≤1、最近连续 3 次检测通过 |
| 外部通知 | 按同一对象同一轮合并多个模型；邮件按收件人分别投递 |

一个模型完成全部适用正式题目才是一轮有效检测：全部通过为 PASS，无接口异常且有答错为 FAIL。有接口异常、缺题或中断为 ERROR，不计入 X 或 Y，并打断告警恢复所需的连续通过次数。一轮多题答错仍只计一次 FAIL。标准答案、题目、模型或匹配规则改变后使用新题库版本，旧数据仍可导出。

仅使用功能上线后的新汇总，不从旧的全批次成功／失败标志推断质量。答题质量与启停写回分开：即使禁用请求失败，已经完整完成的模型答题仍记为质量 FAIL；启停失败仍在原检测记录中显示。

窗口不足 X 次只显示“样本不足”。统计时间跨度限制不会删除历史数据；旧样本过期或没有新数据不能触发“稳定性恢复”。账号／渠道恢复启用不会清空统计。更改告警规则后重新评估告警状态，下一次符合来源要求的检测完成时应用，不发送虚假的恢复通知。

质量阈值告警之外，V12 增加独立的可用性、数据过期及启停写回异常事件。ERROR 不计入质量失败率，连续异常和长期未有效检测通过独立事件提示。

## SMTP 配置

在“系统设置 → 邮件与通知（SMTP）”配置主机、端口、用户名、授权码、发件地址、加密方式和强制 AUTH LOGIN。保存后立即用于后续发送，无需重启；在“稳定性与告警 → 通知连接”发送测试邮件，并在规则中设置收件人。

密码留空保留已有凭据，勾选“清除已保存的密码”可清除。更换主机、端口、用户名或加密方式必须重新输入密码或清除，避免旧凭据被发送到新服务。密码通过 AES-GCM 加密保存，接口只返回是否已配置，不返回密码或密文；加密密钥默认在服务工作目录 `data/smtp.key`，可用 `poolguard.credentials.smtp-key-file` 指定。迁移服务时须同时迁移该密钥文件。

未在线保存时仍读取 `application.yml` 的 `poolguard.notifications`，支持环境变量占位符；在线保存后数据库配置优先。以下为服务器配置示例，修改文件需重启：

```yaml
poolguard:
  notifications:
    worker-enabled: true
    public-url: https://poolguard.example.com
    smtp:
      enabled: true
      host: smtp.example.com
      port: 587
      username: sender@example.com
      password: "<邮箱提供的 SMTP 授权码>"
      from: sender@example.com
      security: STARTTLS
      force-login: false
    webhook:
      enabled: false
      url: ""
      token: ""
```

- `STARTTLS` 通常使用 587，必须成功升级为 TLS；`SSL` 通常使用 465，连接时直接使用 TLS。始终验证服务器证书与主机名。
- `NONE` 用于不需要账号认证的邮件中继；不允许在该模式下发送 SMTP 账号密码。
- `from` 留空时使用 `username`，也可单独设置发件地址。授权码或密码填写在 password。
- 默认协商 PLAIN、LOGIN、NTLM；服务商要求 LOGIN 时设置 force-login=true。未实现 OAuth2 邮箱登录。
- 每个收件人独立投递，避免其他收件人地址暴露以及部分收件失败时重复给所有人发送。
- `public-url` 是邮件中的访问地址；跨机器收信时填写实际可访问地址，不能使用收件人电脑无法访问的 localhost。
- `worker-enabled=false` 暂停外部发送；站内统计和事件照常记录。演示模式默认暂停发送。
- 页面“SMTP 已配置”仅表示必需配置存在；以测试邮件发送记录和实际收件情况验证可达性。

参考了 New API 的 `common/email.go`、`common/email_ntlm_auth.go` 中的 SSL／STARTTLS、独立发件地址及认证方式。在 Java 项目中采用 [Spring Mail](https://docs.spring.io/spring-boot/3.4/reference/io/email.html) 和 [Angus SMTP](https://eclipse-ee4j.github.io/angus-mail/docs/api/org.eclipse.angus.mail/org/eclipse/angus/mail/smtp/package-summary.html)，设置连接、读写超时，未复制跳过证书校验的选项。

## Webhook

在后端配置固定 URL 和可选 Bearer token，然后在告警规则中开启。发送 UTF-8 JSON：

```json
{"id":"通知UUID","title":"[PoolGuard] 稳定性告警","text":"告警详情","createdAt":"ISO时间"}
```

`Idempotency-Key` 请求头与 id 相同，接收端可以据此去重。只将 HTTP 2xx 视为成功，不自动跟随重定向。这是通用 HTTP Webhook 格式，不等同于直接适配所有聊天软件机器人。

## 去重、静音和可靠性

首次达到阈值产生 OPEN 事件；持续超标只更新统计，满足冷却间隔且有新失败才产生 REMINDER；满足恢复规则才产生 RECOVERY。同一对象一轮内多个模型合并为通知，详情保留各模型结果。

样本唯一键为批次、对象和模型；重复处理同一轮不会重复计数或重复入队。汇总、告警状态、事件和通知任务在同一数据库事务提交，通知发送在事务外执行。通过数据库锁领取任务，支持多个 PoolGuard 实例共享数据库；发送中断超过 2 分钟后可重新领取。

失败后等待 1、2、4、8 分钟重试，共最多 5 次；最终失败在页面中保留，可人工重新发送。邮件复用 Message-ID，Webhook 复用幂等键。网络中断时无法保证邮件恰好一次送达，SMTP 接收成功后进程中断仍可能重发；“服务端已接收”也不等于已进入收件箱。

静音按对象和模型设置，期间仍生成站内事件并执行原有自动管控。静音操作会取消该对象尚未开始发送的合并通知；已开始发送的任务可能送达。取消静音后在后续新检测中按提醒条件判断，不补发整个静音期间的历史。关闭通知规则时，待发送任务会被取消。

不保存上游 Key 或 SMTP 凭据到邮件证据。默认保留近期失败题目、标准答案和实际回答摘要；通知和导出供已认证管理员查看。

## 接口与存储

所有 `/api/alerts/**` 接口要求现有管理员 Bearer 会话。

- GET /api/alerts：模型统计、规则和通知连接状态（无凭据）
- PUT /api/alerts/rules?scope=global：保存规则；scope 也支持 project:项目代码、account:对象UUID
- DELETE /api/alerts/rules?scope=...：删除专属规则
- GET /api/alerts/events、GET /api/alerts/deliveries：分页事件、发送记录
- POST /api/alerts/mute?accountId=...&model=...：设置静音小时数；0 表示取消
- GET /api/alerts/evidence?accountId=...&model=...：最近最多 1000 轮证据
- POST /api/alerts/test：发送测试邮件或 Webhook（每分钟最多一次）
- POST /api/alerts/deliveries/{id}/retry：重新发送最终失败的通知

V11 迁移新增 alert_rules、quality_samples、alert_states、alert_events、alert_deliveries。历史不依赖 Redis，正常重启不会清空统计或通知队列；演示模式的内存数据库仍会随重启清空。

## 验证记录（2026-10-02）

- `mvn test package`：25 项通过，包含既有 19 项回归与当时的 6 项告警测试；补充已移除对象的统计展示测试后，`mvn -Dtest=AlertLifecycleTest package` 的 7 项告警测试全部通过，并生成最新 JAR。
- 覆盖按模型汇总、多题只计一轮、异常排除、手动检测来源、窗口触发、提醒冷却、恢复条件、规则继承、题库变更、去重、静音、通知合并、鉴权及凭据不外泄。
- 通知测试使用本地 SMTP 接收器和 HTTP Webhook 接收器，验证 UTF-8 邮件、稳定 Message-ID／幂等键、STARTTLS 不可用时拒绝发送、失败退避、重试上限、人工重试及中断任务重领。
- PostgreSQL 16.15：独立测试库从 V10 升级到 V11；全新测试库完成 V1—V11；重启确认无需重复迁移，Hibernate 结构校验通过。
- 在真实后端进程中通过页面入队测试邮件，停止进程再启动，原任务从 PENDING 变为 SENT；本地 SMTP 接收器收到对应邮件，页面规则和发送历史保持一致。
- 页面验证了左侧入口、模型列表、规则编辑与继承、发送记录；浏览器无 JavaScript 错误。验证截图位于 `backend/.runtime/alerts-delivery-proof.png`。

这些验证使用隔离数据库和本地通知接收器，没有调用真实上游模型或调整生产渠道启停。尚未提供实际邮箱的 SMTP 配置，因此真实服务商认证、TLS 连接及最终收件仍需配置后使用页面测试邮件验证。
