<script setup lang="ts">
import { isAxiosError } from "axios";
import { ElMessage } from "element-plus";
import { computed, onMounted, reactive, ref } from "vue";
import { useRoute, useRouter } from "vue-router";
import { listJmxFiles } from "../api/config";
import { listCleanupPlans, type CleanupPlan } from "../api/cleanup";
import type { ApiResponse } from "../api/http";
import { createTask, getTask, updateTask, type TaskPayload } from "../api/tasks";
import { minutesFromSeconds, secondsFromMinutes } from "../utils/dateTime";

const route = useRoute();
const router = useRouter();
const routeProjectId = computed(() => Number(route.query.projectId || route.params.projectId));
const taskId = computed(() => Number(route.params.taskId));
const isEditing = computed(() => Number.isFinite(taskId.value) && taskId.value > 0);
const projectId = ref<number>();
const jmxFiles = ref<string[]>([]);
const jmxFilesError = ref("");
const cleanupPlans = ref<CleanupPlan[]>([]);
const loadingJmxFiles = ref(false);
const loadingCleanupPlans = ref(false);
const loadingTask = ref(false);
const form = reactive({
  name: "",
  description: "",
  defaultSaveJtl: false,
  cleanupPlanId: undefined as number | undefined,
  scaleDeployment: false,
  deploymentNamespace: "",
  deploymentName: "",
  deploymentReplicas: 1,
  stepName: "",
  jmxFile: "",
  threads: 100,
  durationMinutes: 10,
  rampUpMinutes: 1,
  rampUpCount: null as number | null | undefined,
  saveJtl: false,
  jmeterArgsJson: "",
});

function backToTasks() {
  router.push(projectId.value ? `/tasks?projectId=${projectId.value}` : "/tasks");
}

async function loadJmxFiles() {
  if (!projectId.value) {
    jmxFiles.value = [];
    return;
  }
  loadingJmxFiles.value = true;
  jmxFilesError.value = "";
  try {
    jmxFiles.value = await listJmxFiles(projectId.value);
    if (!jmxFiles.value.includes(form.jmxFile)) {
      form.jmxFile = "";
    }
  } catch (error) {
    jmxFiles.value = [];
    form.jmxFile = "";
    const response = isAxiosError<ApiResponse<string[]>>(error) ? error.response : undefined;
    jmxFilesError.value = (response?.status === 400 || response?.status === 404 ? response.data.message : "")
      || "加载 JMX 文件失败，请检查 JMeter 服务器连接后重试。";
  } finally {
    loadingJmxFiles.value = false;
  }
}

async function loadCleanupPlans() {
  if (!projectId.value) {
    cleanupPlans.value = [];
    form.cleanupPlanId = undefined;
    return;
  }
  loadingCleanupPlans.value = true;
  try {
    cleanupPlans.value = await listCleanupPlans(projectId.value);
    if (form.cleanupPlanId && !cleanupPlans.value.some((item) => item.id === form.cleanupPlanId)) {
      form.cleanupPlanId = undefined;
    }
  } finally {
    loadingCleanupPlans.value = false;
  }
}

async function loadTask() {
  if (!isEditing.value) {
    projectId.value = routeProjectId.value || undefined;
    return;
  }
  loadingTask.value = true;
  try {
    const task = await getTask(taskId.value);
    const step = task.steps?.[0];
    projectId.value = task.projectId;
    form.name = task.name;
    form.description = task.description || "";
    form.defaultSaveJtl = task.defaultSaveJtl;
    form.cleanupPlanId = task.cleanupPlanId;
    if (task.deploymentScale) {
      form.scaleDeployment = true;
      form.deploymentNamespace = task.deploymentScale.namespace;
      form.deploymentName = task.deploymentScale.name;
      form.deploymentReplicas = task.deploymentScale.replicas;
    }
    form.stepName = step?.stepName || "";
    form.jmxFile = step?.jmxFile || "";
    form.threads = step?.threads || 100;
    form.durationMinutes = minutesFromSeconds(step?.durationSeconds ?? 600);
    form.rampUpMinutes = minutesFromSeconds(step?.rampUpSeconds ?? 60);
    form.rampUpCount = step?.rampUpCount ?? null;
    form.saveJtl = step?.saveJtl || false;
    form.jmeterArgsJson = step?.jmeterArgsJson || "";
  } finally {
    loadingTask.value = false;
  }
}

function buildPayload(): TaskPayload {
  return {
    name: form.name.trim(),
    description: form.description.trim() || undefined,
    defaultSaveJtl: form.defaultSaveJtl,
    cleanupPlanId: form.cleanupPlanId,
    deploymentScale: form.scaleDeployment
      ? {
          namespace: form.deploymentNamespace.trim(),
          name: form.deploymentName.trim(),
          replicas: form.deploymentReplicas,
        }
      : null,
    step: {
      stepName: form.stepName.trim() || form.name.trim(),
      jmxFile: form.jmxFile,
      threads: form.threads,
      durationSeconds: secondsFromMinutes(form.durationMinutes),
      rampUpSeconds: secondsFromMinutes(form.rampUpMinutes),
      rampUpCount: form.rampUpCount ?? null,
      saveJtl: form.saveJtl,
      jmeterArgsJson: form.jmeterArgsJson.trim() || undefined,
    },
  };
}

