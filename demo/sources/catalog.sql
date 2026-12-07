-- Run on each independently managed source by its database owner.
\getenv reader_password SOURCE_SERVICE_PASSWORD
CREATE ROLE report_service LOGIN PASSWORD :'reader_password';
CREATE SCHEMA reporting;
CREATE SCHEMA business;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA reporting TO report_service;
ALTER DEFAULT PRIVILEGES REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
ALTER DEFAULT PRIVILEGES IN SCHEMA reporting GRANT EXECUTE ON FUNCTIONS TO report_service;

CREATE TABLE reporting.definitions (
    report_key text NOT NULL CHECK (report_key ~ '^[a-z][a-z0-9_-]*$'),
    version integer NOT NULL CHECK (version > 0),
    status text NOT NULL CHECK (status IN ('draft', 'published', 'retired')),
    revision integer NOT NULL CHECK (revision > 0),
    metadata jsonb NOT NULL CHECK (jsonb_typeof(metadata) = 'object'),
    function_name text NOT NULL CHECK (function_name ~ '^[a-z][a-z0-9_]{0,62}$'),
    tested_fingerprint text,
    tested_job_id bigint,
    PRIMARY KEY (report_key, version)
);
CREATE UNIQUE INDEX definitions_published ON reporting.definitions(report_key) WHERE status = 'published';
CREATE UNIQUE INDEX definitions_draft ON reporting.definitions(report_key) WHERE status = 'draft';
GRANT SELECT, INSERT, UPDATE ON reporting.definitions TO report_service;
