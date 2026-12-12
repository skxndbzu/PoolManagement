INSERT INTO projects (id, code, name, base_url) VALUES
    ('44444444-4444-4444-4444-444444444444', 'new-api', 'New API 渠道', 'http://127.0.0.1:3000')
ON CONFLICT (code) DO NOTHING;
ALTER TABLE managed_accounts ALTER COLUMN model TYPE VARCHAR(200);

