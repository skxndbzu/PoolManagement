ALTER TABLE managed_accounts ADD COLUMN pause_cause VARCHAR(32);
ALTER TABLE managed_accounts ADD COLUMN upstream_status INTEGER;
-- Old upstream pauses did not distinguish manual from automatic disabling.
-- Keep them paused until explicitly confirmed; never infer permission to resume.
UPDATE managed_accounts SET pause_cause = CASE
    WHEN pause_reason IN ('人工暂停监测，远端启停未改变', '人工停用并暂停监测') THEN 'MANUAL'
    WHEN pause_reason LIKE '%回执%' OR pause_reason LIKE '%冲突%' OR pause_reason LIKE '%自动管控已暂停%' THEN 'CONFLICT'
    ELSE 'LEGACY' END
WHERE monitoring = FALSE;
UPDATE managed_accounts SET pause_reason = REPLACE(pause_reason, 'CPR', 'New API'),
    last_failure_reason = REPLACE(last_failure_reason, 'CPR', 'New API')
WHERE project_code = 'new-api';
