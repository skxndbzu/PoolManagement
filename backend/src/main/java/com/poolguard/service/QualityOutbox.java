package com.poolguard.service;

import com.poolguard.alert.AlertService;
import com.poolguard.model.*;
import com.poolguard.repository.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.persistence.*;
import lombok.*;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.time.*;
import java.util.*;

@Service
public class QualityOutbox {
    @Entity(name="QualityOutboxTask") @Table(name="quality_outbox")
    @Getter @Setter @NoArgsConstructor
    public static class Task {
        @Id UUID id;
        @Column(nullable=false) UUID runId;
        @Column(nullable=false) UUID accountId;
        @Column(nullable=false,columnDefinition="TEXT") String models;
        @Column(nullable=false,columnDefinition="TEXT") String policies;
        @Column(nullable=false) OffsetDateTime createdAt;
        @Column(nullable=false) int attempts;
        @Column(nullable=false) OffsetDateTime nextAttemptAt;
        String lastError;
        @Column(nullable=false) boolean completed;
    }
    @PersistenceContext EntityManager em;
    private final ObjectMapper mapper;
    private final AlertService alerts;
    private final DetectionRunRepository runs;
    private final ManagedAccountRepository accounts;
    private final TransactionTemplate tx;
    private final OperationLock lock;
    public QualityOutbox(ObjectMapper mapper,AlertService alerts,DetectionRunRepository runs,ManagedAccountRepository accounts,
                         PlatformTransactionManager manager,OperationLock lock) {
        this.mapper=mapper;this.alerts=alerts;this.runs=runs;this.accounts=accounts;this.tx=new TransactionTemplate(manager);this.lock=lock;
    }
    public void prepare(DetectionRun run,ManagedAccount account,List<String> models,List<CheckPolicy> policies) {
        tx.executeWithoutResult(status -> {
            var task=new Task(); task.id=UUID.randomUUID(); task.runId=run.getId();task.accountId=account.getId();
            try { task.models=mapper.writeValueAsString(models);task.policies=mapper.writeValueAsString(policies); }
            catch(Exception e) { throw new IllegalStateException("无法保存检测快照",e); }
            task.createdAt=OffsetDateTime.now(ZoneOffset.UTC); task.nextAttemptAt=task.createdAt; em.persist(task);
        });
    }
    @Scheduled(fixedDelay=5000)
    public void drain() {
        try(var lease=lock.acquireQueue()) {
            var ids=tx.execute(s -> em.createQuery("select t.id from QualityOutboxTask t, DetectionRun r where t.runId=r.id and t.completed=false and t.nextAttemptAt<=:now and r.status<>com.poolguard.model.RunStatus.RUNNING order by t.createdAt",UUID.class)
                .setParameter("now",OffsetDateTime.now(ZoneOffset.UTC)).setMaxResults(50).getResultList());
            for(var id:ids) {
                try {
                    tx.executeWithoutResult(s -> {
                        var task=em.find(Task.class,id,LockModeType.PESSIMISTIC_WRITE);
                        if(task.completed) return;
                        try {
                            alerts.recordRound(runs.findById(task.runId).orElseThrow(),accounts.findById(task.accountId).orElseThrow(),
                                mapper.readValue(task.models,new TypeReference<List<String>>(){}),mapper.readValue(task.policies,new TypeReference<List<CheckPolicy>>(){}));
                        } catch(RuntimeException e) { throw e; } catch(Exception e) { throw new IllegalStateException(e); }
                        task.completed=true;task.lastError=null;
                    });
                } catch(Exception e) {
                    tx.executeWithoutResult(s -> {var task=em.find(Task.class,id);task.attempts++;task.lastError="告警汇总暂未完成，后台自动重试";
                        task.nextAttemptAt=OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(Math.min(3600,5L << Math.min(task.attempts,9)));});
                }
            }
        } catch(org.springframework.web.server.ResponseStatusException busy) {
            if(busy.getStatusCode().value()!=409) throw busy;
        }
    }
    public long pending() { return em.createQuery("select count(t) from QualityOutboxTask t where t.completed=false",Long.class).getSingleResult(); }
}
