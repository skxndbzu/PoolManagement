package com.poolguard.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.poolguard.model.*;
import com.poolguard.repository.*;
import jakarta.annotation.PostConstruct;
import jakarta.persistence.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import static com.poolguard.alert.AlertModels.*;
import static com.poolguard.alert.AlertDtos.*;

@Service
public class AlertService {
    private final EntityManager em;
    private final TransactionTemplate transactions;
    private final ManagedAccountRepository accounts;
    private final DetectionResultRepository results;
    private final CheckPolicyRepository policies;
    private final ObjectMapper mapper;
    private final NotificationProperties config;
    private final NotificationSender sender;
    private final com.poolguard.service.SettingsService settings;
    private final com.poolguard.adapter.ProjectAdapterRegistry adapters;
    public AlertService(EntityManager em, PlatformTransactionManager manager, ManagedAccountRepository accounts,
            DetectionResultRepository results, CheckPolicyRepository policies, ObjectMapper mapper,
            NotificationProperties config, NotificationSender sender, com.poolguard.adapter.ProjectAdapterRegistry adapters,com.poolguard.service.SettingsService settings) {
        this.em=em; this.transactions=new TransactionTemplate(manager); this.accounts=accounts; this.results=results;
        this.policies=policies; this.mapper=mapper; this.config=config; this.sender=sender;
        this.adapters=adapters;this.settings=settings;
    }
    @PostConstruct void initialize() {
        transactions.executeWithoutResult(tx -> {
            if(em.find(Rule.class,"global")==null) { var r=new Rule(); r.setScope("global"); em.persist(r); }
        });
        upgradeLegacyEvidence();
    }
    public void upgradeLegacyEvidence() {
        locked(() -> {
            var current=policies.findByActiveTrueOrderBySortOrderAsc();
            if(current.isEmpty() || current.stream().anyMatch(p -> p.isObserveOnly() || p.getTolerance()!=0
                || !com.poolguard.service.PolicySelection.scope(p.getProjectScope()).isEmpty()
                || !com.poolguard.service.PolicySelection.scope(p.getModelScope()).isEmpty())) return null;
            for(var account:accounts.findAll()) {
                var models=account.modelsToDetect();
                if(com.poolguard.service.PolicySelection.legacyFingerprint(String.join("\n",models),current,false).equals(account.getEvaluationFingerprint())) {
                    account.setEvaluationFingerprint(fingerprint(String.join("\n",models.stream().sorted().toList()),current));
                    if(account.getLastQualityAt()==null) account.setLastQualityAt(account.getLastCheckAt());
                }
                for(var model:models) {
                    var legacy=com.poolguard.service.PolicySelection.legacyFingerprint(model,current,true);var updated=fingerprint(model,current);
                    em.createQuery("update QualitySample set fingerprint=:updated where accountId=:a and model=:m and fingerprint=:legacy")
                        .setParameter("updated",updated).setParameter("a",account.getId()).setParameter("m",model).setParameter("legacy",legacy).executeUpdate();
                    var state=em.find(State.class,stateId(account.getId(),model));var rule=effective(account);
                    if(state!=null && legacy.equals(state.getFingerprint())) {
                        state.setFingerprint(updated);
                        if((rule.getScope()+":"+rule.getRevision()).equals(state.getRuleSignature())) state.setRuleSignature(evaluationSignature(rule));
                    }
                }
            }
            return null;
        });
    }
    // All alert mutations take the same database row lock, including delivery claims.
    // Network calls happen after this transaction, never while holding the lock.
    <T> T locked(Supplier<T> action) {
        return transactions.execute(tx -> { em.find(Rule.class,"global",LockModeType.PESSIMISTIC_WRITE); return action.get(); });
    }
    private OffsetDateTime now() { return OffsetDateTime.now(ZoneOffset.UTC); }
    public List<Rule> rules() { return em.createQuery("from AlertRule order by scope",Rule.class).getResultList(); }
    Rule effective(ManagedAccount account) {
        var rule=em.find(Rule.class,"account:"+account.getId());
        if(rule==null) rule=em.find(Rule.class,"project:"+account.getProjectCode());
        return rule==null?em.find(Rule.class,"global"):rule;
    }
    private void validateScope(String scope) {
        if(scope.equals("global")) return;
        if(scope.startsWith("account:")) {
            try { if(accounts.existsById(UUID.fromString(scope.substring(8)))) return; } catch(IllegalArgumentException ignored) {}
        }
        if(scope.startsWith("project:") && adapters.all().stream().anyMatch(a -> a.projectCode().equals(scope.substring(8)))) return;
        throw new IllegalArgumentException("请选择存在的项目或账号／渠道");
    }
    public Rule saveRule(String scope, RuleInput input) {
        if(input.failureThreshold()>input.windowSize() || input.recoveryFailures()>=input.failureThreshold()
                || input.recoveryPasses()>input.windowSize()) throw new IllegalArgumentException("失败阈值不得超过窗口，恢复失败数须小于失败阈值，恢复连续通过数不得超过窗口");
        var recipients=NotificationSender.addresses(input.recipients());
        if(input.emailEnabled() && recipients.isEmpty()) throw new IllegalArgumentException("启用邮件时至少填写一个收件人");
        return locked(() -> {
            validateScope(scope);
            var rule=em.find(Rule.class,scope);
            if((rule==null && input.revision()!=0) || (rule!=null && rule.getRevision()!=input.revision()))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"规则已被修改，请刷新后重试");
            if(rule==null) { rule=new Rule(); rule.setScope(scope); rule.setRevision(0); em.persist(rule); }
            String before=ruleData(rule);
            rule.setEnabled(input.enabled()); rule.setWindowSize(input.windowSize()); rule.setFailureThreshold(input.failureThreshold());
            rule.setMaxAgeHours(input.maxAgeHours()); rule.setIncludeManual(input.includeManual()); rule.setReminderMinutes(input.reminderMinutes());
            rule.setRecoveryFailures(input.recoveryFailures()); rule.setRecoveryPasses(input.recoveryPasses());
            rule.setEmailEnabled(input.emailEnabled()); rule.setWebhookEnabled(input.webhookEnabled()); rule.setRecipients(String.join(";",recipients));
            if(!before.equals(ruleData(rule))) rule.setRevision(rule.getRevision()+1);
            return rule;
        });
    }
    public void removeRule(String scope) {
        if(scope.equals("global")) throw new IllegalArgumentException("全局规则不能删除，可关闭告警");
        locked(() -> { validateScope(scope); var rule=em.find(Rule.class,scope); if(rule!=null) em.remove(rule); return null; });
    }
    private String ruleData(Rule r) {return evaluationSignature(r)+":"+r.isEnabled()+":"+r.getReminderMinutes()+":"+r.isEmailEnabled()+":"+r.isWebhookEnabled()+":"+r.getRecipients();}
    private String evaluationSignature(Rule r) {return r.getWindowSize()+":"+r.getFailureThreshold()+":"+r.getMaxAgeHours()+":"+r.isIncludeManual()+":"+r.getRecoveryFailures()+":"+r.getRecoveryPasses();}
    private String fingerprint(String model,List<CheckPolicy> snapshot) {return com.poolguard.service.PolicySelection.fingerprint(model,snapshot);}
    private UUID stateId(UUID account,String model) {
        return UUID.nameUUIDFromBytes((account+"\n"+model).getBytes(StandardCharsets.UTF_8));
    }
    private State state(ManagedAccount account,String model,String fingerprint,Rule rule) {
        UUID id=stateId(account.getId(),model);
        var state=em.find(State.class,id);
        if(state==null) {
            state=new State(); state.setId(id); state.setAccountId(account.getId()); state.setModel(model);
            state.setFingerprint(fingerprint); state.setRuleSignature(evaluationSignature(rule)); em.persist(state);
        }
        String signature=evaluationSignature(rule);
        if(!fingerprint.equals(state.getFingerprint()) || !signature.equals(state.getRuleSignature())) {
            if(state.isActive()) {
                var event=new Event();event.setId(UUID.randomUUID());event.setIncidentId(state.getIncidentId());event.setAccountId(account.getId());
                event.setModel(model);event.setKind("CONFIG_CHANGED");event.setObjectLabel(account.getProjectCode()+" / "+account.getExternalAccountId());
                event.setSummary("检测条件已变更；原告警保留，等待新条件下的足够有效证据确认恢复");event.setMuted(true);event.setCreatedAt(now());em.persist(event);
            }
            state.setFingerprint(fingerprint); state.setRuleSignature(signature);
        }
        return state;
    }
    public void recordRound(DetectionRun run,ManagedAccount account,List<String> models,List<CheckPolicy> snapshot) {
        if(run.isDiagnostic()) return;
        var detail=results.findByRunIdAndAccountIdOrderByCreatedAtAsc(run.getId(),account.getId());
        locked(() -> {
            var rule=effective(account); var events=new ArrayList<Event>(); var at=now();
            for(String model:models) {
                var selected=com.poolguard.service.PolicySelection.forModel(snapshot,account.getProjectCode(),model).stream().filter(p -> !p.isObserveOnly()).toList();
                if(selected.isEmpty()) continue;
                if(em.createQuery("select count(s) from QualitySample s where s.runId=:r and s.accountId=:a and s.model=:m",Long.class)
                    .setParameter("r",run.getId()).setParameter("a",account.getId()).setParameter("m",model).getSingleResult()>0) continue;
                var selectedIds=selected.stream().map(CheckPolicy::getId).collect(java.util.stream.Collectors.toSet());
                var answers=detail.stream().filter(r -> model.equals(r.getModel()) && selectedIds.contains(r.getPolicyId())).toList();
                var expected=new HashSet<>(selectedIds);
                boolean complete=answers.size()==selected.size() && !selected.isEmpty()
                    && answers.stream().map(DetectionResult::getPolicyId).collect(java.util.stream.Collectors.toSet()).equals(expected);
                int failed=(int)answers.stream().filter(r -> "FAIL".equals(r.getOutcome())).count();
                boolean error=!complete || answers.stream().anyMatch(r -> !"PASS".equals(r.getOutcome()) && !"FAIL".equals(r.getOutcome()));
                var sample=new Sample(); sample.setId(UUID.randomUUID()); sample.setRunId(run.getId()); sample.setAccountId(account.getId());
                sample.setModel(model); sample.setFingerprint(fingerprint(model,selected)); sample.setTriggerType(run.getTriggerType());
                sample.setOutcome(error?"ERROR":failed>0?"FAIL":"PASS"); sample.setPlannedQuestions(selected.size());
                sample.setCompletedQuestions(answers.size()); sample.setFailedQuestions(failed); sample.setCreatedAt(run.getFinishedAt()==null?at:run.getFinishedAt());
                var evidence=new StringBuilder();
                for(var r:answers) if(!"PASS".equals(r.getOutcome())) {
                    evidence.append("题目：").append(shortText(r.getQuestion(),500)).append("\n标准答案：")
                        .append(shortText(r.getExpectedAnswer(),500)).append("\n实际回答：").append(shortText(r.getAnswerExcerpt(),1000))
                        .append("\n结果：").append(r.getOutcome()).append("；").append(shortText(r.getReason(),300)).append("\n\n");
                    if(evidence.length()>8000) break;
                }
                sample.setEvidence(evidence.toString()); em.persist(sample);
                if(!rule.isIncludeManual() && !"SCHEDULED".equals(run.getTriggerType())) continue;
                var state=state(account,model,sample.getFingerprint(),rule); state.setUpdatedAt(at); em.flush();
                var window=window(account.getId(),model,sample.getFingerprint(),rule,at);
                var event=evaluate(state,window,rule,sample,account,at);
                if(event!=null) events.add(event);
            }
            var deliverable=events.stream().filter(e -> !e.isMuted()).toList();
            if(!deliverable.isEmpty()) {
                String body=String.join("\n\n--------------------\n\n",deliverable.stream().map(Event::getSummary).toList());
                String title="[PoolGuard] 稳定性告警 · "+account.getEmailMasked();
                if(deliverable.stream().allMatch(e -> e.getKind().equals("RECOVERY"))) title="[PoolGuard] 稳定性恢复 · "+account.getEmailMasked();
                queue(rule,account.getId(),run.getId(),title,body,at);
            }
            return null;
        });
    }
    private Event evaluate(State state,Window w,Rule rule,Sample sample,ManagedAccount account,OffsetDateTime at) {
        if(!rule.isEnabled() || !account.getMonitoring() || !account.getSourcePresent() || !account.modelsToDetect().contains(state.getModel())) return null;
        // Errors do not create or resolve an incident, even if old samples still cross a threshold.
        if(sample.getOutcome().equals("ERROR") || w.valid()<rule.getWindowSize()) return null;
        Sample latestFailure=w.validSamples().stream().filter(s -> s.getOutcome().equals("FAIL")).findFirst().orElse(null);
        String kind=null;
        if(!state.isActive() && w.failures()>=rule.getFailureThreshold()) {
            state.setActive(true); state.setIncidentId(UUID.randomUUID()); state.setOpenedAt(at); kind="OPEN";
        } else if(state.isActive() && w.failures()<=rule.getRecoveryFailures() && w.trailingPasses()>=rule.getRecoveryPasses()) {
            state.setActive(false); kind="RECOVERY";
        } else if(state.isActive() && w.failures()>=rule.getFailureThreshold() && latestFailure!=null
                && !latestFailure.getId().equals(state.getLastEventFailureId())
                && (state.getLastEventAt()==null || !at.isBefore(state.getLastEventAt().plusMinutes(rule.getReminderMinutes())))) kind="REMINDER";
        if(kind==null) return null;
        var event=new Event(); event.setId(UUID.randomUUID()); event.setIncidentId(state.getIncidentId());
        event.setAccountId(account.getId()); event.setRunId(sample.getRunId()); event.setModel(state.getModel()); event.setKind(kind); event.setCreatedAt(at);
        event.setObjectLabel(shortText(account.getProjectCode()+" / "+account.getExternalAccountId()+" · "+account.getEmailMasked(),512));
        event.setMuted(state.getMutedUntil()!=null && at.isBefore(state.getMutedUntil()));
        String label=switch(kind) { case "OPEN" -> "频繁检测未通过（疑似降智）"; case "RECOVERY" -> "稳定性恢复"; default -> "持续不稳定提醒"; };
        String summary=label+"\n项目："+account.getProjectCode()+"\n账号／渠道："+account.getEmailMasked()+"（"+account.getExternalAccountId()+"）"
            +"\n模型："+state.getModel()+"\n最近 "+w.valid()+" 次有效检测：通过 "+(w.valid()-w.failures())+" 次，失败 "+w.failures()+" 次"
            +"，失败率 "+String.format(Locale.ROOT,"%.1f",100.0*w.failures()/w.valid())+"%"
            +"\n统计时段："+notificationTime(w.from())+" ～ "+notificationTime(at)+"\n同期接口异常："+w.errors()+" 次（不计入降智率）"
            +"\n最近确认的渠道状态："+(account.getRemoteEnabled()?"启用":"停用")+"；自动隔离："+account.getDisabledByGuard()
            +"\n批次："+sample.getRunId()+"\n题库版本："+state.getFingerprint()+"\n";
        for(var failure:w.validSamples().stream().filter(s -> s.getOutcome().equals("FAIL")).limit(3).toList())
            summary+="\n失败时间："+notificationTime(failure.getCreatedAt())+"；批次："+failure.getRunId()+"\n"+failure.getEvidence();
        if(!config.getPublicUrl().isBlank()) summary+="\n查看记录："+config.getPublicUrl();
        event.setSummary(summary); em.persist(event);
        state.setLastEventAt(at); state.setLastEventFailureId(latestFailure==null?null:latestFailure.getId());
        return event;
    }
    static String notificationTime(OffsetDateTime time) {
        return time==null?"无有效检测":time.atZoneSameInstant(java.time.ZoneId.of("Asia/Shanghai"))
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss '北京时间（UTC+08:00）'",Locale.ROOT));
    }
    private List<Sample> samples(UUID account,String model,String fingerprint,Rule rule,OffsetDateTime since,boolean validOnly,int limit) {
        String q="from QualitySample s where s.accountId=:a and s.model=:m and s.fingerprint=:f and s.createdAt>=:since"
            +(rule.isIncludeManual()?"":" and s.triggerType='SCHEDULED'")
            +(validOnly?" and s.outcome in ('PASS','FAIL')":"")+" order by s.createdAt desc,s.id desc";
        return em.createQuery(q,Sample.class).setParameter("a",account).setParameter("m",model).setParameter("f",fingerprint)
            .setParameter("since",since).setMaxResults(limit).getResultList();
    }
    private Window window(UUID account,String model,String fingerprint,Rule rule,OffsetDateTime at) {
        var since=at.minusHours(rule.getMaxAgeHours());
        var valid=samples(account,model,fingerprint,rule,since,true,rule.getWindowSize());
        var timeline=samples(account,model,fingerprint,rule,since,false,Math.max(40,rule.getRecoveryPasses()));
        var from=valid.size()==rule.getWindowSize()?valid.get(valid.size()-1).getCreatedAt():since;
        long errors=em.createQuery("select count(s) from QualitySample s where s.accountId=:a and s.model=:m and s.fingerprint=:f"
            +" and s.createdAt>=:since and s.outcome='ERROR'"+(rule.isIncludeManual()?"":" and s.triggerType='SCHEDULED'"),Long.class)
            .setParameter("a",account).setParameter("m",model).setParameter("f",fingerprint).setParameter("since",from).getSingleResult();
        int streak=0; for(var s:timeline) { if(!"PASS".equals(s.getOutcome())) break; streak++; }
        return new Window(valid.size(),(int)valid.stream().filter(s -> s.getOutcome().equals("FAIL")).count(),errors,streak,
            valid.isEmpty()?null:valid.get(valid.size()-1).getCreatedAt(),
            timeline.stream().limit(40).map(s -> new Point(s.getId(),s.getRunId(),s.getOutcome(),s.getCreatedAt())).toList(),valid);
    }
    public List<Row> rows() {return rowsPage(1,Integer.MAX_VALUE,"","",false).rows();}
    public record RowsPage(List<Row> rows,long total,int page,int pageSize,long monitored,long active) {}
    public RowsPage rowsPage(int page,int size,String project,String search,boolean onlyAlerts) {
        if(page<1 || size<1) throw new IllegalArgumentException("页码无效");
        return transactions.execute(tx -> {
            var current=policies.findByActiveTrueOrderBySortOrderAsc();var rows=new ArrayList<Row>();var at=now();
            var saved=em.createQuery("from AlertState where model <> '__availability__'",State.class).getResultList();
            var states=new HashMap<UUID,State>();saved.forEach(v -> states.put(v.getId(),v));
            long total=0,monitored=0,active=saved.stream().filter(State::isActive).count();
            for(var account:accounts.findAll()) {
                var models=new LinkedHashSet<>(account.modelsToDetect());
                saved.stream().filter(v -> v.getAccountId().equals(account.getId()) && v.isActive()).map(State::getModel).forEach(models::add);
                for(var model:models) {
                    var state=states.get(stateId(account.getId(),model));
                    if(!account.getSourcePresent() && state==null) continue;
                    if(account.getSourcePresent() && account.getMonitoring() && account.modelsToDetect().contains(model)) monitored++;
                    if(project!=null && !project.isBlank() && !project.equals(account.getProjectCode())) continue;
                    if(search!=null && !search.isBlank() && !(account.getProjectCode()+" "+account.getExternalAccountId()+" "+account.getEmailMasked()+" "+model).toLowerCase(Locale.ROOT).contains(search.toLowerCase(Locale.ROOT))) continue;
                    if(onlyAlerts && (state==null || !state.isActive())) continue;
                    total++;if(total<=((long)page-1)*size || rows.size()>=size) continue;
                    var rule=effective(account);var selected=com.poolguard.service.PolicySelection.forModel(current,account.getProjectCode(),model).stream().filter(p -> !p.isObserveOnly()).toList();
                    var fp=fingerprint(model,selected);var w=window(account.getId(),model,fp,rule,at);
                    boolean matching=state!=null && fp.equals(state.getFingerprint()) && evaluationSignature(rule).equals(state.getRuleSignature());
                    boolean isActive=state!=null && state.isActive();var latest=w.timeline().isEmpty()?null:w.timeline().get(0);
                    String status=!rule.isEnabled()?"OFF":!account.getMonitoring() || !account.getSourcePresent() || !account.modelsToDetect().contains(model)?"PAUSED":
                        isActive && !matching?"CONFIG_CHANGED":latest!=null && latest.outcome().equals("ERROR")?"ERROR":w.valid()<rule.getWindowSize()?"INSUFFICIENT":isActive?"ALERT":"NORMAL";
                    rows.add(new Row(stateId(account.getId(),model),account.getId(),account.getProjectCode(),account.getExternalAccountId(),account.getEmailMasked(),model,
                        account.getMonitoring(),account.getSourcePresent(),account.getRemoteEnabled(),account.modelsToDetect().contains(model),rule.getScope(),rule,status,isActive,
                        w.valid(),w.failures(),w.errors(),w.valid()==0?null:100.0*w.failures()/w.valid(),w.from(),latest==null?null:latest.at(),state==null?null:state.getMutedUntil(),w.timeline()));
                }
            }
            return new RowsPage(rows,total,page,size,monitored,active);
        });
    }
    public List<String> warnings() {
        var warnings=new ArrayList<String>();
        if(!settings.schedulerEnabled()) warnings.add("自动调度已暂停；仅诊断不会累计质量告警样本");
        for(var r:rules()) if(r.isEnabled() && (long)(r.getWindowSize()-1)*settings.intervalSeconds()>=r.getMaxAgeHours()*3600L)
            warnings.add(r.getScope()+"：按当前周期无法在 "+r.getMaxAgeHours()+" 小时内稳定积累 "+r.getWindowSize()+" 次；请增大时间跨度、缩小窗口或缩短周期");
        return warnings;
    }
    public List<Map<String,Object>> operational() {
        var output=new ArrayList<Map<String,Object>>();
        for(var a:accounts.findAll()) {
            String reason=availabilityProblem(a);
            if(reason!=null) output.add(Map.of("accountId",a.getId(),"name",a.getEmailMasked(),"project",a.getProjectCode(),"reason",reason));
        }
        return output;
    }
    private String availabilityProblem(ManagedAccount a) {
        if(!a.getSourcePresent() || !a.getMonitoring()) return null;
        if(a.getLastFailureReason()!=null && a.getLastFailureReason().startsWith("状态回写未确认")) return a.getLastFailureReason();
        if(a.getConsecutiveErrors()>=3) return "连续 "+a.getConsecutiveErrors()+" 轮接口异常，尚未获得有效检测结果";
        var valid=a.getLastValidCheckAt()==null?a.getCreatedAt():a.getLastValidCheckAt();
        if(settings.stale(valid)) return "有效检测已过期，请检查上游连接、目录同步和调度状态";
        return null;
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000,initialDelay=60000)
    public void monitorAvailability() {
        locked(() -> {
            for(var a:accounts.findAll()) {
                if(!a.getMonitoring() || !a.getSourcePresent()) continue;
                var rule=effective(a);if(!rule.isEnabled()) continue;
                var state=state(a,"__availability__","availability-v1",rule);String problem=availabilityProblem(a);
                if((problem!=null)==state.isActive()) continue;
                state.setActive(problem!=null);state.setUpdatedAt(now());
                if(problem!=null) state.setIncidentId(UUID.randomUUID());
                var event=new Event();event.setId(UUID.randomUUID());event.setIncidentId(state.getIncidentId());event.setAccountId(a.getId());event.setModel("可用性 / 检测新鲜度");
                event.setKind(problem==null?"UP":"DOWN");event.setObjectLabel(a.getProjectCode()+" / "+a.getExternalAccountId());
                event.setSummary(problem==null?"已重新获得有效检测结果":problem);event.setCreatedAt(now());em.persist(event);
                queue(rule,a.getId(),null,"[PoolGuard] "+(problem==null?"可用性恢复":"可用性异常")+" · "+a.getEmailMasked(),event.getSummary(),now());
            }
            return null;
        });
    }
    public void mute(UUID accountId,String model,int hours) {
        locked(() -> {
            var account=accounts.findById(accountId).orElseThrow(() -> new IllegalArgumentException("对象不存在"));
            if(!account.canRetestModel(model)) throw new IllegalArgumentException("模型未配置");
            var rule=effective(account); var s=state(account,model,fingerprint(model,com.poolguard.service.PolicySelection.forModel(policies.findByActiveTrueOrderBySortOrderAsc(),account.getProjectCode(),model).stream().filter(p -> !p.isObserveOnly()).toList()),rule);
            s.setMutedUntil(hours==0?null:now().plusHours(hours));
            if(hours>0) em.createQuery("update AlertDelivery set status='SKIPPED',lastError='静音后取消同对象待发送的合并通知' where accountId=:a and status='PENDING'")
                .setParameter("a",accountId).executeUpdate();
            return null;
        });
    }
    public List<Sample> evidence(UUID accountId,String model) {
        if(!accounts.existsById(accountId)) throw new IllegalArgumentException("对象不存在");
        return em.createQuery("from QualitySample where accountId=:a and model=:m order by createdAt desc,id desc",Sample.class)
            .setParameter("a",accountId).setParameter("m",model).setMaxResults(1000).getResultList();
    }
    public Map<String,Object> history(String type,int page) {
        if(page<1 || page>100000) throw new IllegalArgumentException("页码无效");
        String entity=type.equals("events")?"AlertEvent":"AlertDelivery";
        var items=em.createQuery("from "+entity+" order by createdAt desc,id desc").setFirstResult((page-1)*20).setMaxResults(20).getResultList();
        var total=em.createQuery("select count(e) from "+entity+" e",Long.class).getSingleResult();
        // Render legacy masked snapshots using the current directory without rewriting audit records.
        var accountIds=new HashSet<UUID>();
        for(Object item:items) {
            UUID id=item instanceof Event event?event.getAccountId():((Delivery)item).getAccountId();
            if(id!=null) accountIds.add(id);
        }
        var owners=new HashMap<UUID,ManagedAccount>();
        accounts.findAllById(accountIds).forEach(a -> owners.put(a.getId(),a));
        var display=new ArrayList<com.fasterxml.jackson.databind.node.ObjectNode>();
        for(Object item:items) {
            com.fasterxml.jackson.databind.node.ObjectNode view=mapper.valueToTree(item);
            UUID id=item instanceof Event event?event.getAccountId():((Delivery)item).getAccountId();
            var owner=owners.get(id);
            if(owner!=null) {
                for(String field:List.of("objectLabel","summary","subject","body")) {
                    if(view.hasNonNull(field)) view.put(field,fullEmailInSnapshot(view.path(field).asText(),owner.getEmailMasked()));
                }
            }
            display.add(view);
        }
        return Map.of("items",display,"total",total,"page",page,"pageSize",20);
    }
    private String fullEmailInSnapshot(String text,String email) {
        int at=email.indexOf('@');
        if(at<=0 || email.contains("•••") || email.contains("***")) return text;
        String prefix=email.substring(0,1),domain=email.substring(at);
        return text.replace(prefix+"•••"+domain,email).replace(prefix+"***"+domain,email);
    }
    public Map<String,Object> transportStatus() {
        var smtp=sender.smtpView();
        return Map.of("emailReady",sender.emailReady(),"webhookReady",sender.webhookReady(),"workerEnabled",config.isWorkerEnabled(),
            "smtpHost",smtp.host(),"smtpPort",smtp.port(),"smtpSecurity",smtp.security());
    }
    private void queue(Rule rule,UUID account,UUID run,String title,String body,OffsetDateTime at) {
        if(rule.isEmailEnabled()) for(var recipient:NotificationSender.addresses(rule.getRecipients())) delivery("EMAIL",recipient,account,run,title,body,at);
        if(rule.isWebhookEnabled()) delivery("WEBHOOK","",account,run,title,body,at);
    }
    public void queueFinanceAlert(String title, String body) {
        locked(() -> {
            var rule = em.find(Rule.class, "global");
            if (rule.isEnabled()) queue(rule, null, null, title, body, now());
            return null;
        });
    }
    private Delivery delivery(String channel,String recipient,UUID account,UUID run,String title,String body,OffsetDateTime at) {
        var task=new Delivery(); task.setId(UUID.randomUUID()); task.setAccountId(account); task.setRunId(run); task.setChannel(channel);
        task.setRecipient(recipient); task.setSubject(title); task.setBody(body); task.setStatus("PENDING");
        task.setCreatedAt(at); task.setNextAttemptAt(at); em.persist(task); return task;
    }
    public UUID testNotification(TestInput input) {
        if(input.channel().equals("EMAIL") && !sender.emailReady()) throw new IllegalArgumentException("请先在 application.yml 配置 SMTP");
        if(input.channel().equals("WEBHOOK") && !sender.webhookReady()) throw new IllegalArgumentException("请先在 application.yml 配置 Webhook");
        var addresses=NotificationSender.addresses(input.recipient());
        if(input.channel().equals("EMAIL") && addresses.size()!=1) throw new IllegalArgumentException("测试邮件请填写一个收件人");
        return locked(() -> {
            if(em.createQuery("select count(d) from AlertDelivery d where d.accountId is null and d.subject='[PoolGuard] 告警通知测试' and d.createdAt>:since",Long.class)
                .setParameter("since",now().minusMinutes(1)).getSingleResult()>0) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"测试通知每分钟最多一次");
            return delivery(input.channel(),addresses.isEmpty()?"":addresses.get(0),null,null,"[PoolGuard] 告警通知测试",
                "这是一条 PoolGuard 测试通知，未执行渠道启停。",now()).getId();
        });
    }
    public void retry(UUID id) {
        locked(() -> {
            var task=em.find(Delivery.class,id);
            if(task==null || !"FAILED".equals(task.getStatus())) throw new IllegalArgumentException("只能重试发送失败的通知");
            task.setAttempts(0); task.setStatus("PENDING"); task.setNextAttemptAt(now()); task.setLastError(null); return null;
        });
    }
    private static String shortText(String s,int length) {
        if(s==null) return ""; return s.length()<=length?s:s.substring(0,length)+"…";
    }
}
