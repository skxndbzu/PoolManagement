# PoolGuard 核心功能设计复查

日期：2026-10-03。审查对象为当前工作区代码，包含已有未提交修改。

本轮审查了账号同步、题库与模型配置、检测判分、自动隔离及恢复、人工操作、调度、告警和历史查询。只新增本报告和隔离验证材料，未修改应用源码、核心检测接口或 CPR 项目。

现有闭环已经具备重要保护：标准答案不发给上游；普通接口异常不直接触发禁用；自动隔离使用操作 ID、回执及控制版本；外部人工停用不会被直接当成系统隔离后自动恢复。这些机制应保留。主要问题集中在配置变更的副作用、不同检测用途混用状态，以及异常情况下缺少明确的产品状态。

## 验证方式

使用当前后端源码，在独立 Maven 工程、H2 内存数据库、demo 适配器中运行 7 个行为复现用例。调度和通知投递关闭，未调用真实上游、未调整真实账号启停。

- 测试结果：7 个用例全部复现预期现象，0 断言失败、0 执行错误、0 跳过。
- **这些用例验证的是问题确实存在，不代表问题已经修复。**
- 测试源码：[CoreDesignReviewTest.java](/D:/Project/poolManagement/backend/.runtime/core-review-20261003/src/test/java/com/poolguard/CoreDesignReviewTest.java)
- 结果：[Surefire 报告](/D:/Project/poolManagement/backend/.runtime/core-review-20261003/target/surefire-reports/com.poolguard.CoreDesignReviewTest.txt)
- 运行材料在被 Git 忽略的 `backend/.runtime/core-review-20261003` 中；未替换原工程构建产物。
- 未做生产规模压测、真实进程强杀或 PostgreSQL 多实例故障注入；相关发现明确按代码审查结论列出。

## 优先处理的问题

### 1. 普通保存操作会重置检测记忆和当前告警

**性质：已复现的配置副作用，优先级高。**

题库批量保存会给每道题递增版本，即使内容完全不变；而检测计数和告警样本都依赖该版本指纹。仅修改能力标签，也会让判分内容未变的题库被视作新题库。

复现：禁用阈值设为 3，连续失败两轮；原样保存题库后，再失败一轮，连续失败数变成 1，账号未隔离。同一场景中，已有活动告警立即从当前视图消失，有效样本从 2 变成 0。历史记录仍存在，实际问题是新指纹不再使用这些记录。

另外，原样保存账号模型列表也会直接清零连续计数。保存告警规则时，哪怕只改通知渠道或原样保存，规则 revision 也会变化，使现有告警暂时不再被视为活动告警；下一次有效检测可能重新产生 OPEN。

建议：无变化保存应无副作用；区分“影响判分的版本”与“标签、顺序、通知配置版本”。真实评估条件改变时记录明确的状态迁移，不能让未解决告警静默消失。模型集合的顺序调整也不应改变质量判定范围。

依据：[PolicyService.java:92](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/PolicyService.java:92)、[AccountService.java:65](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/AccountService.java:65)、[DetectionService.java:123](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:123)、[AlertService.java:79](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/alert/AlertService.java:79)、[AlertService.java:216](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/alert/AlertService.java:216)。

### 2. 手动复检同时承担诊断和生产启停，作用范围过大

**性质：已复现的设计风险；当前文档有说明，并非实现偏离文档。**

单账号手动复检固定使用 1 轮失败阈值，不使用用户设置的自动检测阈值。允许选择从上游目录拉取、但未加入定时计划的模型；此模型答错一次，也会禁用整个账号，包括正常工作的其他模型。

复现：账号定时检测 model-a、model-b，禁用阈值为 3；单独测试目录中的 exploratory-model，答错一次，整个账号立即被自动禁用。点击全量“立即检测”使用配置阈值，点击账号“复检”却使用 1，两个手动入口语义也不一致。

建议：分开“仅诊断”和“参与自动管控”。探索新模型默认只产生结果；参与管控应明确显示作用范围和阈值。CPR 当前启停粒度是账号，不能承诺仅禁用一个模型；可以先在 PoolGuard 中划分关键检测模型与观察模型，减少附加模型对整账号的影响。

