<script setup lang="ts">
import { ElMessage, ElMessageBox } from "element-plus";
import { computed, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { listProjects, type Project } from "../api/projects";
import { deleteTask, listTasks, type TestTask } from "../api/tasks";
import StatusTag from "../components/StatusTag.vue";
import { resolveProjectId, setCurrentProjectId } from "../stores/currentProject";
import { formatDisplayDateTime, minutesFromSeconds } from "../utils/dateTime";

const route = useRoute();
const router = useRouter();
const loading = ref(false);
const projects = ref<Project[]>([]);
const tasks = ref<TestTask[]>([]);
const selectedProjectId = ref<number>();
let initialized = false;

const selectedProject = computed(() => projects.value.find((project) => project.id === selectedProjectId.value));

function compareText(left?: string, right?: string) {
  return (left || "").localeCompare(right || "", "zh-CN", { numeric: true, sensitivity: "base" });
}

function firstStepThreads(task: TestTask) {
  return task.steps?.[0]?.threads || 0;
}

function compareTaskNameThenThreads(left: TestTask, right: TestTask) {
  const nameResult = compareText(left.name, right.name);
  if (nameResult !== 0) {
    return nameResult;
  }
  return firstStepThreads(left) - firstStepThreads(right);
}

function compareTaskJmx(left: TestTask, right: TestTask) {
  return compareText(left.steps?.[0]?.jmxFile, right.steps?.[0]?.jmxFile);
}

function compareTaskThreads(left: TestTask, right: TestTask) {
  return firstStepThreads(left) - firstStepThreads(right);
}

function compareTaskDuration(left: TestTask, right: TestTask) {
  return (left.steps?.[0]?.durationSeconds || 0) - (right.steps?.[0]?.durationSeconds || 0);
}

async function loadProjects() {
  projects.value = await listProjects();
  const queryProjectId = Number(route.query.projectId);
  selectedProjectId.value = resolveProjectId(projects.value, queryProjectId);
}

async function loadTasks() {
  if (!selectedProjectId.value) {
    tasks.value = [];
    return;
  }
  loading.value = true;
  try {
    tasks.value = await listTasks(selectedProjectId.value);
  } finally {
    loading.value = false;
  }
}

function createTask() {
  if (!selectedProjectId.value) {
    return;
  }
  router.push(`/tasks/new?projectId=${selectedProjectId.value}`);
}

function runTask(task: TestTask) {
  router.push(`/executions?projectId=${task.projectId}&taskId=${task.id}`);
}

function editTask(task: TestTask) {
  router.push(`/tasks/${task.id}/edit`);
}

async function removeTask(task: TestTask) {
  try {
    await ElMessageBox.confirm(
      `删除任务「${task.name}」会同时删除关联执行、结果和报告，确认继续？`,
      "删除任务",
      { type: "warning", confirmButtonText: "删除", cancelButtonText: "取消" }
    );
  } catch {
    return;
  }
  await deleteTask(task.id);
  ElMessage.success("任务已删除");
  await loadTasks();
}

watch(selectedProjectId, (projectId) => {
  setCurrentProjectId(projectId);
  if (initialized) {
    loadTasks();
  }
});

onMounted(async () => {
  await loadProjects();
  await loadTasks();
  initialized = true;
});
</script>

<template>
  <section v-loading="loading" class="page-section">
    <div class="page-toolbar">
      <div>
        <h1>任务管理</h1>
        <p>{{ selectedProject?.name || "选择项目后管理压测任务模板" }}</p>
      </div>
      <div class="toolbar-actions">
        <el-select v-model="selectedProjectId" placeholder="选择项目" aria-label="选择项目" class="project-select">
          <el-option v-for="project in projects" :key="project.id" :label="project.name" :value="project.id" />
        </el-select>
        <el-button type="primary" :disabled="!selectedProjectId" @click="createTask">创建任务</el-button>
      </div>
    </div>

    <el-table :data="tasks" border stripe :default-sort="{ prop: 'name', order: 'ascending' }">
      <el-table-column prop="name" label="任务名称" min-width="180" sortable :sort-method="compareTaskNameThenThreads" />
      <el-table-column prop="status" label="状态" width="110" sortable>
        <template #default="{ row }"><StatusTag :status="row.status" /></template>
      </el-table-column>
      <el-table-column label="JMX" min-width="160" sortable :sort-method="compareTaskJmx">
        <template #default="{ row }">{{ row.steps?.[0]?.jmxFile || "-" }}</template>
      </el-table-column>
      <el-table-column label="并发" width="90" sortable :sort-method="compareTaskThreads">
        <template #default="{ row }">{{ row.steps?.[0]?.threads || "-" }}</template>
      </el-table-column>
      <el-table-column label="持续时间（分钟）" width="150" sortable :sort-method="compareTaskDuration">
        <template #default="{ row }">{{ row.steps?.[0] ? minutesFromSeconds(row.steps[0].durationSeconds) : "-" }}</template>
      </el-table-column>
      <el-table-column label="梯度数量" width="100">
        <template #default="{ row }">{{ row.steps?.[0]?.rampUpCount ?? (row.steps?.[0] ? "脚本默认" : "-") }}</template>
      </el-table-column>
      <el-table-column prop="updatedAt" label="更新时间" min-width="200" sortable>
        <template #default="{ row }">{{ formatDisplayDateTime(row.updatedAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="190" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="runTask(row)">执行</el-button>
          <el-button link type="primary" @click="editTask(row)">编辑</el-button>
          <el-button link type="danger" @click="removeTask(row)">删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty v-if="!loading" :description="selectedProjectId ? '当前项目还没有任务' : '选择项目后查看压测任务'" :image-size="72" />
      </template>
    </el-table>
  </section>
</template>
