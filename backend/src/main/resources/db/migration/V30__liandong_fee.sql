CREATE TABLE IF NOT EXISTS finance_liandong_fee (
    source VARCHAR(150) NOT NULL,
    effective_date DATE NOT NULL,
    percent_rate NUMERIC(7,4) NOT NULL CHECK (percent_rate BETWEEN 0 AND 100),
    PRIMARY KEY(source,effective_date)
);
