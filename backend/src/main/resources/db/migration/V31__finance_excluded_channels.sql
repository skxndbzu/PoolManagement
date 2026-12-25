ALTER TABLE finance_channel_policy
    ADD COLUMN IF NOT EXISTS excluded_from_profit BOOLEAN NOT NULL DEFAULT FALSE;
