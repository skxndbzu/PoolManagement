# 完整邮箱显示发布记录

## 改动

- CPR 同步保存完整邮箱；sub2api 优先使用上游邮箱字段、credentials.email、extra.email，没有邮箱时保留完整账号名称。
- 现有 `email_masked` 数据库字段名保留兼容，内容改为完整邮箱；同步后账号池、概览、模型配置、复检、检测结果及告警共享完整邮箱。
- 删除账号名称的省略号样式，长邮箱换行显示；弹窗、答题结果和告警表格也支持长邮箱换行。
- 检测历史搜索提示改为完整邮箱。历史告警和通知页面读取时，用当前账号目录补全匹配的旧脱敏邮箱，原始历史记录保持不变。
- 新通知标题保留完整邮箱；V13 将 alert_deliveries.subject 扩展为 VARCHAR(512)。

升级后需点击“同步账号”或等待定时检测的账号同步，才能更新原来已保存的脱敏邮箱。上游已移除或不提供完整邮箱的账号无法从脱敏文本反推。

## 验证

- Java 17，`mvn -f backend/pom.xml -Prelease package`：48 项测试全部通过。
- 新增验证 sub2api 邮箱与名称回退、旧账号重新同步后的目录和告警展示、历史快照不被改写、长邮箱通知标题不截断。
- 本机 WSL PostgreSQL 16 独立临时数据库执行 V1–V13 通过，确认 subject 长度为 512，验证后删除临时数据库。
- 打包 JAR 本机 demo 启动健康检查 UP；登录并同步模拟账号后 API 返回完整邮箱，静态 CSS 包含长邮箱换行规则，随后关闭验证进程。
- app.js、alerts.js 语法检查通过。
- 发布 JAR 配置与无开发机凭据的 release 配置一致。

## 构建产物

- `D:/Project/poolManagement/backend/target/poolguard.jar`
- SHA-256：`e3c9def3c59d51a719c201e0bad08ed0ff1d3b9ebdfcfda59325fb9f4417ddff`
- 目标位置：`64.32.22.221:/root/poolGuard/poolguard.jar`

上传尚未完成：2026-10-08 00:43–00:47 北京时间，多次 SSH 已建立 TCP 连接，但在服务器版本握手阶段超时，另有一次被服务器关闭。未通过认证，未写入服务器文件、未改配置或重启服务。
