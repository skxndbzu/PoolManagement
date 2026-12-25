ALTER TABLE finance_balance_alert ADD COLUMN IF NOT EXISTS last_notified_at BIGINT;
CREATE TABLE IF NOT EXISTS finance_balance_alert_settings (
    source VARCHAR(150) PRIMARY KEY,
    start_time VARCHAR(5) NOT NULL DEFAULT '00:00',
    end_time VARCHAR(5) NOT NULL DEFAULT '23:59',
    repeat_minutes INTEGER NOT NULL DEFAULT 1440 CHECK (repeat_minutes BETWEEN 15 AND 10080),
    updated_at BIGINT NOT NULL
);