依据：[DetectionService.java:53](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:53)、[DetectionService.java:96](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:96)、[ManagedAccount.java:68](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/model/ManagedAccount.java:68)。

### 3. 单模型复检会干扰全模型连续失败和恢复计数

**性质：已复现的状态范围混用，优先级高。**

整个账号只有一组评估指纹、连续失败次数和连续通过次数。定时检测 A+B 与人工检测 A 共用这组状态，切换范围就清零。

复现：A+B 全量失败一次 → 人工只测 A，通过 → 再次 A+B 全量失败。最终连续失败次数为 1。频繁穿插部分复检，可能使自动隔离阈值一直积累不上去；同样可能打断隔离账号的全量恢复观察。

建议：诊断记录与自动巡检状态分离。按稳定的检测范围保存计数，部分模型通过只更新该模型证据，不能清除整个账号尚未解决的失败记录。

依据：[DetectionService.java:124](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:124)、[DetectionService.java:205](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:205)。

### 4. “健康”混合了历史质量、当前可用性和远端启停

**性质：已复现的状态表达缺陷；接口异常不禁用属于已有保护策略。**

复现：上一轮全部通过，状态 HEALTHY、评分 100；下一轮模型 A 答错、B 返回 HTTP 502，批次记录 ERROR，但账号仍是 HEALTHY、100 分，连续失败计数为 0。账号汇总仍将其计入健康数量。前端已有“上次有效评分”提示，但后端缺少当前有效性状态。

仅有答错、尚未达到禁用阈值时，也只更新说明，不进入独立的“异常观察”状态。连续 ERROR 还会不断更新最近检测时间，无法用该时间判断上次成功验证到底是多久以前。

ERROR 清零失败次数也是一个需要重新评估的取舍：例如阈值 2 下反复出现 FAIL → ERROR → FAIL，始终不会达到阈值；一个不稳定模型还会阻止同账号其他模型的明确失败参与整账号管控。

建议独立表达：远端启用状态、监测开关、最近质量结果、可用性结果、最后有效全量检测时间和数据是否过期。保留“接口异常不直接禁用”的保护；异常轮是暂停还是重置质量计数，应按检测范围和证据有效期定义，而非统一清零。

依据：[DetectionService.java:176](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:176)、[DetectionService.java:179](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:179)、[DetectionService.java:202](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:202)、[AccountService.java:24](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/AccountService.java:24)。

### 5. 整批串行检测期间，人工紧急操作也被全局锁挡住

**性质：代码确认的扩展性与操作设计问题；未做规模压测。**

账号、模型和题目逐层串行执行；整批一直持有同一把锁。同步、配置保存、手工启停等也需要这把锁。没有取消检测接口，前端会禁用部分操作，直接调接口也会被拒绝。

按 100 个账号 × 2 个模型 × 3 道题 × 每题 10 秒估算，一轮仅答题就约 100 分钟。适配器单次读取超时为 200 秒，上游故障时等待还可能更长。线程池配置了多个线程，不代表这一轮组合会并发运行。

建议：保留批次唯一性，同时拆分账号级控制互斥；提供停止后续检测、安全取消和人工紧急停用；做有上限的并发、项目限速、批次预算及预计耗时。人工操作后，旧检测必须通过版本校验，防止延迟结果覆盖人工决定。不能只简单移除现有锁。

依据：[DetectionService.java:79](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:79)、[DetectionService.java:141](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:141)、[OperationLock.java:22](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/OperationLock.java:22)、[AccountService.java:70](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/AccountService.java:70)、[AbstractHttpProjectAdapter.java:21](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/adapter/AbstractHttpProjectAdapter.java:21)。

### 6. 告警记录失败会中断检测主流程

**性质：故障注入已复现，优先级高。**

每个账号检测完成、甚至执行启停之后，同步调用告警记录，然后才更新批次账号统计。告警记录抛异常会跳到整个批次的异常处理，余下账号全部跳过。

