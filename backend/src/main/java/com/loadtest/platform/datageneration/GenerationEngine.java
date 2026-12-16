package com.loadtest.platform.datageneration;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class GenerationEngine {
    private static final int SAMPLE_LIMIT = 5000;
    private static final long SAMPLE_BYTES = 8 * 1024 * 1024;
    private static final int BATCH_ROW_LIMIT = 10000;
    private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}_][\\p{L}\\p{N}_$#]*");
    private static final Pattern SQL_TOKEN = Pattern.compile(
            "'(?:[^']|'')*+'|\"(?:[^\"]|\"\")*+\"|\u0060(?:[^\u0060]|\u0060\u0060)*+\u0060|--|/\\*|[a-zA-Z_][a-zA-Z_0-9$#]*|\\S");

    record Target(String name, Connection connection) {}
    record Column(String name, String sql, int type) {}
    record Sample(Long databaseId, String name, String sql, List<Column> columns, List<List<String>> rows,
                  List<String> primaryKeys) {}
    record Inspection(Long databaseId, String table, List<String> columns, int sampleRows, List<String> primaryKeys) {}
    record Reference(int table, int row, int parentColumn, int childColumn) {}
    record Field(int column, String kind, String prefix, BigInteger start, BigInteger step, int padding,
                 List<String> values, long cycleLength) {
        Field(int column, String kind, String prefix, BigInteger start, BigInteger step, int padding, List<String> values) {
            this(column, kind, prefix, start, step, padding, values, 0);
        }
    }
    record LinkColumns(int child, int parent) {}
    record SharedReference(int column, List<Integer> phases, int parentColumn) {}
    record Table(Sample sample, List<Field> fields, List<List<Reference>> references, List<List<Integer>> groups,
                 List<Integer> offsets, List<Integer> insertColumns, List<Integer> sharedColumns,
                 List<SharedReference> sharedReferences, boolean referenceOnly) {
        Table {
            sharedColumns = sharedColumns == null ? List.of() : sharedColumns;
            sharedReferences = sharedReferences == null ? List.of() : sharedReferences;
        }
    }
    record Snapshot(List<Table> tables, int groupCount, int maxBatchSize) {}
    record ReuseReference(int parentPhase, int parentColumn, int column) {}
    record Phase(long count, Snapshot snapshot, List<ReuseReference> reuse) {
        boolean hasWrites() {
            return snapshot.tables().stream().anyMatch(table -> !table.referenceOnly());
        }
    }
    record Deletion(long databaseId, String table, Map<String, String> prefixes, long deleteRows, long plannedRows) {}
    record Plan(List<Phase> phases, Map<Long, String> databaseVersions, List<Deletion> deletions) {
        Plan {
            deletions = deletions == null ? List.of() : deletions;
        }

        List<Table> writeTables() {
            return phases.stream().flatMap(phase -> phase.snapshot().tables().stream())
                    .filter(table -> !table.referenceOnly()).toList();
        }

        long totalGroups() {
            try {
                return phases.stream().filter(Phase::hasWrites).mapToLong(Phase::count).reduce(0L, Math::addExact);
            } catch (ArithmeticException exception) {
                throw invalid("主表生成总量超出任务容量");
            }
        }
    }
    record PreviewRow(Long databaseId, String table, int sampleRows, long plannedRows, List<String> sharedFields,
                      List<Map<String, String>> examples) {}
    record Preview(long totalRows, int batchSize, List<PreviewRow> tables, List<Deletion> deletions) {}

    List<Sample> read(Map<Long, Target> targets, GenerationSpec spec) throws SQLException {
        var shared = sharedFields(spec);
        List<Sample> samples = new ArrayList<>();
        long bytes = 0;
        int rows = 0;
        for (GenerationSpec.Table table : spec.tables()) {
            long databaseId = table.databaseId() == null ? spec.databaseId() : table.databaseId();
            if (samples.stream().anyMatch(sample -> sample.databaseId() == databaseId && key(sample.name()).equals(key(table.name())))) {
                throw invalid("同一数据源的目标表重复 " + table.name());
            }
            Target source = targets.get(databaseId);
            try {
                Connection connection = source.connection();
                DatabaseMetaData metadata = connection.getMetaData();
                String target = tableName(metadata, table.name());
                Map<String, Column> targetColumns = targetColumns(connection, metadata, target);
                var keys = primaryKeys(connection, table.name(), targetColumns.values().stream().map(Column::name).toList());
                String query = sampleQuery(target, table.query());
                try (PreparedStatement statement = connection.prepareStatement(query)) {
                    statement.setQueryTimeout(15);
                    statement.setMaxRows(SAMPLE_LIMIT + 1);
                    try (ResultSet result = statement.executeQuery()) {
                        List<Column> columns = selectedColumns(targetColumns, result.getMetaData());
                        int selectedCount = columns.size();
                        for (String name : shared.keySet()) {
                            Column targetColumn = targetColumns.get(name);
                            if (targetColumn != null && !columns.contains(targetColumn)) {
                                columns.add(targetColumn);
                            }
                        }
                        List<List<String>> values = new ArrayList<>();
                        while (result.next()) {
                            if (++rows > SAMPLE_LIMIT) {
                                throw invalid("查询样本合计超过 " + SAMPLE_LIMIT + " 行，请缩小 SELECT 的范围");
                            }
                            List<String> row = new ArrayList<>(columns.size());
                            for (int index = 0; index < columns.size(); index++) {
                                String value = index < selectedCount ? readValue(result, index + 1, columns.get(index).type()) : null;
                                bytes += value == null ? 4 : 2L * value.length() + 4;
                                if (bytes > SAMPLE_BYTES) {
                                    throw invalid("查询样本过大，请缩小 SELECT 的范围或减少所选字段");
                                }
                                row.add(value);
                            }
                            values.add(row);
                        }
                        samples.add(new Sample(databaseId, table.name().strip(), target, columns, values, keys));
                    }
                }
            } catch (SQLException | IllegalArgumentException exception) {
                throw new SQLException("数据源「" + source.name() + "」的 " + table.name()
                        + " 取样失败：" + exception.getMessage(), exception);
            }
        }
        return samples;
    }

    List<Inspection> inspect(Map<Long, Target> targets, GenerationSpec spec) throws SQLException {
        List<Inspection> result = new ArrayList<>();
        for (Sample sample : read(targets, spec)) {
            var columns = sample.columns().stream().map(Column::name).toList();
            var selectedKeys = sample.primaryKeys().stream().filter(columns::contains).toList();
            result.add(new Inspection(sample.databaseId(), sample.name(), columns, sample.rows().size(), selectedKeys));
        }
        return result;
    }

    private record TableLocation(String catalog, String schema, String table) {}

    private TableLocation location(Connection connection, String name) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        List<String> parts = identifiers(metadata, name);
        int last = parts.size() - 1;
        boolean catalogOnly = !metadata.supportsSchemasInTableDefinitions()
                && metadata.supportsCatalogsInTableDefinitions();
        String catalog = last >= 2 ? parts.get(last - 2)
                : catalogOnly && last == 1 ? parts.get(0) : connection.getCatalog();
        String schema = null;
        if (!catalogOnly) {
            if (last > 0) {
                schema = parts.get(last - 1);
            } else {
                try {
                    schema = connection.getSchema();
                } catch (SQLException | UnsupportedOperationException | AbstractMethodError ignored) {
                    schema = null;
                }
            }
        }
        return new TableLocation(catalog, schema, parts.get(last));
    }

    private List<String> primaryKeys(Connection connection, String name, List<String> columns) {
        try {
            var location = location(connection, name);
            Map<Integer, String> keys = new TreeMap<>();
            try (ResultSet rows = connection.getMetaData().getPrimaryKeys(location.catalog(), location.schema(), location.table())) {
                while (rows.next()) {
                    String column = rows.getString("COLUMN_NAME");
                    int order = rows.getInt("KEY_SEQ");
                    columns.stream().filter(column::equalsIgnoreCase).findFirst()
                            .ifPresent(match -> keys.put(order, match));
                }
            }
            return List.copyOf(keys.values());
        } catch (SQLException | UnsupportedOperationException | AbstractMethodError ignored) {
            return List.of();
        }
    }

    void validateTablePlan(GenerationSpec spec) {
        orderedGroups(spec);
        sharedFields(spec);
        for (GenerationSpec.Table table : spec.tables()) {
            var used = new HashSet<String>();
            for (GenerationSpec.Link link : links(table)) {
                if (!used.add(key(link.column()))) {
                    throw invalid(table.name() + "." + link.column() + " 存在多条关联");
                }
            }
            if (table.rules() == null) {
                continue;
            }
            for (GenerationSpec.Rule rule : table.rules()) {
                for (String name : rule.columns()) {
                    if (!used.add(key(name))) {
                        throw invalid(table.name() + "." + name + " 重复配置，请检查字段规则和关联");
                    }
                }
            }
        }
    }

    private Map<String, GenerationSpec.SharedField> sharedFields(GenerationSpec spec) {
        Map<String, GenerationSpec.SharedField> fields = new LinkedHashMap<>();
        if (spec.sharedFields() == null) {
            return fields;
        }
        for (GenerationSpec.SharedField entry : spec.sharedFields()) {
            for (String name : entry.rule().columns()) {
                if (fields.putIfAbsent(key(name), entry) != null) {
                    throw invalid("共享字段 " + name + " 配置重复");
                }
            }
        }
        return fields;
    }

    private String tableKey(GenerationSpec spec, GenerationSpec.Table table) {
        return key(table.name()) + "@" + (table.databaseId() == null ? spec.databaseId() : table.databaseId());
    }

    private String parentKey(GenerationSpec spec, GenerationSpec.Link link) {
        String name = key(link.parentTable());
        if (link.parentDatabaseId() != null) {
            return name + "@" + link.parentDatabaseId();
        }
        var matches = spec.tables().stream().filter(table -> key(table.name()).equals(name)).toList();
        if (matches.size() > 1) {
            throw invalid("多个数据源包含 " + link.parentTable() + "，请重新选择父表");
        }
        return matches.isEmpty() ? name : tableKey(spec, matches.get(0));
    }

    private Map<String, List<Integer>> orderedGroups(GenerationSpec spec) {
        Map<String, Integer> indexes = new LinkedHashMap<>();
        for (int index = 0; index < spec.tables().size(); index++) {
            String name = spec.tables().get(index).name();
            if (indexes.putIfAbsent(tableKey(spec, spec.tables().get(index)), index) != null) {
                throw invalid("目标表重复 " + name);
            }
        }
        Map<String, List<Integer>> groups = new LinkedHashMap<>();
        Map<String, String> owners = new HashMap<>();
        while (owners.size() < indexes.size()) {
            int resolved = owners.size();
            for (var entry : indexes.entrySet()) {
                String name = entry.getKey();
                if (owners.containsKey(name)) {
                    continue;
                }
                int index = entry.getValue();
                GenerationSpec.Table config = spec.tables().get(index);
                boolean main = mainCount(spec, index) != null;
                List<String> parents = links(config).stream().map(link -> parentKey(spec, link)).distinct().toList();
                if (!main && parents.isEmpty()) {
                    throw invalid(config.name() + " 请填写主表生成数量或配置父表关联");
                }
                for (String parent : parents) {
                    Integer parentIndex = indexes.get(parent);
                    if (parentIndex == null) {
                        throw invalid(config.name() + " 引用的父表不存在 " + parent);
                    }
                    if (main && mainCount(spec, parentIndex) == null) {
                        throw invalid(config.name() + " 单独设置生成数量时，请选择另一张主表作为父表");
                    }
                }
                if (!parents.stream().allMatch(owners::containsKey)) {
                    continue;
                }
                String owner = name;
                if (main) {
                    groups.put(name, new ArrayList<>());
                } else {
                    owner = owners.get(parents.get(0));
                    String group = owner;
                    if (parents.stream().anyMatch(parent -> !group.equals(owners.get(parent)))) {
                        throw invalid(config.name() + " 的关联父表应属于同一主表");
                    }
                }
                groups.get(owner).add(index);
                owners.put(name, owner);
            }
            if (owners.size() == resolved) {
                String unresolved = indexes.keySet().stream().filter(name -> !owners.containsKey(name))
                        .collect(Collectors.joining("、"));
                throw invalid("请检查样本表是否存在循环引用 " + unresolved);
            }
        }
        return groups;
    }

    private Long mainCount(GenerationSpec spec, int index) {
        Long count = spec.tables().get(index).count();
        return count == null && index == 0 ? spec.count() : count;
    }

    record Scope(GenerationSpec spec, Set<String> writes) {}

    Scope scope(GenerationSpec spec, List<Integer> selected) {
        Set<String> writes = new HashSet<>();
        if (selected == null) {
            spec.tables().forEach(table -> writes.add(tableKey(spec, table)));
            return new Scope(spec, writes);
        }
        if (selected.isEmpty()) {
            throw invalid("请至少选择一张要重造的表");
        }
        for (Integer index : selected) {
            if (index == null || index < 0 || index >= spec.tables().size()) {
                throw invalid("重造表不存在，请重新选择");
            }
            writes.add(tableKey(spec, spec.tables().get(index)));
        }
        var required = new HashSet<>(writes);
        int previous;
        do {
            previous = required.size();
            for (GenerationSpec.Table table : spec.tables()) {
                if (required.contains(tableKey(spec, table))) {
                    for (GenerationSpec.Link link : links(table)) {
                        required.add(parentKey(spec, link));
                    }
                }
            }
        } while (required.size() != previous);
        var tables = spec.tables().stream().filter(table -> required.contains(tableKey(spec, table))).toList();
        Long count = required.contains(tableKey(spec, spec.tables().get(0))) ? spec.count() : null;
        return new Scope(new GenerationSpec(spec.name(), spec.transactionCode(), spec.databaseId(), count,
                spec.batchSize(), tables, spec.sharedFields()), writes);
    }

    Plan prepare(Scope scope, List<Sample> samples, Map<Long, String> versions) {
        GenerationSpec spec = scope.spec();
        List<Phase> phases = new ArrayList<>();
        Map<String, Integer> phaseIndexes = new HashMap<>();
        var shared = sharedFields(spec);
        for (var entry : orderedGroups(spec).entrySet()) {
            List<Integer> indexes = entry.getValue();
            int rootIndex = indexes.get(0);
            Sample root = samples.get(rootIndex);
            int groupCount = root.rows().size();
            if (groupCount == 0) {
                throw invalid("主表 " + root.name() + " 的 SELECT 没有查到样本");
            }
            List<ReuseReference> reuse = new ArrayList<>();
            for (GenerationSpec.Link link : links(spec.tables().get(rootIndex))) {
                int parentPhase = phaseIndexes.get(parentKey(spec, link));
                Table parent = phases.get(parentPhase).snapshot().tables().get(0);
                reuse.add(new ReuseReference(parentPhase, referenceColumn(parent, link.parentColumn()),
                        column(root, link.column())));
            }
            List<Table> tables = new ArrayList<>();
            Map<String, Integer> ordered = new HashMap<>();
            for (int index : indexes) {
                var config = spec.tables().get(index);
                boolean referenceOnly = !scope.writes().contains(tableKey(spec, config));
                addTable(spec, config, samples.get(index), groupCount, tables, ordered, shared, referenceOnly);
            }
            int maxBatchSize = Math.min(spec.batchSize(), BATCH_ROW_LIMIT / maxGroupRows(tables, groupCount));
            phaseIndexes.put(entry.getKey(), phases.size());
            phases.add(new Phase(mainCount(spec, rootIndex), new Snapshot(tables, groupCount, maxBatchSize), reuse));
        }
        Map<Long, String> writeVersions = new LinkedHashMap<>();
        for (Phase phase : phases) {
            for (Table table : phase.snapshot().tables()) {
                if (!table.referenceOnly()) {
                    Long id = table.sample().databaseId();
                    writeVersions.put(id, versions.get(id));
                }
            }
        }
        return new Plan(phases, writeVersions, List.of());
    }

    private int maxGroupRows(List<Table> tables, int groupCount) {
        int maxGroupRows = 0;
        for (int group = 0; group < groupCount; group++) {
            int rows = 0;
            for (Table table : tables) {
                rows += table.groups().get(group).size();
            }
            maxGroupRows = Math.max(maxGroupRows, rows);
        }
        return maxGroupRows;
    }

    private void validatePrimaryKeys(Table table, long rows) {
        int digits = Long.toString(rows).length();
        for (Field field : table.fields()) {
            if (field.kind().equals("sequence") && field.cycleLength() == 0 && digits > field.padding()) {
                String column = table.sample().columns().get(field.column()).name();
                throw invalid(table.sample().name() + "." + column + " 的主键递增编号超出配置的 "
                        + field.padding() + " 位数字。本次生成 " + rows + " 行，编号从 1 到 " + rows
                        + "，至少需要 " + digits + " 位数字。");
            }
        }
    }

    Preview preview(Plan plan) {
        List<PreviewRow> result = new ArrayList<>();
        long total = 0;
        int maxBatchSize = 0;
        try {
            for (Phase phase : plan.phases()) {
                for (Table table : phase.snapshot().tables()) {
                    validatePrimaryKeys(table, rowsThrough(phase.snapshot(), table, phase.count()));
                }
                if (!phase.hasWrites()) {
                    continue;
                }
                Preview preview = previewPhase(plan, phase);
                total = Math.addExact(total, preview.totalRows());
                maxBatchSize = Math.max(maxBatchSize, preview.batchSize());
                result.addAll(preview.tables());
            }
        } catch (ArithmeticException exception) {
            throw invalid("预计写入行数超出任务容量");
        }
        return new Preview(total, maxBatchSize, result, plan.deletions());
    }

    private Preview previewPhase(Plan plan, Phase phase) {
        Snapshot snapshot = phase.snapshot();
        List<List<List<String>>> values = generate(plan, phase, 0, (int) Math.min(phase.count(), 3));
        List<PreviewRow> result = new ArrayList<>();
        long total = 0;
        for (int tableIndex = 0; tableIndex < snapshot.tables().size(); tableIndex++) {
            Table table = snapshot.tables().get(tableIndex);
            if (table.referenceOnly()) {
                continue;
            }
            long rows = rowsThrough(snapshot, table, phase.count());
            total = Math.addExact(total, rows);
            List<Map<String, String>> examples = values.get(tableIndex).stream().limit(5).map(row -> {
                Map<String, String> example = new LinkedHashMap<>();
                for (int column : table.insertColumns()) {
                    String value = row.get(column);
                    example.put(table.sample().columns().get(column).name(),
                            value != null && value.length() > 120 ? value.substring(0, 120) + "…" : value);
                }
                return example;
            }).toList();
            List<String> sharedFields = table.sharedColumns().stream()
                    .map(index -> table.sample().columns().get(index).name()).toList();
            result.add(new PreviewRow(table.sample().databaseId(), table.sample().name(), table.sample().rows().size(), rows, sharedFields, examples));
        }
        return new Preview(total, snapshot.maxBatchSize(), result, List.of());
    }

    Plan rebuild(Plan plan, Map<Long, Target> targets, List<Deletion> confirmed) throws SQLException {
        List<Deletion> deletions = new ArrayList<>();
        for (Phase phase : plan.phases()) {
            for (Table table : phase.snapshot().tables()) {
                if (table.referenceOnly()) {
                    continue;
                }
                Sample sample = table.sample();
                long rows = rowsThrough(phase.snapshot(), table, phase.count());
                validatePrimaryKeys(table, rows);
                if (rows == 0) {
                    throw invalid(sample.name() + " 没有可生成的记录，不能重造");
                }
                Map<String, String> prefixes = new LinkedHashMap<>();
                for (Field field : table.fields()) {
                    if (field.kind().equals("sequence") && field.cycleLength() == 0 && !field.prefix().isBlank()
                            && !table.sharedColumns().contains(field.column())) {
                        prefixes.put(sample.columns().get(field.column()).name(), field.prefix());
                    }
                }
                if (prefixes.isEmpty() || !prefixes.keySet().containsAll(sample.primaryKeys())) {
                    throw invalid(sample.name() + " 重造需要为每个主键字段配置递增编号和前缀");
                }
                if (confirmed != null && deletions.size() >= confirmed.size()) {
                    throw invalid("重造范围已变化，请重新预览后确认");
                }
                long matches = confirmed == null
                        ? matchPrefix(targets.get(sample.databaseId()), table, prefixes, false)
                        : confirmed.get(deletions.size()).deleteRows();
                if (matches > 0) {
                    checkCascadeTargets(targets.get(sample.databaseId()).connection(), sample, plan);
                }
                deletions.add(new Deletion(sample.databaseId(), sample.name(), prefixes, matches, rows));
            }
        }
        if (confirmed != null && !deletions.equals(confirmed)) {
            throw invalid("重造范围已变化，请重新预览后确认");
        }
        return new Plan(plan.phases(), plan.databaseVersions(), deletions);
    }

    private void checkCascadeTargets(Connection connection, Sample sample, Plan plan) throws SQLException {
        var parent = location(connection, sample.name());
        try (var keys = connection.getMetaData().getExportedKeys(parent.catalog(), parent.schema(), parent.table())) {
            while (keys.next()) {
                int rule = keys.getInt("DELETE_RULE");
                if (rule != DatabaseMetaData.importedKeyCascade && rule != DatabaseMetaData.importedKeySetNull
                        && rule != DatabaseMetaData.importedKeySetDefault) {
                    continue;
                }
                String child = keys.getString("FKTABLE_NAME");
                String schema = keys.getString("FKTABLE_SCHEM");
                String catalog = keys.getString("FKTABLE_CAT");
                boolean selected = false;
                for (Table target : plan.writeTables()) {
                    if (!target.sample().databaseId().equals(sample.databaseId())) {
                        continue;
                    }
                    var table = location(connection, target.sample().name());
                    if (child.equalsIgnoreCase(table.table()) && (schema == null || schema.equalsIgnoreCase(table.schema()))
                            && (catalog == null || catalog.equalsIgnoreCase(table.catalog()))) {
                        selected = true;
                        break;
                    }
                }
                if (!selected) {
                    throw invalid("重造 " + sample.name() + " 可能通过外键改动未选中的表 " + child + "，请检查级联规则");
                }
            }
        } catch (java.sql.SQLFeatureNotSupportedException | UnsupportedOperationException | AbstractMethodError ignored) {
            return;
        }
    }

    void deletePrevious(Map<Long, Target> targets, Plan plan, Set<Long> pending) throws SQLException {
        var tables = plan.writeTables();
        for (int i = tables.size() - 1; i >= 0; i--) {
            Table table = tables.get(i);
            Deletion deletion = plan.deletions().get(i);
            if (!pending.contains(deletion.databaseId())) {
                continue;
            }
            long actual = matchPrefix(targets.get(deletion.databaseId()), table, deletion.prefixes(), true);
            if (actual != deletion.deleteRows()) {
                throw invalid(deletion.table() + " 删除范围已变化，预览 " + deletion.deleteRows()
                        + " 行，实际匹配 " + actual + " 行，请重新预览并创建任务");
            }
        }
    }

    private long matchPrefix(Target target, Table table, Map<String, String> prefixes, boolean delete) throws SQLException {
        Sample sample = table.sample();
        List<String> predicates = new ArrayList<>();
        List<String> values = new ArrayList<>();
        for (var entry : prefixes.entrySet()) {
            Column column = sample.columns().get(column(sample, entry.getKey()));
            String expression = column.sql();
            if (Set.of(Types.BIGINT, Types.INTEGER, Types.SMALLINT, Types.TINYINT, Types.NUMERIC, Types.DECIMAL)
                    .contains(column.type())) {
                String product = target.connection().getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
                if (product.contains("postgres") || product.contains("gauss")) {
                    expression = "CAST(" + expression + " AS VARCHAR(128))";
                }
            }
            predicates.add(expression + " LIKE ? ESCAPE '!'");
            values.add(entry.getValue().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
        }
        String sql = (delete ? "DELETE FROM " : "SELECT COUNT(*) FROM ") + sample.sql()
                + " WHERE " + String.join(" AND ", predicates);
        try (var statement = target.connection().prepareStatement(sql)) {
            for (int i = 0; i < values.size(); i++) {
                statement.setString(i + 1, values.get(i));
            }
            if (delete) {
                return statement.executeUpdate();
            }
            try (var result = statement.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        } catch (SQLException exception) {
            throw new SQLException("数据源「" + target.name() + "」的 " + sample.name()
                    + (delete ? " 删除失败：" : " 统计待删除记录失败：") + exception.getMessage(), exception);
        }
    }

    Map<Long, Long> write(Map<Long, Target> targets, long defaultId, Plan plan, Phase phase,
                          long start, int count, int committedSources, Set<Long> pendingRebuild) throws SQLException {
        Snapshot snapshot = phase.snapshot();
        List<List<List<String>>> values = generate(plan, phase, start, count);
        Map<Long, Long> inserted = new LinkedHashMap<>();
        var skipped = new HashSet<Long>();
        for (int tableIndex = 0; tableIndex < snapshot.tables().size(); tableIndex++) {
            Table table = snapshot.tables().get(tableIndex);
            List<List<String>> rows = values.get(tableIndex);
            if (table.referenceOnly() || rows.isEmpty()) {
                continue;
            }
            long databaseId = table.sample().databaseId() == null ? defaultId : table.sample().databaseId();
            if (skipped.size() < committedSources) {
                skipped.add(databaseId);
            }
            if (skipped.contains(databaseId) || (pendingRebuild != null && !pendingRebuild.contains(databaseId))) {
                continue;
            }
            Target source = targets.get(databaseId);
            String columns = table.insertColumns().stream()
                    .map(index -> table.sample().columns().get(index).sql()).collect(Collectors.joining(", "));
            String sql = "INSERT INTO " + table.sample().sql() + " (" + columns + ") VALUES ("
                    + String.join(", ", Collections.nCopies(table.insertColumns().size(), "?")) + ")";
            try (PreparedStatement statement = source.connection().prepareStatement(sql)) {
                for (List<String> row : rows) {
                    for (int index = 0; index < table.insertColumns().size(); index++) {
                        int column = table.insertColumns().get(index);
                        bind(statement, index + 1, table.sample().columns().get(column).type(), row.get(column));
                    }
                    statement.addBatch();
                }
                int[] counts = statement.executeBatch();
                if (counts.length != rows.size()) {
                    throw new SQLException("批量写入返回的行数与预期不符");
                }
                for (int affected : counts) {
                    if (affected != 1 && affected != Statement.SUCCESS_NO_INFO) {
                        throw new SQLException("有记录未成功插入");
                    }
                }
                inserted.merge(databaseId, (long) rows.size(), Long::sum);
            } catch (SQLException | IllegalArgumentException exception) {
                throw new SQLException("数据源「" + source.name() + "」的 " + table.sample().name()
                        + " 写入失败：" + exception.getMessage(), exception);
            }
        }
        if (inserted.isEmpty() && committedSources > 0) {
            throw invalid("批次数据源进度异常，请核对造数任务");
        }
        return inserted;
    }

    private void addTable(GenerationSpec spec, GenerationSpec.Table config, Sample sample, int groupCount,
                          List<Table> tables, Map<String, Integer> ordered,
                          Map<String, GenerationSpec.SharedField> shared, boolean referenceOnly) {
        Map<Integer, Field> fields = new LinkedHashMap<>();
        if (config.rules() != null) {
            for (GenerationSpec.Rule rule : config.rules()) {
                for (String name : rule.columns()) {
                    int column = column(sample, name);
                    if (fields.putIfAbsent(column, field(rule, column, sample)) != null) {
                        throw invalid(sample.name() + "." + name + " 存在多条字段规则");
                    }
                }
            }
        }
        List<List<Integer>> groups = new ArrayList<>();
        for (int group = 0; group < groupCount; group++) {
            groups.add(new ArrayList<>());
        }
        List<List<Reference>> references = new ArrayList<>();
        List<Integer> rowGroups = new ArrayList<>(Collections.nCopies(sample.rows().size(), -1));
        for (int row = 0; row < sample.rows().size(); row++) {
            references.add(new ArrayList<>());
        }
        if (tables.isEmpty()) {
            for (int row = 0; row < sample.rows().size(); row++) {
                rowGroups.set(row, row);
            }
        }
        Map<Integer, List<LinkColumns>> byParent = new LinkedHashMap<>();
        for (GenerationSpec.Link link : links(config)) {
            int child = column(sample, link.column());
            if (fields.containsKey(child)) {
                throw invalid(sample.name() + "." + link.column() + " 已有字段规则，请使用关联或字段规则中的一种");
            }
            fields.put(child, new Field(child, "reference", "", BigInteger.ZERO, BigInteger.ONE, 0, List.of()));
            if (tables.isEmpty()) {
                continue;
            }
            int parentIndex = ordered.get(parentKey(spec, link));
            Table parent = tables.get(parentIndex);
            int parentColumn = referenceColumn(parent, link.parentColumn());
            byParent.computeIfAbsent(parentIndex, ignored -> new ArrayList<>()).add(new LinkColumns(child, parentColumn));
        }
        byParent.forEach((parent, pairs) -> associate(sample, tables.get(parent), parent, pairs, rowGroups, references));
        List<Integer> sharedColumns = new ArrayList<>();
        for (int column = 0; column < sample.columns().size(); column++) {
            var rule = shared.get(key(sample.columns().get(column).name()));
            if (fields.containsKey(column) || rule == null) {
                continue;
            }
            sharedColumns.add(column);
            fields.put(column, field(rule.rule(), column, sample));
        }
        for (int row = 0; row < rowGroups.size(); row++) {
            groups.get(rowGroups.get(row)).add(row);
        }
        List<Integer> offsets = new ArrayList<>();
        int offset = 0;
        for (List<Integer> group : groups) {
            offsets.add(offset);
            offset += group.size();
        }
        List<Integer> insertColumns = new ArrayList<>();
        for (int index = 0; index < sample.columns().size(); index++) {
            if (!fields.containsKey(index) || !fields.get(index).kind().equals("default")) {
                insertColumns.add(index);
            }
        }
        if (insertColumns.isEmpty()) {
            throw invalid(sample.name() + " 至少需要一个可写入字段");
        }
        ordered.put(tableKey(spec, config), tables.size());
        tables.add(new Table(sample, List.copyOf(fields.values()), references, groups, offsets, insertColumns,
                sharedColumns, List.of(), referenceOnly));
    }

    private int referenceColumn(Table table, String name) {
        int index = column(table.sample(), name);
        if (!table.insertColumns().contains(index)) {
            throw invalid("关联字段 " + table.sample().name() + "." + name + " 需要可确定的新值");
        }
        return index;
    }

    private void associate(Sample child, Table parent, int parentIndex, List<LinkColumns> pairs, List<Integer> rowGroups,
                           List<List<Reference>> references) {
        Map<List<String>, Integer> parentRows = new HashMap<>();
        int[] parentGroups = new int[parent.sample().rows().size()];
        List<Integer> parentColumns = pairs.stream().map(LinkColumns::parent).toList();
        List<Integer> childColumns = pairs.stream().map(LinkColumns::child).toList();
        for (int group = 0; group < parent.groups().size(); group++) {
            for (int row : parent.groups().get(group)) {
                parentGroups[row] = group;
                List<String> values = tuple(parent.sample().rows().get(row), parentColumns);
                if (!values.contains(null)) {
                    parentRows.merge(values, row, (first, second) -> -1);
                }
            }
        }
        for (int row = 0; row < child.rows().size(); row++) {
            Integer match = parentRows.get(tuple(child.rows().get(row), childColumns));
            if (match == null || match < 0) {
                throw invalid(child.name() + " 第 " + (row + 1) + " 条样本无法唯一匹配 " + parent.sample().name());
            }
            int group = parentGroups[match];
            if (rowGroups.get(row) >= 0 && rowGroups.get(row) != group) {
                throw invalid(child.name() + " 第 " + (row + 1) + " 条样本关联到了不同的主表记录");
            }
            rowGroups.set(row, group);
            for (LinkColumns pair : pairs) {
                references.get(row).add(new Reference(parentIndex, match, pair.parent(), pair.child()));
            }
        }
    }

    private List<String> tuple(List<String> row, List<Integer> columns) {
        return columns.stream().map(row::get).collect(Collectors.toCollection(ArrayList::new));
    }

    private List<List<List<String>>> generate(Plan plan, Phase phase, long start, int count) {
        Snapshot snapshot = phase.snapshot();
        List<List<List<String>>> result = new ArrayList<>();
        snapshot.tables().forEach(table -> result.add(new ArrayList<>()));
        for (int index = 0; index < count; index++) {
            long ordinal = start + index;
            int group = (int) (ordinal % snapshot.groupCount());
            List<Map<Integer, List<String>>> generated = new ArrayList<>();
            for (int tableIndex = 0; tableIndex < snapshot.tables().size(); tableIndex++) {
                Table table = snapshot.tables().get(tableIndex);
                List<Integer> groupRows = table.groups().get(group);
                if (groupRows.isEmpty()) {
                    generated.add(Map.of());
                    continue;
                }
                long position = rowsThrough(snapshot, table, ordinal);
                Map<Integer, List<String>> tableRows = new HashMap<>();
                for (int sourceRow : groupRows) {
                    List<String> row = new ArrayList<>(table.sample().rows().get(sourceRow));
                    for (Field field : table.fields()) {
                        switch (field.kind()) {
                            case "sequence" -> row.set(field.column(), sequence(field, position));
                            case "enum" -> row.set(field.column(), field.values().get((int) (position % field.values().size())));
                            default -> {}
                        }
                    }
                    if (tableIndex == 0) {
                        for (ReuseReference ref : phase.reuse()) {
                            row.set(ref.column(), reusedValue(plan, ref, ordinal));
                        }
                    }
                    for (Reference ref : table.references().get(sourceRow)) {
                        row.set(ref.childColumn(), generated.get(ref.table()).get(ref.row()).get(ref.parentColumn()));
                    }
                    for (SharedReference ref : table.sharedReferences()) {
                        row.set(ref.column(), sharedValue(plan, ref, ordinal));
                    }
                    tableRows.put(sourceRow, row);
                    result.get(tableIndex).add(row);
                    position++;
                }
                generated.add(tableRows);
            }
        }
        return result;
    }

    private String reusedValue(Plan plan, ReuseReference ref, long ordinal) {
        Phase parent = plan.phases().get(ref.parentPhase());
        return rootValue(plan, parent, ref.parentColumn(), ordinal % parent.count());
    }

    private String sharedValue(Plan plan, SharedReference ref, long ordinal) {
        for (int index : ref.phases()) {
            ordinal %= plan.phases().get(index).count();
        }
        Phase parent = plan.phases().get(ref.phases().get(ref.phases().size() - 1));
        return rootValue(plan, parent, ref.parentColumn(), ordinal);
    }

    private String rootValue(Plan plan, Phase parent, int column, long position) {
        for (ReuseReference parentRef : parent.reuse()) {
            if (parentRef.column() == column) {
                return reusedValue(plan, parentRef, position);
            }
        }
        Table table = parent.snapshot().tables().get(0);
        for (SharedReference parentRef : table.sharedReferences()) {
            if (parentRef.column() == column) {
                return sharedValue(plan, parentRef, position);
            }
        }
        for (Field field : table.fields()) {
            if (field.column() == column) {
                if (field.kind().equals("sequence")) {
                    return sequence(field, position);
                }
                if (field.kind().equals("enum")) {
                    return field.values().get((int) (position % field.values().size()));
                }
            }
        }
        int sampleRow = (int) (position % parent.snapshot().groupCount());
        return table.sample().rows().get(sampleRow).get(column);
    }

    private long rowsThrough(Snapshot snapshot, Table table, long groups) {
        return Math.addExact(Math.multiplyExact(groups / snapshot.groupCount(), table.sample().rows().size()),
                table.offsets().get((int) (groups % snapshot.groupCount())));
    }

    private String sequence(Field field, long position) {
        if (field.cycleLength() > 0) {
            String digits = Long.toString(position % field.cycleLength() + 1);
            return field.prefix() + "0".repeat(field.padding() - digits.length()) + digits;
        }
        BigInteger number = field.start().add(field.step().multiply(BigInteger.valueOf(position)));
        String digits = number.abs().toString();
        return field.prefix() + (number.signum() < 0 ? "-" : "")
                + "0".repeat(Math.max(0, field.padding() - digits.length())) + digits;
    }

    private Field field(GenerationSpec.Rule rule, int column, Sample sample) {
        String prefix = rule.prefix() == null ? "" : rule.prefix();
        return switch (rule.kind()) {
            case "default" -> new Field(column, "default", "", BigInteger.ZERO, BigInteger.ONE, 0, List.of());
            case "enum" -> {
                if (rule.values() == null || rule.values().isEmpty() || rule.values().stream().anyMatch(value -> value == null)) {
                    throw invalid(rule.column() + " 至少需要一个枚举值");
                }
                yield new Field(column, "enum", "", BigInteger.ZERO, BigInteger.ONE, 0, rule.values());
            }
            case "sequence" -> {
                Integer digits = rule.digits();
                if (digits == null || digits < 1 || digits > 1000) {
                    throw invalid(rule.column() + " 的数字位数须在 1 至 1000 之间");
                }
                boolean primary = rule.primaryKey() || sample.primaryKeys().contains(sample.columns().get(column).name());
                long cycleLength = 0;
                if (!primary) {
                    cycleLength = digits >= 19 ? Long.MAX_VALUE : BigInteger.TEN.pow(digits).longValueExact() - 1;
                }
                yield new Field(column, "sequence", prefix, BigInteger.ONE, BigInteger.ONE, digits, List.of(), cycleLength);
            }
            default -> throw invalid("未知字段规则 " + rule.kind());
        };
    }

    private Map<String, Column> targetColumns(Connection connection, DatabaseMetaData database, String table) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + table + " WHERE 1=0");
             ResultSet result = statement.executeQuery()) {
            Map<String, Column> columns = new HashMap<>();
            ResultSetMetaData metadata = result.getMetaData();
            for (int index = 1; index <= metadata.getColumnCount(); index++) {
                String name = metadata.getColumnLabel(index);
                columns.put(key(name), new Column(name, quote(database, name), metadata.getColumnType(index)));
            }
            return columns;
        }
    }

    private List<Column> selectedColumns(Map<String, Column> target, ResultSetMetaData metadata) throws SQLException {
        List<Column> columns = new ArrayList<>();
        for (int index = 1; index <= metadata.getColumnCount(); index++) {
            String label = metadata.getColumnLabel(index);
            Column column = target.get(key(label));
            if (column == null || columns.contains(column)) {
                throw invalid("SELECT 返回的列需要与目标表列一一对应：" + label);
            }
            columns.add(column);
        }
        return columns;
    }

    private String tableName(DatabaseMetaData metadata, String value) throws SQLException {
        List<String> parts = new ArrayList<>();
        for (String part : identifiers(metadata, value)) {
            parts.add(quote(metadata, part));
        }
        return String.join(".", parts);
    }

    private List<String> identifiers(DatabaseMetaData metadata, String value) throws SQLException {
        List<String> parts = new ArrayList<>();
        for (String part : value.strip().split("\\.", -1)) {
            if (!IDENTIFIER.matcher(part).matches()) {
                throw invalid("无效的目标表名 " + value);
            }
            if (metadata.storesUpperCaseIdentifiers()) {
                part = part.toUpperCase(Locale.ROOT);
            } else if (metadata.storesLowerCaseIdentifiers()) {
                part = part.toLowerCase(Locale.ROOT);
            }
            parts.add(part);
        }
        return parts;
    }

    private String quote(DatabaseMetaData database, String name) throws SQLException {
        String delimiter = database.getIdentifierQuoteString().strip();
        if (delimiter.isEmpty()) {
            if (!IDENTIFIER.matcher(name).matches()) {
                throw invalid("驱动不支持引用此列名：" + name);
            }
            return name;
        }
        return delimiter + name.replace(delimiter, delimiter + delimiter) + delimiter;
    }

    static String sampleQuery(String target, String value) {
        String condition = value.strip();
        if (condition.matches("(?is)^select\\b.*")) {
            return selectOnly(condition, "取样 SQL");
        }
        condition = condition.replaceFirst("(?i)^where\\b", "").strip();
        if (condition.isEmpty() || condition.equals(";")) {
            throw invalid("请填写 WHERE 后的取样条件");
        }
        return selectOnly("SELECT * FROM " + target + " WHERE " + condition, "取样 SQL");
    }

    static String selectOnly(String value, String label) {
        String query = value.strip();
        if (query.endsWith(";")) {
            query = query.substring(0, query.length() - 1).stripTrailing();
        }
        var tokens = SQL_TOKEN.matcher(query);
        if (!tokens.find() || !tokens.group().equalsIgnoreCase("select")) {
            throw invalid(label + " 必须为一条 SELECT");
        }
        while (tokens.find()) {
            String token = tokens.group().toUpperCase(Locale.ROOT);
            switch (token) {
                case ";", "--", "/*", "#", "'", "\"", "\u0060", "INTO", "UPDATE", "DELETE", "INSERT",
                     "MERGE", "CALL", "LOCK" -> throw invalid(label + " 仅接受单条查询语句");
                default -> {}
            }
        }
        return query;
    }

    private String readValue(ResultSet result, int index, int type) throws SQLException {
        return switch (type) {
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> {
                byte[] bytes = result.getBytes(index);
                yield bytes == null ? null : Base64.getEncoder().encodeToString(bytes);
            }
            case Types.DATE -> stringify(result.getDate(index));
            case Types.TIME -> stringify(result.getObject(index, LocalTime.class));
            case Types.TIMESTAMP -> {
                var value = result.getTimestamp(index);
                yield value == null ? null : value.toLocalDateTime().toString();
            }
            case Types.TIME_WITH_TIMEZONE -> stringify(result.getObject(index, OffsetTime.class));
            case Types.TIMESTAMP_WITH_TIMEZONE, -101 -> stringify(result.getObject(index, OffsetDateTime.class));
            default -> result.getString(index);
        };
    }

    private void bind(PreparedStatement statement, int index, int type, String value) throws SQLException {
        if (value == null) {
            statement.setNull(index, type);
            return;
        }
        switch (type) {
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY -> statement.setBytes(index, Base64.getDecoder().decode(value));
            case Types.BLOB -> statement.setBinaryStream(index, new java.io.ByteArrayInputStream(Base64.getDecoder().decode(value)));
            case Types.CLOB, Types.NCLOB -> statement.setCharacterStream(index, new java.io.StringReader(value), value.length());
            case Types.BIGINT, Types.INTEGER, Types.SMALLINT, Types.TINYINT, Types.NUMERIC, Types.DECIMAL ->
                    statement.setBigDecimal(index, new BigDecimal(value));
            case Types.REAL, Types.FLOAT, Types.DOUBLE -> statement.setDouble(index, Double.parseDouble(value));
            case Types.DATE -> statement.setDate(index, java.sql.Date.valueOf(LocalDate.parse(value)));
            case Types.TIME -> statement.setObject(index, LocalTime.parse(value), Types.TIME);
            case Types.TIMESTAMP -> statement.setTimestamp(index, java.sql.Timestamp.valueOf(LocalDateTime.parse(value)));
            case Types.TIME_WITH_TIMEZONE -> statement.setObject(index, OffsetTime.parse(value), Types.TIME_WITH_TIMEZONE);
            case Types.TIMESTAMP_WITH_TIMEZONE, -101 -> statement.setObject(index, OffsetDateTime.parse(value));
            case Types.BIT, Types.BOOLEAN -> statement.setBoolean(index, value.equals("1") || value.equalsIgnoreCase("true")
                    || value.equalsIgnoreCase("t"));
            case Types.OTHER -> statement.setObject(index, value, Types.OTHER);
            default -> statement.setString(index, value);
        }
    }

    private String stringify(Object value) {
        return value == null ? null : value.toString();
    }

    private int column(Sample sample, String name) {
        for (int index = 0; index < sample.columns().size(); index++) {
            if (key(sample.columns().get(index).name()).equals(key(name))) {
                return index;
            }
        }
        throw invalid(sample.name() + " 的 SELECT 未返回列 " + name);
    }

    private List<GenerationSpec.Link> links(GenerationSpec.Table table) {
        return table.links() == null ? List.of() : table.links();
    }

    private String key(String name) {
        return name.strip().toLowerCase(Locale.ROOT);
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }
}
