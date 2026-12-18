package com.loadtest.platform.datageneration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loadtest.platform.cleanup.BusinessDatabase;
import com.loadtest.platform.common.NotFoundException;
import com.loadtest.platform.projectconfig.BusinessDatabaseService;
import jakarta.annotation.PreDestroy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.function.LongUnaryOperator;
import java.util.stream.Collectors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class DataGenerationService {
    private static final String JOB_COLUMNS = """
            id, name, transaction_code, database_name, status, total_groups, completed_groups, total_rows, completed_rows,
            pending_groups, pending_rows, pending_source, pause_requested, error, created_at, updated_at
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final BusinessDatabaseService databases;
    private final GenerationEngine engine = new GenerationEngine();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable ->
            new Thread(runnable, "data-generation"));
    private final AtomicBoolean processing = new AtomicBoolean();
    private volatile boolean ready;

    public record Template(long id, GenerationSpec config) {}
    public record Job(long id, String name, String transactionCode, String databaseName, String status, long totalGroups, long completedGroups,
                      long totalRows, long completedRows, Long pendingGroups, Long pendingRows, String pendingSource,
                      boolean pauseRequested, String error, String createdAt, String updatedAt) {}
    private record Work(long id, long projectId, long databaseId, String databaseUpdatedAt, long totalGroups,
                        long completedGroups, int committedSources, String snapshot) {}

    public List<GenerationEngine.Inspection> inspect(long projectId, GenerationSpec spec) {
        try (var connections = new Connections()) {
            connections.open(sources(projectId, spec), false);
            return engine.inspect(connections.byId, spec);
        } catch (SQLException exception) {
            throw new IllegalArgumentException(exception.getMessage(), exception);
        }
    }

    public GenerationEngine.Preview preview(long projectId, GenerationSpec spec, List<Integer> selected) {
        var scope = engine.scope(spec, selected);
        return engine.preview(plan(sources(projectId, scope.spec()), scope, selected != null, null));
    }

    public List<Template> templates(long projectId) {
        return jdbc.query("SELECT id, config_json FROM data_generation_templates WHERE project_id = ? ORDER BY id DESC",
                (row, index) -> new Template(row.getLong(1), decode(row.getString(2), GenerationSpec.class)), projectId);
    }

    private void validateConfiguration(GenerationSpec spec) {
        engine.validateTablePlan(spec);
        for (GenerationSpec.Table table : spec.tables()) {
            GenerationEngine.sampleQuery(table.name(), table.query());
        }
    }

    public Template saveTemplate(long projectId, Long templateId, GenerationSpec spec) {
        String code = transactionCode(spec);
        databases.get(projectId, spec.databaseId());
        spec.tables().stream().map(GenerationSpec.Table::databaseId).filter(id -> id != null && !id.equals(spec.databaseId()))
                .distinct().forEach(id -> databases.get(projectId, id));
        validateConfiguration(spec);
        GenerationSpec config = new GenerationSpec(spec.name(), code, spec.databaseId(), spec.count(), spec.batchSize(),
                spec.tables(), spec.sharedFields());
        if (templateId == null) {
            templateId = jdbc.query("""
                    INSERT INTO data_generation_templates (project_id, name, transaction_code, config_json)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT (project_id, transaction_code) DO NOTHING RETURNING id
                    """, (row, index) -> row.getLong(1), projectId, config.name(), code, encode(config))
                    .stream().findFirst().orElseThrow(() -> duplicateTransaction(code));
        } else if (jdbc.update("""
                UPDATE data_generation_templates SET name = ?, transaction_code = ?, config_json = ?
                WHERE project_id = ? AND id = ? AND NOT EXISTS (
                    SELECT 1 FROM data_generation_templates WHERE project_id = ? AND transaction_code = ? AND id <> ?
                )
                """, config.name(), code, encode(config), projectId, templateId, projectId, code, templateId) == 0) {
            boolean exists = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM data_generation_templates WHERE project_id = ? AND id = ?)
                    """, Boolean.class, projectId, templateId));
            if (exists) {
                throw duplicateTransaction(code);
            }
            throw new NotFoundException("交易造数配置不存在");
        }
        return new Template(templateId, config);
    }

    private IllegalArgumentException duplicateTransaction(String code) {
        return new IllegalArgumentException("该项目已存在交易编码 " + code);
    }

    public void deleteTemplate(long projectId, long templateId) {
        if (jdbc.update("DELETE FROM data_generation_templates WHERE project_id = ? AND id = ?", projectId, templateId) == 0) {
            throw new NotFoundException("交易造数配置不存在");
        }
    }

    public List<Job> jobs(long projectId) {
        return jdbc.query("SELECT " + JOB_COLUMNS
                        + " FROM data_generation_jobs WHERE project_id = ? ORDER BY id DESC LIMIT 100",
                this::jobRow, projectId);
    }

    public record Archive(int version, List<GenerationSpec> configs) {}
    public record Folder(long id, Long parentId, String name) {}
    public record Scene(long id, Long folderId, String name, String description,
                        GenerationSpec config, String updatedAt) {}

    private GenerationSpec remap(GenerationSpec spec, LongUnaryOperator database) {
        var tables = spec.tables().stream().map(table -> {
            long id = database.applyAsLong(table.databaseId() == null ? spec.databaseId() : table.databaseId());
            var links = table.links() == null ? List.<GenerationSpec.Link>of() : table.links().stream()
                    .map(link -> new GenerationSpec.Link(link.column(), link.parentTable(), link.parentColumn(),
                            link.parentDatabaseId() == null ? null : database.applyAsLong(link.parentDatabaseId())))
                    .toList();
            return new GenerationSpec.Table(table.name(), table.query(), table.count(), table.rules(), links, id);
        }).toList();
        return new GenerationSpec(spec.name(), spec.transactionCode(), tables.get(0).databaseId(), spec.count(), spec.batchSize(),
                tables, spec.sharedFields());
    }

    public Archive exportTemplates(long projectId, List<Long> ids) {
        Map<Long, Long> slots = new LinkedHashMap<>();
        var configs = ids.stream().distinct().map(id -> {
            var spec = jdbc.query("SELECT config_json FROM data_generation_templates WHERE project_id = ? AND id = ?",
                    (row, index) -> decode(row.getString(1), GenerationSpec.class), projectId, id)
                    .stream().findFirst().orElseThrow(() -> new NotFoundException("交易造数配置不存在"));
            return remap(spec, source -> slots.computeIfAbsent(source, key -> slots.size() + 1L));
        }).toList();
        return new Archive(1, configs);
    }

    @Transactional
    public List<Template> importTemplates(long projectId, int version, List<GenerationSpec> configs, Map<Long, Long> bindings) {
        if (version != 1) {
            throw new IllegalArgumentException("不支持该造数配置文件版本");
        }
        Map<Long, Long> checked = new LinkedHashMap<>();
        return configs.stream().map(spec -> {
            var mapped = remap(spec, slot -> checked.computeIfAbsent(slot, key -> {
                Long id = bindings.get(key);
                if (id == null) {
                    throw new IllegalArgumentException("请为数据源 " + key + " 选择当前项目的数据源");
                }
                return activeDatabase(projectId, id).getId();
            }));
            try {
                return saveTemplate(projectId, null, mapped);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("交易「" + spec.name() + "」" + exception.getMessage(), exception);
            }
        }).toList();
    }

    private Long nullableId(ResultSet row, int column) throws SQLException {
        long id = row.getLong(column);
        return row.wasNull() ? null : id;
    }

    public List<Folder> folders() {
        return jdbc.query("SELECT id, parent_id, name FROM data_generation_folders ORDER BY name, id",
                (row, index) -> new Folder(row.getLong(1), nullableId(row, 2), row.getString(3)));
    }

    private void requireFolder(Long id) {
        if (id != null && !Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM data_generation_folders WHERE id = ?)", Boolean.class, id))) {
            throw new NotFoundException("案例目录不存在，请刷新后重试");
        }
    }

    @Transactional
    public Folder saveFolder(Long id, Long parentId, String name) {
        String title = name == null ? "" : name.strip();
        if (title.isEmpty() || title.length() > 120) {
            throw new IllegalArgumentException("目录名称须为 1 至 120 个字符");
        }
        requireFolder(parentId);
        if (id == null) {
            id = jdbc.query("""
                    INSERT INTO data_generation_folders(parent_id, name) VALUES (?, ?)
                    ON CONFLICT DO NOTHING RETURNING id
                    """, (row, index) -> row.getLong(1), parentId, title)
                    .stream().findFirst().orElseThrow(() -> new IllegalArgumentException("同一层级已有同名目录"));
        } else {
            requireFolder(id);
            if (parentId != null && Boolean.TRUE.equals(jdbc.queryForObject("""
                    WITH RECURSIVE descendants(id) AS (
                        SELECT id FROM data_generation_folders WHERE id = ?
                        UNION SELECT f.id FROM data_generation_folders f JOIN descendants d ON f.parent_id = d.id
                    ) SELECT EXISTS(SELECT 1 FROM descendants WHERE id = ?)
                    """, Boolean.class, id, parentId))) {
                throw new IllegalArgumentException("不能将目录移到自身或其子目录中");
            }
            if (jdbc.update("UPDATE OR IGNORE data_generation_folders SET name = ?, parent_id = ? WHERE id = ?",
                    title, parentId, id) == 0) {
                throw new IllegalArgumentException("同一层级已有同名目录");
            }
        }
        return new Folder(id, parentId, title);
    }

    @Transactional
    public void deleteFolder(long id) {
        requireFolder(id);
        if (jdbc.update("""
                DELETE FROM data_generation_folders WHERE id = ?
                AND NOT EXISTS (SELECT 1 FROM data_generation_folders WHERE parent_id = ?)
                AND NOT EXISTS (SELECT 1 FROM data_generation_cases WHERE folder_id = ?)
                """, id, id, id) == 0) {
            throw new IllegalArgumentException("目录中仍有子目录或案例，请先移走内容");
        }
    }

    private static final String CASE_SELECT =
            "SELECT id, folder_id, name, description, config_json, updated_at FROM data_generation_cases";

    private Scene readScene(ResultSet row, int index) throws SQLException {
        return new Scene(row.getLong(1), nullableId(row, 2), row.getString(3), row.getString(4),
                decode(row.getString(5), GenerationSpec.class), row.getString(6));
    }

    public List<Scene> scenes() {
        return jdbc.query(CASE_SELECT + " ORDER BY updated_at DESC, id DESC", this::readScene);
    }

    public Scene scene(long id) {
        return jdbc.query(CASE_SELECT + " WHERE id = ?", this::readScene, id)
                .stream().findFirst().orElseThrow(() -> new NotFoundException("案例不存在"));
    }

    @Transactional
    public Scene saveFromTemplate(long projectId, Long sceneId, Long templateId, Long folderId, String name, String description) {
        if (templateId == null && sceneId == null) {
            throw new IllegalArgumentException("请选择要保存为案例的交易");
        }
        GenerationSpec config = templateId == null ? scene(sceneId).config()
                : exportTemplates(projectId, List.of(templateId)).configs().get(0);
        return saveScene(sceneId, folderId, name, description, config);
    }

    @Transactional
    public Scene saveScene(Long sceneId, Long folderId, String name, String description, GenerationSpec config) {
        requireFolder(folderId);
        validateConfiguration(config);
        String title = name.strip();
        String notes = description == null ? "" : description.strip();
        String updated = now();
        if (sceneId == null) {
            sceneId = jdbc.query("""
                    INSERT INTO data_generation_cases (folder_id, name, description, config_json, updated_at)
                    VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING RETURNING id
                    """, (row, index) -> row.getLong(1), folderId, title, notes, encode(config), updated)
                    .stream().findFirst().orElseThrow(() -> new IllegalArgumentException("当前目录已有同名案例"));
        } else if (jdbc.update("""
                UPDATE OR IGNORE data_generation_cases SET folder_id = ?, name = ?, description = ?,
                    config_json = ?, updated_at = ? WHERE id = ?
                """, folderId, title, notes, encode(config), updated, sceneId) == 0) {
            scene(sceneId);
            throw new IllegalArgumentException("当前目录已有同名案例");
        }
        return new Scene(sceneId, folderId, title, notes, config, updated);
    }

    public void deleteScene(long sceneId) {
        if (jdbc.update("DELETE FROM data_generation_cases WHERE id = ?", sceneId) == 0) {
            throw new NotFoundException("案例不存在");
        }
    }

    public Job start(long projectId, GenerationSpec spec, List<Integer> selected, List<GenerationEngine.Deletion> confirmed) {
        if (selected != null && (confirmed == null || confirmed.isEmpty())) {
            throw new IllegalArgumentException("请先预览并确认重造的删除范围");
        }
        String code = transactionCode(spec);
        var scope = engine.scope(spec, selected);
        var sources = sources(projectId, scope.spec());
        GenerationEngine.Plan plan = plan(sources, scope, selected != null, confirmed);
        long totalGroups = plan.totalGroups();
        GenerationEngine.Preview preview = engine.preview(plan);
        if (preview.totalRows() == 0) {
            throw new IllegalArgumentException("所选表没有可写入的记录，请检查取样条件和关联关系");
        }
        BusinessDatabase database = sources.get(preview.tables().get(0).databaseId());
        String names = preview.tables().stream().map(GenerationEngine.PreviewRow::databaseId).distinct()
                .map(id -> sources.get(id).getName()).collect(Collectors.joining("、"));
        String name = spec.name();
        if (selected != null) {
            name += "（重造 " + preview.tables().stream().map(GenerationEngine.PreviewRow::table)
                    .collect(Collectors.joining("、")) + "）";
        }
        String now = now();
        Long id = jdbc.queryForObject("""
                INSERT INTO data_generation_jobs
                (project_id, database_id, database_name, database_updated_at, name, transaction_code, status,
                 total_groups, batch_size, total_rows, snapshot_json, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, 'queued', ?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, projectId, database.getId(), names, database.getUpdatedAt(), name,
                code, totalGroups, preview.batchSize(), preview.totalRows(), encode(plan), now, now);
        dispatch();
        return job(projectId, id);
    }

    private String transactionCode(GenerationSpec spec) {
        if (spec.transactionCode() == null || spec.transactionCode().isBlank()) {
            throw new IllegalArgumentException("请填写交易编码");
        }
        return spec.transactionCode().strip();
    }

    public Job pause(long projectId, long id) {
        if (jdbc.update("""
                UPDATE data_generation_jobs
                SET status = CASE WHEN status = 'queued' THEN 'paused' ELSE status END,
                    pause_requested = CASE WHEN status = 'queued' THEN 0 ELSE 1 END, updated_at = ?
                WHERE project_id = ? AND id = ? AND status IN ('queued', 'running', 'committing')
                """, now(), projectId, id) == 0) {
            rejectState(projectId, id, "当前任务无法暂停");
        }
        return job(projectId, id);
    }

    public Job resume(long projectId, long id) {
        if (jdbc.update("""
                UPDATE data_generation_jobs SET status = 'queued', pause_requested = 0, error = NULL, updated_at = ?
                WHERE project_id = ? AND id = ? AND status IN ('paused', 'failed')
                """, now(), projectId, id) == 0) {
            rejectState(projectId, id, "当前任务无法继续");
        }
        dispatch();
        return job(projectId, id);
    }

    public Job resolve(long projectId, long id, boolean committed) {
        int count = committed ? jdbc.update("""
                UPDATE data_generation_jobs
                SET completed_groups = completed_groups + pending_groups * pending_last,
                    completed_rows = completed_rows + pending_rows,
                    committed_sources = CASE WHEN pending_last THEN 0 ELSE committed_sources + 1 END,
                    status = CASE WHEN pending_last AND completed_groups + pending_groups = total_groups THEN 'success' ELSE 'paused' END,
                    snapshot_json = CASE WHEN pending_last AND completed_groups + pending_groups = total_groups THEN NULL ELSE snapshot_json END,
                    pending_groups = NULL, pending_rows = NULL, pending_source = NULL, pause_requested = 0, error = NULL, updated_at = ?
                WHERE project_id = ? AND id = ? AND status = 'uncertain' AND pending_groups IS NOT NULL
                """, now(), projectId, id) : jdbc.update("""
                UPDATE data_generation_jobs
                SET status = 'paused', pending_groups = NULL, pending_rows = NULL, pending_source = NULL, pause_requested = 0, error = NULL, updated_at = ?
                WHERE project_id = ? AND id = ? AND status = 'uncertain' AND pending_groups IS NOT NULL
                """, now(), projectId, id);
        if (count == 0) {
            rejectState(projectId, id, "当前任务没有待核对的批次");
        }
        return job(projectId, id);
    }

    @EventListener(ApplicationReadyEvent.class)
    void recover() {
        jdbc.update("""
                UPDATE data_generation_jobs
                SET status = CASE WHEN status = 'committing' THEN 'uncertain' ELSE 'paused' END,
                    error = CASE WHEN status = 'committing' THEN '服务中断，请在目标库核对待确认批次' ELSE NULL END,
                    updated_at = ?
                WHERE status IN ('running', 'committing')
                """, now());
        ready = true;
    }

    @Scheduled(fixedDelay = 1500)
    void dispatch() {
        if (!ready || !processing.compareAndSet(false, true)) {
            return;
        }
        executor.execute(() -> {
            try {
                List<Long> queued = jdbc.query("SELECT id FROM data_generation_jobs WHERE status = 'queued' ORDER BY id LIMIT 1",
                        (row, index) -> row.getLong(1));
                if (!queued.isEmpty()) {
                    run(queued.get(0));
                }
            } finally {
                processing.set(false);
            }
        });
    }

    @PreDestroy
    void shutdown() {
        ready = false;
        executor.shutdownNow();
    }

    private void run(long id) {
        if (jdbc.update("""
                UPDATE data_generation_jobs SET status = 'running', updated_at = ? WHERE id = ? AND status = 'queued'
                """, now(), id) == 0) {
            return;
        }
        try {
            Work work = jdbc.queryForObject("""
                    SELECT project_id, database_id, database_updated_at, total_groups, completed_groups, committed_sources, snapshot_json
                    FROM data_generation_jobs WHERE id = ?
                    """, (row, index) -> new Work(id, row.getLong(1), row.getLong(2), row.getString(3), row.getLong(4),
                    row.getLong(5), row.getInt(6), row.getString(7)), id);
            GenerationEngine.Plan plan = storedPlan(work);
            var versions = plan.databaseVersions() == null
                    ? Map.of(work.databaseId(), work.databaseUpdatedAt()) : plan.databaseVersions();
            Map<Long, BusinessDatabase> sources = new LinkedHashMap<>();
            for (var entry : versions.entrySet()) {
                BusinessDatabase database = activeDatabase(work.projectId(), entry.getKey());
                if (!database.getUpdatedAt().equals(entry.getValue())) {
                    throw new IllegalArgumentException("数据源「" + database.getName() + "」配置已变更，请创建新的生成任务");
                }
                sources.put(entry.getKey(), database);
            }
            try (var connections = new Connections()) {
                connections.open(sources, true);
                writeBatches(connections.byId, work, plan);
            }
        } catch (RuntimeException | SQLException exception) {
            String message = exception.getMessage();
            jdbc.update("""
                    UPDATE data_generation_jobs
                    SET status = CASE WHEN status = 'committing' THEN 'uncertain' ELSE 'failed' END,
                        error = ?, updated_at = ?
                    WHERE id = ? AND status IN ('running', 'committing')
                    """, message == null ? "造数失败" : message.substring(0, Math.min(message.length(), 2000)), now(), id);
        }
    }

    private GenerationEngine.Plan storedPlan(Work work) {
        JsonNode snapshot = decode(work.snapshot(), JsonNode.class);
        if (snapshot.has("phases")) {
            return json.convertValue(snapshot, GenerationEngine.Plan.class);
        }
        var legacy = json.convertValue(snapshot, GenerationEngine.Snapshot.class);
        return new GenerationEngine.Plan(List.of(new GenerationEngine.Phase(work.totalGroups(), legacy, List.of())), null, List.of());
    }

    private void writeBatches(Map<Long, GenerationEngine.Target> connections,
                              Work work, GenerationEngine.Plan plan) throws SQLException {
        Map<Long, Long> rebuild = null;
        if (!plan.deletions().isEmpty()) {
            if (pauseRequested(work)) {
                return;
            }
            rebuild = new LinkedHashMap<>();
            for (var deletion : plan.deletions()) {
                rebuild.put(deletion.databaseId(), 0L);
            }
            for (int i = 0; i < work.committedSources(); i++) {
                rebuild.remove(rebuild.keySet().iterator().next());
            }
            engine.deletePrevious(connections, plan, rebuild.keySet());
        }
        long phaseStart = 0;
        for (GenerationEngine.Phase phase : plan.phases()) {
            if (!phase.hasWrites()) {
                continue;
            }
            if (!writePhase(connections, work, plan, phase, phaseStart, rebuild)) {
                return;
            }
            phaseStart += phase.count();
        }
        if (rebuild != null && !pauseRequested(work)) {
            commit(connections, work, rebuild, 0, work.totalGroups());
        }
    }

    private boolean pauseRequested(Work work) {
        return Thread.currentThread().isInterrupted() || jdbc.update("""
                UPDATE data_generation_jobs SET status = 'paused', pause_requested = 0, updated_at = ?
                WHERE id = ? AND status = 'running' AND pause_requested = 1
                """, now(), work.id()) > 0;
    }

    private boolean writePhase(Map<Long, GenerationEngine.Target> connections,
                               Work work, GenerationEngine.Plan plan,
                               GenerationEngine.Phase phase, long phaseStart, Map<Long, Long> rebuild) throws SQLException {
        long phaseEnd = phaseStart + phase.count();
        for (long start = Math.max(work.completedGroups(), phaseStart); start < phaseEnd; ) {
            if (pauseRequested(work)) {
                return false;
            }
            int count = (int) Math.min(phase.snapshot().maxBatchSize(), phaseEnd - start);
            int skip = rebuild == null && start == work.completedGroups() ? work.committedSources() : 0;
            var inserted = engine.write(connections, work.databaseId(), plan, phase, start - phaseStart, count, skip,
                    rebuild == null ? null : rebuild.keySet());
            if (rebuild != null) {
                for (var entry : inserted.entrySet()) {
                    rebuild.merge(entry.getKey(), entry.getValue(), Long::sum);
                }
                start += count;
                continue;
            }
            if (inserted.isEmpty()) {
                boolean done = start + count == work.totalGroups();
                jdbc.update("""
                        UPDATE data_generation_jobs SET status = ?, completed_groups = ?, updated_at = ?,
                            snapshot_json = CASE WHEN ? THEN NULL ELSE snapshot_json END
                        WHERE id = ? AND status = 'running'
                        """, done ? "success" : "running", start + count, now(), done, work.id());
            }
            commit(connections, work, inserted, start, count);
            start += count;
        }
        return true;
    }

    private void commit(Map<Long, GenerationEngine.Target> connections, Work work, Map<Long, Long> inserted,
                        long start, long count) throws SQLException {
        int remaining = inserted.size();
        for (var entry : inserted.entrySet()) {
            boolean last = --remaining == 0;
            var target = connections.get(entry.getKey());
            String source = target.name();
            int pending = jdbc.update("""
                    UPDATE data_generation_jobs SET status = 'committing', pending_groups = ?, pending_rows = ?,
                        pending_source = ?, pending_last = ?, updated_at = ?
                    WHERE id = ? AND status = 'running'
                    """, count, entry.getValue(), source, last, now(), work.id());
            if (pending != 1) {
                throw new IllegalStateException("当前批次状态已变更");
            }
            target.connection().commit();
            boolean done = last && start + count == work.totalGroups();
            int updated = jdbc.update("""
                    UPDATE data_generation_jobs
                    SET status = ?, completed_groups = ?, completed_rows = completed_rows + ?,
                        committed_sources = CASE WHEN ? THEN 0 ELSE committed_sources + 1 END,
                        pending_groups = NULL, pending_rows = NULL, pending_source = NULL, updated_at = ?,
                        snapshot_json = CASE WHEN ? THEN NULL ELSE snapshot_json END
                    WHERE id = ? AND status = 'committing'
                    """, done ? "success" : "running", last ? start + count : start, entry.getValue(),
                    last, now(), done, work.id());
            if (updated != 1) {
                throw new IllegalStateException("当前批次状态已变更，请核对数据源「" + source + "」");
            }
        }
    }

    private Job job(long projectId, long id) {
        return jdbc.query("SELECT " + JOB_COLUMNS + " FROM data_generation_jobs WHERE project_id = ? AND id = ?",
                this::jobRow, projectId, id).stream().findFirst().orElseThrow(() -> new NotFoundException("生成任务不存在"));
    }

    private Job jobRow(ResultSet row, int index) throws SQLException {
        long pending = row.getLong("pending_groups");
        boolean noPending = row.wasNull();
        return new Job(row.getLong("id"), row.getString("name"), row.getString("transaction_code"),
                row.getString("database_name"), row.getString("status"),
                row.getLong("total_groups"), row.getLong("completed_groups"), row.getLong("total_rows"),
                row.getLong("completed_rows"), noPending ? null : pending, noPending ? null : row.getLong("pending_rows"),
                row.getString("pending_source"), row.getBoolean("pause_requested"), row.getString("error"), row.getString("created_at"), row.getString("updated_at"));
    }

    private void rejectState(long projectId, long id, String message) {
        job(projectId, id);
        throw new IllegalArgumentException(message);
    }

    private BusinessDatabase activeDatabase(long projectId, long databaseId) {
        BusinessDatabase database = databases.get(projectId, databaseId);
        if (!"active".equals(database.getStatus())) {
            throw new IllegalArgumentException("数据源「" + database.getName() + "」已停用");
        }
        return database;
    }

    private Map<Long, BusinessDatabase> sources(long projectId, GenerationSpec spec) {
        Map<Long, BusinessDatabase> sources = new LinkedHashMap<>();
        for (GenerationSpec.Table table : spec.tables()) {
            Long id = table.databaseId() == null ? spec.databaseId() : table.databaseId();
            sources.computeIfAbsent(id, key -> activeDatabase(projectId, key));
        }
        return sources;
    }

    private GenerationEngine.Plan plan(Map<Long, BusinessDatabase> sources, GenerationEngine.Scope scope,
                                       boolean rebuild, List<GenerationEngine.Deletion> confirmed) {
        Map<Long, String> versions = new LinkedHashMap<>();
        sources.forEach((id, source) -> versions.put(id, source.getUpdatedAt()));
        try (var connections = new Connections()) {
            connections.open(sources, false);
            var plan = engine.prepare(scope, engine.read(connections.byId, scope.spec()), versions);
            return rebuild ? engine.rebuild(plan, connections.byId, confirmed) : plan;
        } catch (SQLException exception) {
            throw new IllegalArgumentException(exception.getMessage(), exception);
        }
    }

    static Properties connectionOptions(String jdbcUrl, boolean writing) {
        Properties options = new Properties();
        if (!writing) {
            return options;
        }
        String url = jdbcUrl.toLowerCase(Locale.ROOT);
        if (url.startsWith("jdbc:mysql:") && !url.contains("rewritebatchedstatements")) {
            options.setProperty("rewriteBatchedStatements", "true");
        }
        return options;
    }

    private static final class Connections implements AutoCloseable {
        private final Map<Long, GenerationEngine.Target> byId = new LinkedHashMap<>();

        void open(Map<Long, BusinessDatabase> sources, boolean writing) throws SQLException {
            for (BusinessDatabase source : sources.values()) {
                try {
                    Connection connection = BusinessDatabaseService.open(source, connectionOptions(source.getJdbcUrl(), writing));
                    byId.put(source.getId(), new GenerationEngine.Target(source.getName(), connection));
                    if (writing && !connection.getMetaData().supportsTransactions()) {
                        throw new SQLException("目标数据源需要支持事务");
                    }
                    connection.setAutoCommit(false);
                } catch (SQLException exception) {
                    throw new SQLException("数据源「" + source.getName() + "」连接失败：" + exception.getMessage(), exception);
                }
            }
        }

        @Override
        public void close() throws SQLException {
            SQLException failure = null;
            for (var target : byId.values()) {
                try (Connection connection = target.connection()) {
                    if (!connection.getAutoCommit()) {
                        connection.rollback();
                    }
                } catch (SQLException exception) {
                    if (failure == null) {
                        failure = exception;
                    } else {
                        failure.addSuppressed(exception);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    private String now() {
        return OffsetDateTime.now().toString();
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法保存造数配置", exception);
        }
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法读取造数配置", exception);
        }
    }
}
