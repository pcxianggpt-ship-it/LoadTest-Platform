CREATE TABLE data_generation_folders (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    parent_id INTEGER REFERENCES data_generation_folders(id) ON DELETE RESTRICT,
    name TEXT NOT NULL COLLATE NOCASE
);

CREATE UNIQUE INDEX uq_generation_folder_name
    ON data_generation_folders (IFNULL(parent_id, 0), name);

INSERT INTO data_generation_folders (id, name)
SELECT DISTINCT s.project_id, substr(COALESCE(p.name, '原项目'), 1, 95) || '（#' || s.project_id || '）'
FROM data_generation_scenes s LEFT JOIN projects p ON p.id = s.project_id;

CREATE TABLE data_generation_cases (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    project_id INTEGER REFERENCES projects(id) ON DELETE SET NULL,
    folder_id INTEGER REFERENCES data_generation_folders(id) ON DELETE RESTRICT,
    name TEXT NOT NULL COLLATE NOCASE,
    description TEXT NOT NULL,
    config_json TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE UNIQUE INDEX uq_generation_case_name
    ON data_generation_cases (IFNULL(folder_id, 0), name);

INSERT INTO data_generation_cases (id, project_id, folder_id, name, description, config_json, updated_at)
SELECT s.id, p.id, s.project_id, s.name, s.description, s.config_json, s.updated_at
FROM data_generation_scenes s LEFT JOIN projects p ON p.id = s.project_id;

DROP TABLE data_generation_scenes;
