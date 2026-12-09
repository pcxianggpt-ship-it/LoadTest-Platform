package com.loadtest.platform.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.loadtest.platform.cleanup.CleanupService;
import com.loadtest.platform.cleanup.DeletionService;
import com.loadtest.platform.common.NotFoundException;
import com.loadtest.platform.jmeter.JMeterCommand;
import com.loadtest.platform.jmeter.JMeterCommandBuilder;
import com.loadtest.platform.kubernetes.DeploymentScale;
import com.loadtest.platform.kubernetes.KubernetesDeploymentScaler;
import com.loadtest.platform.projectconfig.JMeterServer;
import com.loadtest.platform.projectconfig.JMeterServerMapper;
import com.loadtest.platform.ssh.SshCommandResult;
import com.loadtest.platform.ssh.SshCommandRunner;
import com.loadtest.platform.task.TestTask;
import com.loadtest.platform.task.TestTaskMapper;
import com.loadtest.platform.task.TestTaskStep;
import com.loadtest.platform.task.TestTaskStepMapper;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ExecutionService {

    private static final Duration DEPLOYMENT_READY_TIMEOUT = Duration.ofMinutes(5);

    private final TestTaskMapper testTaskMapper;
    private final TestTaskStepMapper testTaskStepMapper;
    private final TestExecutionMapper testExecutionMapper;
    private final TestExecutionStepMapper testExecutionStepMapper;
    private final JMeterServerMapper jMeterServerMapper;
    private final JMeterCommandBuilder jMeterCommandBuilder;
    private final SshCommandRunner sshCommandRunner;
    private final DeletionService deletionService;
    private final CleanupService cleanupService;
    private final KubernetesDeploymentScaler deploymentScaler;

    @Transactional
    public ExecutionResponse createManualExecution(Long taskId) {
        TestTask task = getTaskOrThrow(taskId);
        TestExecution execution = newExecution(task, "manual", "pending", null);
        testExecutionMapper.insert(execution);
        return ExecutionResponse.from(execution);
    }

    @Transactional
    public ExecutionResponse createScheduledExecution(Long taskId, ExecutionRequest request) {
        TestTask task = getTaskOrThrow(taskId);
        TestExecution execution = newExecution(task, "scheduled", "scheduled", request.getScheduledAt());
        testExecutionMapper.insert(execution);
        return ExecutionResponse.from(execution);
    }

    public List<ExecutionResponse> listExecutions(Long projectId) {
        LambdaQueryWrapper<TestExecution> wrapper = new LambdaQueryWrapper<TestExecution>()
                .eq(TestExecution::getProjectId, projectId)
                .orderByDesc(TestExecution::getId);
        return testExecutionMapper.selectList(wrapper).stream()
                .map(ExecutionResponse::from)
                .toList();
    }

    public ExecutionResponse getExecution(Long executionId) {
        return ExecutionResponse.from(getExecutionOrThrow(executionId));
    }

    @Transactional
    public ExecutionResponse updateExecution(Long executionId, ExecutionUpdateRequest request) {
        TestExecution execution = getExecutionOrThrow(executionId);
        execution.setExecutionName(request.getExecutionName().trim());
        execution.setRemark(blankToNull(request.getRemark()));
        execution.setUpdatedAt(OffsetDateTime.now().toString());
        testExecutionMapper.updateById(execution);
        return ExecutionResponse.from(execution);
    }

    @Transactional
    public void deleteExecution(Long executionId) {
        getExecutionOrThrow(executionId);
        deletionService.deleteExecution(executionId);
    }

    @Transactional
    public ExecutionResponse cancelExecution(Long executionId) {
        TestExecution execution = getExecutionOrThrow(executionId);
        if (!List.of("scheduled", "pending", "preparing").contains(execution.getStatus())) {
            throw new IllegalArgumentException("只能取消尚未启动 JMeter 的执行。");
        }
        String now = OffsetDateTime.now().toString();
        if (testExecutionMapper.update(null, executionStatusUpdate(execution)
                .set(TestExecution::getStatus, "cancelled")
                .set(TestExecution::getUpdatedAt, now)) == 0) {
            throw new IllegalArgumentException("执行状态已变更，请刷新后重试。");
        }
        execution.setStatus("cancelled");
        execution.setUpdatedAt(now);
        return ExecutionResponse.from(execution);
    }

    @Transactional
    public ExecutionResponse stopExecution(Long executionId) {
        TestExecution execution = getExecutionOrThrow(executionId);
        if (!"running".equals(execution.getStatus())) {
            throw new IllegalArgumentException("only running execution can be stopped");
        }
        TestExecutionStep runningStep = runningStep(executionId);
        if (runningStep == null) {
            throw new IllegalStateException("running execution has no running step");
        }

        JMeterServer server = getJMeterServerOrThrow(execution.getProjectId());
        try {
            SshCommandResult result = stopRemoteCommand(server, runningStep);
            runningStep.setSshLog(combineLog(result));
            if (result.getExitCode() != 0) {
                throw new IllegalStateException("failed to stop remote JMeter process with exit code " + result.getExitCode());
            }
        } catch (Exception exception) {
            throw new IllegalStateException(exception.getMessage(), exception);
        }

        String endedAt = OffsetDateTime.now().toString();
        runningStep.setStatus("cancelled");
        runningStep.setEndedAt(endedAt);
        runningStep.setDurationSeconds(durationSeconds(runningStep.getStartedAt(), endedAt));
        runningStep.setErrorMessage("Execution stopped by user");
        runningStep.setUpdatedAt(endedAt);
        testExecutionStepMapper.updateById(runningStep);

        execution.setStatus("cancelled");
        execution.setEndedAt(endedAt);
        execution.setDurationSeconds(durationSeconds(execution.getStartedAt(), endedAt));
        execution.setErrorMessage("Execution stopped by user");
        execution.setUpdatedAt(endedAt);
        testExecutionMapper.updateById(execution);
        return ExecutionResponse.from(execution);
    }

    @Transactional
    public void promoteDueScheduledExecutions() {
        String now = OffsetDateTime.now().toString();
        LambdaQueryWrapper<TestExecution> wrapper = new LambdaQueryWrapper<TestExecution>()
                .eq(TestExecution::getStatus, "scheduled");
        for (TestExecution execution : testExecutionMapper.selectList(wrapper)) {
            if (!isDue(execution.getScheduledAt(), now)) {
                continue;
            }
            testExecutionMapper.update(null, executionStatusUpdate(execution)
                    .set(TestExecution::getStatus, "pending")
                    .set(TestExecution::getUpdatedAt, now));
        }
    }

    static boolean isDue(String scheduledAt, String now) {
        try {
            return !OffsetDateTime.parse(scheduledAt).toInstant()
                    .isAfter(OffsetDateTime.parse(now).toInstant());
        } catch (Exception exception) {
            return scheduledAt != null && now != null && scheduledAt.compareTo(now) <= 0;
        }
    }

    public synchronized void runOnePendingExecution() {
        if (hasActiveExecution()) {
            return;
        }
        TestExecution execution = nextPendingExecution();
        if (execution == null) {
            return;
        }

        String nextStatus = execution.getDeploymentScale() == null ? "running" : "preparing";
        if (moveExecutionTo(execution, nextStatus)) {
            startClaimedExecution(execution);
        }
    }

    public synchronized void checkRunningExecutions() {
        List<TestExecution> activeExecutions = testExecutionMapper.selectList(new LambdaQueryWrapper<TestExecution>()
                .in(TestExecution::getStatus, "preparing", "running")
                .orderByAsc(TestExecution::getId));
        for (TestExecution execution : activeExecutions) {
            if ("preparing".equals(execution.getStatus())) {
                checkDeploymentPreparation(execution);
            } else {
                checkRunningExecution(execution);
            }
        }
    }

    private boolean moveExecutionTo(TestExecution execution, String status) {
        String now = OffsetDateTime.now().toString();
        LambdaUpdateWrapper<TestExecution> update = executionStatusUpdate(execution)
                .set(TestExecution::getStatus, status)
                .set(TestExecution::getStartedAt, now)
                .set(TestExecution::getUpdatedAt, now);
        if ("pending".equals(execution.getStatus())) {
            update.notExists("SELECT 1 FROM test_executions WHERE status IN ('preparing', 'running')");
        }
        if (testExecutionMapper.update(null, update) == 0) {
            return false;
        }
        execution.setStatus(status);
        execution.setStartedAt(now);
        execution.setUpdatedAt(now);
        return true;
    }

    private void startClaimedExecution(TestExecution execution) {
        try {
            JMeterServer server = getJMeterServerOrThrow(execution.getProjectId());
            List<TestTaskStep> steps = enabledSteps(execution.getTaskId());
            if (steps.isEmpty()) {
                throw new IllegalStateException("task has no enabled steps");
            }
            if ("preparing".equals(execution.getStatus())) {
                deploymentScaler.scale(execution.getDeploymentScale());
            } else {
                startStep(server, execution, steps.get(0));
            }
        } catch (Exception exception) {
            finishExecution(execution, "failed", exception.getMessage());
        }
    }

    private void checkDeploymentPreparation(TestExecution execution) {
        DeploymentScale target = execution.getDeploymentScale();
        try {
            if (!OffsetDateTime.now().isBefore(OffsetDateTime.parse(execution.getStartedAt()).plus(DEPLOYMENT_READY_TIMEOUT))) {
                throw new IllegalStateException("Deployment " + target.namespace() + "/" + target.name()
                        + " 未在 " + DEPLOYMENT_READY_TIMEOUT.toMinutes() + " 分钟内达到 " + target.replicas() + " 个可用副本。");
            }
            if (deploymentScaler.isReady(target) && moveExecutionTo(execution, "running")) {
                startClaimedExecution(execution);
            }
        } catch (Exception exception) {
            finishExecution(execution, "failed", exception.getMessage());
        }
    }

    private boolean hasActiveExecution() {
        Long count = testExecutionMapper.selectCount(new LambdaQueryWrapper<TestExecution>()
                .in(TestExecution::getStatus, "preparing", "running"));
        return count != null && count > 0;
    }

    private LambdaUpdateWrapper<TestExecution> executionStatusUpdate(TestExecution execution) {
        return new LambdaUpdateWrapper<TestExecution>()
                .eq(TestExecution::getId, execution.getId())
                .eq(TestExecution::getStatus, execution.getStatus());
    }

    private TestExecution nextPendingExecution() {
        return testExecutionMapper.selectOne(new LambdaQueryWrapper<TestExecution>()
                .eq(TestExecution::getStatus, "pending")
                .orderByAsc(TestExecution::getId)
                .last("limit 1"));
    }

    private List<TestTaskStep> enabledSteps(Long taskId) {
        return testTaskStepMapper.selectList(new LambdaQueryWrapper<TestTaskStep>()
                .eq(TestTaskStep::getTaskId, taskId)
                .eq(TestTaskStep::getEnabled, true)
                .orderByAsc(TestTaskStep::getStepOrder));
    }

    private JMeterServer getJMeterServerOrThrow(Long projectId) {
        JMeterServer server = jMeterServerMapper.selectOne(new LambdaQueryWrapper<JMeterServer>()
                .eq(JMeterServer::getProjectId, projectId)
                .eq(JMeterServer::getStatus, "active")
                .last("limit 1"));
        if (server == null) {
            throw new NotFoundException("jmeter server not found");
        }
        return server;
    }

    private TestExecutionStep createExecutionStep(TestExecution execution, TestTaskStep taskStep) {
        String now = OffsetDateTime.now().toString();
        TestExecutionStep executionStep = new TestExecutionStep();
        executionStep.setExecutionId(execution.getId());
        executionStep.setTaskStepId(taskStep.getId());
        executionStep.setStepOrder(taskStep.getStepOrder());
        executionStep.setJmxFile(taskStep.getJmxFile());
        executionStep.setStatus("running");
        executionStep.setStartedAt(now);
        executionStep.setCreatedAt(now);
        executionStep.setUpdatedAt(now);
        testExecutionStepMapper.insert(executionStep);
        return executionStep;
    }

    private void startStep(JMeterServer server, TestExecution execution, TestTaskStep taskStep) {
        execution.setCurrentStepOrder(taskStep.getStepOrder());
        execution.setUpdatedAt(OffsetDateTime.now().toString());
        testExecutionMapper.updateById(execution);

        TestExecutionStep executionStep = createExecutionStep(execution, taskStep);
        JMeterCommand command = jMeterCommandBuilder.build(server, taskStep, executionStep.getExecutionId());
        executionStep.setCommand(command.getCommand());
        executionStep.setJtlPath(command.getJtlPath());
        executionStep.setRemoteRunDir(remoteRunDir(server, executionStep));
        testExecutionStepMapper.updateById(executionStep);

        try {
            SshCommandResult result = startRemoteCommand(server, command, executionStep.getRemoteRunDir());
            executionStep.setSshLog(combineLog(result));
            if (result.getExitCode() == 0) {
                executionStep.setRemotePid(firstLine(result.getStdout()));
            } else {
                executionStep.setStatus("failed");
                executionStep.setExitCode(result.getExitCode());
                executionStep.setErrorMessage("failed to start JMeter command with exit code " + result.getExitCode());
                finishExecution(execution, "failed", executionStep.getErrorMessage());
            }
        } catch (Exception exception) {
            executionStep.setStatus("failed");
            executionStep.setErrorMessage(exception.getMessage());
            finishExecution(execution, "failed", exception.getMessage());
        }
        executionStep.setUpdatedAt(OffsetDateTime.now().toString());
        testExecutionStepMapper.updateById(executionStep);
    }

    private void checkRunningExecution(TestExecution execution) {
        TestExecutionStep runningStep = runningStep(execution.getId());
        if (runningStep == null) {
            finishExecution(execution, "failed", "running execution has no running step");
            return;
        }

        try {
            JMeterServer server = getJMeterServerOrThrow(execution.getProjectId());
            SshCommandResult result = checkRemoteCommand(server, runningStep);
            String stdout = nullToEmpty(result.getStdout());
            runningStep.setSshLog(combineLog(result));
            if (stdout.startsWith("RUNNING")) {
                runningStep.setUpdatedAt(OffsetDateTime.now().toString());
                testExecutionStepMapper.updateById(runningStep);
                return;
            }
            if (stdout.startsWith("DONE")) {
                finishRunningStep(execution, runningStep, stdout);
                return;
            }
            failRunningStep(execution, runningStep, "Remote JMeter process stopped before completion");
        } catch (Exception exception) {
            failRunningStep(execution, runningStep, exception.getMessage());
        }
    }

    private TestExecutionStep runningStep(Long executionId) {
        return testExecutionStepMapper.selectOne(new LambdaQueryWrapper<TestExecutionStep>()
                .eq(TestExecutionStep::getExecutionId, executionId)
                .eq(TestExecutionStep::getStatus, "running")
                .orderByAsc(TestExecutionStep::getStepOrder)
                .last("limit 1"));
    }

    private void finishRunningStep(TestExecution execution, TestExecutionStep runningStep, String statusOutput) {
        Integer exitCode = parseExitCode(statusOutput);
        String endedAt = OffsetDateTime.now().toString();
        runningStep.setExitCode(exitCode);
        runningStep.setEndedAt(endedAt);
        runningStep.setDurationSeconds(durationSeconds(runningStep.getStartedAt(), endedAt));
        runningStep.setUpdatedAt(endedAt);
        if (exitCode != null && exitCode == 0) {
            runningStep.setStatus("success");
            testExecutionStepMapper.updateById(runningStep);
            startNextStepOrFinish(execution, runningStep.getStepOrder());
            return;
        }
        runningStep.setStatus("failed");
        runningStep.setErrorMessage("JMeter command failed with exit code " + exitCode);
        testExecutionStepMapper.updateById(runningStep);
        finishExecution(execution, "failed", runningStep.getErrorMessage());
    }

    private void failRunningStep(TestExecution execution, TestExecutionStep runningStep, String errorMessage) {
        String endedAt = OffsetDateTime.now().toString();
        runningStep.setStatus("failed");
        runningStep.setEndedAt(endedAt);
        runningStep.setDurationSeconds(durationSeconds(runningStep.getStartedAt(), endedAt));
        runningStep.setErrorMessage(errorMessage);
        runningStep.setUpdatedAt(endedAt);
        testExecutionStepMapper.updateById(runningStep);
        finishExecution(execution, "failed", errorMessage);
    }

    private void startNextStepOrFinish(TestExecution execution, Integer completedStepOrder) {
        List<TestTaskStep> steps = enabledSteps(execution.getTaskId());
        for (TestTaskStep step : steps) {
            if (step.getStepOrder() != null && completedStepOrder != null
                    && step.getStepOrder() > completedStepOrder) {
                startStep(getJMeterServerOrThrow(execution.getProjectId()), execution, step);
                return;
            }
        }
        finishExecution(execution, "success", null);
    }

    private SshCommandResult startRemoteCommand(JMeterServer server, JMeterCommand command, String runDir) throws Exception {
        if (!"password".equals(server.getSshAuthType())) {
            throw new IllegalArgumentException("only password ssh auth is supported in MVP");
        }
        return sshCommandRunner.runWithPassword(
                server.getHost(),
                server.getSshPort(),
                server.getSshUsername(),
                server.getSshPasswordEncrypted(),
                startCommand(command, runDir),
                Duration.ofSeconds(30)
        );
    }

    private SshCommandResult checkRemoteCommand(JMeterServer server, TestExecutionStep step) throws Exception {
        if (!"password".equals(server.getSshAuthType())) {
            throw new IllegalArgumentException("only password ssh auth is supported in MVP");
        }
        return sshCommandRunner.runWithPassword(
                server.getHost(),
                server.getSshPort(),
                server.getSshUsername(),
                server.getSshPasswordEncrypted(),
                checkCommand(step),
                Duration.ofSeconds(30)
        );
    }

    private SshCommandResult stopRemoteCommand(JMeterServer server, TestExecutionStep step) throws Exception {
        if (!"password".equals(server.getSshAuthType())) {
            throw new IllegalArgumentException("only password ssh auth is supported in MVP");
        }
        return sshCommandRunner.runWithPassword(
                server.getHost(),
                server.getSshPort(),
                server.getSshUsername(),
                server.getSshPasswordEncrypted(),
                stopCommand(step),
                Duration.ofSeconds(30)
        );
    }

    private String combineLog(SshCommandResult result) {
        return "stdout:\n" + nullToEmpty(result.getStdout()) + "\nstderr:\n" + nullToEmpty(result.getStderr());
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private String blankToNull(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        return value.trim();
    }

    private String remoteRunDir(JMeterServer server, TestExecutionStep step) {
        return joinPath(server.getLogDir(), "execution_" + step.getExecutionId() + "_step_" + step.getStepOrder() + "_run");
    }

    private String startCommand(JMeterCommand command, String runDir) {
        String stdoutPath = joinPath(runDir, "stdout.log");
        String stderrPath = joinPath(runDir, "stderr.log");
        String exitCodePath = joinPath(runDir, "exit_code");
        String donePath = joinPath(runDir, "done");
        String script = command.getCommand()
                + " > " + shellQuote(stdoutPath)
                + " 2> " + shellQuote(stderrPath)
                + "; code=$?"
                + "; echo $code > " + shellQuote(exitCodePath)
                + "; touch " + shellQuote(donePath);
        return "mkdir -p " + shellQuote(runDir)
                + " && (setsid nohup sh -c " + shellQuote(script)
                + " >/dev/null 2>&1 & echo $!)";
    }

    private String checkCommand(TestExecutionStep step) {
        String runDir = step.getRemoteRunDir();
        String donePath = joinPath(runDir, "done");
        String exitCodePath = joinPath(runDir, "exit_code");
        String stdoutPath = joinPath(runDir, "stdout.log");
        String stderrPath = joinPath(runDir, "stderr.log");
        String pid = step.getRemotePid();
        return "if [ -f " + shellQuote(donePath) + " ]; then "
                + "echo DONE; cat " + shellQuote(exitCodePath) + "; "
                + "echo stdout:; cat " + shellQuote(stdoutPath) + " 2>/dev/null; "
                + "echo stderr:; cat " + shellQuote(stderrPath) + " 2>/dev/null; "
                + "elif kill -0 " + shellQuote(pid) + " 2>/dev/null; then "
                + "echo RUNNING; "
                + "else echo LOST; fi";
    }

    private String stopCommand(TestExecutionStep step) {
        String pid = step.getRemotePid();
        String stoppedPath = joinPath(step.getRemoteRunDir(), "stopped");
        return "if kill -0 " + shellQuote(pid) + " 2>/dev/null; then "
                + "kill -TERM -- -" + pid + " 2>/dev/null || kill -TERM " + shellQuote(pid) + " 2>/dev/null || true; "
                + "sleep 2; "
                + "if kill -0 " + shellQuote(pid) + " 2>/dev/null; then "
                + "kill -KILL -- -" + pid + " 2>/dev/null || kill -KILL " + shellQuote(pid) + " 2>/dev/null || true; "
                + "fi; "
                + "touch " + shellQuote(stoppedPath) + "; "
                + "echo STOPPED; "
                + "else touch " + shellQuote(stoppedPath) + "; echo NOT_RUNNING; fi";
    }

    private String firstLine(String value) {
        if (value == null) {
            return null;
        }
        return value.lines().findFirst().map(String::trim).orElse(null);
    }

    private Integer parseExitCode(String statusOutput) {
        return statusOutput.lines()
                .skip(1)
                .findFirst()
                .map(String::trim)
                .filter(value -> !value.isBlank())
                .map(Integer::parseInt)
                .orElse(null);
    }

    private String joinPath(String base, String child) {
        String normalizedBase = base == null ? "" : base.replaceAll("/+$", "");
        String normalizedChild = child == null ? "" : child.replaceAll("^/+", "");
        return normalizedBase + "/" + normalizedChild;
    }

    private String shellQuote(String value) {
        return "'" + nullToEmpty(value).replace("'", "'\"'\"'") + "'";
    }

    private void finishExecution(TestExecution execution, String status, String errorMessage) {
        String endedAt = OffsetDateTime.now().toString();
        int updated = testExecutionMapper.update(null, executionStatusUpdate(execution)
                .set(TestExecution::getStatus, status)
                .set(TestExecution::getEndedAt, endedAt)
                .set(TestExecution::getDurationSeconds, durationSeconds(execution.getStartedAt(), endedAt))
                .set(TestExecution::getErrorMessage, errorMessage)
                .set(TestExecution::getUpdatedAt, endedAt));
        if (updated > 0 && "success".equals(status)) {
            cleanupService.runAfterExecution(execution.getId());
        }
    }

    private Integer durationSeconds(String startedAt, String endedAt) {
        try {
            long seconds = Duration.between(OffsetDateTime.parse(startedAt), OffsetDateTime.parse(endedAt)).toSeconds();
            return Math.toIntExact(Math.max(0, seconds));
        } catch (Exception exception) {
            return null;
        }
    }

    private TestExecution newExecution(
            TestTask task,
            String triggerType,
            String status,
            String scheduledAt
    ) {
        String now = OffsetDateTime.now().toString();
        TestExecution execution = new TestExecution();
        execution.setProjectId(task.getProjectId());
        execution.setTaskId(task.getId());
        execution.setExecutionName(task.getName() + "-" + now);
        execution.setTriggerType(triggerType);
        execution.setScheduledAt(scheduledAt);
        execution.setDeploymentScale(task.getDeploymentScale());
        execution.setStatus(status);
        execution.setCleanupStatus("none");
        execution.setCreatedAt(now);
        execution.setUpdatedAt(now);
        return execution;
    }

    private TestTask getTaskOrThrow(Long taskId) {
        TestTask task = testTaskMapper.selectById(taskId);
        if (task == null) {
            throw new NotFoundException("task not found");
        }
        return task;
    }

    private TestExecution getExecutionOrThrow(Long executionId) {
        TestExecution execution = testExecutionMapper.selectById(executionId);
        if (execution == null) {
            throw new NotFoundException("execution not found");
        }
        return execution;
    }
}
