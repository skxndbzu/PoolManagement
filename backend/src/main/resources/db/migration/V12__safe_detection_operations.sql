ALTER TABLE detection_runs ADD COLUMN stop_requested BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE detection_runs ADD COLUMN heartbeat_at TIMESTAMPTZ;
ALTER TABLE detection_runs ADD COLUMN diagnostic BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE managed_accounts ADD COLUMN control_epoch BIGINT NOT NULL DEFAULT 0;
ALTER TABLE managed_accounts ADD COLUMN observe_only BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE managed_accounts ADD COLUMN pause_reason VARCHAR(255);
ALTER TABLE managed_accounts ADD COLUMN last_outcome VARCHAR(255);
ALTER TABLE managed_accounts ADD COLUMN last_valid_check_at TIMESTAMPTZ;
ALTER TABLE managed_accounts ADD COLUMN last_quality_at TIMESTAMPTZ;
ALTER TABLE managed_accounts ADD COLUMN consecutive_errors INTEGER NOT NULL DEFAULT 0;
UPDATE managed_accounts SET last_valid_check_at=last_check_at WHERE status='HEALTHY';
ALTER TABLE check_policies ADD COLUMN project_scope TEXT;
ALTER TABLE check_policies ADD COLUMN model_scope TEXT;
ALTER TABLE check_policies ADD COLUMN observe_only BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE check_policies ADD COLUMN tolerance DOUBLE PRECISION NOT NULL DEFAULT 0;
ALTER TABLE check_policies ADD COLUMN retired BOOLEAN NOT NULL DEFAULT FALSE;
CREATE TABLE quality_outbox (
 id UUID PRIMARY KEY, run_id UUID NOT NULL, account_id UUID NOT NULL,
 models TEXT NOT NULL, policies TEXT NOT NULL, created_at TIMESTAMPTZ NOT NULL,
 attempts INTEGER NOT NULL DEFAULT 0, next_attempt_at TIMESTAMPTZ NOT NULL,
 last_error VARCHAR(255), completed BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX idx_quality_outbox_due ON quality_outbox(completed,next_attempt_at);
CREATE TABLE operation_audit (
 id UUID PRIMARY KEY, actor VARCHAR(255) NOT NULL, action VARCHAR(255) NOT NULL,
 target VARCHAR(255) NOT NULL, detail TEXT, created_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX idx_audit_time ON operation_audit(created_at);
