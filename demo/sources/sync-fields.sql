-- Authoring helper. Field keys are named PostgreSQL inputs; OUT/TABLE columns are excluded.
-- renames maps old keys to new keys. JSON null explicitly confirms a removed input.
CREATE OR REPLACE FUNCTION reporting.sync_fields(
    implementation regprocedure,
    previous jsonb DEFAULT '[]',
    renames jsonb DEFAULT '{}',
    rules jsonb DEFAULT '[]'
) RETURNS jsonb LANGUAGE plpgsql STABLE SET search_path = pg_catalog AS $$
DECLARE
    signature pg_proc%ROWTYPE;
    arg record;
    field jsonb;
    matches jsonb;
    rule jsonb;
    result jsonb := '[]';
    old_key text;
    new_key text;
    widget text;
    arg_index integer := 0;
BEGIN
    SELECT * INTO STRICT signature FROM pg_proc WHERE oid = implementation;
    IF jsonb_typeof(previous) <> 'array' OR jsonb_typeof(renames) <> 'object' OR jsonb_typeof(rules) <> 'array' THEN
        RAISE EXCEPTION 'Expected previous fields and rules as arrays, renames as an object';
    END IF;
    IF EXISTS (SELECT 1 FROM jsonb_array_elements(previous) f GROUP BY f->>'key' HAVING count(*) > 1) THEN
        RAISE EXCEPTION 'Previous fields contain duplicate keys';
    END IF;
    FOR arg IN
        SELECT signature.proargnames[n] AS name, format_type(a, NULL) AS sql_type
        FROM unnest(coalesce(signature.proallargtypes, signature.proargtypes::oid[])) WITH ORDINALITY args(a,n)
        WHERE coalesce(signature.proargmodes[n], 'i') IN ('i','b')
        ORDER BY n
    LOOP
        arg_index := arg_index + 1;
        IF arg.name IS NULL OR arg.name !~ '^[a-z][a-z0-9_]*$' THEN
            RAISE EXCEPTION 'Input % needs a named lowercase key', arg_index;
        END IF;
        SELECT coalesce(jsonb_agg(f), '[]') INTO matches FROM jsonb_array_elements(previous) f
        WHERE CASE WHEN renames ? (f->>'key') THEN renames->>(f->>'key') ELSE f->>'key' END = arg.name;
        IF jsonb_array_length(matches) > 1 THEN
            RAISE EXCEPTION 'More than one previous field maps to %', arg.name;
        END IF;
        field := matches->0;
        widget := CASE arg.sql_type
            WHEN 'date' THEN 'date' WHEN 'boolean' THEN 'boolean' WHEN 'numeric' THEN 'decimal'
            WHEN 'integer' THEN 'integer' WHEN 'bigint' THEN 'integer' WHEN 'smallint' THEN 'integer'
            WHEN 'text' THEN 'text' WHEN 'character varying' THEN 'text' WHEN 'uuid' THEN 'text' END;
        IF widget IS NULL THEN RAISE EXCEPTION 'Unsupported type % on %', arg.sql_type, arg.name; END IF;
        IF field->>'type' = 'select' AND widget = 'text' THEN widget := 'select'; END IF;
        field := jsonb_build_object('label', arg.name, 'required', arg_index <= signature.pronargs - signature.pronargdefaults)
            || coalesce(field, '{}') || jsonb_build_object('key', arg.name, 'type', widget);
        result := result || jsonb_build_array(field);
    END LOOP;
    FOR old_key, new_key IN SELECT * FROM jsonb_each_text(renames) LOOP
        IF NOT previous @> jsonb_build_array(jsonb_build_object('key',old_key)) THEN
            RAISE EXCEPTION 'Unknown old field %', old_key;
        END IF;
        IF new_key IS NOT NULL AND NOT result @> jsonb_build_array(jsonb_build_object('key',new_key)) THEN
            RAISE EXCEPTION 'Rename target % is missing from %', new_key, implementation;
        END IF;
    END LOOP;
    FOR rule IN SELECT value FROM jsonb_array_elements(rules) LOOP
        IF rule->>'type' = 'dateOrder' THEN
            FOREACH new_key IN ARRAY ARRAY[rule->>'from', rule->>'to'] LOOP
                IF NOT result @> jsonb_build_array(jsonb_build_object('key',new_key,'type','date')) THEN
                    RAISE EXCEPTION 'Rule % references missing date field %', rule->>'key', new_key;
                END IF;
            END LOOP;
        END IF;
    END LOOP;
    FOR old_key IN SELECT value->>'key' FROM jsonb_array_elements(previous) LOOP
        IF NOT renames ? old_key AND NOT result @> jsonb_build_array(jsonb_build_object('key',old_key)) THEN
            RAISE EXCEPTION 'Field % disappeared. Map it to its new key or confirm removal with JSON null', old_key;
        END IF;
    END LOOP;
    RETURN result;
END
$$;
