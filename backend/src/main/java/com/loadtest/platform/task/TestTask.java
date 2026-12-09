package com.loadtest.platform.task;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import com.loadtest.platform.kubernetes.DeploymentScale;
import lombok.Data;

@Data
@TableName(value = "test_tasks", autoResultMap = true)
public class TestTask {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long projectId;
    private String name;
    private String description;
    private Boolean defaultSaveJtl;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long cleanupPlanId;
    @TableField(value = "deployment_scale_json", typeHandler = JacksonTypeHandler.class, updateStrategy = FieldStrategy.ALWAYS)
    private DeploymentScale deploymentScale;
    private String status;
    private String createdAt;
    private String updatedAt;
}
