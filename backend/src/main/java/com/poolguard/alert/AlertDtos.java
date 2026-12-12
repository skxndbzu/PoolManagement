package com.poolguard.alert;

import jakarta.validation.constraints.*;
import java.time.OffsetDateTime;
import java.util.*;
import static com.poolguard.alert.AlertModels.*;

public final class AlertDtos {
    private AlertDtos() {}
    public record RuleInput(
        boolean enabled, @Min(1) @Max(1000) int windowSize,
        @Min(1) @Max(1000) int failureThreshold, @Min(1) @Max(720) int maxAgeHours,
        boolean includeManual, @Min(1) @Max(10080) int reminderMinutes,
        @Min(0) @Max(999) int recoveryFailures, @Min(1) @Max(1000) int recoveryPasses,
        boolean emailEnabled, boolean webhookEnabled, @NotNull @Size(max=2000) String recipients,
        @Min(0) long revision) {}
    public record Point(UUID id, UUID runId, String outcome, OffsetDateTime at) {}
    public record Window(int valid, int failures, long errors, int trailingPasses,
                         OffsetDateTime from, List<Point> timeline, List<Sample> validSamples) {}
    public record Row(UUID id, UUID accountId, String project, String externalId, String name, String model,
        boolean monitoring, boolean sourcePresent, boolean channelEnabled, boolean configuredModel,
        String ruleScope, Rule rule, String status, boolean active, int valid, int failures,
        long errors, Double failureRate, OffsetDateTime from, OffsetDateTime lastSampleAt,
        OffsetDateTime mutedUntil, List<Point> timeline) {}
    public record MuteInput(@Min(0) @Max(720) int hours) {}
    public record TestInput(@Pattern(regexp="EMAIL|WEBHOOK") @NotNull String channel,
                            @Size(max=320) String recipient) {}
}
