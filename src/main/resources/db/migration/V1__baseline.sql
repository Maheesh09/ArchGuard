-- Baseline: matches the schema Hibernate generated before Flyway was introduced.
create table analysis_jobs (
    id             uuid primary key,
    repository_url varchar(255),
    status         varchar(32) not null,
    error_message  varchar(2000),
    files_analyzed integer,
    files_skipped  integer,
    created_at     timestamptz,
    updated_at     timestamptz
);

create table violations (
    id          uuid primary key,
    job_id      uuid not null,
    file_path   varchar(1024) not null,
    rule_broken varchar(128) not null,
    line_number integer not null
);