-- Old Hibernate-created databases may contain violations whose job was deleted.
-- Remove them first, otherwise adding the foreign key fails.
delete from violations v
where not exists (select 1 from analysis_jobs j where j.id = v.job_id);

alter table violations
    add constraint fk_violations_job
    foreign key (job_id) references analysis_jobs (id) on delete cascade;

-- Serves GET /api/jobs/{id}/violations (filtered by job, sorted by file and line)
create index if not exists idx_violations_job_file_line
    on violations (job_id, file_path, line_number);

-- Serves stale job recovery (#13): find jobs by status that have not been updated recently
create index if not exists idx_analysis_jobs_status_updated
    on analysis_jobs (status, updated_at);