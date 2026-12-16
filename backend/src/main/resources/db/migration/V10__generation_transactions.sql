ALTER TABLE data_generation_templates ADD COLUMN transaction_code TEXT COLLATE NOCASE;
ALTER TABLE data_generation_jobs ADD COLUMN transaction_code TEXT;

CREATE UNIQUE INDEX idx_generation_template_transaction
    ON data_generation_templates(project_id, transaction_code);

CREATE TABLE data_generation_sequences (
    database_id INTEGER NOT NULL REFERENCES business_databases(id) ON DELETE CASCADE,
    table_name TEXT NOT NULL,
    column_name TEXT NOT NULL,
    prefix TEXT NOT NULL,
    next_value TEXT NOT NULL,
    PRIMARY KEY (database_id, table_name, column_name, prefix)
);