复现：计划检测两个账号，第一个答题通过，在告警记录处注入异常；结果只完成一道题，第二个完全未执行，账号通过/失败/异常统计却全部为 0。这里验证的是告警持久化或汇总故障，**不是 SMTP 发送失败**；当前网络通知投递已在独立工作器中执行。

建议：检测结果持久化与告警消费解耦。完成检测先提交可靠结果及处理状态，再以可补偿、幂等的任务生成告警；告警模块局部失败可重试。主数据库确实不可用时仍应停止远端动作，不能为了继续执行而吞掉所有数据库异常。

依据：[DetectionService.java:99](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:99)、[DetectionService.java:109](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:109)、[AlertService.java:113](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/alert/AlertService.java:113)。

### 7. 进程中断后，页面可能一直认为有检测正在运行

**性质：代码路径确认，未对真实服务做强杀实验。**

遗留 RUNNING 批次仅在下一次启动检测时清理，没有启动恢复或独立的失活任务识别。前端又会根据历史 RUNNING 禁用新检测入口。调度器开启且满足启动条件时可以由后续调度修复；调度关闭时，用户可能一直卡在“检测中”。

建议：启动后或后台定期检查任务归属、心跳及实际锁状态，确认已无执行者再标记为中断，并保留已完成结果。多实例部署不能简单按创建时间强制结束仍在其他实例运行的任务。

依据：[DetectionService.java:60](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:60)、[app.js:117](/D:/Project/poolManagement/app.js:117)、[app.js:218](/D:/Project/poolManagement/app.js:218)。

## 功能完整性方面的缺口

### 8. 告警配置与调度频率缺少联动校验

告警默认要求过去 24 小时内有 20 次有效检测，窗口不足就不触发。例如定时周期设为 2 小时、不计人工检测时，24 小时通常只有 12～13 次，永远凑不满 20 次；即使每次都失败，也可能一直显示“样本不足”。ERROR 又不计入有效样本，实际等待更长。

接口连续异常、长期没有成功检测、项目目录同步失败，目前也没有独立可用性或失联告警。现有文档明确限定告警为质量频率，属于功能边界，但对完整监控系统仍是缺口。

建议：保存规则时结合周期给出窗口可达性、预计首次告警时间；质量、可用性、数据过期和启停回写失败分别告警。质量告警可以保留满窗口策略，但必须把等待条件说明白。

依据：[AlertModels.java:16](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/alert/AlertModels.java:16)、[AlertService.java:157](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/alert/AlertService.java:157)、[AlertService.java:193](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/alert/AlertService.java:193)。

### 9. 暂停监测与远端停用绑在一起

目前人工动作只有“停用并停止监测”“启用并恢复监测”。缺少只暂停监测、只恢复监测、停用状态下仅做诊断、仅观察不自动启停等常用操作。手工恢复会立即重新启用流量，之后才验证质量。

同步发现上游手工停用时会暂停监测；上游随后重新启用，并不会自动恢复监测。这种保守处理可以保留，但应明确展示“上游已启用、PoolGuard 仍暂停”的原因及恢复入口，避免长时间漏检。

建议拆分远端启停、监测开关和自动管控授权，并记录暂停原因；允许在不改变远端状态的前提下恢复观察。自动恢复仍只处理系统拥有有效隔离回执的账号。

依据：[AccountService.java:76](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/AccountService.java:76)、[AccountSyncService.java:36](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/AccountSyncService.java:36)、[DetectionService.java:55](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:55)。

### 10. 判分适合固定题目的回归检查，不能充分代表模型整体能力

已复现：模糊匹配下，标准答案为 408，回答“答案不是408，正确答案是409。”仍为 PASS。数字边界保护避免了 408 命中 1408，但不理解否定、自相矛盾或推理过程。精确匹配则会拒绝带解释的正确回答。这些是当前匹配方式的明确边界。

此外，所有项目和模型使用同一套启用题目，“能力标签”不参与题目分配；任一题失败会影响整个账号。缺少按能力/模型分组、重要性区分、重复测量、基线、题库变更试运行和批量异常时的管控保护。错误标准答案可能让大量正常账号一起被隔离。

