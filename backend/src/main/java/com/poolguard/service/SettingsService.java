package com.poolguard.service;

import com.poolguard.dto.SettingsDtos;
import com.poolguard.model.AppSetting;
import com.poolguard.repository.AppSettingRepository;
import jakarta.transaction.Transactional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

@Service
public class SettingsService {
    private static final String SCHEDULE_VALUE = "schedule_value";
    private static final String SCHEDULE_UNIT = "schedule_unit";
    private static final String RESTORE_PASSES = "restore_passes";
    private static final String DISABLE_FAILURES = "disable_failures";
    private static final String NEXT_RUN_AT = "next_run_at";

    private final AppSettingRepository repository;
    private final OperationLock lock;
    private final org.springframework.transaction.support.TransactionTemplate transactions;
    @Value("${poolguard.detection.disable-failures:2}")
    private int defaultDisableFailures;
    @Value("${poolguard.scheduler.enabled:true}") private boolean defaultSchedulerEnabled;

    public SettingsService(AppSettingRepository repository, OperationLock lock, org.springframework.transaction.PlatformTransactionManager manager) {
        this.repository = repository;
        this.lock = lock;
        this.transactions = new org.springframework.transaction.support.TransactionTemplate(manager);
    }

    public SettingsDtos.SettingsResponse get() {
        int value = intValue(SCHEDULE_VALUE, 5);
        String unit = stringValue(SCHEDULE_UNIT, "minutes");
        int restorePasses = intValue(RESTORE_PASSES, 1);
        OffsetDateTime nextRun = nextRunAt();
        return new SettingsDtos.SettingsResponse(value, unit, restorePasses, disableFailures(), schedulerEnabled()?nextRun:null,
            schedulerEnabled(),parallelism(),maxRunMinutes(),maxChecks(),retentionDays(),"AFTER_COMPLETION");
    }

    public SettingsDtos.SettingsResponse update(SettingsDtos.SettingsRequest request) {
        if (request == null || request.scheduleValue() == null || request.restorePasses() == null
                || request.scheduleValue() < 1 || request.scheduleValue() > 999
                || request.restorePasses() < 1 || request.restorePasses() > 20
                || (request.disableFailures() != null && (request.disableFailures() < 1 || request.disableFailures() > 20))
                || !isSupportedUnit(request.scheduleUnit())) {
            throw new IllegalArgumentException("间隔必须为 1–999，单位为 minutes/hours/days，恢复和禁用轮数必须为 1–20");
        }
        try (var lease = lock.acquire()) {
        lease.assertHeld();
        return transactions.execute(status -> {
        boolean scheduleChanged=scheduleValue()!=request.scheduleValue() || !scheduleUnit().equals(request.scheduleUnit())
            || Boolean.TRUE.equals(request.schedulerEnabled()) && !schedulerEnabled();
        put(SCHEDULE_VALUE, String.valueOf(request.scheduleValue()));
        put(SCHEDULE_UNIT, request.scheduleUnit());
        put(RESTORE_PASSES, String.valueOf(request.restorePasses()));
        // 旧版客户端未提交此字段时，保留现有阈值。
        if (request.disableFailures() != null) put(DISABLE_FAILURES, String.valueOf(request.disableFailures()));
        if(request.schedulerEnabled()!=null) put("scheduler_enabled",request.schedulerEnabled().toString());
        if(request.parallelism()!=null) { range(request.parallelism(),1,4); put("parallelism",request.parallelism().toString()); }
        if(request.maxRunMinutes()!=null) { range(request.maxRunMinutes(),1,1440); put("max_run_minutes",request.maxRunMinutes().toString()); }
        if(request.maxChecks()!=null) { range(request.maxChecks(),1,100000); put("max_checks",request.maxChecks().toString()); }
        if(request.retentionDays()!=null) { range(request.retentionDays(),0,3650); put("retention_days",request.retentionDays().toString()); }
        if(scheduleChanged) put(NEXT_RUN_AT, OffsetDateTime.now(ZoneOffset.UTC).plus(request.scheduleValue(), unit(request.scheduleUnit())).toString());
        return get();
        });
        }
    }

    @Transactional
    public void moveNextRunForward() {
        OffsetDateTime base = OffsetDateTime.now(ZoneOffset.UTC);
        put(NEXT_RUN_AT, base.plus(intValue(SCHEDULE_VALUE, 5), unit(stringValue(SCHEDULE_UNIT, "minutes"))).toString());
    }

    public OffsetDateTime nextRunAt() {
        String raw = stringValue(NEXT_RUN_AT, null);
        if (raw == null) return OffsetDateTime.now(ZoneOffset.UTC);
        try {
            return OffsetDateTime.parse(raw);
        } catch (Exception ignored) {
            try {
                return OffsetDateTime.parse(raw.replace(' ', 'T'));
            } catch (Exception ignoredAgain) {
                return OffsetDateTime.now(ZoneOffset.UTC);
            }
        }
    }

    public int scheduleValue() { return intValue(SCHEDULE_VALUE, 5); }
    public boolean schedulerEnabled() { return Boolean.parseBoolean(stringValue("scheduler_enabled",String.valueOf(defaultSchedulerEnabled))); }
    public int parallelism() { return Math.min(4,Math.max(1,intValue("parallelism",2))); }
    public int maxRunMinutes() { return Math.max(1,intValue("max_run_minutes",120)); }
    public int maxChecks() { return Math.max(1,intValue("max_checks",20000)); }
    public int retentionDays() { return Math.max(0,intValue("retention_days",0)); }
    public long intervalSeconds() { return (long)scheduleValue()*switch(scheduleUnit()) {case "hours" -> 3600;case "days" -> 86400;default -> 60;}; }
    public OffsetDateTime freshSince() {
        return OffsetDateTime.now().minusSeconds(Math.max(600, intervalSeconds() * 2));
    }
    public boolean stale(OffsetDateTime lastValid) { return lastValid == null || lastValid.isBefore(freshSince()); }
    private void range(int value,int min,int max) { if(value<min || value>max) throw new IllegalArgumentException("设置值超出允许范围"); }
    public String scheduleUnit() { return stringValue(SCHEDULE_UNIT, "minutes"); }
    public int disableFailures() { return Math.max(1, intValue(DISABLE_FAILURES, defaultDisableFailures)); }

    private void put(String key, String value) {
        AppSetting setting = repository.findById(key).orElseGet(() -> new AppSetting(key, value, OffsetDateTime.now(ZoneOffset.UTC)));
        setting.setValue(value);
        setting.setUpdatedAt(OffsetDateTime.now(ZoneOffset.UTC));
        repository.save(setting);
    }

    private int intValue(String key, int fallback) {
        try { return Integer.parseInt(stringValue(key, String.valueOf(fallback))); }
        catch (NumberFormatException ignored) { return fallback; }
    }

    private String stringValue(String key, String fallback) {
        return repository.findById(key).map(AppSetting::getValue).orElse(fallback);
    }

    private boolean isSupportedUnit(String unit) { return "minutes".equals(unit) || "hours".equals(unit) || "days".equals(unit); }
    private ChronoUnit unit(String value) { return switch (value) { case "hours" -> ChronoUnit.HOURS; case "days" -> ChronoUnit.DAYS; default -> ChronoUnit.MINUTES; }; }
}
