CREATE TABLE finance_sync (
    source VARCHAR(150) NOT NULL,
    dataset VARCHAR(24) NOT NULL,
    checked_at BIGINT NOT NULL,
    successful_at BIGINT,
    problem VARCHAR(255),
    PRIMARY KEY (source, dataset)
);

CREATE TABLE finance_wallet (
    source VARCHAR(150) NOT NULL,
    user_id BIGINT NOT NULL,
    quota BIGINT NOT NULL,
    observed_at BIGINT NOT NULL,
    prior_quota BIGINT,
    prior_at BIGINT,
    PRIMARY KEY (source, user_id)
);

CREATE TABLE finance_redemption (
    source VARCHAR(150) NOT NULL,
    redemption_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    quota BIGINT NOT NULL,
    redeemed_at BIGINT NOT NULL,
    PRIMARY KEY (source, redemption_id)
);
CREATE INDEX finance_redemption_date ON finance_redemption (source, redeemed_at);

CREATE TABLE finance_sale (
    source VARCHAR(150) NOT NULL,
    order_no VARCHAR(100) NOT NULL,
    paid_at BIGINT NOT NULL,
    paid_fen BIGINT NOT NULL,
    refund_fen BIGINT NOT NULL,
    PRIMARY KEY (source, order_no)
);
CREATE INDEX finance_sale_date ON finance_sale (source, paid_at);

CREATE TABLE finance_card (
    source VARCHAR(150) NOT NULL,
    redemption_id BIGINT NOT NULL,
    order_no VARCHAR(100) NOT NULL,
    expected_quota BIGINT NOT NULL,
    PRIMARY KEY (source, redemption_id),
    FOREIGN KEY (source, order_no) REFERENCES finance_sale (source, order_no)
);

CREATE TABLE finance_issue (
    source VARCHAR(150) NOT NULL,
    issue_key VARCHAR(150) NOT NULL,
    rule VARCHAR(32) NOT NULL,
    severity VARCHAR(12) NOT NULL,
    user_id BIGINT,
    evidence VARCHAR(500) NOT NULL,
    opened_at BIGINT NOT NULL,
    seen_at BIGINT NOT NULL,
    resolved_at BIGINT,
    acknowledged_at BIGINT,
    PRIMARY KEY (source, issue_key)
);
CREATE INDEX finance_issue_recent ON finance_issue (source, seen_at);

CREATE TABLE finance_report (
    source VARCHAR(150) NOT NULL,
    report_date DATE NOT NULL,
    checked_at BIGINT NOT NULL,
    consumption_count BIGINT,
    wallet_quota BIGINT,
    subscription_quota BIGINT,
    unclassified_quota BIGINT,
    problem VARCHAR(255),
    PRIMARY KEY (source, report_date)
);
