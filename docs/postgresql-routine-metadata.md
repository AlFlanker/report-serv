# Как получить метаданные процедуры или функции PostgreSQL через SELECT

Подключитесь к **той базе, в которой создана процедура**. Запросы ниже можно выполнить в SQL-редакторе DBeaver, DataGrip или в `psql`. Они читают системный каталог PostgreSQL без выполнения самой процедуры. Для примера используется табличная функция `reporting.operations_v1` из БД `operations`. Те же запросы подходят для `CREATE PROCEDURE`.

В запущенном Docker Compose проекта открыть нужную базу можно из корня репозитория:

```bash
docker compose exec operations psql -X -U source_admin -d operations
```

## 1. Найдите точную сигнатуру

Подставьте схему и имя своей процедуры в `WHERE`. Каждая строка результата — отдельная перегрузка. Чтобы увидеть все процедуры конкретной схемы, уберите условие на `p.proname` и оставьте `p.prokind = 'p'`.

```sql
SELECT format('%I.%I(%s)', n.nspname, p.proname,
              oidvectortypes(p.proargtypes)) AS lookup_signature,
       CASE p.prokind WHEN 'p' THEN 'PROCEDURE' ELSE 'FUNCTION' END AS kind,
       pg_get_function_arguments(p.oid) AS declared_arguments,
       pg_get_function_result(p.oid) AS declared_result,
       obj_description(p.oid, 'pg_proc') AS comment
FROM pg_catalog.pg_proc AS p
JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
WHERE n.nspname = 'reporting'
  AND p.proname = 'operations_v1'
  AND p.prokind IN ('p', 'f')
ORDER BY lookup_signature;
```

Скопируйте `lookup_signature` нужной строки в следующий запрос. В примере это `reporting.operations_v1(date, date, text, text, numeric)`. Для выбора перегрузки PostgreSQL использует типы входящих аргументов, включая `INOUT`. Чистые `OUT` и выходные колонки `TABLE` в эту сигнатуру не входят. У процедуры `declared_result` равен SQL `NULL`, а её выходные аргументы видны в `declared_arguments`.

## 2. Получите по строке на параметр или выходную колонку

```sql
SELECT a.pos AS position,
       NULLIF(p.proargnames[a.pos::int], '') AS parameter_name,
       CASE COALESCE(p.proargmodes[a.pos::int], 'i')
           WHEN 'i' THEN 'IN'
           WHEN 'o' THEN 'OUT'
           WHEN 'b' THEN 'INOUT'
           WHEN 'v' THEN 'VARIADIC'
           WHEN 't' THEN 'TABLE'
       END AS mode,
       format_type(a.type_oid, NULL) AS sql_type,
       pg_get_function_arg_default(p.oid, a.pos::int) AS default_sql
FROM pg_catalog.pg_proc AS p
CROSS JOIN LATERAL unnest(COALESCE(p.proallargtypes, p.proargtypes::oid[]))
     WITH ORDINALITY AS a(type_oid, pos)
WHERE p.oid = to_regprocedure('reporting.operations_v1(date,date,text,text,numeric)')
ORDER BY a.pos;
```

В примере запрос возвращает **10 строк** — пять входных параметров и пять выходных колонок функции, объявленных через `RETURNS TABLE`. Несколько строк для сверки:

| position | parameter_name | mode | sql_type | default_sql |
|---:|---|---|---|---|
| 1 | from_date | IN | date | *SQL NULL* |
| 3 | department | IN | text | `NULL::text` |
| 4 | operation_state | IN | text | `'posted'::text` |
| 5 | min_amount | IN | numeric | `0` |
| 10 | amount | TABLE | numeric | *SQL NULL* |

Колонка `default_sql` содержит текст SQL-выражения. Пустая ячейка (SQL `NULL`) означает отсутствие объявления `DEFAULT`. Текст `NULL::text` означает, что автор явно объявил значение по умолчанию `NULL`. Обязательность поля в пользовательской форме задаётся отдельно.

Если строк нет, выполните `SELECT to_regprocedure('reporting.operations_v1(date,date,text,text,numeric)');` в той же базе. Значение `NULL` указывает, что PostgreSQL не нашёл такую сигнатуру. Существующая процедура без аргументов видна в первом запросе и даёт ноль строк во втором.

## 3. Разберите результат для refcursor

Если во втором запросе у аргумента указан тип `refcursor` и режим `OUT` или `INOUT`, вы нашли параметр с именем открываемого курсора. Например, для процедуры с аргументами `IN dept text, OUT label text, INOUT rows_ref refcursor` укажите типы `(text, refcursor)` в `to_regprocedure`. Второй запрос покажет все три аргумента. Список колонок **внутри** курсора в `pg_proc` отсутствует. Автору нужно указать имена, порядок и типы возвращаемых колонок отдельно, особенно если процедура формирует SQL динамически. Текущий сервис исполняет табличные функции `RETURNS TABLE`. Запросы этой инструкции позволяют посмотреть сигнатуру процедуры с курсором независимо от поддержки её запуска в сервисе.

Для просмотра исходного определения используйте точную сигнатуру из первого шага:

```sql
SELECT pg_get_functiondef(
    to_regprocedure('reporting.operations_v1(date,date,text,text,numeric)')
) AS ddl;
```

## 4. Получите метаданные формы отчёта

Для зарегистрированного отчёта сервиса русские подписи, варианты выбора, правила, параметры пробного запуска и заголовки Excel хранятся в самой БД-источнике. Этот запрос возвращает прикладное описание в JSON:

```sql
SELECT current_database() AS database_name,
       report_key, version, revision, status, function_name, metadata
FROM reporting.definitions
WHERE report_key = 'summary'
  AND status = 'published';
```

В `operations` поле `metadata.name` содержит «Свод по операциям», в `inventory` тот же ключ `summary` относится к «Остаткам на складах». В `metadata.fields` находятся настройки формы, в `metadata.columns` — порядок колонок и подписи для Excel. Например, у поля `department` SQL-default равен `NULL`, а для формы автор выбрал подразделение `007`.
