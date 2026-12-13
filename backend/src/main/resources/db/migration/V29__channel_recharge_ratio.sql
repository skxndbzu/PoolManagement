ALTER TABLE finance_channel_policy ADD COLUMN IF NOT EXISTS units_per_yuan NUMERIC(20,8) DEFAULT 1 NOT NULL CHECK (units_per_yuan > 0);
