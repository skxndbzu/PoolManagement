ALTER TABLE finance_redemption ADD COLUMN code_fingerprint VARCHAR(64);
CREATE INDEX finance_redemption_fingerprint ON finance_redemption (source, code_fingerprint);

CREATE TABLE finance_delivered_card (
    source VARCHAR(150) NOT NULL,
    code_fingerprint VARCHAR(64) NOT NULL,
    order_no VARCHAR(100) NOT NULL,
    expected_quota BIGINT NOT NULL,
    PRIMARY KEY (source, code_fingerprint),
    FOREIGN KEY (source, order_no) REFERENCES finance_sale (source, order_no)
);
CREATE INDEX finance_delivered_order ON finance_delivered_card (source, order_no);

CREATE TABLE finance_review (
    source VARCHAR(150) NOT NULL,
    review_date DATE NOT NULL,
    checked_at BIGINT NOT NULL,
    wallet_count BIGINT,
    redemptions_ready BOOLEAN NOT NULL,
    topups_ready BOOLEAN NOT NULL,
    quota_per_unit NUMERIC(24,8),
    PRIMARY KEY (source, review_date)
);
