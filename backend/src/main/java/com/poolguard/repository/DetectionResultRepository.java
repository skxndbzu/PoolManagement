package com.poolguard.repository;

import com.poolguard.model.DetectionResult;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface DetectionResultRepository extends JpaRepository<DetectionResult, UUID>,org.springframework.data.jpa.repository.JpaSpecificationExecutor<DetectionResult> {
    java.util.List<DetectionResult> findByRunIdAndAccountIdOrderByCreatedAtAsc(UUID runId, UUID accountId);
    java.util.List<DetectionResult> findByRunIdOrderByCreatedAtAsc(UUID runId);
}
