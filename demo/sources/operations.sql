CREATE TABLE business.operations (
    id integer PRIMARY KEY,
    booked date NOT NULL,
    department_code text NOT NULL,
    account_no text NOT NULL,
    state text NOT NULL,
    amount numeric(14, 2) NOT NULL
);

-- Four operations per day throughout November; fixed values make XLSX verification repeatable.
INSERT INTO business.operations
SELECT n + 1, DATE '2026-11-01' + n / 4,
       CASE WHEN n % 2 = 0 THEN '007' ELSE '012' END,
       (100000000000000001::bigint + n)::text,
       CASE WHEN n % 4 < 2 THEN 'posted' ELSE 'pending' END,
       1000.25 + n * 15.50
FROM generate_series(0, 119) AS n;

CREATE FUNCTION reporting.operations_v1(
    from_date date, to_date date, department text DEFAULT NULL,
    operation_state text DEFAULT 'posted', min_amount numeric DEFAULT 0
) RETURNS TABLE(op_date date, branch_code text, account_no text, state_label text, amount numeric)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog
AS $sql$
    SELECT o.booked, o.department_code, o.account_no,
           CASE o.state WHEN 'posted' THEN 'Проведена' ELSE 'Ожидает' END, o.amount
    FROM business.operations o
    WHERE o.booked BETWEEN from_date AND to_date
      AND (department IS NULL OR o.department_code = department)
      AND (operation_state IS NULL OR o.state = operation_state)
      AND (min_amount IS NULL OR o.amount >= min_amount)
    ORDER BY o.booked, o.id
$sql$;

INSERT INTO reporting.definitions (report_key, version, status, revision, function_name, metadata)
VALUES ('summary', 1, 'published', 1, 'operations_v1', $json${
  "name": "Свод по операциям",
  "description": "Операции подразделений за выбранный период. Демонстрационные данные охватывают ноябрь 2026 года.",
  "nightOnly": false,
  "fields": [
    { "key": "from_date", "label": "Дата начала", "type": "date", "required": true, "default": "2026-11-01" },
    { "key": "to_date", "label": "Дата окончания", "type": "date", "required": true, "default": "2026-11-01" },
    {
      "key": "department",
      "nullLabel": "Все подразделения",
      "label": "Подразделение",
      "type": "select",
      "required": false,
      "default": "007",
      "options": [
        {
          "value": "007",
          "label": "007 · Москва"
        },
        {
          "value": "012",
          "label": "012 · Казань"
        }
      ]
    },
    {
      "key": "operation_state",
      "nullLabel": "Все состояния операций",
      "label": "Состояние операции",
      "type": "select",
      "required": false,
      "default": "posted",
      "options": [
        {
          "value": "posted",
          "label": "Проведена"
        },
        {
          "value": "pending",
          "label": "Ожидает"
        }
      ]
    },
    { "key": "min_amount", "nullLabel": "Без минимальной суммы", "label": "Минимальная сумма, ₽", "type": "decimal", "required": false, "default": "0.00" }
  ],
  "columns": [
    { "key": "op_date", "label": "Дата" },
    { "key": "branch_code", "label": "Подразделение" },
    { "key": "account_no", "label": "Лицевой счёт" },
    { "key": "state_label", "label": "Состояние" },
    { "key": "amount", "label": "Сумма, ₽" }
  ],
  "rules": [{"key":"period","type":"dateOrder","from":"from_date","to":"to_date"}],
  "testParameters": {
    "from_date": "2026-11-01",
    "to_date": "2026-11-01",
    "department": "007",
    "operation_state": "posted",
    "min_amount": "0.00"
  }
}$json$::jsonb);
