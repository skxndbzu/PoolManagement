package com.poolguard.service;

import com.poolguard.dto.PolicyDtos;
import com.poolguard.model.CheckPolicy;
import com.poolguard.model.MatchMode;
import com.poolguard.repository.CheckPolicyRepository;
import jakarta.transaction.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

@Service
public class PolicyService {
    private final CheckPolicyRepository repository;
    private final OperationLock lock;
    private final AuditService audit;
    private final jakarta.validation.Validator validator;
    private final org.springframework.transaction.support.TransactionTemplate transactions;

    public PolicyService(CheckPolicyRepository repository, OperationLock lock, org.springframework.transaction.PlatformTransactionManager manager, jakarta.validation.Validator validator, AuditService audit) {
        this.repository = repository; this.audit=audit;
        this.lock = lock;
        this.validator = validator;
        this.transactions = new org.springframework.transaction.support.TransactionTemplate(manager);
    }

    public List<PolicyDtos.PolicyResponse> list() {
        return repository.findAllByOrderBySortOrderAsc().stream().map(this::toResponse).toList();
    }

    public PolicyDtos.PolicyResponse create(PolicyDtos.PolicyRequest request) {
        return change(() -> {
        var policy=CheckPolicy.builder().id(UUID.randomUUID()).version(0).createdAt(now()).build();
        apply(policy,request,request.sortOrder()==null?repository.findAll().size()+1:request.sortOrder());
        audit.record("CREATE_POLICY",policy.getId().toString(),"新增题目；建议先试运行再参与启停");
        return toResponse(repository.save(policy));
        });
    }
    public PolicyDtos.PolicyResponse update(UUID id, PolicyDtos.PolicyRequest request) {
        return change(() -> {
            var policy=repository.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"检测策略不存在"));
            apply(policy,request,request.sortOrder()==null?policy.getSortOrder():request.sortOrder());
            audit.record("UPDATE_POLICY",id.toString(),"更新题目配置");return toResponse(repository.save(policy));
        });
    }

    public void delete(UUID id) {
        change(() -> {
        var policy=repository.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "检测策略不存在"));
        retire(policy);
        audit.record("DELETE_POLICY",id.toString(),"移出题库，保留历史及进行中批次引用");
        return null;
        });
    }

    public List<PolicyDtos.PolicyResponse> replace(List<PolicyDtos.PolicySave> items) { return replace(items,null); }
    public List<PolicyDtos.PolicyResponse> replace(List<PolicyDtos.PolicySave> items,String expectedRevision) {
        if (items == null || items.size() > 200) throw new IllegalArgumentException("问题集最多支持 200 道题");
        for (var item : items) {
            if (item == null) throw new IllegalArgumentException("题目不能为空");
            var violations = validator.validate(item);
            if (!violations.isEmpty()) throw new IllegalArgumentException(violations.iterator().next().getMessage());
        }
        return change(() -> {
            if(expectedRevision!=null && !expectedRevision.equals(revision())) throw new ResponseStatusException(HttpStatus.CONFLICT,"题库已被其他窗口修改，请刷新后合并修改");
            var keep = new java.util.HashSet<UUID>();
            int order = 1;
            for (var item : items) {
                var request = item.policy();
                validateAnswer(request.answer());
                var policy = item.id() == null
                    ? CheckPolicy.builder().id(UUID.randomUUID()).createdAt(now()).version(0).build()
                    : repository.findById(item.id()).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "检测策略不存在"));
                if (!keep.add(policy.getId())) throw new IllegalArgumentException("问题集包含重复 ID");
                apply(policy,request,order++);
                repository.save(policy);
            }
            for (var policy : repository.findAll()) if (!keep.contains(policy.getId())) retire(policy);
            audit.record("SAVE_POLICIES","policy-set","保存问题集，共 "+items.size()+" 道；未变更内容保留版本");
            return list();
        });
    }

    public String revision() {
        try {return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(list().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));}
        catch(Exception e) {throw new IllegalStateException(e);}
    }
    private void retire(CheckPolicy policy) {
        policy.setRetired(true);policy.setActive(false);policy.setUpdatedAt(now());repository.save(policy);
    }
    public java.util.Map<String,Object> catalog() {return change(() -> java.util.Map.of("items",list(),"revision",revision()));}
    private void apply(CheckPolicy p,PolicyDtos.PolicyRequest r,int order) {
        validateAnswer(r.answer());
        var mode=r.matchMode()==null?(p.getMatchMode()==null?MatchMode.FUZZY:p.getMatchMode()):r.matchMode();
        double tolerance=r.tolerance()==null?p.getTolerance():r.tolerance();
        if(!Double.isFinite(tolerance) || tolerance<0) throw new IllegalArgumentException("数值容差必须为非负有限数值");
        try {
            if(mode==MatchMode.NUMERIC) new java.math.BigDecimal(r.answer().strip());
            if(mode==MatchMode.JSON) new com.fasterxml.jackson.databind.ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(r.answer());
        } catch(Exception e) {throw new IllegalArgumentException("标准答案与所选判分方式不匹配");}
        String before=java.util.Arrays.asList(p.getTitle(),p.getExpectedAnswer(),p.getMatchMode(),p.getCapabilityTag(),p.getSortOrder(),p.getActive(),PolicySelection.scope(p.getProjectScope()),PolicySelection.scope(p.getModelScope()),p.isObserveOnly(),p.getTolerance()).toString();
        p.setTitle(r.title());p.setExpectedAnswer(r.answer());p.setMatchMode(mode);p.setCapabilityTag(r.model());p.setSortOrder(order);
        p.setActive(r.active()==null || r.active());
        if(r.projectScope()!=null) p.setProjectScope(PolicySelection.scope(r.projectScope()));
        if(r.modelScope()!=null) p.setModelScope(PolicySelection.scope(r.modelScope()));
        if(r.observeOnly()!=null) p.setObserveOnly(r.observeOnly());
        p.setTolerance(tolerance);
        String after=java.util.Arrays.asList(p.getTitle(),p.getExpectedAnswer(),p.getMatchMode(),p.getCapabilityTag(),p.getSortOrder(),p.getActive(),PolicySelection.scope(p.getProjectScope()),PolicySelection.scope(p.getModelScope()),p.isObserveOnly(),p.getTolerance()).toString();
        if(!before.equals(after)) {p.setVersion(p.getVersion()+1);p.setUpdatedAt(now());}
    }
    private void validateAnswer(String answer) {
        if (answer.startsWith("keywords:") && answer.substring(9).isBlank())
            throw new IllegalArgumentException("keywords: 后必须填写至少一个关键词");
    }

    private <T> T change(java.util.function.Supplier<T> operation) {
        try (var lease = lock.acquire()) {
            lease.assertHeld();
            return transactions.execute(status -> operation.get());
        }
    }

    private PolicyDtos.PolicyResponse toResponse(CheckPolicy policy) {
        return new PolicyDtos.PolicyResponse(policy.getId(), policy.getTitle(), policy.getExpectedAnswer(),
            policy.getCapabilityTag(), policy.getSortOrder(), Boolean.TRUE.equals(policy.getActive()), policy.getVersion(), policy.getMatchMode(),PolicySelection.scope(policy.getProjectScope()),PolicySelection.scope(policy.getModelScope()),policy.isObserveOnly(),policy.getTolerance());
    }

    private OffsetDateTime now() { return OffsetDateTime.now(ZoneOffset.UTC); }
}
