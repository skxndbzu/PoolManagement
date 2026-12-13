CREATE TABLE finance_upstream_observation (
    source VARCHAR(150) NOT NULL,
    channel_id BIGINT NOT NULL,
    observed_at BIGINT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY(source,channel_id,observed_at)
);
CREATE TABLE finance_observed_rate (
    source VARCHAR(150) NOT NULL,
    channel_id BIGINT NOT NULL,
    model VARCHAR(512) NOT NULL,
    observation_date DATE NOT NULL,
    unit_cost NUMERIC(24,10) NOT NULL,
    PRIMARY KEY(source,channel_id,model,observation_date)
);
