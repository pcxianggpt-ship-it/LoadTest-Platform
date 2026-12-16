package com.loadtest.platform.projectconfig;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.loadtest.platform.cleanup.BusinessDatabase;
import com.loadtest.platform.cleanup.BusinessDatabaseMapper;
import com.loadtest.platform.cleanup.BusinessDatabaseRequest;
import com.loadtest.platform.cleanup.BusinessDatabaseResponse;
import com.loadtest.platform.cleanup.CleanupPlan;
import com.loadtest.platform.cleanup.CleanupPlanMapper;
import com.loadtest.platform.cleanup.CleanupRun;
import com.loadtest.platform.cleanup.CleanupRunMapper;
import com.loadtest.platform.common.NotFoundException;
import com.loadtest.platform.project.ProjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Properties;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class BusinessDatabaseService {
    private final ProjectMapper projectMapper;
    private final BusinessDatabaseMapper businessDatabaseMapper;
    private final CleanupPlanMapper cleanupPlanMapper;
    private final CleanupRunMapper cleanupRunMapper;
    private final JdbcTemplate jdbc;

    @Transactional
    public BusinessDatabaseResponse createBusinessDatabase(Long projectId, BusinessDatabaseRequest request) {
        ensureProjectExists(projectId);
        String now = OffsetDateTime.now().toString();
        BusinessDatabase database = new BusinessDatabase();
        database.setProjectId(projectId);
        apply(database, request);
        database.setCreatedAt(now);
        database.setUpdatedAt(now);
        businessDatabaseMapper.insert(database);
        return BusinessDatabaseResponse.from(database);
    }

    public List<BusinessDatabaseResponse> listBusinessDatabases(Long projectId) {
        ensureProjectExists(projectId);
        return businessDatabaseMapper.selectList(new LambdaQueryWrapper<BusinessDatabase>()
                        .eq(BusinessDatabase::getProjectId, projectId)
                        .orderByAsc(BusinessDatabase::getId))
                .stream()
                .map(BusinessDatabaseResponse::from)
                .toList();
    }

    @Transactional
    public BusinessDatabaseResponse updateBusinessDatabase(Long projectId, Long databaseId, BusinessDatabaseRequest request) {
        ensureProjectExists(projectId);
        BusinessDatabase database = get(projectId, databaseId);
        apply(database, request);
        database.setUpdatedAt(OffsetDateTime.now().toString());
        businessDatabaseMapper.updateById(database);
        return BusinessDatabaseResponse.from(database);
    }

    @Transactional
    public void deleteBusinessDatabase(Long projectId, Long databaseId) {
        get(projectId, databaseId);
        if (cleanupPlanMapper.selectCount(new LambdaQueryWrapper<CleanupPlan>()
                .eq(CleanupPlan::getBusinessDatabaseId, databaseId)) > 0
                || cleanupRunMapper.selectCount(new LambdaQueryWrapper<CleanupRun>()
                .eq(CleanupRun::getBusinessDatabaseId, databaseId)) > 0) {
            throw new IllegalArgumentException("该数据源已用于清理方案或清理记录，可以将其停用");
        }
        Long references = jdbc.queryForObject("""
                SELECT (SELECT COUNT(*) FROM data_generation_templates WHERE project_id = ?
                        AND (json_extract(config_json, '$.databaseId') = ? OR EXISTS (
                            SELECT 1 FROM json_each(config_json, '$.tables')
                            WHERE json_extract(value, '$.databaseId') = ?)))
                     + (SELECT COUNT(*) FROM data_generation_jobs WHERE project_id = ? AND status <> 'success'
                        AND (database_id = ? OR EXISTS (
                            SELECT 1 FROM json_each(snapshot_json, '$.databaseVersions') WHERE key = CAST(? AS TEXT))))
                """, Long.class, projectId, databaseId, databaseId, projectId, databaseId, databaseId);
        if (references != null && references > 0) {
            throw new IllegalArgumentException("该数据源仍有关联的造数模板或未结束的任务，可以将其停用");
        }
        jdbc.update("DELETE FROM data_generation_sequences WHERE database_id = ?", databaseId);
        businessDatabaseMapper.deleteById(databaseId);
    }

    public ProjectConnectionTester.Result test(Long projectId, Long databaseId) {
        BusinessDatabase database = get(projectId, databaseId);
        try (Connection connection = open(database)) {
            return connection.isValid(5)
                    ? new ProjectConnectionTester.Result(true, connection.getMetaData().getDatabaseProductName() + " 连接成功")
                    : new ProjectConnectionTester.Result(false, "无法验证数据库连接");
        } catch (SQLException exception) {
            return new ProjectConnectionTester.Result(false, exception.getMessage());
        }
    }

    public BusinessDatabase get(Long projectId, Long databaseId) {
        BusinessDatabase database = find(projectId, databaseId);
        if (database == null) {
            throw new NotFoundException("business database not found");
        }
        return database;
    }

    public BusinessDatabase find(Long projectId, Long databaseId) {
        return businessDatabaseMapper.selectOne(new LambdaQueryWrapper<BusinessDatabase>()
                .eq(BusinessDatabase::getProjectId, projectId)
                .eq(BusinessDatabase::getId, databaseId)
                .last("limit 1"));
    }

    private void apply(BusinessDatabase database, BusinessDatabaseRequest request) {
        database.setName(request.getName());
        database.setDatabaseType(request.getDatabaseType());
        database.setJdbcUrl(request.getJdbcUrl());
        database.setUsername(request.getUsername());
        if (request.getPasswordEncrypted() != null) {
            database.setPasswordEncrypted(request.getPasswordEncrypted());
        }
        database.setStatus(request.getStatus() == null || request.getStatus().isBlank()
                ? "active"
                : request.getStatus());
    }

    private void ensureProjectExists(Long projectId) {
        if (projectMapper.selectById(projectId) == null) {
            throw new NotFoundException("project not found");
        }
    }

    public static Connection open(BusinessDatabase database) throws SQLException {
        return open(database, new Properties());
    }

    public static Connection open(BusinessDatabase database, Properties properties) throws SQLException {
        if (database.getUsername() != null) {
            properties.setProperty("user", database.getUsername());
        }
        if (database.getPasswordEncrypted() != null) {
            properties.setProperty("password", database.getPasswordEncrypted());
        }
        return DriverManager.getConnection(database.getJdbcUrl(), properties);
    }
}
