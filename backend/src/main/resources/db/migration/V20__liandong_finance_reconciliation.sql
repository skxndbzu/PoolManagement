ALTER TABLE finance_sale ALTER COLUMN refund_fen DROP NOT NULL;
ALTER TABLE finance_liandong_order ADD COLUMN detail_checked_at BIGINT;
