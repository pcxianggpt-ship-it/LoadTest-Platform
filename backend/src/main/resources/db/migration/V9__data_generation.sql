CREATE TABLE data_generation_templates (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    project_id INTEGER NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    config_json TEXT NOT NULL
);

CREATE TABLE data_generation_jobs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    project_id INTEGER NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    database_id INTEGER NOT NULL,
    database_name TEXT NOT NULL,
    database_updated_at TEXT NOT NULL,
    name TEXT NOT NULL,
    status TEXT NOT NULL,
    total_groups INTEGER NOT NULL,
    batch_size INTEGER NOT NULL,
    completed_groups INTEGER NOT NULL DEFAULT 0,
    pending_groups INTEGER,
    pending_rows INTEGER,
    pause_requested INTEGER NOT NULL DEFAULT 0,
    total_rows INTEGER NOT NULL,
    completed_rows INTEGER NOT NULL DEFAULT 0,
    snapshot_json TEXT,
    error TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX idx_generation_template_project ON data_generation_templates(project_id, id);
CREATE INDEX idx_generation_job_project ON data_generation_jobs(project_id, id);
CREATE INDEX idx_generation_job_status ON data_generation_jobs(status, id);
