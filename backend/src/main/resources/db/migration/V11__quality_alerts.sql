CREATE TABLE alert_rules (
    scope VARCHAR(128) PRIMARY KEY, enabled BOOLEAN NOT NULL, window_size INTEGER NOT NULL,
    failure_threshold INTEGER NOT NULL, max_age_hours INTEGER NOT NULL, include_manual BOOLEAN NOT NULL,
    reminder_minutes INTEGER NOT NULL, recovery_failures INTEGER NOT NULL, recovery_passes INTEGER NOT NULL,
    email_enabled BOOLEAN NOT NULL, webhook_enabled BOOLEAN NOT NULL, recipients VARCHAR(2000),
    revision BIGINT NOT NULL
);
INSERT INTO alert_rules VALUES ('global', TRUE, 20, 3, 24, FALSE, 60, 1, 3, FALSE, FALSE, '', 1);
CREATE TABLE quality_samples (
    id UUID PRIMARY KEY, run_id UUID NOT NULL, account_id UUID NOT NULL, model VARCHAR(200) NOT NULL,
    fingerprint VARCHAR(64) NOT NULL, outcome VARCHAR(16) NOT NULL, trigger_type VARCHAR(16) NOT NULL,
    planned_questions INTEGER NOT NULL, completed_questions INTEGER NOT NULL, failed_questions INTEGER NOT NULL,
    evidence TEXT, created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_quality_round UNIQUE(run_id, account_id, model)
);
CREATE INDEX idx_quality_window ON quality_samples(account_id, model, fingerprint, created_at);
CREATE TABLE alert_states (
    id UUID PRIMARY KEY, account_id UUID NOT NULL, model VARCHAR(200) NOT NULL,
    fingerprint VARCHAR(64) NOT NULL, rule_signature VARCHAR(180) NOT NULL, active BOOLEAN NOT NULL,
    incident_id UUID, opened_at TIMESTAMPTZ, last_event_at TIMESTAMPTZ, last_event_failure_id UUID,
    muted_until TIMESTAMPTZ, updated_at TIMESTAMPTZ,
    CONSTRAINT uq_alert_object_model UNIQUE(account_id, model)
);
CREATE TABLE alert_events (
    id UUID PRIMARY KEY, incident_id UUID, account_id UUID, run_id UUID, object_label VARCHAR(512), model VARCHAR(200),
    kind VARCHAR(16), summary TEXT, muted BOOLEAN NOT NULL, created_at TIMESTAMPTZ
);
CREATE INDEX idx_alert_event_time ON alert_events(created_at);
CREATE TABLE alert_deliveries (
    id UUID PRIMARY KEY, account_id UUID, run_id UUID, channel VARCHAR(16), recipient VARCHAR(320),
    subject VARCHAR(255), body TEXT, status VARCHAR(16), attempts INTEGER NOT NULL,
    next_attempt_at TIMESTAMPTZ, created_at TIMESTAMPTZ, sent_at TIMESTAMPTZ, last_error VARCHAR(300)
);
CREATE INDEX idx_alert_delivery_due ON alert_deliveries(status, next_attempt_at);

