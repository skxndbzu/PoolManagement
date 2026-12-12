package com.poolguard.service;

import com.poolguard.adapter.*;
import com.poolguard.dto.AccountDtos;
import com.poolguard.model.*;
import com.poolguard.repository.ManagedAccountRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import java.time.OffsetDateTime;
import java.util.stream.Collectors;

@Service
public class AccountService {
    private final ManagedAccountRepository repository;
    private final ProjectAdapterRegistry adapters;
    private final OperationLock lock;
    private final AccountSyncService sync;
    private final SettingsService settings;
    private final AuditService audit;
    @org.springframework.beans.factory.annotation.Autowired private com.poolguard.repository.CheckPolicyRepository planPolicies;
    public AccountService(ManagedAccountRepository repository, ProjectAdapterRegistry adapters, OperationLock lock, AccountSyncService sync,SettingsService settings,AuditService audit) {
        this.repository=repository;this.adapters=adapters;this.lock=lock;this.sync=sync;this.settings=settings;this.audit=audit;
    }
    public List<AccountDtos.AccountResponse> search(String project, String search) {
        return repository.search(blank(project),blank(search)).stream().filter(ManagedAccount::getSourcePresent).map(this::toResponse).toList();
    }
    public AccountDtos.AccountSummary summary() {
        return summary(directory(), settings.freshSince());
    }
    private List<ManagedAccount> directory() {
        return repository.findAll().stream().filter(ManagedAccount::getSourcePresent).toList();
    }
    private AccountDtos.AccountSummary summary(List<ManagedAccount> all, OffsetDateTime cutoff) {
        var counts = all.stream().collect(Collectors.groupingBy(a -> displayStatus(a, cutoff), Collectors.counting()));
        return new AccountDtos.AccountSummary(all.size(), counts.getOrDefault(AccountStatus.HEALTHY, 0L),
            counts.getOrDefault(AccountStatus.RECOVERING, 0L), counts.getOrDefault(AccountStatus.DEGRADED, 0L),
            all.stream().filter(a -> !a.getRemoteEnabled()).count());
    }
    public record ProjectHealth(String project, int total, long enabled, long paused, long healthy, long attention) {}
    public record DirectoryHealth(AccountDtos.AccountSummary accounts, List<ProjectHealth> projects,
                                  List<AccountDtos.AccountResponse> priority) {}