建议：先支持结构化答案、数字容差、有限答案集合及题目适用范围；新题先观察、对比再纳入启停依据。显示“本题库通过率”，避免将少量固定题的分数解释成完整模型能力。若考虑语义评分，应单独评估额外成本和评分器本身的不确定性。

依据：[AnswerEvaluator.java:17](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/AnswerEvaluator.java:17)、[DetectionService.java:51](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:51)、[DetectionService.java:141](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:141)。

### 11. 调度状态和时间语义不够清晰

保存设置总会重算下次执行时间，即使只改失败阈值；检测间隔从批次开始算，批次时长超过间隔时，会在后续调度 tick 很快开始下一轮。账号记录的 nextCheckAt 又按账号完成时间加间隔生成，实际选取账号却不按这个字段到期过滤。

设置接口没有返回调度器实际启用状态、最近调度成功时间或持续未执行原因；因此有 nextRunAt 不代表服务真的会自动运行。零目标批次还会标记 SUCCEEDED，同时附带“没有可检测账号”说明，自动化消费方容易误解。

建议明确采用“固定开始间隔”还是“完成后等待间隔”，展示真实调度状态和被阻塞原因；仅当周期变化时调整计划。零任务、部分执行、执行异常、质量未通过应有清晰可区分的结果语义。

依据：[SettingsService.java:34](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/SettingsService.java:34)、[SettingsService.java:58](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/SettingsService.java:58)、[SchedulerService.java:16](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/SchedulerService.java:16)、[DetectionService.java:107](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:107)、[DetectionService.java:289](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:289)。

### 12. 长期运行和多人操作能力仍需补齐

这是容量与操作审查结论，未声称当前已经出现性能事故：

- 告警列表按所有账号、模型逐项查询窗口；账号列表和批次明细主要由前端分页，后端仍全量返回。规模增大时会提高数据库与页面负担。
- 当前源码没有查到检测明细、样本、事件和投递记录的保留/归档任务。以 100 个账号、2 个模型、3 道题、每 5 分钟一轮为例，理论上每天 172,800 条题目结果、57,600 条模型样本；实际数量受批次时长限制。需结合运行频率规划容量。
- 题库批量保存没有提交所读版本做冲突校验；操作锁防同时写入，却不能阻止两个浏览器先后用旧草稿覆盖对方的修改。
- 单账号复检仍先同步所有已启用项目，无关项目的目录超时会拖慢它；无关项目同步失败还会让目标账号已通过的批次整体显示 FAILED。
- 人工启停主要写日志，缺少可查询的操作人、原因、前后状态、请求结果和配置变更审计。

建议：后端分页和批量聚合、可配置保留期与归档、配置乐观锁、按目标项目同步、独立操作审计。以上优先级低于前述会改变账号启停或掩盖故障的问题。

依据：[AlertService.java:206](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/alert/AlertService.java:206)、[DetectionService.java:83](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:83)、[DetectionService.java:296](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/DetectionService.java:296)、[PolicyService.java:70](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/PolicyService.java:70)、[AccountService.java:92](/D:/Project/poolManagement/backend/src/main/java/com/poolguard/service/AccountService.java:92)。

## 建议实施顺序

| 阶段 | 具体工作 | 预期收益 |
| --- | --- | --- |
| 第一阶段 | 无变化保存无副作用；分离部分复检计数；告警处理可补偿；失活任务恢复 | 防止普通操作改变检测结论，避免任务卡住或漏检 |
| 第二阶段 | 诊断与管控分开；监测与启停分开；质量、可用性、过期状态分开 | 操作含义与用户预期一致，异常不会隐藏在旧健康状态下 |
| 第三阶段 | 安全取消、账号级互斥、有限并发、任务预算、调度和告警联动 | 扩大账号规模后仍可操作、可控成本、可解释计划 |
| 第四阶段 | 题库分组和试运行、判分方式扩展、归档分页、审计与配置冲突保护 | 提升质量判断可信度和长期维护能力 |

多数改进可以落在 PoolGuard 的状态、调度和交互层，沿用现有 CPR 检测请求、隔离回执和控制版本协议。模型级远端禁用等超出当前协议能力的功能，应单独设计；本轮未实施任何核心行为变更。
