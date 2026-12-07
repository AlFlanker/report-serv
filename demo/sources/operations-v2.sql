-- Apply once, as source_admin to the operations database.
-- The original v1 function stays available to already accepted jobs. The two text
-- inputs switch order, but keep the department and status widgets by stable key.
-- Control: the included test parameters return one row with account 100000000000000001,
-- branch 007, amount 1000.25, large_operation = true.
BEGIN;
CREATE FUNCTION reporting.operations_v2(
    from_date date, to_date date, operation_state text DEFAULT 'posted',
    department text DEFAULT NULL, min_amount numeric DEFAULT 0
) RETURNS TABLE(op_date date, branch_code text, account_no text, state_label text, amount numeric, large_operation boolean)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog
AS $sql$
    SELECT o.booked, o.department_code, o.account_no,
           CASE o.state WHEN 'posted' THEN 'Проведена' ELSE 'Ожидает' END, o.amount, o.amount >= 1000
    FROM business.operations o
    WHERE o.booked BETWEEN from_date AND to_date
      AND (department IS NULL OR o.department_code = department)
      AND (operation_state IS NULL OR o.state = operation_state)
      AND (min_amount IS NULL OR o.amount >= min_amount)
    ORDER BY o.booked, o.id
$sql$;

WITH previous AS (
    SELECT metadata FROM reporting.definitions
    WHERE report_key = 'summary' AND version = 1 AND status = 'published'
)
INSERT INTO reporting.definitions (report_key, version, status, revision, function_name, metadata)
SELECT 'summary', 2, 'draft', 1, 'operations_v2', metadata || jsonb_build_object(
    'description', 'Добавлен признак крупной операции для сумм от 1000 ₽.',
    'fields', reporting.sync_fields(
       'reporting.operations_v2(date,date,text,text,numeric)'::regprocedure,
       metadata->'fields', '{}', metadata->'rules'
    ),
    'columns', (metadata->'columns') || '[{"key":"large_operation","label":"Крупная операция"}]'::jsonb
)
FROM previous;
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM reporting.definitions WHERE report_key='summary' AND version=2 AND status='draft') THEN
        RAISE EXCEPTION 'Expected published summary v1 as the base for a new draft';
    END IF;
END
$$;
COMMIT;
