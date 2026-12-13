-- Install in the New API log database. Use the same restricted reader as the rewards view.
BEGIN;
CREATE SCHEMA IF NOT EXISTS poolguard_report;
CREATE OR REPLACE VIEW poolguard_report.usage_events AS
SELECT id,user_id,quota,
    COALESCE(nullif(other,'')::jsonb #>> '{public,billing_source}',
             nullif(other,'')::jsonb ->> 'billing_source','') AS billing,
    COALESCE(prompt_tokens,0)::bigint + COALESCE(completion_tokens,0) AS tokens,
    created_at,channel_id,COALESCE(model_name,'') AS model_name,
    COALESCE(token_id=0 AND token_name='Model test',false) AS is_probe
FROM public.logs WHERE type=2;
GRANT USAGE ON SCHEMA poolguard_report TO poolguard_ranking_reader;
GRANT SELECT ON poolguard_report.usage_events TO poolguard_ranking_reader;
COMMIT;
