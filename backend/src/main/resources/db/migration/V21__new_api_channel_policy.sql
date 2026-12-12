ALTER TABLE managed_accounts ADD COLUMN upstream_groups TEXT;
ALTER TABLE managed_accounts ADD COLUMN channel_target VARCHAR(255);

CREATE TABLE channel_sync_log (
    id UUID PRIMARY KEY,
    synced_at TIMESTAMPTZ NOT NULL,
    success BOOLEAN NOT NULL,
    summary TEXT NOT NULL,
    changes TEXT NOT NULL
);
CREATE INDEX idx_channel_sync_time ON channel_sync_log(synced_at);
