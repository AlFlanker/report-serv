-- Example author migration. Apply once to the inventory database as source_admin.
-- Control input {"warehouse":"N"} → one row: N, 24 positions, 1186 units.
BEGIN;

CREATE FUNCTION reporting.stock_totals_v1(warehouse text DEFAULT NULL)
RETURNS TABLE(warehouse_code text, positions bigint, total_units bigint)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog
AS $sql$
    SELECT s.warehouse, count(*), sum(s.units)
    FROM business.stock s
    WHERE (stock_totals_v1.warehouse IS NULL OR s.warehouse = stock_totals_v1.warehouse)
    GROUP BY s.warehouse
    ORDER BY s.warehouse
$sql$;

INSERT INTO reporting.definitions (report_key, version, status, revision, function_name, metadata)
VALUES ('stock_totals', 1, 'draft', 1, 'stock_totals_v1', jsonb_build_object(
    'name', 'Итого по складам',
    'description', 'Количество позиций и суммарный остаток на складе.',
    'fields', reporting.sync_fields('reporting.stock_totals_v1(text)'::regprocedure,
        '[{"key":"warehouse","type":"select","label":"Склад","nullLabel":"Все склады","default":"N","options":[
            {"value":"N","label":"Северный склад"},{"value":"S","label":"Южный склад"}
        ]}]'::jsonb),
    'columns', '[
        {"key":"warehouse_code","label":"Склад"},
        {"key":"positions","label":"Позиций"},
        {"key":"total_units","label":"Остаток, шт."}
    ]'::jsonb,
    'testParameters', '{"warehouse":"N"}'::jsonb
));

COMMIT;
