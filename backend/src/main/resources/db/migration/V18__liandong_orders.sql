CREATE TABLE finance_liandong_order (
    source VARCHAR(150) NOT NULL,
    order_no VARCHAR(100) NOT NULL,
    created_at BIGINT NOT NULL,
    paid_at BIGINT NOT NULL,
    amount_fen BIGINT NOT NULL,
    upstream_status INTEGER NOT NULL,
    checked_at BIGINT NOT NULL,
    PRIMARY KEY (source, order_no)
);
CREATE INDEX finance_liandong_order_created ON finance_liandong_order (source, created_at);
CREATE INDEX finance_liandong_order_paid ON finance_liandong_order (source, paid_at);
