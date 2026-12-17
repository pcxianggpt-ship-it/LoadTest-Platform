package com.loadtest.platform.datageneration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class DataGenerationControllerTest {
    @TempDir
    Path target;

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper json;

    @Autowired
    org.springframework.jdbc.core.JdbcTemplate jdbc;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        Path path = Files.createTempFile("loadtest-generation-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + path.toAbsolutePath());
    }

    @Test
    void inspectsKeysAndAppliesMultiColumnRulesFromWhereConditions() throws Exception {
        Fixture fixture = sample();
        try (var connection = DriverManager.getConnection(fixture.url()); var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE customers (branch TEXT, customer_id TEXT, owner TEXT, editor TEXT, type1 TEXT, type2 TEXT,
                        PRIMARY KEY(customer_id, branch))
                    """);
            statement.executeUpdate("INSERT INTO customers VALUES ('A','C1','a','b','x','y'), ('A','C2','c','d','x','y')");
        }
        var rules = List.of(
                new GenerationSpec.Rule("customer_id", "sequence", "C", 4, null, null, true),
                new GenerationSpec.Rule("owner", "sequence", "U", 3, null, List.of("editor"), false));
        var shared = new GenerationSpec.Rule("type1", "enum", null, null, List.of("one", "two"),
                List.of("type2", "absent"), false);
        var table = new GenerationSpec.Table("customers", "branch='A' ORDER BY customer_id", 2L, rules, List.of());
        var config = new GenerationSpec("客户", "CUSTOMER", fixture.databaseId(), null, 2,
                List.of(table), List.of(new GenerationSpec.SharedField(shared)));
        String body = json.writeValueAsString(config);
        mvc.perform(post(fixture.api() + "/inspect").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].sampleRows").value(2))
                .andExpect(jsonPath("$.data[0].primaryKeys[0]").value("customer_id"))
                .andExpect(jsonPath("$.data[0].primaryKeys[1]").value("branch"));
        mvc.perform(post(fixture.api() + "/templates").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.config.tables[0].rules[0].primaryKey").value(true))
                .andExpect(jsonPath("$.data.config.tables[0].rules[1].additionalColumns[0]").value("editor"));
        mvc.perform(post(fixture.api() + "/preview").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tables[0].examples[1].owner").value("U002"))
                .andExpect(jsonPath("$.data.tables[0].examples[1].editor").value("U002"))
                .andExpect(jsonPath("$.data.tables[0].examples[1].type1").value("two"))
                .andExpect(jsonPath("$.data.tables[0].examples[1].type2").value("two"));
        mvc.perform(post(fixture.api() + "/jobs").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        assertThat(waitFor(fixture.api(), "success").path("completedRows").asLong()).isEqualTo(2);
        try (var connection = DriverManager.getConnection(fixture.url()); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT * FROM customers WHERE customer_id='C0002'")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("editor")).isEqualTo("U002");
            assertThat(rows.getString("type2")).isEqualTo("two");
        }
        mvc.perform(post(fixture.api() + "/inspect").contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("branch='A' ORDER BY customer_id", "WHERE customer_id='C1';")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].sampleRows").value(1));
        mvc.perform(post(fixture.api() + "/templates").contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("\"editor\"", "\"OWNER\"")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("重复配置")));
        for (String invalid : List.of("WHERE ", "1=1; SELECT 1", "1=1 --")) {
            mvc.perform(post(fixture.api() + "/templates").contentType(MediaType.APPLICATION_JSON)
                            .content(body.replace("branch='A' ORDER BY customer_id", invalid)))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(
                            org.hamcrest.Matchers.containsString("取样")));
        }
    }

    @Test
    void cyclesSharedAndLocalSequencesByActualRowAcrossBatchesAndResume() throws Exception {
        Fixture fixture = sample();
        try (var connection = DriverManager.getConnection(fixture.url()); var statement = connection.createStatement()) {
            statement.executeUpdate("ALTER TABLE wf_workitem ADD COLUMN UserId TEXT");
            statement.executeUpdate("ALTER TABLE wf_workitem ADD COLUMN Editor TEXT");
            statement.executeUpdate("INSERT INTO wf_workitem (id, flow_object_id) VALUES (90000001001, 'BA01')");
        }
        var main = new GenerationSpec.Table("business_apply", "id=1001", 5000L,
                List.of(primary("id", "9", 10), primary("serialno", "BA", 8), sequence("cert", "C", 1)), List.of());
        var child = new GenerationSpec.Table("wf_workitem", "id IN (1001,1002) ORDER BY id", null,
                List.of(primary("id", "9", 10), sequence("Editor", "E", 2)),
                List.of(new GenerationSpec.Link("flow_object_id", "business_apply", "serialno")));
        var shared = new GenerationSpec.Rule("USERID", "sequence", "T", 3, null, List.of("Editor"), false);
        var config = new GenerationSpec("工作流", "WF", fixture.databaseId(), null, 500,
                List.of(main, child), List.of(new GenerationSpec.SharedField(shared)));
        String body = json.writeValueAsString(config);
        mvc.perform(post(fixture.api() + "/preview").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tables[1].plannedRows").value(10000))
                .andExpect(jsonPath("$.data.tables[1].examples[0].UserId").value("T001"));
        mvc.perform(post(fixture.api() + "/jobs").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        var failed = waitFor(fixture.api(), "failed");
        assertThat(failed.path("completedGroups").asLong()).isEqualTo(500);
        try (var connection = DriverManager.getConnection(fixture.url()); var statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE wf_workitem SET id=1234 WHERE id=90000001001");
        }
        mvc.perform(post(fixture.api() + "/jobs/" + failed.path("id").asLong() + "/resume"))
                .andExpect(status().isOk());
        assertThat(waitFor(fixture.api(), "success").path("completedRows").asLong()).isEqualTo(15000);
        try (var connection = DriverManager.getConnection(fixture.url()); var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT w.UserId, w.Editor, a.cert FROM wf_workitem w
                     JOIN business_apply a ON w.flow_object_id=a.serialno
                     WHERE w.id > 90000000000 ORDER BY w.id
                     """)) {
            for (int i = 0; i < 10000; i++) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("T%03d".formatted(i % 999 + 1));
                assertThat(rows.getString(2)).isEqualTo("E%02d".formatted(i % 99 + 1));
                assertThat(rows.getString(3)).isEqualTo("C" + (i / 2 % 9 + 1));
            }
            assertThat(rows.next()).isFalse();
        }
        mvc.perform(post(fixture.api() + "/preview").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tables[0].examples[0].serialno").value("BA00000001"))
                .andExpect(jsonPath("$.data.tables[1].examples[0].UserId").value("T001"));
    }

    @Test
    void startsAtOneEvenAfterUsingAllThreeDigitsAndClearingGeneratedUsers() throws Exception {
        Fixture fixture = sample();
        var users = new GenerationSpec.Table("user_info", "id='original'", 999L,
                List.of(primary("id", "XD04", 3)), List.of());
        var spec = new GenerationSpec("用户", "XD02", fixture.databaseId(), null, 500, List.of(users), List.of());
        String body = json.writeValueAsString(spec);
        jdbc.update("""
                INSERT INTO data_generation_sequences (database_id, table_name, column_name, prefix, next_value)
                VALUES (?, '"user_info"', 'id', 'XD04', '1000')
                """, fixture.databaseId());
        for (int run = 0; run < 2; run++) {
            mvc.perform(post(fixture.api() + "/preview").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.tables[0].examples[0].id").value("XD04001"));
            mvc.perform(post(fixture.api() + "/jobs").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk());
            assertThat(waitFor(fixture.api(), "success").path("completedRows").asInt()).isEqualTo(999);
            try (var connection = DriverManager.getConnection(fixture.url()); var statement = connection.createStatement()) {
                try (var rows = statement.executeQuery("SELECT MIN(id), MAX(id) FROM user_info WHERE id LIKE 'XD04%'")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo("XD04001");
                    assertThat(rows.getString(2)).isEqualTo("XD04999");
                }
                if (run == 0) {
                    assertThat(statement.executeUpdate("DELETE FROM user_info WHERE id LIKE 'XD04%'")).isEqualTo(999);
                }
            }
        }
    }

    @Test
    void rejectsOverflowForBothMainAndRelatedPrimaryKeys() throws Exception {
        Fixture fixture = sample();
        var main = new GenerationSpec.Table("business_apply", "id=1001", 1000L,
                List.of(primary("id", "9", 3)), List.of());
        var config = new GenerationSpec("申请", "APPLY", fixture.databaseId(), null, 500, List.of(main), List.of());
        mvc.perform(post(fixture.api() + "/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(config)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(
                        "business_apply.id 的主键递增编号超出配置的 3 位数字")));
        var child = new GenerationSpec.Table("wf_workitem", "id IN (1001,1002)", null,
                List.of(sequence("id", "9", 3)),
                List.of(new GenerationSpec.Link("flow_object_id", "business_apply", "serialno")));
        var parent = new GenerationSpec.Table(main.name(), main.query(), 500L, main.rules(), List.of());
        var linked = new GenerationSpec(config.name(), config.transactionCode(), fixture.databaseId(), null, 500,
                List.of(parent, child), List.of());
        mvc.perform(post(fixture.api() + "/preview").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(linked)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("wf_workitem.id 的主键递增编号超出配置的 3 位数字。"
                        + "本次生成 1000 行，编号从 1 到 1000，至少需要 4 位数字。"));
        mvc.perform(get(fixture.api() + "/jobs")).andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void previewsLargeCountsAndWritesRelatedSamplesInBatches() throws Exception {
        Fixture fixture = sample();
        GenerationSpec large = spec(fixture.databaseId(), 100_000_000, 10, 9);
        mvc.perform(post(fixture.api() + "/preview").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(large)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalRows").value(250_000_000))
                .andExpect(jsonPath("$.data.tables[0].examples[0].serialno").value("BA000000001"));

        mvc.perform(post(fixture.api() + "/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(spec(fixture.databaseId(), 10, 2, 1))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));

        GenerationSpec config = spec(fixture.databaseId(), 3, 2, 8);
        String saved = mvc.perform(post(fixture.api() + "/templates").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(config)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.config.transactionCode").value("APPLY"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long templateId = json.readTree(saved).path("data").path("id").asLong();
        ObjectNode invalidConfig = json.valueToTree(config);
        ObjectNode firstRule = (ObjectNode) invalidConfig.path("tables").path(0).path("rules").path(0);
        firstRule.put("column", "");
        mvc.perform(put(fixture.api() + "/templates/" + templateId).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(invalidConfig)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("第 1 张样本表的第 1 条字段规则，请填写字段名"));
        firstRule.put("column", "id");
        firstRule.remove("prefix");
        mvc.perform(put(fixture.api() + "/templates/" + templateId).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(invalidConfig)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("第 1 张样本表的第 1 条字段规则，请填写递增编号的前缀"));
        mvc.perform(post(fixture.api() + "/templates").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(config)))
                .andExpect(status().isBadRequest());
        GenerationSpec renamed = new GenerationSpec("业务申请与审批", "APPLY", config.databaseId(),
                config.count(), config.batchSize(), config.tables(), List.of());
        mvc.perform(put(fixture.api() + "/templates/" + templateId).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(renamed)))
                .andExpect(status().isOk());
        mvc.perform(get(fixture.api() + "/templates"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].config.databaseId").value(fixture.databaseId()))
                .andExpect(jsonPath("$.data[0].config.name").value("业务申请与审批"));
        GenerationSpec secondTrade = new GenerationSpec("复核交易", "REVIEW", config.databaseId(),
                config.count(), config.batchSize(), config.tables(), List.of());
        String secondSaved = mvc.perform(post(fixture.api() + "/templates").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(secondTrade)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long secondId = json.readTree(secondSaved).path("data").path("id").asLong();
        mvc.perform(put(fixture.api() + "/templates/" + secondId).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(config)))
                .andExpect(status().isBadRequest());
        mvc.perform(get(fixture.api() + "/templates")).andExpect(jsonPath("$.data.length()").value(2));
        mvc.perform(post(fixture.api() + "/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(config)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.transactionCode").value("APPLY"));

        assertThat(waitFor(fixture.api(), "success").path("completedRows").asLong()).isEqualTo(8);
        try (var connection = DriverManager.getConnection(fixture.url());
             var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT a.serialno, a.cert, COUNT(w.id) FROM business_apply a JOIN wf_workitem w ON a.serialno = w.flow_object_id
                     WHERE a.id > 1003 GROUP BY a.id, a.serialno, a.cert ORDER BY a.id
                     """)) {
            assertThat(rows.next()).isTrue();
            assertThat(List.of(rows.getString(1), rows.getString(2), rows.getString(3))).containsExactly("BA00000001", "ind01", "2");
            assertThat(rows.next()).isTrue();
            assertThat(List.of(rows.getString(1), rows.getString(2), rows.getString(3))).containsExactly("BA00000002", "ind02", "1");
            assertThat(rows.next()).isTrue();
            assertThat(List.of(rows.getString(1), rows.getString(2), rows.getString(3))).containsExactly("BA00000003", "ind01", "2");
            assertThat(rows.next()).isFalse();
        }
        mvc.perform(post(fixture.api() + "/preview").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(config)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tables[0].examples[0].serialno").value("BA00000001"));
        mvc.perform(post(fixture.api() + "/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(config)))
                .andExpect(status().isOk());
        var conflict = waitFor(fixture.api(), "failed");
        assertThat(conflict.path("completedRows").asLong()).isZero();
        assertThat(conflict.path("error").asText()).contains("business_apply", "UNIQUE");
        mvc.perform(delete(fixture.api() + "/templates/" + templateId)).andExpect(status().isOk());
        mvc.perform(get(fixture.api() + "/templates"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].config.transactionCode").value("REVIEW"));
        mvc.perform(get(fixture.api() + "/jobs")).andExpect(jsonPath("$.data.length()").value(2));
    }

    @Test
    void rollsBackParentsWhenTheChildBatchFails() throws Exception {
        Fixture fixture = sample();
        try (var connection = DriverManager.getConnection(fixture.url()); var statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO wf_workitem VALUES (90000000001, 'BA01')");
        }
        mvc.perform(post(fixture.api() + "/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(spec(fixture.databaseId(), 2, 2, 8))))
                .andExpect(status().isOk());
        assertThat(waitFor(fixture.api(), "failed").path("completedGroups").asLong()).isZero();
        try (var connection = DriverManager.getConnection(fixture.url());
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT COUNT(*) FROM business_apply WHERE id > 1003")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isZero();
        }
    }

    @Test
    void givesEachMainTableItsOwnCountAndReusesNewUsersInOrder() throws Exception {
        Fixture fixture = sample();
        mvc.perform(post(fixture.api() + "/preview").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(withUsers(fixture.databaseId(), 10_000_000, 100))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalRows").value(25_000_100))
                .andExpect(jsonPath("$.data.tables[0].table").value("user_info"))
                .andExpect(jsonPath("$.data.tables[0].plannedRows").value(100))
                .andExpect(jsonPath("$.data.tables[1].table").value("business_apply"))
                .andExpect(jsonPath("$.data.tables[1].plannedRows").value(10_000_000))
                .andExpect(jsonPath("$.data.tables[1].examples[0].user_id").value("U001"))
                .andExpect(jsonPath("$.data.tables[1].examples[1].user_id").value("U002"))
                .andExpect(jsonPath("$.data.tables[2].plannedRows").value(15_000_000));

        mvc.perform(post(fixture.api() + "/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(withUsers(fixture.databaseId(), 5, 2))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalGroups").value(7));
        var job = waitFor(fixture.api(), "success");
        assertThat(job.path("completedGroups").asLong()).isEqualTo(7);
        assertThat(job.path("completedRows").asLong()).isEqualTo(15);
        try (var connection = DriverManager.getConnection(fixture.url()); var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("SELECT user_id FROM business_apply WHERE id > 1003 ORDER BY id")) {
                List<String> users = new ArrayList<>();
                while (rows.next()) {
                    users.add(rows.getString(1));
                }
                assertThat(users).containsExactly("U001", "U002", "U001", "U002", "U001");
            }
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM user_info WHERE id LIKE 'U%'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(2);
            }
        }
    }

    @Test
    void rebuildsOnlySelectedTablesUsingCurrentRulesAndOriginalParentNumbers() throws Exception {
        Fixture fixture = sample();
        var original = withUsers(fixture.databaseId(), 4, 2);
        mvc.perform(post(fixture.api() + "/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(original)))
                .andExpect(status().isOk());
        waitFor(fixture.api(), "success");
        var child = original.tables().get(1);
        var corrected = new GenerationSpec.Table(child.name(), "id=1001", null,
                List.of(primary("id", "9", 6)), child.links());
        var config = new GenerationSpec(original.name(), original.transactionCode(), fixture.databaseId(), null, 1,
                List.of(original.tables().get(0), corrected, original.tables().get(2)), List.of());
        for (var indexes : List.of(List.of(), List.of(3))) {
            mvc.perform(post(fixture.api() + "/preview/rebuild").contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of("config", config, "tableIndexes", indexes))))
                    .andExpect(status().isBadRequest());
        }
        String body = json.writeValueAsString(Map.of("config", config, "tableIndexes", List.of(1)));
        mvc.perform(post(fixture.api() + "/preview/rebuild").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalRows").value(2))
                .andExpect(jsonPath("$.data.tables.length()").value(1))
                .andExpect(jsonPath("$.data.tables[0].table").value("wf_workitem"))
                .andExpect(jsonPath("$.data.deletions[0].deleteRows").value(6))
                .andExpect(jsonPath("$.data.deletions[0].prefixes.id").value("9"))
                .andExpect(jsonPath("$.data.tables[0].examples[0].flow_object_id").value("BA00000001"))
                .andExpect(jsonPath("$.data.tables[0].examples[1].flow_object_id").value("BA00000003"));
        mvc.perform(post(fixture.api() + "/jobs/rebuild").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        mvc.perform(post(fixture.api() + "/jobs/rebuild").contentType(MediaType.APPLICATION_JSON)
                        .content(rebuildRequest(fixture, config, 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalGroups").value(4));
        var job = waitFor(fixture.api(), "success");
        assertThat(job.path("completedGroups").asInt()).isEqualTo(4);
        assertThat(job.path("completedRows").asInt()).isEqualTo(2);
        try (var connection = DriverManager.getConnection(fixture.url()); var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT w.id, w.flow_object_id, (SELECT COUNT(*) FROM business_apply), (SELECT COUNT(*) FROM user_info)
                     FROM wf_workitem w WHERE w.id > 1003 ORDER BY w.id
                     """)) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getLong(1)).isEqualTo(9000001);
            assertThat(rows.getString(2)).isEqualTo("BA00000001");
            assertThat(rows.getInt(3)).isEqualTo(6);
            assertThat(rows.getInt(4)).isEqualTo(3);
            assertThat(rows.next()).isTrue();
            assertThat(rows.getLong(1)).isEqualTo(9000002);
            assertThat(rows.getString(2)).isEqualTo("BA00000003");
            assertThat(rows.next()).isFalse();
        }
    }

    @Test
    void rebuildDeletesTheWholeLiteralPrefixAndRejectsChangedCounts() throws Exception {
        Fixture fixture = sample();
        var users = new GenerationSpec.Table("user_info", "id='original'", 2L,
                List.of(primary("id", "TD_%!", 3)), List.of());
        var config = new GenerationSpec("用户", "TEST", fixture.databaseId(), null, 1, List.of(users), List.of());
        try (var connection = DriverManager.getConnection(fixture.url()); var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO user_info VALUES ('TD_%!999', 'old'), ('TD1abc!001', 'keep'), ('TD_abc!001', 'keep')
                    """);
            String request = rebuildRequest(fixture, config, 0);
            assertThat(json.readTree(request).at("/deletions/0/deleteRows").asLong()).isEqualTo(1);
            statement.executeUpdate("INSERT INTO user_info VALUES ('TD_%!new', 'new')");
            mvc.perform(post(fixture.api() + "/jobs/rebuild").contentType(MediaType.APPLICATION_JSON).content(request))
                    .andExpect(status().isOk());
            assertThat(waitFor(fixture.api(), "failed").path("error").asText()).contains("删除范围已变化");
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM user_info WHERE name IN ('old','new')")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(2);
            }
            mvc.perform(post(fixture.api() + "/jobs/rebuild").contentType(MediaType.APPLICATION_JSON)
                            .content(rebuildRequest(fixture, config, 0)))
                    .andExpect(status().isOk());
            assertThat(waitFor(fixture.api(), "success").path("completedRows").asLong()).isEqualTo(2);
            try (var rows = statement.executeQuery("SELECT id FROM user_info")) {
                List<String> ids = new ArrayList<>();
                while (rows.next()) {
                    ids.add(rows.getString(1));
                }
                assertThat(ids).containsExactlyInAnyOrder("original", "TD_%!001", "TD_%!002", "TD1abc!001", "TD_abc!001");
            }
        }
    }

    @Test
    void rebuildRequiresPrimaryKeyPrefixesAndVerifiesConfirmedScope() throws Exception {
        Fixture fixture = sample();
        var users = new GenerationSpec.Table("user_info", "id='original'", 2L,
                List.of(primary("id", "TD", 3)), List.of());
        var config = new GenerationSpec("用户", "TEST", fixture.databaseId(), null, 1, List.of(users), List.of());
        ObjectNode request = (ObjectNode) json.readTree(rebuildRequest(fixture, config, 0));
        ((ObjectNode) request.at("/config/tables/0/rules/0")).put("prefix", "OTHER");
        mvc.perform(post(fixture.api() + "/jobs/rebuild").contentType(MediaType.APPLICATION_JSON).content(request.toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("重造范围已变化")));
        ((ObjectNode) request.at("/config/tables/0")).putArray("rules");
        mvc.perform(post(fixture.api() + "/preview/rebuild").contentType(MediaType.APPLICATION_JSON).content(request.toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("主键字段")));
        mvc.perform(get(fixture.api() + "/jobs")).andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void rebuildDoesNotCascadeIntoUnselectedTables() throws Exception {
        Fixture fixture = sample();
        try (var connection = DriverManager.getConnection(fixture.url()); var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE roles (owner TEXT REFERENCES user_info(id) ON DELETE CASCADE)");
            statement.executeUpdate("INSERT INTO user_info VALUES ('TD001', 'existing')");
            statement.executeUpdate("INSERT INTO roles VALUES ('TD001')");
        }
        var users = new GenerationSpec.Table("user_info", "id='original'", 1L,
                List.of(primary("id", "TD", 3)), List.of());
        var config = new GenerationSpec("用户", "TEST", fixture.databaseId(), null, 1, List.of(users), List.of());
        mvc.perform(post(fixture.api() + "/preview/rebuild").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("config", config, "tableIndexes", List.of(0)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("未选中的表 roles")));
    }

    private String rebuildRequest(Fixture fixture, GenerationSpec config, Integer... indexes) throws Exception {
        ObjectNode request = json.valueToTree(Map.of("config", config, "tableIndexes", List.of(indexes)));
        var response = mvc.perform(post(fixture.api() + "/preview/rebuild").contentType(MediaType.APPLICATION_JSON)
                        .content(request.toString())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        request.set("deletions", json.readTree(response).path("data").path("deletions"));
        return request.toString();
    }

    @Test
    void writesMultipleSelectedTablesWithoutSamplingUnrelatedTables() throws Exception {
        Fixture fixture = sample();
        var spec = spec(fixture.databaseId(), 3, 2, 8);
        var unrelated = new GenerationSpec.Table("unused_table", "id=1", 99L, List.of(), List.of());
        var config = new GenerationSpec(spec.name(), spec.transactionCode(), fixture.databaseId(), spec.count(), 2,
                List.of(spec.tables().get(0), unrelated, spec.tables().get(1)), List.of());
        mvc.perform(post(fixture.api() + "/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(spec))).andExpect(status().isOk());
        waitFor(fixture.api(), "success");
        mvc.perform(post(fixture.api() + "/jobs/rebuild").contentType(MediaType.APPLICATION_JSON)
                        .content(rebuildRequest(fixture, config, 2, 0)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalGroups").value(3))
                .andExpect(jsonPath("$.data.totalRows").value(8));
        assertThat(waitFor(fixture.api(), "success").path("completedRows").asInt()).isEqualTo(8);
    }

    private GenerationSpec withUsers(long databaseId, long applications, long users) {
        GenerationSpec base = spec(databaseId, applications, 2, 8);
        GenerationSpec.Table sample = base.tables().get(0);
        var business = new GenerationSpec.Table(sample.name(), sample.query(), applications, sample.rules(),
                List.of(new GenerationSpec.Link("user_id", "user_info", "id")));
        var user = new GenerationSpec.Table("user_info", "SELECT * FROM user_info WHERE id = 'original'",
                users, List.of(sequence("id", "U", 3)), List.of());
        return new GenerationSpec(base.name(), base.transactionCode(), databaseId, null, 2,
                List.of(business, base.tables().get(1), user), List.of());
    }

    @Test
    void appliesSharedFieldsByNameUnlessOverriddenAndIgnoresLegacySources() throws Exception {
        Fixture fixture = sample();
        try (var connection = DriverManager.getConnection(fixture.url()); var statement = connection.createStatement()) {
            for (String table : List.of("business_apply", "wf_workitem")) {
                statement.executeUpdate("ALTER TABLE " + table + " ADD COLUMN customer_name TEXT");
                statement.executeUpdate("ALTER TABLE " + table + " ADD COLUMN input_user_id TEXT");
                statement.executeUpdate("ALTER TABLE " + table + " ADD COLUMN org_no TEXT");
            }
        }
        GenerationSpec base = withUsers(fixture.databaseId(), 5, 2);
        var business = base.tables().get(0);
        var workItem = base.tables().get(1);
        var businessRules = new ArrayList<>(business.rules());
        businessRules.add(sequence("customer_name", "CUS", 2));
        var workRules = new ArrayList<>(workItem.rules());
        workRules.add(new GenerationSpec.Rule("org_no", "enum", null, null, List.of("LOCAL")));
        var tables = List.of(
                new GenerationSpec.Table(business.name(), business.query().replace("*", "id, serialno, cert, user_id"),
                        business.count(), businessRules, business.links()),
                new GenerationSpec.Table(workItem.name(), workItem.query().replace("*", "id, flow_object_id"),
                        null, workRules, workItem.links()),
                base.tables().get(2));
        var shared = List.of(
                new GenerationSpec.SharedField(sequence("Customer_Name", "COMMON", 2)),
                new GenerationSpec.SharedField(sequence("input_user_id", "OP", 3)),
                new GenerationSpec.SharedField(new GenerationSpec.Rule("org_no", "enum", null, null, List.of("PUBLIC"))),
                new GenerationSpec.SharedField(sequence("absent", "SKIP", 3)));
        GenerationSpec config = new GenerationSpec(base.name(), base.transactionCode(), fixture.databaseId(), null,
                base.batchSize(), tables, shared);
        ObjectNode legacy = json.valueToTree(config);
        ((ObjectNode) legacy.path("sharedFields").path(1)).put("sourceTable", "user_info").put("sourceColumn", "id");
        String body = json.writeValueAsString(legacy);
        mvc.perform(post(fixture.api() + "/templates").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.config.sharedFields.length()").value(4))
                .andExpect(jsonPath("$.data.config.sharedFields[1].sourceTable").doesNotExist());
        mvc.perform(post(fixture.api() + "/preview").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tables[1].examples[0].customer_name").value("CUS01"))
                .andExpect(jsonPath("$.data.tables[1].examples[0].input_user_id").value("OP001"))
                .andExpect(jsonPath("$.data.tables[1].examples[0].org_no").value("PUBLIC"))
                .andExpect(jsonPath("$.data.tables[1].examples[0].absent").doesNotExist())
                .andExpect(jsonPath("$.data.tables[2].examples[0].customer_name").value("COMMON01"))
                .andExpect(jsonPath("$.data.tables[2].examples[2].input_user_id").value("OP003"))
                .andExpect(jsonPath("$.data.tables[2].examples[0].org_no").value("LOCAL"));
        mvc.perform(post(fixture.api() + "/jobs").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        assertThat(waitFor(fixture.api(), "success").path("completedRows").asLong()).isEqualTo(15);
        try (var connection = DriverManager.getConnection(fixture.url());
             var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT COUNT(*) FROM wf_workitem w JOIN business_apply b ON w.flow_object_id = b.serialno
                     WHERE b.id > 1003 AND w.customer_name LIKE 'COMMON%' AND b.customer_name LIKE 'CUS%'
                        AND w.input_user_id LIKE 'OP%' AND b.input_user_id LIKE 'OP%' AND b.org_no = 'PUBLIC' AND w.org_no = 'LOCAL'
                     """)) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(8);
        }
    }

    @Test
    void routesSameNamedTablesAndReferencesAcrossDatabases() throws Exception {
        Fixture fixture = sample();
        String url = "jdbc:sqlite:" + target.resolve("branch.db");
        try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE user_info (id TEXT PRIMARY KEY, ref TEXT, name TEXT)");
            statement.executeUpdate("INSERT INTO user_info VALUES ('seed', 'original', '旧值')");
        }
        long branch = registerBranch(fixture, url);
        var tables = List.of(
                new GenerationSpec.Table("user_info", "SELECT * FROM user_info WHERE id='original'", 3L,
                        List.of(sequence("id", "U", 3)), List.of()),
                new GenerationSpec.Table("user_info", "SELECT * FROM user_info WHERE id='seed'", null,
                        List.of(sequence("id", "U", 3)),
                        List.of(new GenerationSpec.Link("ref", "user_info", "id", fixture.databaseId())), branch));
        var config = new GenerationSpec("跨库", "BRANCH", fixture.databaseId(), null, 2, tables,
                List.of(new GenerationSpec.SharedField(sequence("NAME", "测试", 2))));
        String body = json.writeValueAsString(config);
        mvc.perform(post(fixture.api() + "/inspect").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[1].databaseId").value(branch))
                .andExpect(jsonPath("$.data[1].columns[1]").value("ref"));
        mvc.perform(post(fixture.api() + "/templates").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.config.tables[1].databaseId").value(branch));
        mvc.perform(delete(fixture.api().replace("data-generation", "business-databases/") + branch))
                .andExpect(status().isBadRequest());
        mvc.perform(post(fixture.api() + "/preview").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tables[1].databaseId").value(branch))
                .andExpect(jsonPath("$.data.tables[1].examples[2].ref").value("U003"))
                .andExpect(jsonPath("$.data.tables[1].examples[2].name").value("测试03"));
        mvc.perform(post(fixture.api() + "/jobs").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        var job = waitFor(fixture.api(), "success");
        assertThat(job.path("completedRows").asLong()).isEqualTo(6);
        assertThat(job.path("databaseName").asText()).contains("业务测试库", "分库");
        for (String database : List.of(url, fixture.url())) {
            try (var connection = DriverManager.getConnection(database); var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT * FROM user_info WHERE id LIKE 'U%' ORDER BY id")) {
                for (int i = 1; i <= 3; i++) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("id")).isEqualTo("U00" + i);
                    assertThat(rows.getString("name")).isEqualTo("测试0" + i);
                    if (database.equals(url)) {
                        assertThat(rows.getString("ref")).isEqualTo("U00" + i);
                    }
                }
                assertThat(rows.next()).isFalse();
            }
        }
        try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE user_info SET name='old' WHERE id LIKE 'U%'");
            statement.executeUpdate("""
                    CREATE TRIGGER check_user BEFORE INSERT ON user_info
                    WHEN NEW.id='U003' AND EXISTS (SELECT 1 FROM user_info WHERE id='seed' AND name='旧值')
                    BEGIN SELECT RAISE(ABORT, 'reject user'); END
                    """);
        }
        mvc.perform(post(fixture.api() + "/jobs/rebuild").contentType(MediaType.APPLICATION_JSON)
                        .content(rebuildRequest(fixture, config, 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.databaseName").value("分库"))
                .andExpect(jsonPath("$.data.totalRows").value(3));
        var failed = waitFor(fixture.api(), "failed");
        assertThat(failed.path("completedRows").asInt()).isZero();
        assertThat(failed.path("error").asText()).contains("分库", "user_info", "reject user");
        try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM user_info WHERE name='old'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(3);
            }
            statement.executeUpdate("UPDATE user_info SET name='allow' WHERE id='seed'");
        }
        mvc.perform(post(fixture.api() + "/jobs/" + failed.path("id").asLong() + "/resume")).andExpect(status().isOk());
        assertThat(waitFor(fixture.api(), "success").path("completedRows").asInt()).isEqualTo(3);
        try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT COUNT(*) FROM user_info WHERE id=ref AND id LIKE 'U%'")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(3);
        }
    }

    @Test
    void rollsBackAcrossSourcesAndSkipsConfirmedSourceWhenResuming() throws Exception {
        Fixture fixture = sample();
        String url = "jdbc:sqlite:" + target.resolve("workflow.db");
        try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE wf_workitem (id INTEGER PRIMARY KEY, flow_object_id TEXT)");
            statement.executeUpdate("INSERT INTO wf_workitem VALUES (1001, 'BA01'), (90000000001, 'collision')");
        }
        long branch = registerBranch(fixture, url);
        ObjectNode config = json.valueToTree(spec(fixture.databaseId(), 1, 1, 8));
        ((ObjectNode) config.path("tables").path(1)).put("databaseId", branch);
        mvc.perform(post(fixture.api() + "/jobs").contentType(MediaType.APPLICATION_JSON).content(config.toString()))
                .andExpect(status().isOk());
        var failed = waitFor(fixture.api(), "failed");
        assertThat(failed.path("error").asText()).contains("分库", "wf_workitem");
        long jobId = failed.path("id").asLong();
        mvc.perform(delete(fixture.api().replace("data-generation", "business-databases/") + branch))
                .andExpect(status().isBadRequest());
        try (var connection = DriverManager.getConnection(fixture.url()); var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM business_apply WHERE id > 1003")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isZero();
            }
            statement.executeUpdate("INSERT INTO business_apply(id,serialno) VALUES (90000000001, 'BA00000001')");
        }
        try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE wf_workitem SET id=5000 WHERE flow_object_id='collision'");
        }
        jdbc.update("""
                UPDATE data_generation_jobs SET status='uncertain', pending_groups=1, pending_rows=1,
                    pending_source='业务测试库', pending_last=0 WHERE id=?
                """, jobId);
        mvc.perform(post(fixture.api() + "/jobs/" + jobId + "/resolve").param("committed", "true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paused"))
                .andExpect(jsonPath("$.data.completedGroups").value(0))
                .andExpect(jsonPath("$.data.completedRows").value(1));
        mvc.perform(post(fixture.api() + "/jobs/" + jobId + "/resume")).andExpect(status().isOk());
        assertThat(waitFor(fixture.api(), "success").path("completedRows").asLong()).isEqualTo(2);
        try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT flow_object_id FROM wf_workitem WHERE id=90000000001")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString(1)).isEqualTo("BA00000001");
        }
    }

    private com.fasterxml.jackson.databind.JsonNode postData(String path, Object body) throws Exception {
        String response = mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(response).path("data");
    }

    @Test
    void transfersMultipleTransactionsAndRemapsParentDatabasesWithoutWritingBusinessRows() throws Exception {
        Fixture source = sample();
        Fixture destination = sample();
        long fromBranch = registerBranch(source, source.url());
        long toBranch = registerBranch(destination, destination.url());
        var parent = new GenerationSpec.Table("user_info", "id='original'", 10L,
                List.of(primary("id", "TD", 3)), List.of());
        var child = new GenerationSpec.Table("business_apply", "id=1001", 500L,
                List.of(primary("id", "9", 8)), List.of(new GenerationSpec.Link("user_id", "user_info", "id",
                source.databaseId())), fromBranch);
        var shared = new GenerationSpec.Rule("editor", "sequence", "U", 3, null, List.of("owner"), false);
        var config = new GenerationSpec("跨库申请", "CROSS", source.databaseId(), null, 50,
                List.of(parent, child), List.of(new GenerationSpec.SharedField(shared)));
        var first = postData(source.api() + "/templates", config).path("id").asLong();
        var second = postData(source.api() + "/templates", spec(source.databaseId(), 100, 5, 8)).path("id").asLong();
        var ids = Map.of("ids", List.of(first, second));
        var bundle = (ObjectNode) postData(source.api() + "/templates/export", ids);
        assertThat(bundle.toString()).doesNotContain("jdbc:", "password", "username", "projectId");
        assertThat(bundle.at("/configs/0/tables/1/databaseId").asLong()).isEqualTo(2);
        assertThat(bundle.at("/configs/0/tables/1/links/0/parentDatabaseId").asLong()).isEqualTo(1);
        assertThat(bundle.at("/configs/1/tables/0/databaseId").asLong()).isEqualTo(1);
        mvc.perform(post(destination.api() + "/templates/export").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(ids))).andExpect(status().isNotFound());
        bundle.putObject("bindings").put("1", destination.databaseId()).put("2", toBranch);
        var result = postData(destination.api() + "/templates/import", bundle);
        assertThat(result.size()).isEqualTo(2);
        assertThat(result.at("/0/config/tables/1/databaseId").asLong()).isEqualTo(toBranch);
        assertThat(result.at("/0/config/tables/1/links/0/parentDatabaseId").asLong()).isEqualTo(destination.databaseId());
        assertThat(result.at("/0/config/sharedFields/0/rule/additionalColumns/0").asText()).isEqualTo("owner");
        assertThat(result.at("/1/config/tables/0/rules/2/values/1").asText()).isEqualTo("ind02");
        assertThat(result.at("/1/config/tables/0/rules/1/primaryKey").asBoolean()).isTrue();
        mvc.perform(get(destination.api() + "/jobs")).andExpect(jsonPath("$.data.length()").value(0));
        ((ObjectNode) bundle.at("/configs/0")).put("transactionCode", "NEW");
        mvc.perform(post(destination.api() + "/templates/import").contentType(MediaType.APPLICATION_JSON)
                        .content(bundle.toString())).andExpect(status().isBadRequest());
        mvc.perform(get(destination.api() + "/templates")).andExpect(jsonPath("$.data.length()").value(2));
        var invalid = bundle.deepCopy();
        ((ObjectNode) invalid.at("/configs/1/tables/0/rules/0")).put("column", "");
        mvc.perform(post(destination.api() + "/templates/import").contentType(MediaType.APPLICATION_JSON)
                        .content(invalid.toString())).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("第 2 条交易，第 1 张样本表的第 1 条字段规则，请填写字段名"));
        ((ObjectNode) bundle.path("bindings")).put("2", source.databaseId());
        mvc.perform(post(destination.api() + "/templates/import").contentType(MediaType.APPLICATION_JSON)
                        .content(bundle.toString())).andExpect(status().isNotFound());
        ((ObjectNode) bundle.path("bindings")).remove("2");
        mvc.perform(post(destination.api() + "/templates/import").contentType(MediaType.APPLICATION_JSON)
                        .content(bundle.toString())).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("数据源 2")));
    }

    @Test
    void managesCaseConfigurationWithoutProjectOrDatabase() throws Exception {
        String cases = "/api/data-generation/scenes";
        var body = Map.of("name", "独立案例", "config", spec(7777, 10, 2, 8));
        var created = postData(cases, body);
        assertThat(created.has("projectId")).isFalse();
        String path = cases + "/" + created.path("id").asLong();
        mvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.data.config.databaseId").value(7777));
        mvc.perform(post(cases).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("当前目录已有同名案例"));
        var invalid = (ObjectNode) json.valueToTree(body);
        ((ObjectNode) invalid.at("/config/tables/0/rules/0")).put("column", "");
        mvc.perform(put(path).contentType(MediaType.APPLICATION_JSON).content(invalid.toString()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("第 1 张样本表的第 1 条字段规则，请填写字段名"));
        mvc.perform(put(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                        Map.of("name", "修改案例", "description", "修改主键规则", "config", spec(8888, 20, 5, 9)))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.name").value("修改案例"));
        mvc.perform(get(path)).andExpect(jsonPath("$.data.config.tables[0].rules[1].digits").value(9))
                .andExpect(jsonPath("$.data.config.count").value(20));
        mvc.perform(delete(path)).andExpect(status().isOk());
        mvc.perform(get(path)).andExpect(status().isNotFound());
    }

    @Test
    void globalCasesAreVisibleAcrossProjectsAndIndependentOfSourceTransactions() throws Exception {
        Fixture project = sample();
        Fixture other = sample();
        long id = postData(project.api() + "/templates", spec(project.databaseId(), 5, 2, 8)).path("id").asLong();
        var body = Map.of("templateId", id, "name", "申请场景", "description", "一笔申请，多条工作流");
        var scene = postData(project.api() + "/scenes", body);
        long sceneId = scene.path("id").asLong();
        mvc.perform(post(project.api() + "/scenes").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(body))).andExpect(status().isBadRequest());
        mvc.perform(get(other.api() + "/scenes")).andExpect(jsonPath("$.data[0].id").value(sceneId));
        mvc.perform(get("/api/data-generation/scenes")).andExpect(jsonPath("$.data[0].name").value("申请场景"));
        var referenced = postData(other.api() + "/templates/import", Map.of("version", 1,
                "configs", List.of(scene.path("config")), "bindings", Map.of("1", other.databaseId())));
        assertThat(referenced.at("/0/config/databaseId").asLong()).isEqualTo(other.databaseId());
        mvc.perform(get(other.api() + "/jobs")).andExpect(jsonPath("$.data.length()").value(0));
        mvc.perform(post(other.api() + "/scenes").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(body))).andExpect(status().isNotFound());
        mvc.perform(put(other.api() + "/scenes/" + sceneId).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "跨项目修改")))).andExpect(status().isOk());
        mvc.perform(put(project.api() + "/templates/" + id).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(spec(project.databaseId(), 1000, 5, 8))))
                .andExpect(status().isOk());
        mvc.perform(get(project.api() + "/scenes")).andExpect(jsonPath("$.data[0].config.count").value(5));
        mvc.perform(delete(project.api() + "/templates/" + id)).andExpect(status().isOk());
        mvc.perform(put(project.api() + "/scenes/" + sceneId).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "工作流"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.config.count").value(5));
        mvc.perform(get(project.api() + "/scenes")).andExpect(jsonPath("$.data[0].name").value("工作流"));
        var copied = postData(project.api() + "/templates/import", Map.of("version", 1,
                "configs", List.of(scene.path("config")), "bindings", Map.of("1", project.databaseId())));
        assertThat(copied.at("/0/id").asLong()).isNotEqualTo(id);
        mvc.perform(delete("/api/data-generation/scenes/" + sceneId)).andExpect(status().isOk());
        mvc.perform(get(project.api() + "/templates")).andExpect(jsonPath("$.data.length()").value(1));
        mvc.perform(get(project.api() + "/jobs")).andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void maintainsCaseHierarchyWithoutCyclesOrLosingCases() throws Exception {
        String folders = "/api/data-generation/folders";
        long root = postData(folders, Map.of("name", "企业客户")).path("id").asLong();
        long child = postData(folders, Map.of("name", "开户", "parentId", root)).path("id").asLong();
        long leaf = postData(folders, Map.of("name", "工作流", "parentId", child)).path("id").asLong();
        mvc.perform(get(folders)).andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(3));
        mvc.perform(post(folders).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "开户", "parentId", root))))
                .andExpect(status().isBadRequest());
        mvc.perform(put(folders + "/" + root).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "企业", "parentId", leaf))))
                .andExpect(status().isBadRequest());
        mvc.perform(delete(folders + "/" + root)).andExpect(status().isBadRequest());
        mvc.perform(put(folders + "/" + leaf).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "流程", "parentId", root))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.parentId").value(root));
        Fixture source = sample();
        long id = postData(source.api() + "/templates", spec(source.databaseId(), 3, 1, 8)).path("id").asLong();
        var scene = postData(source.api() + "/scenes", Map.of("name", "测试案例", "templateId", id, "folderId", leaf));
        long sceneId = scene.path("id").asLong();
        mvc.perform(get("/api/data-generation/scenes")).andExpect(jsonPath("$.data[0].folderId").value(leaf));
        mvc.perform(delete(folders + "/" + leaf)).andExpect(status().isBadRequest());
        mvc.perform(put(source.api() + "/scenes/" + sceneId).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "测试案例", "folderId", child))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.folderId").value(child));
        mvc.perform(delete(folders + "/" + leaf)).andExpect(status().isOk());
        mvc.perform(delete(source.api() + "/scenes/" + sceneId)).andExpect(status().isOk());
        mvc.perform(delete(folders + "/" + child)).andExpect(status().isOk());
        mvc.perform(delete(folders + "/" + root)).andExpect(status().isOk());
    }

    @Test
    void exportsInterleavedUsersToIndependentNumberedFiles() throws Exception {
        Fixture fixture = sample();
        Fixture other = sample();
        String sql = """
                SELECT '客户,1' AS customerid, 'b' AS UserID, 'f"1' AS flowid
                UNION ALL SELECT '客户2', 'A', NULL
                UNION ALL SELECT '客户3', 'b', 'f3'
                UNION ALL SELECT '客户4', 'a', 'f4';
                """;
        var task = parameterTask(fixture, sql, "success");
        assertThat(task.path("rows").asLong()).isEqualTo(4);
        assertThat(task.path("files").asLong()).isEqualTo(3);
        assertThat(task.path("columns").toString()).isEqualTo("[\"customerid\",\"UserID\",\"flowid\"]");
        String path = "/parameters/" + task.path("id").asText();
        mvc.perform(get(other.api() + path)).andExpect(status().isNotFound());
        mvc.perform(get(other.api() + path + "/download")).andExpect(status().isNotFound());
        var response = mvc.perform(get(fixture.api() + path + "/download"))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(response.getHeader("Content-Disposition")).contains("attachment", ".tar.gz");
        try (var tar = new GZIPInputStream(new ByteArrayInputStream(response.getContentAsByteArray()))) {
            int index = 0;
            for (String csv : List.of("客户2,A,\n", "客户4,a,f4\n", "\"客户,1\",b,\"f\"\"1\"\n客户3,b,f3\n")) {
                byte[] header = tar.readNBytes(512);
                assertThat(new String(header, 0, 100, StandardCharsets.US_ASCII).trim()).isEqualTo(++index + ".txt");
                int size = Integer.parseInt(new String(header, 124, 11, StandardCharsets.US_ASCII), 8);
                assertThat(new String(tar.readNBytes(size), StandardCharsets.UTF_8)).isEqualTo(csv);
                tar.skipNBytes((512 - size % 512) % 512);
            }
            assertThat(tar.readAllBytes()).isEqualTo(new byte[1024]);
        }
    }

    @Test
    void exportsEveryMatchingRowBeyondTheSampleLimit() throws Exception {
        Fixture fixture = sample();
        try (var connection = DriverManager.getConnection(fixture.url()); var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE VIEW applications AS
                    WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM ids WHERE n < 12001)
                    SELECT 'user1' userid, n customerid, n + 20 flowid,
                           CASE WHEN n = 12001 THEN 'other' ELSE 'YC04' || n END serialno FROM ids
                    """);
        }
        var task = parameterTask(fixture,
                "select userid,customerid,flowid from applications where serialno like 'YC04%';", "success");
        assertThat(task.path("rows").asLong()).isEqualTo(12000);
        assertThat(task.path("files").asLong()).isEqualTo(1);
        byte[] archive = mvc.perform(get(fixture.api() + "/parameters/" + task.path("id").asText() + "/download"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (var tar = new GZIPInputStream(new ByteArrayInputStream(archive))) {
            byte[] header = tar.readNBytes(512);
            int size = Integer.parseInt(new String(header, 124, 11, StandardCharsets.US_ASCII), 8);
            var data = new String(tar.readNBytes(size), StandardCharsets.UTF_8);
            assertThat(data.lines().count()).isEqualTo(12000);
            assertThat(data).startsWith("user1,1,21\n").endsWith("user1,12000,12020\n");
        }
    }

    @Test
    void rejectsUnsafeParameterQueriesAndIncompleteGroups() throws Exception {
        Fixture fixture = sample();
        for (String sql : List.of("DELETE FROM business_apply", "SELECT 1; SELECT 2", "SELECT 1 INTO x", "SELECT 1 FOR UPDATE")) {
            mvc.perform(post(fixture.api() + "/parameters").contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of("databaseId", fixture.databaseId(), "sql", sql))))
                    .andExpect(status().isBadRequest());
        }
        for (String sql : List.of("SELECT 1 AS id", "SELECT 1 AS userid, 2 AS userid",
                "SELECT 'a' AS userid UNION ALL SELECT NULL", "SELECT ' ' AS userid", "SELECT 1 AS userid WHERE 0")) {
            var task = parameterTask(fixture, sql, "failed");
            assertThat(task.path("error").asText()).containsAnyOf("userid", "没有查到数据");
            mvc.perform(get(fixture.api() + "/parameters/" + task.path("id").asText() + "/download"))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post(sample().api() + "/parameters").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("databaseId", fixture.databaseId(), "sql", "SELECT 1 AS userid"))))
                .andExpect(status().isNotFound());
        jdbc.update("UPDATE business_databases SET status = 'inactive' WHERE id = ?", fixture.databaseId());
        mvc.perform(post(fixture.api() + "/parameters").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("databaseId", fixture.databaseId(), "sql", "SELECT 1 AS userid"))))
                .andExpect(status().isBadRequest());
    }

    private com.fasterxml.jackson.databind.JsonNode parameterTask(Fixture fixture, String sql, String expected) throws Exception {
        String base = fixture.api() + "/parameters";
        var task = postData(base, Map.of("databaseId", fixture.databaseId(), "sql", sql));
        for (int i = 0; i < 100; i++) {
            var result = json.readTree(mvc.perform(get(base + "/" + task.path("id").asText()))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
            if (result.hasNonNull("expiresAt")) {
                assertThat(result.path("status").asText()).as(result.toString()).isEqualTo(expected);
                return result;
            }
            Thread.sleep(30);
        }
        throw new AssertionError("参数化数据未生成完成");
    }

    private long registerBranch(Fixture fixture, String url) throws Exception {
        return json.readTree(mvc.perform(post(fixture.api().replace("data-generation", "business-databases"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "分库", "databaseType", "mysql", "jdbcUrl", url))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("id").asLong();
    }

    private GenerationSpec spec(long databaseId, long count, int batchSize, int digits) {
        var parent = new GenerationSpec.Table("business_apply", "SELECT * FROM business_apply WHERE id BETWEEN 1001 AND 1002 ORDER BY id;",
                null, List.of(sequence("id", "9", 10), primary("serialno", "BA", digits),
                        new GenerationSpec.Rule("cert", "enum", null, null, List.of("ind01", "ind02"))), List.of());
        var child = new GenerationSpec.Table("wf_workitem", "SELECT * FROM wf_workitem WHERE id BETWEEN 1001 AND 1003 ORDER BY id",
                null, List.of(sequence("id", "9", 10)),
                List.of(new GenerationSpec.Link("flow_object_id", "business_apply", "serialno")));
        return new GenerationSpec("申请复制", "APPLY", databaseId, count, batchSize, List.of(parent, child), List.of());
    }

    private GenerationSpec.Rule primary(String column, String prefix, int digits) {
        return new GenerationSpec.Rule(column, "sequence", prefix, digits, null, null, true);
    }

    private GenerationSpec.Rule sequence(String column, String prefix, int digits) {
        return new GenerationSpec.Rule(column, "sequence", prefix, digits, null);
    }

    private Fixture sample() throws Exception {
        String url = "jdbc:sqlite:" + Files.createTempFile(target, "business-", ".db").toAbsolutePath() + "?foreign_keys=on";
        try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE user_info (id TEXT PRIMARY KEY, name TEXT NOT NULL)");
            statement.executeUpdate("INSERT INTO user_info VALUES ('original', '模板用户')");
            statement.executeUpdate("""
                    CREATE TABLE business_apply (id INTEGER PRIMARY KEY, serialno TEXT UNIQUE, cert TEXT,
                                                 user_id TEXT REFERENCES user_info(id))
                    """);
            statement.executeUpdate("""
                    CREATE TABLE wf_workitem (id INTEGER PRIMARY KEY, flow_object_id TEXT REFERENCES business_apply(serialno))
                    """);
            statement.executeUpdate("""
                    INSERT INTO business_apply VALUES
                    (1001, 'BA01', 'original', 'original'), (1002, 'BA02', 'original', 'original')
                    """);
            statement.executeUpdate("INSERT INTO wf_workitem VALUES (1001, 'BA01'), (1002, 'BA01'), (1003, 'BA02')");
        }
        long projectId = json.readTree(mvc.perform(post("/api/projects").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "造数测试 " + target.getFileName(), "environmentName", "测试"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("id").asLong();
        String urlBase = "/api/projects/" + projectId;
        long databaseId = json.readTree(mvc.perform(post(urlBase + "/business-databases").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "业务测试库", "databaseType", "mysql", "jdbcUrl", url))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("id").asLong();
        return new Fixture(url, urlBase + "/data-generation", databaseId);
    }

    private com.fasterxml.jackson.databind.JsonNode waitFor(String api, String expected) throws Exception {
        for (int index = 0; index < 120; index++) {
            var row = json.readTree(mvc.perform(get(api + "/jobs")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data").path(0);
            if (List.of("success", "failed", "uncertain").contains(row.path("status").asText())) {
                assertThat(row.path("status").asText()).as(row.toString()).isEqualTo(expected);
                return row;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("造数任务未完成");
    }

    private record Fixture(String url, String api, long databaseId) {}
}
