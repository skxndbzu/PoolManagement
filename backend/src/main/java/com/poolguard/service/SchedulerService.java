package com.poolguard.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.slf4j.LoggerFactory;
import java.time.OffsetDateTime;

@Component
public class SchedulerService {
    private final SettingsService settings;
    private final DetectionService detection;
    private final AccountSyncService sync;
    private final OperationLock lock;
    public SchedulerService(SettingsService settings,DetectionService detection,AccountSyncService sync,OperationLock lock) {
        this.settings=settings;this.detection=detection;this.sync=sync;this.lock=lock;
    }
    // Status-only polling never probes models or changes upstream channel status.
    // A running detection batch holds the same lease and performs its own sync.
    // Retry a busy lease promptly. Preflight and manual syncs also refresh the directory.
    @Scheduled(fixedDelay = 10000, initialDelay = 5000)
    public void syncNewApiStatus() {
        if (!settings.schedulerEnabled() || sync.nextChannelSync().isAfter(OffsetDateTime.now())) return;
        try(var batch=lock.acquireBatch();var lease=lock.acquire()) {
            if (sync.nextChannelSync().isAfter(OffsetDateTime.now())) return;
            for(var report:sync.sync(lease,"new-api")) if(!report.success())
                LoggerFactory.getLogger(getClass()).warn("New API 状态同步失败：{}",report.message());
        } catch(ResponseStatusException e) { LoggerFactory.getLogger(getClass()).debug("暂缓状态同步：{}",e.getReason()); }
    }
    @Scheduled(fixedDelayString="${poolguard.scheduler.tick-ms:30000}")
    public void dispatchDueRun() {
        if(!settings.schedulerEnabled()) return;
        if (settings.nextRunAt().isAfter(OffsetDateTime.now())) return;
        try { detection.startNow("SCHEDULED"); }
        catch(ResponseStatusException e) { LoggerFactory.getLogger(getClass()).debug("暂缓自动检测：{}",e.getReason()); }
    }
}
