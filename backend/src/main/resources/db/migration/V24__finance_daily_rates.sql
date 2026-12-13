CREATE TABLE finance_daily_rate (
    source VARCHAR(150) NOT NULL,
    channel_id BIGINT NOT NULL,
    model VARCHAR(512) NOT NULL,
    effective_date DATE NOT NULL,
    cost_per_million_tokens NUMERIC(20,8) NOT NULL CHECK (cost_per_million_tokens >= 0),
    PRIMARY KEY (source, channel_id, model, effective_date)
);
