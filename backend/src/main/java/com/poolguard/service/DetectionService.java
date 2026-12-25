package com.poolguard.service;

import com.poolguard.adapter.*;
import com.poolguard.dto.RunDtos;
import com.poolguard.model.*;
import com.poolguard.repository.*;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.slf4j.LoggerFactory;
import org.springframework.web.server.ResponseStatusException;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
public class DetectionService {
    private static final org.slf4j.Logger log = LoggerFactory.getLogger(DetectionService.class);
    private final DetectionRunRepository runs;
    private final DetectionResultRepository results;
    private final ManagedAccountRepository accounts;
    private final CheckPolicyRepository policies;
    private final SettingsService settings;
    private final TaskExecutor executor;
    private final ProjectAdapterRegistry adapters;
    private final AnswerEvaluator evaluator;
    private final OperationLock lock;
    private final AccountSyncService sync;
    private final QualityOutbox outbox;
    private final DetectionTasks tasks;

    public DetectionService(DetectionRunRepository runs, DetectionResultRepository results,
            ManagedAccountRepository accounts, CheckPolicyRepository policies, SettingsService settings,
            TaskExecutor detectionExecutor, ProjectAdapterRegistry adapters, AnswerEvaluator evaluator,
            OperationLock lock, AccountSyncService sync, QualityOutbox outbox, DetectionTasks tasks) {
        this.runs=runs; this.results=results; this.accounts=accounts; this.policies=policies;
        this.settings=settings; this.executor=detectionExecutor; this.adapters=adapters;
        this.evaluator=evaluator; this.lock=lock; this.sync=sync;
        this.outbox=outbox; this.tasks=tasks;
    }
    public RunDtos.RunResponse startNow(String trigger) { return start(trigger,null,null,false); }
    public RunDtos.RunResponse startDiagnostic() { return start("MANUAL",null,null,true); }
    public RunDtos.RunResponse startOne(UUID id) { return startOne(id,null); }
    public RunDtos.RunResponse startOne(UUID id,String model) { return startOne(id,model,false); }
    public RunDtos.RunResponse startOne(UUID id,String model,boolean applyControl) { return start("RETEST",id,model,!applyControl); }
    public RunDtos.RunResponse stop(UUID id) {
        tasks.stop(id); return toResponse(runs.findById(id).orElseThrow());
    }
    private RunDtos.RunResponse start(String trigger,UUID accountId,String selectedModel,boolean diagnostic) {
        var lease=lock.acquireBatch();
        DetectionRun run=null;
        try {
            if("SCHEDULED".equals(trigger) && settings.nextRunAt().isAfter(now())) { lease.close(); return latest(); }
            if(adapters.enabledAdapters().isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT,"尚未配置任何项目管理 API Key");
            var snapshot=policies.findByActiveTrueOrderBySortOrderAsc();
            if(snapshot.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT,"请先启用至少一道检测题目");
            if(accountId!=null) {
                var a=accounts.findById(accountId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"账号不存在"));
                if(!a.getSourcePresent() || !diagnostic && !a.getMonitoring()) throw new ResponseStatusException(HttpStatus.CONFLICT,"账号已移除或监测已暂停；暂停账号可使用仅诊断");
                if(selectedModel!=null && !a.canRetestModel(selectedModel)) throw new IllegalArgumentException("请选择已配置或从上游同步的模型");
                if(selectedModel==null && a.modelsToDetect().isEmpty()) throw new IllegalArgumentException("请先为此渠道配置检测模型，或选择一个上游模型仅诊断");
                if(!diagnostic && selectedModel!=null && !a.modelsToDetect().equals(List.of(selectedModel)))
                    throw new IllegalArgumentException("参与管控必须检测全部配置模型；部分模型请使用仅诊断");
            }
            for(var old:runs.findByStatus(RunStatus.RUNNING)) {
                old.setStatus(old.isStopRequested()?RunStatus.CANCELLED:RunStatus.INTERRUPTED);old.setFinishedAt(now());
                old.setErrorMessage("原执行进程已退出，保留已完成结果");runs.save(old);
            }
            run=runs.save(DetectionRun.builder().id(UUID.randomUUID()).triggerType(trigger).status(RunStatus.RUNNING)
                .diagnostic(diagnostic).totalAccounts(0).passedAccounts(0).failedAccounts(0).errorAccounts(0).startedAt(now()).heartbeatAt(now()).build());
            var id=run.getId(); var response=toResponse(run);
            executor.execute(() -> execute(id,accountId,selectedModel,snapshot,lease));
            return response;
        } catch(RuntimeException e) {
            try { if(run!=null) {run.setStatus(RunStatus.FAILED);run.setFinishedAt(now());run.setErrorMessage("无法提交检测任务");runs.save(run);} }
            finally {lease.close();} throw e;
        }
    }
    private void execute(UUID id,UUID accountId,String selectedModel,List<CheckPolicy> snapshot,OperationLock.Lease lease) {
        try(lease) {
            var run=runs.findById(id).orElseThrow();
            var workers=java.util.concurrent.Executors.newFixedThreadPool(settings.parallelism());
            try {
                String project=accountId==null?null:accounts.findById(accountId).orElseThrow().getProjectCode();
                var reports=tasks.call(run,lease,() -> {
                    try (var directory = lock.acquire()) {
                        lease.assertHeld();
                        return sync.sync(directory, project);
                    }
                });
                var available=new HashSet<String>();var errors=new ArrayList<String>();
                for(var report:reports) { if(report.success()) available.add(report.project());else errors.add(report.message()); }
                var targets=accounts.findAll().stream().filter(a -> a.getSourcePresent() && (a.getMonitoring() || run.isDiagnostic() && accountId!=null)
                    && (selectedModel == null ? !a.modelsToDetect().isEmpty()
                        : run.isDiagnostic() ? a.canRetestModel(selectedModel) : a.modelsToDetect().equals(List.of(selectedModel)))
                    && available.contains(a.getProjectCode()) && (accountId==null || accountId.equals(a.getId()))).toList();
                long planned=targets.stream().mapToLong(a -> (selectedModel==null?a.modelsToDetect():List.of(selectedModel)).stream()
                    .mapToLong(m -> PolicySelection.forModel(snapshot,a.getProjectCode(),m).size()).sum()).sum();
                run.setTotalAccounts(targets.size());run.setPlannedChecks(planned);runs.save(run);
                if(planned>settings.maxChecks()) throw new DetectionTasks.Stopped("计划 "+planned+" 次调用，超过批次调用预算 "+settings.maxChecks()+"，未开始答题");
                var completion=new java.util.concurrent.ExecutorCompletionService<String>(workers);
                for(var target:targets) completion.submit(() -> {
                    tasks.checkpoint(run,lease);
                    var account=accounts.findById(target.getId()).orElseThrow();
                    var models=selectedModel==null?account.modelsToDetect():List.of(selectedModel);
                    String outcome;
                    try {
                        if (account.getControlEpoch() != target.getControlEpoch()
                                || !run.isDiagnostic() && !account.getMonitoring()) throw new AccountChanged();
                        if (!run.isDiagnostic()) outbox.prepare(run, account, models, snapshot);
                        outcome = detect(run, account, models, snapshot, lease, settings.disableFailures());
                    }
                    catch(AccountChanged e) {outcome="ERROR";}
                    catch(ResponseStatusException e) {
                        if(e.getStatusCode()!=HttpStatus.CONFLICT) throw e;
                        outcome="ERROR"; // A manual operation on one account does not cancel unrelated accounts.
                    }
                    synchronized(run) {
                        if("PASS".equals(outcome)) run.setPassedAccounts(run.getPassedAccounts()+1);
                        else if("FAIL".equals(outcome)) run.setFailedAccounts(run.getFailedAccounts()+1);
                        else run.setErrorAccounts(run.getErrorAccounts()+1);
                        runs.save(run);
                    }
                    return outcome;
                });
                String stopped=null; boolean internalError=false;
                for(int finished=0;finished<targets.size();) {
                    var future=completion.poll(1,java.util.concurrent.TimeUnit.SECONDS);
                    if(future==null) {runs.heartbeat(id,now());continue;}
                    finished++;
                    try {future.get();}
                    catch(java.util.concurrent.ExecutionException e) {
                        if(e.getCause() instanceof DetectionTasks.Stopped) stopped=e.getCause().getMessage();
                        else {internalError=true; tasks.stop(id); log.error("检测子任务中断 run={} error={}",id,e.getCause().getClass().getSimpleName());}
                    }
                }
                if(stopped!=null || runs.isStopRequested(id)) {
                    run.setStatus(internalError?RunStatus.FAILED:RunStatus.CANCELLED);
                    run.setErrorMessage(internalError?"检测持久化或执行故障，已停止剩余工作":stopped==null?"用户已停止检测":stopped);
                } else {
                    run.setStatus(planned==0 && errors.isEmpty()?RunStatus.SKIPPED:!errors.isEmpty() || run.getErrorAccounts()>0?RunStatus.FAILED:RunStatus.SUCCEEDED);
                    run.setErrorMessage(planned==0?"没有符合监测范围的账号或题目":errors.isEmpty()?null:String.join("；",errors));
                }
            } catch(DetectionTasks.Stopped e) {run.setStatus(RunStatus.CANCELLED);run.setErrorMessage(e.getMessage());}
            catch(Exception e) {run.setStatus(RunStatus.FAILED);run.setErrorMessage("检测任务中断，已保留完成结果");log.error("检测中断 run={}",id,e);}
            finally {
                workers.shutdown();
                try {while(!workers.awaitTermination(1,java.util.concurrent.TimeUnit.SECONDS)) runs.heartbeat(id,now());}
                catch(InterruptedException e) {Thread.currentThread().interrupt();workers.shutdownNow();}
                run.setFinishedAt(now());runs.save(run);
                if("SCHEDULED".equals(run.getTriggerType())) settings.moveNextRunForward();
            }
        }
        // Alert persistence is retriable and cannot change detection outcome or skip another account.
        try {outbox.drain();} catch(Exception e) {log.warn("告警汇总等待后台重试 run={}",id);}
    }
    private String detect(DetectionRun run,ManagedAccount account,List<String> models,List<CheckPolicy> snapshot,OperationLock.Lease lease,int threshold) {
        var adapter=adapters.forProject(account.getProjectCode());
        boolean diagnostic=run.isDiagnostic();long epoch=account.getControlEpoch();
        var governing=snapshot.stream().filter(p -> !p.isObserveOnly()).toList();
        boolean hasGoverning=models.stream().allMatch(m -> !PolicySelection.forModel(governing,account.getProjectCode(),m).isEmpty());
        boolean controls=!diagnostic && account.getMonitoring() && !account.isObserveOnly() && hasGoverning && (account.getRemoteEnabled() || account.getDisabledByGuard() || account.getGuardOperationId()!=null);
        String fp=PolicySelection.fingerprint(String.join("\n",models.stream().sorted().toList()),governing.stream()
            .filter(p -> models.stream().anyMatch(m -> PolicySelection.applies(p,account.getProjectCode(),m))).toList());
        if(!diagnostic) {
            if(!fp.equals(account.getEvaluationFingerprint()) || account.getLastQualityAt()!=null && settings.stale(account.getLastQualityAt())) {
                account.setPassStreak(0);account.setFailStreak(0);account.setEvaluationFingerprint(fp);
            }
            try(var accountLease=lock.acquireAccount(account.getId())) {
                checkEpoch(account,epoch);tasks.checkpoint(run,lease);
                try {if(controls && !reconcileIsolation(adapter,account)) {accounts.save(account);return "ERROR";}}
                catch(AdapterException e) {account.setLastFailureReason(e.getMessage());account.setLastOutcome("ERROR");account.setConsecutiveErrors(account.getConsecutiveErrors()+1);account.setStatus(AccountStatus.ERROR);accounts.save(account);return "ERROR";}
            }
        }
        var tally=new CheckTally();
        var checks=new ArrayList<java.util.function.Supplier<CheckReply>>();
        // Interleave models so the first four slots cover four models even with multiple questions.
        var byModel=models.stream().map(m -> PolicySelection.forModel(snapshot,account.getProjectCode(),m)).toList();
        int questionCount=byModel.stream().mapToInt(List::size).max().orElse(0);
        for(int question=0;question<questionCount;question++) for(int modelIndex=0;modelIndex<models.size();modelIndex++) {
            if(question>=byModel.get(modelIndex).size()) continue;
            String model=models.get(modelIndex);var policy=byModel.get(modelIndex).get(question);
            checks.add(() -> askQuestion(run,account,epoch,model,policy,adapter,lease));
        }
        tasks.forEachConcurrent(run,lease,checks,reply -> {
            checkEpoch(account,epoch);
            var result=reply.result();var error=reply.error();
            boolean quality=!reply.policy().isObserveOnly();
            if(error==null) {
                if(controls && tally.controlVersion!=null && !tally.controlVersion.equals(reply.controlVersion())) {
                    error=new ControlConflictException("New API 控制状态在检测期间发生变化，本轮已跳过自动启停");
                    result.setPassed(false);result.setScore(0);result.setOutcome("ERROR");result.setReason(error.getMessage());
                } else tally.controlVersion=reply.controlVersion();
            }
            tally.total++;if(quality) tally.qualityTotal++;
            if(error==null && result.getPassed()) {tally.passed++;if(quality) tally.qualityPassed++;}
            if(error!=null && quality && tally.problem==null) tally.problem="模型 "+result.getModel()+"："+error.getMessage();
            tally.latency=(int)Math.min(Integer.MAX_VALUE,(long)tally.latency+result.getLatencyMs());
            results.save(result);progress(run);
            if(error instanceof ControlConflictException && !diagnostic) {
                try(var accountLease=lock.acquireAccount(account.getId())) {checkEpoch(account,epoch);pauseControl(account,error.getMessage());accounts.save(account);}
                throw new AccountChanged(); // Cancels remaining checks before any automatic control.
            }
        });
        int passed=tally.passed,total=tally.total,qualityPassed=tally.qualityPassed,qualityTotal=tally.qualityTotal,latency=tally.latency;
        String problem=tally.problem,controlVersion=tally.controlVersion;
        tasks.checkpoint(run,lease);
        if(diagnostic) return total==0?"ERROR":results.findByRunIdAndAccountIdOrderByCreatedAtAsc(run.getId(),account.getId()).stream().anyMatch(r -> "ERROR".equals(r.getOutcome()))?"ERROR":passed==total?"PASS":"FAIL";
        try(var accountLease=lock.acquireAccount(account.getId())) {
            tasks.checkpoint(run,lease);checkEpoch(account,epoch);
            account.setCheckCount(account.getCheckCount()+1);account.setLastCheckAt(now());account.setLatencyMs(latency);account.setNextCheckAt(null);
            String outcome;
            if(problem!=null || qualityTotal==0) {
                outcome="ERROR";account.setPassStreak(0); // An inconclusive round pauses failure accumulation; it does not erase evidence.
                account.setConsecutiveErrors(account.getConsecutiveErrors()+1);account.setStatus(AccountStatus.ERROR);
                account.setLastFailureReason(problem==null?"当前范围没有正式题目，请先验证试运行题再启用管控":problem);
            } else {
                boolean ok=qualityPassed==qualityTotal;outcome=ok?"PASS":"FAIL";
                account.setScore(100*qualityPassed/qualityTotal);account.setLastValidCheckAt(now());account.setLastQualityAt(now());account.setConsecutiveErrors(0);
                try {
                    if(!ok) {
                        account.setPassStreak(0);account.setFailStreak(Math.min(1000,account.getFailStreak()+1));account.setStatus(AccountStatus.WATCHING);
                        account.setLastFailureReason("本题库未通过，连续 "+account.getFailStreak()+"/"+threshold+" 轮"+(controls?"":"；仅观察，不执行启停"));
                        if(controls && account.getDisabledByGuard()) account.setStatus(AccountStatus.DEGRADED);
                        else if(controls && account.getFailStreak()>=threshold) {
                            tasks.checkpoint(run,lease);
                            if(account.getGuardOperationId()==null) account.setGuardOperationId(UUID.randomUUID().toString());
                            account.setLastFailureReason("已请求隔离，等待远端确认");accounts.save(account);
                            adapter.isolate(account.getExternalAccountId(),account.getGuardOperationId(),controlVersion);
                            account.setRemoteEnabled(false);account.setDisabledByGuard(true);account.setStatus(AccountStatus.DEGRADED);account.setLastFailureReason("题库未通过，远端已确认自动隔离");log.warn("[自动禁用成功] account={} operation={}",label(account),account.getGuardOperationId());
                        }
                    } else {
                        account.setFailStreak(0);account.setPassStreak(Math.min(1000,account.getPassStreak()+1));
                        if(account.getDisabledByGuard()) {
                            account.setStatus(AccountStatus.RECOVERING);log.info("[恢复观察] account={} passes={}",label(account),account.getPassStreak());account.setLastFailureReason(controls?"恢复观察中，保持隔离":"全部通过；仅观察，保持远端状态");
                            if(controls && account.getPassStreak()>=settings.get().restorePasses()) {
                                tasks.checkpoint(run,lease);adapter.restoreIsolation(account.getExternalAccountId(),account.getGuardOperationId());
                                account.setRemoteEnabled(true);account.setDisabledByGuard(false);account.setGuardOperationId(null);account.setStatus(AccountStatus.HEALTHY);account.setLastFailureReason(null);log.info("[能力恢复/自动启用成功] account={}",label(account));
                            }
                        } else {account.setStatus(AccountStatus.HEALTHY);account.setLastFailureReason(null);}
                    }
                } catch(AdapterException e) {
                    outcome="ERROR";account.setLastFailureReason("状态回写未确认："+e.getMessage());account.setStatus(AccountStatus.ERROR);
                    if(e instanceof ControlConflictException) pauseControl(account,e.getMessage());
                    results.save(DetectionResult.builder().id(UUID.randomUUID()).runId(run.getId()).accountId(account.getId()).passed(false).score(account.getScore()).outcome("ERROR").reason(account.getLastFailureReason()).createdAt(now()).build());
                }
            }
            account.setLastOutcome(outcome);accounts.save(account);return outcome;
        }
    }
    private record CheckReply(CheckPolicy policy,DetectionResult result,String controlVersion,AdapterException error) {}
    private static class CheckTally {
        int passed,total,qualityPassed,qualityTotal,latency;
        String problem,controlVersion;
    }
    private CheckReply askQuestion(DetectionRun run,ManagedAccount account,long epoch,String model,
            CheckPolicy policy,ProjectAdapter adapter,OperationLock.Lease lease) {
        tasks.pace(account.getProjectCode());
        tasks.checkpoint(run,lease);checkEpoch(account,epoch);
        var result=DetectionResult.builder().id(UUID.randomUUID()).runId(run.getId()).accountId(account.getId())
            .policyId(policy.getId()).model(model).question(policy.getTitle()).expectedAnswer(policy.getExpectedAnswer())
            .matchMode(policy.getMatchMode()).createdAt(now());
        long started=System.nanoTime();
        try {
            var answer=adapter.ask(account.getExternalAccountId(),model,policy.getTitle());
            boolean ok=evaluator.passes(answer.text(),policy.getExpectedAnswer(),policy.getMatchMode(),policy.getTolerance());
            if(!ok) log.warn("[题目未通过/疑似降智] account={} model={} policy={}",label(account),model,policy.getId());
            return new CheckReply(policy,result.passed(ok).score(ok?100:0).outcome(ok?"PASS":"FAIL")
                .latencyMs(answer.latencyMs()).answerExcerpt(excerpt(answer.text()))
                .reason(ok?null:policy.isObserveOnly()?"试运行题未通过，不参与启停":"回答未匹配标准答案").build(),answer.controlVersion(),null);
        } catch(AdapterException e) {
            int elapsed=(int)Math.min(Integer.MAX_VALUE,(System.nanoTime()-started)/1_000_000);
            return new CheckReply(policy,result.passed(false).score(0).outcome("ERROR").latencyMs(elapsed).reason(e.getMessage()).build(),null,e);
        }
    }
    private void progress(DetectionRun run) {
        synchronized(run) {run.setCompletedChecks(run.getCompletedChecks()+1);runs.save(run);runs.heartbeat(run.getId(),now());}
    }
    private static class AccountChanged extends RuntimeException {}
    private void checkEpoch(ManagedAccount account,long epoch) {
        if(accounts.findById(account.getId()).orElseThrow().getControlEpoch()!=epoch)
            throw new AccountChanged();
    }
    private boolean reconcileIsolation(ProjectAdapter adapter, ManagedAccount account) {
        if (!adapter.supportsIsolationReceipts()) return true;
        if (account.getGuardOperationId() == null) {
            if (!account.getDisabledByGuard()) return true;
            pauseControl(account, adapter.projectCode()+" 缺少隔离回执，请手工确认后恢复监测");
            return false;
        }
        var receipt=adapter.isolationReceipt(account.getExternalAccountId(), account.getGuardOperationId());
        switch (receipt.state()) {
            case ISOLATED -> {
                if (!account.getDisabledByGuard()) {
                    account.setStatus(AccountStatus.DEGRADED);
                    log.warn("[隔离对账确认] account={} 上游已确认隔离", label(account));
                }
                account.setDisabledByGuard(true);
                account.setRemoteEnabled(false);
            }
            case RESTORED -> {
                account.setRemoteEnabled(true);
                account.setDisabledByGuard(false); account.setGuardOperationId(null); account.setStatus(AccountStatus.HEALTHY);
                log.info("[恢复对账确认] account={} 上游已确认恢复", label(account));
            }
            case NONE -> { account.setGuardOperationId(null); account.setDisabledByGuard(false); account.setRemoteEnabled(true); }
            case CONFLICT -> {
                if(Boolean.TRUE.equals(receipt.enabled())) {
                    resumeAfterConflict(account);
                    log.warn("[冲突后恢复自动监测] account={} New API 当前已启用，已清除旧隔离归属",label(account));
                    return true;
                }
                pauseControl(account, adapter.projectCode()+" 启停已被其他操作改变或隔离回执失效，请手工确认后恢复监测");
                return false;
            }
        }
        return true;
    }
    private void resumeAfterConflict(ManagedAccount account) {
        account.setRemoteEnabled(true);
        account.setMonitoring(true);
        account.setDisabledByGuard(false);
        account.setGuardOperationId(null);
        account.setPassStreak(0);
        account.setFailStreak(0);
        account.setConsecutiveErrors(0);
        account.setEvaluationFingerprint(null);
        account.setPauseCause(null);
        account.setPauseReason(null);
        account.setLastFailureReason(null);
        account.setStatus(AccountStatus.UNTESTED);
    }
    private void pauseControl(ManagedAccount account, String reason) {
        account.setPauseCause("CONFLICT");
        account.setMonitoring(false); account.setDisabledByGuard(false); account.setGuardOperationId(null);
        account.setPassStreak(0); account.setFailStreak(0); account.setStatus(AccountStatus.DISABLED);
        account.setLastFailureReason(reason); account.setPauseReason(reason); account.setControlEpoch(account.getControlEpoch()+1); account.setNextCheckAt(null);
        log.warn("[自动管控暂停] account={} reason={}", label(account), reason);
    }
    private String label(ManagedAccount account) {
        return logText(account.getProjectCode()+"/"+account.getExternalAccountId()+"/"+account.getEmailMasked());
    }
    private String logText(String text) { return text == null ? "" : text.replaceAll("[\\p{Cntrl}\\u2028\\u2029]", " ").substring(0, Math.min(text.length(), 180)); }
    private String fingerprint(String model, List<CheckPolicy> snapshot) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            var values = new ArrayList<String>(); values.add(model);
            for (var p : snapshot) values.addAll(List.of(p.getId().toString(), p.getVersion().toString(), p.getTitle(), p.getExpectedAnswer(), p.getMatchMode().name()));
            for (String value : values) {
                byte[] bytes=value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array()); digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private OffsetDateTime nextCheck() {
        return now().plus(settings.scheduleValue(), switch(settings.scheduleUnit()) {
            case "hours" -> ChronoUnit.HOURS; case "days" -> ChronoUnit.DAYS; default -> ChronoUnit.MINUTES;
        });
    }
    private String excerpt(String value) { return value==null?null:value.substring(0,Math.min(value.length(),4000)); }
    public RunDtos.RunResponse latest() { return history().stream().findFirst().orElse(null); }
    public List<RunDtos.RunResponse> scheduledHistory() {
        return runs.findTop12ByTriggerTypeOrderByStartedAtDesc("SCHEDULED").stream().map(this::toResponse).toList();
    }
    public List<RunDtos.RunResponse> history() { return runs.findTop20ByOrderByStartedAtDesc().stream().map(this::toResponse).toList(); }
    public List<DetectionResult> results(UUID id) { return results.findByRunIdOrderByCreatedAtAsc(id); }
    public Object resultPage(UUID id,int page,String outcome,String search) {
        if(page<1 || page>100000 || search.length()>200 || !Set.of("","PASS","FAIL","ERROR").contains(outcome)) throw new IllegalArgumentException("查询条件无效");
        org.springframework.data.jpa.domain.Specification<DetectionResult> filter=(root,query,cb) -> {
            var predicates=new ArrayList<jakarta.persistence.criteria.Predicate>();predicates.add(cb.equal(root.get("runId"),id));
            if(!outcome.isBlank()) predicates.add(cb.equal(root.get("outcome"),outcome));
            if(!search.isBlank()) {
                String pattern="%"+search.toLowerCase(Locale.ROOT).replace("\\","\\\\").replace("%","\\%").replace("_","\\_")+"%";
                var parts=new ArrayList<jakarta.persistence.criteria.Predicate>();
                for(String field:List.of("model","question","answerExcerpt","reason")) parts.add(cb.like(cb.lower(root.get(field)),pattern,'\\'));
                try {parts.add(cb.equal(root.get("accountId"),UUID.fromString(search)));} catch(IllegalArgumentException ignored) {}
                var owner=query.subquery(Integer.class);var a=owner.from(ManagedAccount.class);
                owner.select(cb.literal(1)).where(cb.equal(a.get("id"),root.get("accountId")),cb.or(cb.like(cb.lower(a.get("emailMasked")),pattern,'\\'),cb.like(cb.lower(a.get("externalAccountId")),pattern,'\\')));
                parts.add(cb.exists(owner));predicates.add(cb.or(parts.toArray(jakarta.persistence.criteria.Predicate[]::new)));
            }
            return cb.and(predicates.toArray(jakarta.persistence.criteria.Predicate[]::new));
        };
        var found=results.findAll(filter,org.springframework.data.domain.PageRequest.of(page-1,20,org.springframework.data.domain.Sort.by("createdAt","id")));
        return Map.of("items",found.getContent(),"total",found.getTotalElements(),"page",page,"totalPages",found.getTotalPages(),"run",toResponse(runs.findById(id).orElseThrow()));
    }
    public RunDtos.RunPage search(int page, int pageSize, RunStatus status, String triggerType,
            String project, String account, String outcome, OffsetDateTime from, OffsetDateTime to) {
        if (page < 1 || pageSize < 1 || pageSize > 100) throw new IllegalArgumentException("页码从 1 开始，每页支持 1–100 条记录");
        if (from != null && to != null && from.isAfter(to)) throw new IllegalArgumentException("开始时间不能晚于结束时间");
        if (triggerType != null && !Set.of("MANUAL", "SCHEDULED", "RETEST").contains(triggerType))
            throw new IllegalArgumentException("触发方式无效");
        if (outcome != null && !Set.of("PASS", "FAIL", "ERROR").contains(outcome))
            throw new IllegalArgumentException("答题结果无效");
        if ((account != null && account.length() > 200) || (project != null && project.length() > 128))
            throw new IllegalArgumentException("查询条件过长");
        String keyword = account == null ? "" : account.strip().toLowerCase(Locale.ROOT);
        org.springframework.data.jpa.domain.Specification<DetectionRun> filter = (root, query, cb) -> {
            var conditions = new ArrayList<jakarta.persistence.criteria.Predicate>();
            if (status != null) conditions.add(cb.equal(root.get("status"), status));
            if (triggerType != null) conditions.add(cb.equal(root.get("triggerType"), triggerType));
            if (from != null) conditions.add(cb.greaterThanOrEqualTo(root.get("startedAt"), from));
            if (to != null) conditions.add(cb.lessThanOrEqualTo(root.get("startedAt"), to));
            // 用 EXISTS 保证同一批次多道题命中时不重复，账号与结果条件必须落在同一条记录上。
            if (project != null || !keyword.isEmpty() || outcome != null) {
                var matching = query.subquery(Integer.class);
                var result = matching.from(DetectionResult.class);
                var match = new ArrayList<jakarta.persistence.criteria.Predicate>();
                match.add(cb.equal(result.get("runId"), root.get("id")));
                if (outcome != null) match.add(cb.equal(result.get("outcome"), outcome));
                if (project != null || !keyword.isEmpty()) {
                    var owner = matching.from(ManagedAccount.class);
                    match.add(cb.equal(owner.get("id"), result.get("accountId")));
                    if (project != null) match.add(cb.equal(owner.get("projectCode"), project));
                    if (!keyword.isEmpty()) {
                        String pattern = "%" + keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
                        var names = cb.or(cb.like(cb.lower(owner.get("externalAccountId")), pattern, '\\'),
                            cb.like(cb.lower(owner.get("emailMasked")), pattern, '\\'));
                        // 内部 UUID 也可直接查询，不依赖数据库专有的 UUID 转字符串语法。
                        try { names = cb.or(names, cb.equal(owner.get("id"), UUID.fromString(keyword))); }
                        catch (IllegalArgumentException ignored) { /* 非 UUID 时按账号文字查询。 */ }
                        match.add(names);
                    }
                }
                matching.select(cb.literal(1)).where(match.toArray(jakarta.persistence.criteria.Predicate[]::new));
                conditions.add(cb.exists(matching));
            }
            return cb.and(conditions.toArray(jakarta.persistence.criteria.Predicate[]::new));
        };
        var found = runs.findAll(filter, org.springframework.data.domain.PageRequest.of(page - 1, pageSize,
            org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Order.desc("startedAt"),
                org.springframework.data.domain.Sort.Order.desc("id"))));
        return new RunDtos.RunPage(found.stream().map(this::toResponse).toList(), found.getTotalElements(), page, pageSize, found.getTotalPages());
    }
    private RunDtos.RunResponse toResponse(DetectionRun run) {
        return new RunDtos.RunResponse(run.getId(),run.getTriggerType(),run.getStatus(),run.getTotalAccounts(),
            run.getPassedAccounts(),run.getFailedAccounts(),run.getErrorAccounts(),run.getErrorMessage(),run.getStartedAt(),run.getFinishedAt(),
            Math.max(0, java.time.Duration.between(run.getStartedAt(), run.getFinishedAt() == null ? now() : run.getFinishedAt()).toMillis()),
            run.getPlannedChecks(),run.getCompletedChecks(),run.isStopRequested(),run.isDiagnostic());
    }
    private OffsetDateTime now() { return OffsetDateTime.now(java.time.ZoneOffset.UTC); }
}
