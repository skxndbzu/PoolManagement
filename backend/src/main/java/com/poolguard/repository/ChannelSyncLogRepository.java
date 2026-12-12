package com.poolguard.repository;

import com.poolguard.model.ChannelSyncLog;
import org.springframework.data.jpa.repository.JpaRepository;
import java.time.OffsetDateTime;
import java.util.*;

public interface ChannelSyncLogRepository extends JpaRepository<ChannelSyncLog, UUID> {
    Optional<ChannelSyncLog> findFirstByOrderBySyncedAtDesc();
    List<ChannelSyncLog> findTop20ByOrderBySyncedAtDesc();
    void deleteBySyncedAtBefore(OffsetDateTime cutoff);
}
