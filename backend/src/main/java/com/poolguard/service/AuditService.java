package com.poolguard.service;

import jakarta.persistence.*;
import lombok.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.core.context.SecurityContextHolder;
import java.time.*;
import java.util.*;

@Service
public class AuditService {
    @PersistenceContext EntityManager em;
    @Entity(name="OperationAudit") @Table(name="operation_audit")
    @Getter @Setter @NoArgsConstructor
    public static class Entry {
        @Id UUID id;
        @Column(nullable=false) String actor;
        @Column(nullable=false) String action;
        @Column(nullable=false) String target;
        @Column(columnDefinition="TEXT") String detail;
        @Column(nullable=false) OffsetDateTime createdAt;
    }
    @Transactional public void record(String action,String target,String detail) {
        var auth=SecurityContextHolder.getContext().getAuthentication();
        var row=new Entry(); row.id=UUID.randomUUID(); row.actor=auth==null?"system":auth.getName();
        row.action=action; row.target=target; row.detail=detail; row.createdAt=OffsetDateTime.now(ZoneOffset.UTC); em.persist(row);
    }
    @Transactional(readOnly=true) public Map<String,Object> history(int page) {
        if(page<1 || page>100000) throw new IllegalArgumentException("页码无效");
        return Map.of("items",em.createQuery("from OperationAudit order by createdAt desc,id desc",Entry.class)
            .setFirstResult((page-1)*20).setMaxResults(20).getResultList(),"total",em.createQuery("select count(a) from OperationAudit a",Long.class).getSingleResult(),"page",page);
    }
}
