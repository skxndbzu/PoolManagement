-- Keep the complete account email alongside the notification prefix.
ALTER TABLE alert_deliveries ALTER COLUMN subject TYPE VARCHAR(512);
