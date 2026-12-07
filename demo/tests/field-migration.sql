-- Run with psql -v ON_ERROR_STOP=1 against the operations source.
BEGIN;
CREATE FUNCTION pg_temp.reordered(to_date date, from_date date, unit_code text DEFAULT NULL)
RETURNS TABLE(label text) LANGUAGE sql AS 'SELECT unit_code';
DO $test$
DECLARE
    previous jsonb;
    generated jsonb;
BEGIN
    SELECT metadata->'fields' INTO STRICT previous FROM reporting.definitions
    WHERE report_key = 'summary' AND version = 1;
    generated := reporting.sync_fields(
        'pg_temp.reordered(date,date,text)', previous,
        '{"department":"unit_code", "operation_state": null, "min_amount": null}',
        '[{"type":"dateOrder","key":"range","from":"from_date","to":"to_date"}]');
    IF generated->0->>'label' <> 'Дата окончания' OR generated->1->>'label' <> 'Дата начала'
        OR generated->2->>'key' <> 'unit_code' OR generated->2->'options' <> previous->2->'options' THEN
        RAISE EXCEPTION 'Keyed field transfer failed';
    END IF;
    BEGIN
        PERFORM reporting.sync_fields('pg_temp.reordered(date,date,text)', previous, '{}',
            '[{"type":"dateOrder","key":"range","from":"removed_date","to":"to_date"}]');
        RAISE EXCEPTION 'Missing rule reference was accepted';
    EXCEPTION WHEN raise_exception THEN
        IF SQLERRM NOT LIKE 'Rule range references missing date field removed_date%' THEN RAISE; END IF;
    END;
END;
$test$;
ROLLBACK;