    public DirectoryHealth overview() {
        var cutoff = settings.freshSince();
        var all = directory();
        var projects = new ArrayList<ProjectHealth>();
        var attention = new ArrayList<ManagedAccount>();
        var grouped = all.stream().collect(Collectors.groupingBy(ManagedAccount::getProjectCode, TreeMap::new, Collectors.toList()));
        grouped.forEach((code, rows) -> {
            int previous = attention.size();
            long enabled = 0, paused = 0, healthy = 0;
            for (var account : rows) {
                if (account.getRemoteEnabled()) enabled++;
                if (!account.getMonitoring()) paused++;
                if (displayStatus(account, cutoff) == AccountStatus.HEALTHY) healthy++;
                if (account.getLastFailureReason() != null || account.getDisabledByGuard() || stale(account, cutoff)) {
                    attention.add(account);
                }
            }
            projects.add(new ProjectHealth(code, rows.size(), enabled, paused, healthy, attention.size() - previous));
        });
        var priority = attention.stream()
            .sorted(Comparator.comparing((ManagedAccount a) -> a.getLastFailureReason() == null)
                .thenComparing(ManagedAccount::getUpdatedAt, Comparator.reverseOrder()).thenComparing(ManagedAccount::getId))
            .limit(5).map(a -> toResponse(a, cutoff)).toList();
        return new DirectoryHealth(summary(all, cutoff), projects, priority);
    }
    public Object page(int page,int size,String project,String search,String status,String sort) {
        if(page<1 || page>100000 || size<1 || size>100 || search.length()>200) throw new IllegalArgumentException("分页或搜索条件无效");
        var cutoff = settings.freshSince();
        org.springframework.data.jpa.domain.Specification<ManagedAccount> filter=(root,query,cb) -> {
            var ps=new ArrayList<jakarta.persistence.criteria.Predicate>();ps.add(cb.isTrue(root.get("sourcePresent")));
            if(project!=null && !project.isBlank() && !project.equals("all")) ps.add(cb.equal(root.get("projectCode"),project));
            if(!search.isBlank()) {
                String pattern="%"+search.toLowerCase(Locale.ROOT).replace("\\","\\\\").replace("%","\\%").replace("_","\\_")+"%";
                var parts=new ArrayList<jakarta.persistence.criteria.Predicate>();
                for(String field:List.of("emailMasked","externalAccountId","projectCode","model","detectionModels","accessType")) parts.add(cb.like(cb.lower(root.get(field)),pattern,'\\'));
                try {parts.add(cb.equal(root.get("id"),UUID.fromString(search)));} catch(IllegalArgumentException ignored) {}
                ps.add(cb.or(parts.toArray(jakarta.persistence.criteria.Predicate[]::new)));
            }
            var fresh=cb.greaterThanOrEqualTo(root.<OffsetDateTime>get("lastValidCheckAt"), cutoff);
            switch(status) {
                case "attention" -> ps.add(cb.or(cb.isNotNull(root.get("lastFailureReason")),cb.isTrue(root.get("disabledByGuard")),cb.isNull(root.get("lastValidCheckAt")),cb.not(fresh)));
                case "enabled" -> ps.add(cb.isTrue(root.get("remoteEnabled")));
                case "disabled" -> ps.add(cb.isFalse(root.get("remoteEnabled")));
                case "paused" -> ps.add(cb.isFalse(root.get("monitoring")));
                case "healthy" -> ps.add(cb.and(cb.equal(root.get("status"),AccountStatus.HEALTHY),fresh));
                case "stale" -> ps.add(cb.and(cb.equal(root.get("status"),AccountStatus.HEALTHY),cb.or(cb.isNull(root.get("lastValidCheckAt")),cb.not(fresh))));
                case "all","" -> {}
                default -> {try {ps.add(cb.equal(root.get("status"),AccountStatus.valueOf(status.toUpperCase(Locale.ROOT))));} catch(Exception e) {throw new IllegalArgumentException("状态筛选无效");}}
            }
            if("status".equals(sort)) {
                // Match the two labels displayed in the operating-state column.
                var stateRank=cb.<Integer>selectCase()
                    .when(cb.isTrue(root.get("remoteEnabled")),0)
                    .when(cb.isTrue(root.get("disabledByGuard")),1)
                    .when(cb.equal(root.get("upstreamStatus"),3),2)
                    .otherwise(3);
                var modeRank=cb.<Integer>selectCase()
                    .when(cb.isFalse(root.get("monitoring")),2)
                    .when(cb.isTrue(root.get("observeOnly")),1)
                    .otherwise(0);
                query.orderBy(cb.asc(stateRank),cb.asc(modeRank),cb.asc(root.get("emailMasked")),cb.asc(root.get("id")));
            }
            if("attention".equals(sort)) query.orderBy(cb.desc(cb.selectCase().when(cb.isNotNull(root.get("lastFailureReason")),1).otherwise(0)),cb.desc(root.get("updatedAt")),cb.asc(root.get("id")));
            return cb.and(ps.toArray(jakarta.persistence.criteria.Predicate[]::new));
        };
        var order="name".equals(sort)?org.springframework.data.domain.Sort.by("emailMasked","id"):"recent".equals(sort)?org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Order.desc("lastCheckAt"),org.springframework.data.domain.Sort.Order.asc("id")):org.springframework.data.domain.Sort.unsorted();
        var found=repository.findAll(filter,org.springframework.data.domain.PageRequest.of(page-1,size,order));
        return Map.of("items",found.map(a -> toResponse(a, cutoff)).getContent(),"total",found.getTotalElements(),"page",page,"totalPages",found.getTotalPages(),"summary",summary(directory(), cutoff));
    }
    public Object catalog() {return repository.catalog();}
    public Object plan() {
        var enabled=adapters.enabledAdapters().stream().map(ProjectAdapter::projectCode).collect(java.util.stream.Collectors.toSet());
        var monitored=repository.findAll().stream().filter(a -> a.getSourcePresent() && a.getMonitoring() && !a.modelsToDetect().isEmpty() && enabled.contains(a.getProjectCode())).toList();
        var questions=planPolicies.findByActiveTrueOrderBySortOrderAsc();
        long calls=monitored.stream().mapToLong(a -> a.modelsToDetect().stream().mapToLong(m -> PolicySelection.forModel(questions,a.getProjectCode(),m).size()).sum()).sum();
        return Map.of("accounts",monitored.size(),"models",monitored.stream().mapToInt(a -> a.modelsToDetect().size()).sum(),"questions",questions.size(),"calls",calls);
    }
    public List<AccountSyncService.Report> sync() {
        try(var batch=lock.acquireBatch(); var lease=lock.acquire()) { return sync.sync(lease); }
    }
    public AccountDtos.AccountResponse syncModels(UUID id) {
        try (var connectionLease = lock.acquire(); var lease = lock.acquireAccount(id)) {
            var account = repository.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "账号不存在"));
            if (!account.getSourcePresent()) throw new ResponseStatusException(HttpStatus.CONFLICT, "账号已从源项目移除");
            if (account.hasChannelPolicy())
                throw new ResponseStatusException(HttpStatus.CONFLICT, "请同步完整渠道目录以同时更新分组和首模型");
            var fetched = adapters.forProject(account.getProjectCode()).refreshModels(account.getExternalAccountId());
            if (fetched == null || fetched.size() > 500) throw new AdapterException("上游模型目录格式无效或超过 500 个模型");
            var models = new LinkedHashSet<String>();
            for (String model : fetched) {
                if (model == null || model.isBlank() || model.length() > 200 || model.chars().anyMatch(Character::isWhitespace)
                        || model.chars().anyMatch(Character::isISOControl))
                    throw new AdapterException("上游模型 ID 格式无效，已保留原目录");
                models.add(model);
            }
            lease.assertHeld();
            account.setUpstreamModels(String.join("\n", models));
            account.setModelsSyncedAt(java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC));
            return toResponse(repository.save(account));
        }
    }
    public AccountDtos.AccountResponse updateModels(UUID id, AccountDtos.DetectionModelsRequest request) {
        try (var global = lock.acquire(); var lease = lock.acquireAccount(id)) {
            var account = repository.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "账号不存在"));
            if (!account.getSourcePresent()) throw new ResponseStatusException(HttpStatus.CONFLICT, "账号已从源项目移除");
            if (account.hasChannelPolicy())
                throw new ResponseStatusException(HttpStatus.CONFLICT, "请在渠道详情的自动管控设置中选择检测模型");
            var models = new LinkedHashSet<String>();
            for (String value : request.models()) {
                String model = value.trim();
                if (model.isEmpty() || model.length() > 200 || model.chars().anyMatch(Character::isWhitespace)
                        || model.chars().anyMatch(Character::isISOControl))
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "模型 ID 不能包含空白或控制字符，且不能超过 200 字符");
                models.add(model);
            }
            lease.assertHeld();
            if(!new java.util.HashSet<>(account.modelsToDetect()).equals(models)) {
                account.setDetectionModels(String.join("\n", models));
                account.setPassStreak(0);account.setFailStreak(0);account.setEvaluationFingerprint(null);
                account.setControlEpoch(account.getControlEpoch()+1);
                audit.record("UPDATE_MODELS",id.toString(),"修改定时检测范围，计数从新范围重新开始");
            }
            return toResponse(repository.save(account));
        }
    }
    public AccountDtos.AccountResponse action(UUID id, AccountDtos.AccountActionRequest request) {
        try(var connectionLease=lock.acquire();var lease=lock.acquireAccount(id)) {
            var account=repository.findById(id).orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"账号不存在"));
            if (!account.getSourcePresent()) throw new ResponseStatusException(HttpStatus.CONFLICT,"账号已从源项目移除");
            var adapter=adapters.forProject(account.getProjectCode());
            lease.assertHeld();
            String before="enabled="+account.getRemoteEnabled()+", monitoring="+account.getMonitoring()+", observeOnly="+account.isObserveOnly();
            audit.record("ACCOUNT_REQUEST_"+request.action(),id.toString(),before+"；原因："+(request.reason()==null?"未填写":request.reason().substring(0,Math.min(500,request.reason().length()))));
            switch(request.action()) {
                case "pause" -> { account.setMonitoring(false);account.setPauseCause("MANUAL");account.setPauseReason("人工暂停监测，远端启停未改变");account.setNextCheckAt(null); }
                case "resume" -> {
                    if(Objects.equals(account.getLastFailureReason(),account.getPauseReason())) account.setLastFailureReason(null);
                    account.setMonitoring(true);account.setPauseCause(null);account.setPauseReason(null);
                }
                case "observe" -> { account.setObserveOnly(true); }
                case "control" -> { account.setObserveOnly(false);account.setFailStreak(0);account.setPassStreak(0); }

                case "restore" -> {
                    adapter.setSchedulable(account.getExternalAccountId(),true);
                    account.setRemoteEnabled(true);
                    account.setMonitoring(true); account.setDisabledByGuard(false); account.setPassStreak(0);
                    account.setStatus(AccountStatus.UNTESTED); account.setLastFailureReason(null);account.setPauseReason(null);
                }
                case "disable" -> {
                    adapter.setSchedulable(account.getExternalAccountId(),false);
                    account.setRemoteEnabled(false);
                    account.setMonitoring(false); account.setDisabledByGuard(false); account.setPassStreak(0);
                    account.setStatus(AccountStatus.DISABLED); account.setNextCheckAt(null);account.setPauseReason("人工停用并暂停监测");
                }
                default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"不支持的账号动作");
            }
            if(java.util.Set.of("restore","disable").contains(request.action())) {
                account.setGuardOperationId(null);account.setFailStreak(0);
                account.setPauseCause("disable".equals(request.action())?"MANUAL":null);
                if("new-api".equals(account.getProjectCode())) account.setUpstreamStatus("disable".equals(request.action())?2:1);
            }
            account.setControlEpoch(account.getControlEpoch()+1);
            audit.record("ACCOUNT_COMPLETED_"+request.action(),id.toString(),before+" → enabled="+account.getRemoteEnabled()+", monitoring="+account.getMonitoring()+", observeOnly="+account.isObserveOnly());
            org.slf4j.LoggerFactory.getLogger(getClass()).info("[人工操作] project={} account={} email={} action={}",
                account.getProjectCode(), account.getExternalAccountId(), account.getEmailMasked(), request.action());
            return toResponse(repository.save(account));
        }
    }
    public AccountDtos.AccountResponse updateAccessType(UUID id, AccountDtos.AccessTypeRequest request) {
        try(var global=lock.acquire();var lease=lock.acquireAccount(id)) {
            var account=repository.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"账号不存在"));
            if(!"new-api".equals(account.getProjectCode())) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"仅 New API 渠道支持接入类型标签");
            if(!account.getSourcePresent()) throw new ResponseStatusException(HttpStatus.CONFLICT,"渠道已从源项目移除");
            account.setAccessType(request.accessType().isEmpty()?null:request.accessType());
            lease.assertHeld();
            return toResponse(repository.save(account));
        }
    }

    public AccountDtos.AccountResponse toResponse(ManagedAccount a) {
        return toResponse(a, settings.freshSince());
    }
    public AccountDtos.AccountResponse toResponse(ManagedAccount a, OffsetDateTime cutoff) {
        return new AccountDtos.AccountResponse(a.getId(),a.getExternalAccountId(),a.getEmailMasked(),a.getProjectCode(),a.getModel(),displayStatus(a, cutoff),
            a.getScore(),a.getLatencyMs(),a.getCheckCount(),a.getLastCheckAt(),a.getNextCheckAt(),a.getMonitoring(),a.getSourcePresent(),
            a.getDisabledByGuard(),a.getPassStreak(),a.getLastFailureReason(),a.getRemoteEnabled(),a.modelsToDetect(),
            a.modelsFromUpstream(),a.getModelsSyncedAt(),a.getLastOutcome(),a.getLastValidCheckAt(),stale(a, cutoff),a.isObserveOnly(),a.getPauseReason(),a.getFailStreak(),a.getAccessType(),a.getUpstreamStatus(),a.getPauseCause(),a.groupsFromUpstream(),a.getChannelTarget(),a.getManualControlModel());
    }
    private boolean stale(ManagedAccount a, OffsetDateTime cutoff) {
        return a.getLastValidCheckAt() == null || a.getLastValidCheckAt().isBefore(cutoff);
    }
    private AccountStatus displayStatus(ManagedAccount a, OffsetDateTime cutoff) {
        if(a.getStatus()==AccountStatus.HEALTHY && stale(a, cutoff)) return AccountStatus.STALE;
        return a.getStatus();
    }
    private String blank(String s) { return s==null||s.isBlank()?null:s; }
}
