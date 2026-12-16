package com.loadtest.platform.datageneration;

import com.loadtest.platform.cleanup.BusinessDatabase;
import com.loadtest.platform.common.NotFoundException;
import com.loadtest.platform.datageneration.ParameterDataExporter.Progress;
import com.loadtest.platform.projectconfig.BusinessDatabaseService;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
@Slf4j
@RequiredArgsConstructor
public class ParameterExportService {
    private final BusinessDatabaseService databases;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "parameter-export"));
    private final Map<UUID, Task> tasks = new HashMap<>();

    public record Status(UUID id, String status, long rows, long files, List<String> columns, String error, Instant expiresAt) {}

    @RequiredArgsConstructor
    private static class Task {
        final UUID id = UUID.randomUUID();
        final long projectId;
        Path archive;
        volatile Status status = new Status(id, "reading", 0, 0, List.of(), null, null);

        void update(Progress progress) {
            Instant expires = progress.status().equals("success") ? Instant.now().plusSeconds(3600) : null;
            status = new Status(id, progress.status(), progress.rows(), progress.files(), progress.columns(), null, expires);
        }

        boolean expired() {
            Instant expires = status.expiresAt();
            return expires != null && Instant.now().isAfter(expires);
        }

        boolean removeFile() {
            try {
                if (archive != null) Files.deleteIfExists(archive);
                return true;
            } catch (IOException e) {
                log.warn("无法清理参数化数据包 {}", id, e);
                return false;
            }
        }
    }

    public synchronized Status start(long projectId, long databaseId, String query) {
        String sql = GenerationEngine.selectOnly(query, "参数化 SQL");
        BusinessDatabase database = databases.get(projectId, databaseId);
        if (!"active".equals(database.getStatus())) {
            throw new IllegalArgumentException("请选择已启用的业务数据源");
        }
        if (tasks.values().stream().anyMatch(task -> task.status.expiresAt() == null)) {
            throw new IllegalArgumentException("已有参数化数据正在生成，请在完成后再试");
        }
        Task task = new Task(projectId);
        tasks.put(task.id, task);
        worker.execute(() -> run(task, database, sql));
        return task.status;
    }

    private void run(Task task, BusinessDatabase database, String sql) {
        String error = "导出失败，请检查服务器临时目录和剩余磁盘空间";
        try {
            task.archive = Files.createTempFile("jmeter-parameters-", ".tar.gz");
            new ParameterDataExporter(task::update).export(database, sql, task.archive);
        } catch (IllegalArgumentException | SQLException e) {
            error = "导出失败：" + e.getMessage();
        } catch (Exception e) {
            log.warn("参数化数据导出失败 {}", task.id, e);
        } finally {
            if (task.status.expiresAt() == null) {
                task.removeFile();
                task.status = new Status(task.id, "failed", task.status.rows(), 0, List.of(), error, Instant.now().plusSeconds(3600));
            }
        }
    }

    public synchronized Status status(long projectId, UUID id) {
        return get(projectId, id).status;
    }

    public synchronized FileSystemResource download(long projectId, UUID id) {
        Task task = get(projectId, id);
        if (!"success".equals(task.status.status())) {
            throw new IllegalArgumentException("参数化数据尚未生成成功");
        }
        return new FileSystemResource(task.archive);
    }

    private Task get(long projectId, UUID id) {
        Task task = tasks.get(id);
        if (task == null || task.projectId != projectId || task.expired()) {
            throw new NotFoundException("参数化数据不存在或已过期，请重新生成");
        }
        return task;
    }

    @Scheduled(fixedDelay = 60000)
    synchronized void cleanExpired() {
        tasks.values().removeIf(task -> task.expired() && task.removeFile());
    }

    @PreDestroy
    synchronized void close() {
        worker.shutdownNow();
        tasks.values().forEach(Task::removeFile);
    }
}
