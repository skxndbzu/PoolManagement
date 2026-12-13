CREATE TABLE finance_channel_policy (
    source VARCHAR(150) NOT NULL,
    channel_id BIGINT NOT NULL,
    effective_date DATE NOT NULL,
    free BOOLEAN NOT NULL,
    PRIMARY KEY(source, channel_id, effective_date)
);
