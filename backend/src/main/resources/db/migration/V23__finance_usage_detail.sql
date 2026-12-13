CREATE TABLE finance_usage_detail (
    source VARCHAR(150) NOT NULL,
    report_date DATE NOT NULL,
    event_key VARCHAR(150) NOT NULL,
    user_id BIGINT NOT NULL,
    channel_id BIGINT NOT NULL,
    model VARCHAR(512) NOT NULL,
    is_probe BOOLEAN NOT NULL,
    quota BIGINT NOT NULL,
    tokens BIGINT NOT NULL,
    PRIMARY KEY (source, report_date, event_key)
);
