# New API 自动停用后的监测恢复

PoolGuard 保留 New API 原始状态：1 启用、2 人工停用、3 自动停用。原本参与监测的渠道被上游自动停用后，记录 `UPSTREAM_AUTO` 暂停原因；上游恢复启用后恢复监测、重置连续计数并等待下一轮检测。同步过程不调用模型，不修改上游启停。

人工暂停、人工停用、回执冲突及来源不明的旧暂停不会自动解除。上游自动停用期间再次发生人工停用会取消自动恢复监测资格。PoolGuard 自己持有的隔离回执继续交给原检测流程核对、复检和恢复。

自动巡检开启时，每分钟尝试同步一次 New API 状态；检测批次或连接管理操作持锁时跳过，批次开始时仍照常同步。关闭自动巡检也关闭此状态轮询。此轮询不改变检测周期，不立即发起模型检测。

V15 新增 `pause_cause`、`upstream_status`。旧版未区分上游停用来源，迁移将不确定的暂停标为 `LEGACY`，不会依据当前已启用状态猜测恢复权限；这些记录需用户确认后点击“只恢复监测”。迁移同时更正 New API 记录中的 CPR 文案，页面对相同暂停原因与失败原因仅显示一次。

验证：Java 21 构建，31 项定向回归测试通过，覆盖同步恢复、人工/冲突/旧暂停保护、隔离所有权、定时互斥、New API 实际适配器对模拟 HTTP 服务的状态解析与冲突处理，以及既有 CPR、排序和安全操作。JavaScript 语法检查通过。V15 在服务器 PostgreSQL 临时表中以现有 70 条记录演练并回滚，新增字段及原因分类成功，0 条记录被误恢复。

命令：`mvn -f backend/pom.xml -Prelease -Dtest=AccountSyncRecoveryTest,NewApiDetectionLifecycleTest,AccountSortingTest,CprDetectionLifecycleTest,SafeOperationsTest,ScheduledCoverageTest test`。

部署：北京时间 2026-11-19 22:13 完成 `/root/poolGuard/poolguard.jar` 替换并重启，未创建旧包备份。SHA-256：`7c9a019bab2c4c5cd42a714df063311ff6dfb854b60fa9f3f7b85e90b721cb7e`。V15 成功，健康检查 UP，外网资源包含上游自动停用标签和提示去重。22:14:49 首轮独立同步完成，45 个 New API 渠道均记录原始状态，人工及历史暂停未被自动解除。没有对真实渠道执行测试性启停。
