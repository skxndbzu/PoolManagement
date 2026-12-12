package com.poolguard.repository;

import com.poolguard.model.DetectionRun;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface DetectionRunRepository extends JpaRepository<DetectionRun, UUID>, org.springframework.data.jpa.repository.JpaSpecificationExecutor<DetectionRun> {
    List<DetectionRun> findTop20ByOrderByStartedAtDesc();
    List<DetectionRun> findTop12ByTriggerTypeOrderByStartedAtDesc(String triggerType);
    java.util.List<DetectionRun> findByStatus(com.poolguard.model.RunStatus status);
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Query("update DetectionRun r set r.stopRequested=true where r.id=:id and r.status=com.poolguard.model.RunStatus.RUNNING and r.stopRequested=false")
    int requestStop(UUID id);
    @org.springframework.data.jpa.repository.Query("select r.stopRequested from DetectionRun r where r.id=:id")
    boolean isStopRequested(UUID id);
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Query("update DetectionRun r set r.heartbeatAt=:at where r.id=:id and r.status=com.poolguard.model.RunStatus.RUNNING")
    void heartbeat(UUID id, java.time.OffsetDateTime at);
}
