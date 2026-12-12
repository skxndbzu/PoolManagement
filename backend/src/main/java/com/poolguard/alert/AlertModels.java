package com.poolguard.alert;

import jakarta.persistence.*;
import lombok.*;
import java.time.OffsetDateTime;
import java.util.UUID;

// Quality history is independent of channel enable/disable operations.
public final class AlertModels {
    private AlertModels() {}
    @Entity(name="AlertRule") @Table(name="alert_rules")
    @Getter @Setter @NoArgsConstructor
    public static class Rule {
        @Id @Column(length=128) private String scope;
        private boolean enabled = true;
        private int windowSize = 20;
        private int failureThreshold = 3;
        private int maxAgeHours = 24;
        private boolean includeManual;
        private int reminderMinutes = 60;
        private int recoveryFailures = 1;
        private int recoveryPasses = 3;
        private boolean emailEnabled;
        private boolean webhookEnabled;
        @Column(length=2000) private String recipients = "";
        private long revision = 1;
    }
    @Entity(name="QualitySample")
    @Table(name="quality_samples", uniqueConstraints=@UniqueConstraint(name="uq_quality_round",columnNames={"run_id","account_id","model"}),
        indexes=@Index(name="idx_quality_window",columnList="account_id,model,fingerprint,created_at"))
    @Getter @Setter @NoArgsConstructor
    public static class Sample {
        @Id private UUID id;
        @Column(nullable=false) private UUID runId;
        @Column(nullable=false) private UUID accountId;
        @Column(nullable=false,length=200) private String model;
        @Column(nullable=false,length=64) private String fingerprint;
        @Column(nullable=false,length=16) private String outcome;
        @Column(nullable=false,length=16) private String triggerType;
        private int plannedQuestions;
        private int completedQuestions;
        private int failedQuestions;
        @Column(columnDefinition="TEXT") private String evidence;
        @Column(nullable=false) private OffsetDateTime createdAt;
    }
    @Entity(name="AlertState")
    @Table(name="alert_states",uniqueConstraints=@UniqueConstraint(name="uq_alert_object_model",columnNames={"account_id","model"}))
    @Getter @Setter @NoArgsConstructor
    public static class State {
        @Id private UUID id;
        @Column(nullable=false) private UUID accountId;
        @Column(nullable=false,length=200) private String model;
        @Column(nullable=false,length=64) private String fingerprint;
        @Column(nullable=false,length=180) private String ruleSignature;
        private boolean active;
        private UUID incidentId;
        private OffsetDateTime openedAt;
        private OffsetDateTime lastEventAt;
        private UUID lastEventFailureId;
        private OffsetDateTime mutedUntil;
        private OffsetDateTime updatedAt;
    }
    @Entity(name="AlertEvent") @Table(name="alert_events",indexes=@Index(name="idx_alert_event_time",columnList="created_at"))
    @Getter @Setter @NoArgsConstructor
    public static class Event {
        @Id private UUID id;
        private UUID incidentId;
        private UUID accountId;
        private UUID runId;
        @Column(length=512) private String objectLabel;
        @Column(length=200) private String model;
        @Column(length=16) private String kind;
        @Column(columnDefinition="TEXT") private String summary;
        private boolean muted;
        private OffsetDateTime createdAt;
    }
    @Entity(name="AlertDelivery") @Table(name="alert_deliveries",indexes=@Index(name="idx_alert_delivery_due",columnList="status,next_attempt_at"))
    @Getter @Setter @NoArgsConstructor
    public static class Delivery {
        @Id private UUID id;
        private UUID accountId;
        private UUID runId;
        @Column(length=16) private String channel;
        @Column(length=320) private String recipient;
        @Column(length=512) private String subject;
        @Column(columnDefinition="TEXT") private String body;
        @Column(length=16) private String status;
        private int attempts;
        private OffsetDateTime nextAttemptAt;
        private OffsetDateTime createdAt;
        private OffsetDateTime sentAt;
        @Column(length=300) private String lastError;
    }
}
