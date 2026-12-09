package com.loadtest.platform.execution;

import com.loadtest.platform.kubernetes.DeploymentScale;
import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class ExecutionResponse {

    private Long id;
    private Long projectId;
    private Long taskId;
    private String executionName;
    private String triggerType;
    private String scheduledAt;
    private DeploymentScale deploymentScale;
    private String status;
    private String startedAt;
    private String endedAt;
    private Integer durationSeconds;
    private Integer currentStepOrder;
    private String errorMessage;
    private String remark;
    private String cleanupStatus;
    private String cleanupStartedAt;
    private String cleanupEndedAt;
    private String cleanupErrorMessage;
    private String createdBy;
    private String createdAt;
    private String updatedAt;

    public static ExecutionResponse from(TestExecution execution) {
        return ExecutionResponse.builder()
                .id(execution.getId())
                .projectId(execution.getProjectId())
                .taskId(execution.getTaskId())
                .executionName(execution.getExecutionName())
                .triggerType(execution.getTriggerType())
                .scheduledAt(execution.getScheduledAt())
                .deploymentScale(execution.getDeploymentScale())
                .status(execution.getStatus())
                .startedAt(execution.getStartedAt())
                .endedAt(execution.getEndedAt())
                .durationSeconds(execution.getDurationSeconds())
                .currentStepOrder(execution.getCurrentStepOrder())
                .errorMessage(execution.getErrorMessage())
                .remark(execution.getRemark())
                .cleanupStatus(execution.getCleanupStatus())
                .cleanupStartedAt(execution.getCleanupStartedAt())
                .cleanupEndedAt(execution.getCleanupEndedAt())
                .cleanupErrorMessage(execution.getCleanupErrorMessage())
                .createdBy(execution.getCreatedBy())
                .createdAt(execution.getCreatedAt())
                .updatedAt(execution.getUpdatedAt())
                .build();
    }
}
