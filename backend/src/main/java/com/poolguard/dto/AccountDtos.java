package com.poolguard.dto;

import com.poolguard.model.AccountStatus;

import java.time.OffsetDateTime;
import java.util.UUID;

public final class AccountDtos {
    private AccountDtos() {}

    public record AccountResponse(
        UUID id,
        String externalId,
        String email,
        String project,
        String model,
        AccountStatus status,
        int score,
        Integer latencyMs,
        int checks,
        OffsetDateTime lastCheck,
        OffsetDateTime nextCheck,
        boolean monitoring,
        boolean sourcePresent,
        boolean disabledByGuard,
        int passStreak,
        String failureReason,
        boolean enabled,
        java.util.List<String> detectionModels,
        java.util.List<String> upstreamModels,
        OffsetDateTime modelsSyncedAt,
        String lastOutcome,
        OffsetDateTime lastValidCheckAt,
        boolean stale,
        boolean observeOnly,
        String pauseReason,
        int failStreak,
        String accessType,
        Integer upstreamStatus,
        String pauseCause,
        java.util.List<String> groups,
        String channelTarget,
        String manualControlModel
    ) {}

    public record AccessTypeRequest(
        @jakarta.validation.constraints.NotNull
        @jakarta.validation.constraints.Pattern(regexp="|gpt|gemini|claude|newapi|sub2api|deepseek|qwen|other")
        String accessType
    ) {}

    public record AccountActionRequest(String action, String model, Boolean applyControl, String reason) {
        public AccountActionRequest(String action) { this(action,null,null,null); }
        public AccountActionRequest(String action,String model) { this(action,model,null,null); }
    }

    public record DetectionModelsRequest(
        @jakarta.validation.constraints.NotEmpty
        @jakarta.validation.constraints.Size(max = 20)
        java.util.List<@jakarta.validation.constraints.NotBlank
            @jakarta.validation.constraints.Size(max = 200) String> models
    ) {}

    public record AccountSummary(
        long total,
        long healthy,
        long recovering,
        long degraded,
        long disabled
    ) {}
}
