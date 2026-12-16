ALTER TABLE data_generation_jobs ADD COLUMN committed_sources INTEGER NOT NULL DEFAULT 0;
ALTER TABLE data_generation_jobs ADD COLUMN pending_source TEXT;
ALTER TABLE data_generation_jobs ADD COLUMN pending_last INTEGER NOT NULL DEFAULT 1;
