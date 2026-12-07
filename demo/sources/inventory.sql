CREATE TABLE business.stock (
    sku text PRIMARY KEY,
    name text NOT NULL,
    warehouse text NOT NULL,
    units integer NOT NULL,
    active boolean NOT NULL
);

INSERT INTO business.stock
SELECT lpad((n + 1)::text, 6, '0'), 'Товар ' || lpad((n + 1)::text, 3, '0'),
       CASE WHEN n % 2 = 0 THEN 'N' ELSE 'S' END, n * 7 % 103, n % 5 <> 0
FROM generate_series(0, 47) AS n;

CREATE FUNCTION reporting.inventory_v1(
    warehouse text DEFAULT NULL, max_stock integer DEFAULT 100, active_only boolean DEFAULT true
) RETURNS TABLE(sku text, warehouse_code text, product_name text, units integer, active boolean)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog
AS $sql$
    SELECT s.sku, s.warehouse, s.name, s.units, s.active
    FROM business.stock s
    WHERE (inventory_v1.warehouse IS NULL OR s.warehouse = inventory_v1.warehouse)
      AND (max_stock IS NULL OR s.units <= max_stock)
      AND (active_only IS NOT TRUE OR s.active)
    ORDER BY s.sku
$sql$;

INSERT INTO reporting.definitions (report_key, version, status, revision, function_name, metadata)
VALUES ('summary', 1, 'published', 1, 'inventory_v1', $json${
  "name": "Остатки на складах",
  "description": "Подбор номенклатуры по складу, остатку и активности. Демонстрационный набор содержит 48 товаров.",
  "nightOnly": false,
  "fields": [
    {
      "key": "warehouse",
      "nullLabel": "Все склады",
      "label": "Склад",
      "type": "select",
      "required": false,
      "default": "N",
      "options": [
        {
          "value": "N",
          "label": "Северный склад"
        },
        {
          "value": "S",
          "label": "Южный склад"
        }
      ]
    },
    { "key": "max_stock", "nullLabel": "Без ограничения остатка", "label": "Максимальный остаток, шт.", "type": "integer", "required": false, "default": 20 },
    { "key": "active_only", "nullLabel": "Включить неактивные позиции", "label": "Только активные позиции", "type": "boolean", "required": false, "default": true }
  ],
  "columns": [
    { "key": "sku", "label": "Артикул" },
    { "key": "warehouse_code", "label": "Склад" },
    { "key": "product_name", "label": "Товар" },
    { "key": "units", "label": "Остаток, шт." },
    { "key": "active", "label": "Активен" }
  ],
  "testParameters": {
    "warehouse": "N",
    "max_stock": 0,
    "active_only": false
  }
}$json$::jsonb);
