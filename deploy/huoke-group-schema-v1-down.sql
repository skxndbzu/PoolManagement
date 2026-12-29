-- OPTIONAL rollback for isolated/test databases only. Normal code rollback must
-- NOT run this: the previous retired-gateways image ignores the six additive
-- tables and preserving group data is required. Production cleanup requires
-- explicit approval, export of the new tables, and a reviewed maintenance
-- window.
--
-- This script refuses to drop any table unless all six new tables are empty.
-- It does not touch group_bridges, group_inbox, group_reply_links or any other
-- existing table. Run with psql -v ON_ERROR_STOP=1.

BEGIN;

DO $$
DECLARE
    table_name text;
    row_count bigint;
BEGIN
    FOREACH table_name IN ARRAY ARRAY[
        'group_collector_checkpoints',
        'group_gaps',
        'group_notifications',
        'group_switches',
        'prompt_revisions',
        'group_device_credentials'
    ] LOOP
        IF to_regclass('public.' || table_name) IS NOT NULL THEN
            EXECUTE format('SELECT count(*) FROM public.%I', table_name) INTO row_count;
            IF row_count > 0 THEN
                RAISE EXCEPTION 'refusing to drop non-empty table %', table_name;
            END IF;
        END IF;
    END LOOP;
END $$;

DROP TABLE IF EXISTS group_notifications;
DROP TABLE IF EXISTS group_switches;
DROP TABLE IF EXISTS group_gaps;
DROP TABLE IF EXISTS prompt_revisions;
DROP TABLE IF EXISTS group_device_credentials;
DROP TABLE IF EXISTS group_collector_checkpoints;

COMMIT;
