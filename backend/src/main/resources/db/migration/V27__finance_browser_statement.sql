CREATE TABLE finance_browser_statement (
    source VARCHAR(150) NOT NULL,
    order_day DATE NOT NULL,
    checked_at BIGINT NOT NULL,
    order_count INTEGER NOT NULL,
    PRIMARY KEY(source,order_day)
);