async function submitTask() {
  if (!projectId.value) {
    ElMessage.warning("请先从任务管理选择项目");
    return;
  }
  if (jmxFiles.value.length === 0) {
    ElMessage.warning("脚本目录下没有可选的 JMX 文件");
    return;
  }
  if (!form.name.trim() || !form.jmxFile) {
    ElMessage.warning("请填写任务名称和 JMX 文件");
    return;
  }
  if (!Number.isFinite(form.durationMinutes) || !Number.isFinite(form.rampUpMinutes)) {
    ElMessage.warning("请填写持续时间和预热时间");
    return;
  }
  if (form.scaleDeployment && (!form.deploymentNamespace.trim() || !form.deploymentName.trim()
      || !Number.isInteger(form.deploymentReplicas) || form.deploymentReplicas < 0)) {
    ElMessage.warning("请填写 Kubernetes 命名空间、Deployment 名称和目标副本数");
    return;
  }
  if (isEditing.value) {
    await updateTask(taskId.value, buildPayload());
    ElMessage.success("任务已更新");
  } else {
    await createTask(projectId.value, buildPayload());
    ElMessage.success("任务已创建");
  }
  backToTasks();
}

onMounted(async () => {
  await loadTask();
  await Promise.all([loadJmxFiles(), loadCleanupPlans()]);
});
</script>

<template>
  <section v-loading="loadingTask" class="page-section narrow-page">
    <div class="page-toolbar">
      <div>
        <h1>{{ isEditing ? "编辑测试任务" : "创建测试任务" }}</h1>
        <p>选择 JMX 脚本，配置并发、持续时间和执行参数。</p>
      </div>
      <el-button @click="backToTasks">返回任务</el-button>
    </div>

    <el-form label-width="130px">
      <el-form-item label="任务名称" required><el-input v-model="form.name" /></el-form-item>
      <el-form-item label="描述"><el-input v-model="form.description" type="textarea" :rows="3" /></el-form-item>
      <el-form-item label="清理方案">
        <el-select
          v-model="form.cleanupPlanId"
          :loading="loadingCleanupPlans"
          placeholder="执行成功后可自动清理数据"
          clearable
          filterable
        >
          <el-option v-for="plan in cleanupPlans" :key="plan.id" :label="plan.name" :value="plan.id" />
        </el-select>
      </el-form-item>
      <el-form-item label="步骤名称"><el-input v-model="form.stepName" /></el-form-item>
      <el-form-item label="JMX 文件" :error="jmxFilesError" required>
        <el-select
          v-model="form.jmxFile"
          :loading="loadingJmxFiles"
          :disabled="loadingJmxFiles || jmxFiles.length === 0"
          :placeholder="!loadingJmxFiles && !jmxFilesError && jmxFiles.length === 0 ? 'JMeter 服务器的脚本目录中没有 JMX 文件' : '请选择 JMeter 服务器上的 JMX 文件'"
          filterable
        >
          <el-option v-for="file in jmxFiles" :key="file" :label="file" :value="file" />
        </el-select>
      </el-form-item>
      <el-form-item label="线程数"><el-input-number v-model="form.threads" :min="1" /></el-form-item>
      <el-form-item label="持续时间" required>
        <el-input-number v-model="form.durationMinutes" :min="0.01" :precision="2" />
        <span class="unit-label">分钟</span>
      </el-form-item>
      <el-form-item label="预热时间" required>
        <el-input-number v-model="form.rampUpMinutes" :min="0" :precision="2" />
        <span class="unit-label">分钟</span>
      </el-form-item>
      <el-form-item label="Ramp Up Count">
        <el-input-number v-model="form.rampUpCount" :min="1" :precision="0" placeholder="脚本默认值" />
        <span class="unit-label">线程组梯度数量</span>
      </el-form-item>
      <el-form-item label="保存 JTL"><el-switch v-model="form.saveJtl" /></el-form-item>
      <el-form-item label="JMeter 参数"><el-input v-model="form.jmeterArgsJson" class="code-input" type="textarea" :rows="4" /></el-form-item>
      <el-form-item label="执行前调整副本">
        <el-switch v-model="form.scaleDeployment" />
        <span v-if="form.scaleDeployment" class="unit-label">Deployment 副本就绪后启动 JMeter</span>
      </el-form-item>
      <template v-if="form.scaleDeployment">
        <el-form-item label="命名空间" required>
          <el-input v-model="form.deploymentNamespace" maxlength="63" placeholder="例如 test" />
        </el-form-item>
        <el-form-item label="Deployment 名称" required>
          <el-input v-model="form.deploymentName" maxlength="253" placeholder="例如 customer" />
        </el-form-item>
        <el-form-item label="目标副本数" required>
          <el-input-number v-model="form.deploymentReplicas" :min="0" :max="2147483647" :precision="0" />
        </el-form-item>
      </template>
      <el-form-item>
        <el-button type="primary" :disabled="loadingTask || loadingJmxFiles || loadingCleanupPlans || jmxFiles.length === 0" @click="submitTask">保存任务</el-button>
        <el-button @click="backToTasks">取消</el-button>
      </el-form-item>
    </el-form>
  </section>
</template>
