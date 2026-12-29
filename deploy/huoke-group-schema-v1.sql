-- Huoke group ingest additive schema v1 (PostgreSQL; targeted at the existing
-- retired-gateways production schema). It creates only tables introduced by
-- the QQ/WeChat group-ingest delivery and leaves existing group_bridges,
-- group_inbox and group_reply_links rows untouched.
--
-- Prerequisites verified 2026-12-29 read-only on production:
--   group_bridges, group_inbox, group_reply_links exist and match the ORM
--   columns; group_collector_checkpoints/group_gaps/group_notifications/
--   group_switches/prompt_revisions were absent.
--
-- group_device_credentials is an additional optional singleton table for
-- collector credential rotation. A 2026-12-29 read-only production check
-- showed 25 public tables and no group_device_credentials; CREATE TABLE IF NOT
-- EXISTS remains safe whether or not it exists.
--
-- Run with psql -v ON_ERROR_STOP=1 in a transaction (the file has its own
-- BEGIN/COMMIT). It is safe to run repeatedly; never use it as a substitute
-- for a backup. Do not run against a database whose existing group tables
-- have not been verified.

BEGIN;

CREATE TABLE IF NOT EXISTS group_collector_checkpoints (
    device VARCHAR NOT NULL,
    platform VARCHAR NOT NULL,
    account VARCHAR NOT NULL,
    cursor BIGINT NOT NULL,
    fingerprint VARCHAR NOT NULL,
    PRIMARY KEY (device, platform, account)
);

CREATE TABLE IF NOT EXISTS group_gaps (
    key VARCHAR NOT NULL,
    device VARCHAR NOT NULL,
    platform VARCHAR NOT NULL,
    account VARCHAR NOT NULL,
    room VARCHAR NOT NULL,
    observed VARCHAR NOT NULL,
    previous_observed VARCHAR,
    reason VARCHAR NOT NULL,
    previous_rows INTEGER NOT NULL,
    current_rows INTEGER NOT NULL,
    legacy_baseline BOOLEAN NOT NULL,
    received VARCHAR NOT NULL,
    PRIMARY KEY (key)
);

CREATE INDEX IF NOT EXISTS ix_group_gaps_received ON group_gaps (received);

CREATE TABLE IF NOT EXISTS group_notifications (
    id SERIAL NOT NULL,
    key VARCHAR(64) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    lead_id INTEGER,
    channel VARCHAR(16) NOT NULL,
    recipient VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempts INTEGER NOT NULL,
    retry_at FLOAT NOT NULL,
    created_at VARCHAR NOT NULL,
    accepted_at VARCHAR NOT NULL,
    confirmed_at VARCHAR NOT NULL,
    last_error VARCHAR(64) NOT NULL,
    payload JSON NOT NULL,
    PRIMARY KEY (id)
);

CREATE UNIQUE INDEX IF NOT EXISTS ix_group_notifications_key ON group_notifications (key);
CREATE INDEX IF NOT EXISTS ix_group_notifications_kind ON group_notifications (kind);
CREATE INDEX IF NOT EXISTS ix_group_notifications_lead_id ON group_notifications (lead_id);
CREATE INDEX IF NOT EXISTS ix_group_notifications_status ON group_notifications (status);

CREATE TABLE IF NOT EXISTS group_switches (
    name VARCHAR(16) NOT NULL,
    enabled BOOLEAN NOT NULL,
    updated_at VARCHAR NOT NULL,
    PRIMARY KEY (name)
);

CREATE TABLE IF NOT EXISTS prompt_revisions (
    id SERIAL NOT NULL,
    scope VARCHAR(16) NOT NULL,
    version INTEGER NOT NULL,
    text TEXT NOT NULL,
    action VARCHAR(16) NOT NULL,
    created_at VARCHAR NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uq_prompt_revision_scope_version UNIQUE (scope, version)
);

CREATE INDEX IF NOT EXISTS ix_prompt_revisions_scope ON prompt_revisions (scope);

-- Singleton row (id = 1) holding only the SHA-256 digest of the rotated
-- single-device collector token. No plaintext token is ever stored here.
CREATE TABLE IF NOT EXISTS group_device_credentials (
    id INTEGER NOT NULL,
    token_hash VARCHAR(64) NOT NULL,
    version INTEGER NOT NULL,
    rotated_at VARCHAR NOT NULL,
    PRIMARY KEY (id)
);

COMMIT;
