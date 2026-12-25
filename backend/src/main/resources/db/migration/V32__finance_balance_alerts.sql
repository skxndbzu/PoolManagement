CREATE TABLE IF NOT EXISTS finance_balance_alert (
    source VARCHAR(150) NOT NULL,
    channel_id BIGINT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    threshold NUMERIC(30,8) NOT NULL CHECK (threshold >= 0),
    recipient VARCHAR(320) NOT NULL DEFAULT '',
    below_threshold BOOLEAN NOT NULL DEFAULT FALSE,
    last_balance NUMERIC(30,8),
    last_observed_at BIGINT,
    updated_at BIGINT NOT NULL,
    PRIMARY KEY (source, channel_id)
);
