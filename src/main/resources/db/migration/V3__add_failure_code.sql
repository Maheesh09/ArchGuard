-- Machine readable failure reason for FAILED jobs (see FailureCode). Null for other statuses.
alter table analysis_jobs add column failure_code varchar(64);