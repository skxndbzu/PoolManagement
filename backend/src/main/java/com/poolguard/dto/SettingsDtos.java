package com.poolguard.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.OffsetDateTime;

public final class SettingsDtos {
    private SettingsDtos() {}

    public record SettingsResponse(
        int scheduleValue,
        String scheduleUnit,
        int restorePasses,
        int disableFailures,
        OffsetDateTime nextRunAt,
        boolean schedulerEnabled,
        int parallelism,
        int maxRunMinutes,
        int maxChecks,
        int retentionDays,
        String intervalMode
    ) {}

    public record SettingsRequest(
        @NotNull @Min(1) @Max(999) Integer scheduleValue,
        @NotBlank String scheduleUnit,
        @NotNull @Min(1) @Max(20) Integer restorePasses,
        @Min(1) @Max(20) Integer disableFailures,
        Boolean schedulerEnabled,
        @Min(1) @Max(4) Integer parallelism,
        @Min(1) @Max(1440) Integer maxRunMinutes,
        @Min(1) @Max(100000) Integer maxChecks,
        @Min(0) @Max(3650) Integer retentionDays
    ) {
        public SettingsRequest(Integer value,String unit,Integer restore,Integer disable) { this(value,unit,restore,disable,null,null,null,null,null); }
    }
}
