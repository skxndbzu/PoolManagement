# SMTP 在线配置

系统设置提供“邮件与通知（SMTP）”入口，配置启用、主机、端口、用户名、密码/授权码、发件邮箱、STARTTLS/SSL/NONE 和强制 AUTH LOGIN。保存后立即供后续邮件使用；告警页面原有测试邮件和收件人规则保持可用。保留 TLS 证书验证，NONE 仅支持无认证中继。

`GET/PUT /api/settings/smtp` 需要登录；查询和保存响应不包含密码或密文。空密码保留原值，显式清除可移除凭据。改变主机、端口、用户名或传输安全设置时，不允许将旧凭据静默带到新配置。配置存于现有 app_settings，密码 AES-GCM 加密，默认密钥文件 data/smtp.key（Linux 创建权限 0600）。无需数据库迁移；在线配置优先，未保存时沿用服务器配置。

验证：`node --check app.js`、`node --check alerts.js`；Java 21 执行 `mvn -f backend/pom.xml -Prelease -Dtest=SmtpConfigTest,AlertLifecycleTest,ProjectConnectionTest test`，13 项通过。包含匿名访问拒绝、凭据不回显和不明文入库、空密码保留、清除、重建服务后读取、输入校验及配置切换后本地 SMTP 实际接收邮件。未发送真实邮件。

发布包 SHA-256：`e273d3de694cd7de155daa29f8303bffb1556c395f88adcca83c07f68da60d4f`。

已于北京时间 2026-11-19 22:28 部署到 `/root/poolGuard/poolguard.jar` 并重启，未备份旧包。无需数据库迁移，健康检查 UP；外网页面资源含 SMTP 配置入口。线上匿名接口返回 401，已认证查询成功且不含密码或密文字段，目前沿用 SERVER 配置。未代填截图中的邮箱或发送真实邮件。
