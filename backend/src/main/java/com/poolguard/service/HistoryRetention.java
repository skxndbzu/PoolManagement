package com.poolguard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;

@Service
public class HistoryRetention {
    @PersistenceContext EntityManager em;
    private final SettingsService settings;private final ObjectMapper mapper;private final TransactionTemplate tx;private final OperationLock lock;private final Path directory;
    public HistoryRetention(SettingsService settings,ObjectMapper mapper,PlatformTransactionManager manager,OperationLock lock,
        @Value("${poolguard.archive.directory:./data/archives}") String directory) {
        this.settings=settings;this.mapper=mapper;this.tx=new TransactionTemplate(manager);this.lock=lock;this.directory=Path.of(directory).toAbsolutePath().normalize();
    }
    @Scheduled(fixedDelay=3600000,initialDelay=60000)
    public void archive() {
        if(settings.retentionDays()==0) return;
        try(var lease=lock.acquireQueue()) {
            tx.executeWithoutResult(status -> {
                Integer maxHours=em.createQuery("select max(r.maxAgeHours) from AlertRule r",Integer.class).getSingleResult();
                var cutoff=OffsetDateTime.now(ZoneOffset.UTC).minusDays(Math.max(settings.retentionDays(),(maxHours==null?24:maxHours)/24+1));
                var ids=em.createQuery("select r.id from DetectionRun r where r.finishedAt<:at and r.status<>com.poolguard.model.RunStatus.RUNNING and not exists (select t.id from QualityOutboxTask t where t.runId=r.id and t.completed=false) order by r.finishedAt",UUID.class)
                    .setParameter("at",cutoff).setMaxResults(100).getResultList();
                var oldEvents=em.createQuery("from AlertEvent e where e.createdAt<:at and not exists (select s.id from AlertState s where s.incidentId=e.incidentId and s.active=true)",com.poolguard.alert.AlertModels.Event.class).setParameter("at",cutoff).setMaxResults(1000).getResultList();
                var oldDeliveries=em.createQuery("from AlertDelivery d where d.createdAt<:at and d.status in ('SENT','SKIPPED','FAILED')",com.poolguard.alert.AlertModels.Delivery.class).setParameter("at",cutoff).setMaxResults(1000).getResultList();
                var oldAudit=em.createQuery("from OperationAudit a where a.createdAt<:at",AuditService.Entry.class).setParameter("at",cutoff).setMaxResults(1000).getResultList();
                if(ids.isEmpty() && oldEvents.isEmpty() && oldDeliveries.isEmpty() && oldAudit.isEmpty()) return;
                var archive=new LinkedHashMap<String,Object>();archive.put("format","poolguard-history-v1");archive.put("archivedAt",OffsetDateTime.now(ZoneOffset.UTC));
                archive.put("runs",em.createQuery("from DetectionRun where id in :ids").setParameter("ids",ids).getResultList());
                for(var pair:List.of(new String[]{"results","DetectionResult"},new String[]{"samples","QualitySample"},new String[]{"outbox","QualityOutboxTask"}))
                    archive.put(pair[0],em.createQuery("from "+pair[1]+" where runId in :ids").setParameter("ids",ids).getResultList());
                archive.put("events",oldEvents);archive.put("deliveries",oldDeliveries);archive.put("audit",oldAudit);
                try {
                    Files.createDirectories(directory);var file=directory.resolve(UUID.randomUUID()+".json.gz");var temporary=directory.resolve(file.getFileName()+".tmp");
                    try(var gzip=new GZIPOutputStream(Files.newOutputStream(temporary,StandardOpenOption.CREATE_NEW))) {mapper.writeValue(gzip,archive);}
                    Files.move(temporary,file,StandardCopyOption.ATOMIC_MOVE);
                } catch(Exception e) {throw new IllegalStateException("归档写入失败，数据库历史未删除",e);}
                for(String entity:List.of("DetectionResult","QualitySample","QualityOutboxTask")) em.createQuery("delete from "+entity+" where runId in :ids").setParameter("ids",ids).executeUpdate();
                em.createQuery("delete from DetectionRun where id in :ids").setParameter("ids",ids).executeUpdate();
                for(var event:oldEvents) em.remove(event);
                for(var delivery:oldDeliveries) em.remove(delivery);
                for(var entry:oldAudit) em.remove(entry);
            });
        } catch(org.springframework.web.server.ResponseStatusException busy) {if(busy.getStatusCode().value()!=409) throw busy;}
    }
    public List<String> files() {
        if(!Files.isDirectory(directory)) return List.of();
        try(var files=Files.list(directory)) {return files.filter(p -> p.getFileName().toString().matches("[a-f0-9-]{36}\\.json\\.gz")).map(p -> p.getFileName().toString()).sorted().toList();}
        catch(java.io.IOException e) {throw new IllegalStateException("无法读取归档目录",e);}
    }
    public org.springframework.core.io.Resource file(String name) {
        if(!name.matches("[a-f0-9-]{36}\\.json\\.gz") || !Files.isRegularFile(directory.resolve(name))) throw new IllegalArgumentException("归档不存在");
        return new org.springframework.core.io.FileSystemResource(directory.resolve(name));
    }
}
