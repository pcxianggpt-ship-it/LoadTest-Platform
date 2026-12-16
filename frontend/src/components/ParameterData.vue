<script setup lang="ts">
import { isAxiosError } from "axios";
import { computed, onMounted, onUnmounted, ref, watch } from "vue";
import type { BusinessDatabase } from "../api/businessDatabases";
import { getParameterExport, parameterDownloadUrl, startParameterExport, type ParameterExport } from "../api/dataGeneration";

const props = defineProps<{ projectId: number; sources: BusinessDatabase[] }>();
const storageKey = "loadtest.parameters." + props.projectId;
const example = "select userid, customerid, flowid\nfrom business_apply\nwhere serialno like 'YC04%';";
const databaseId = ref<number>();
const sql = ref("");
const task = ref<ParameterExport>();
const error = ref("");
const starting = ref(false);
const running = computed(() => starting.value || task.value?.status === "reading" || task.value?.status === "packing");
const count = new Intl.NumberFormat("zh-CN");
let timer: number | undefined;
let disposed = false;

watch(() => props.sources, (sources) => {
  if (!sources.some((source) => source.id === databaseId.value)) {
    databaseId.value = sources.length === 1 ? sources[0].id : undefined;
  }
}, { immediate: true });

function download() {
  if (task.value?.status !== "success") return;
  const link = document.createElement("a");
  link.href = parameterDownloadUrl(props.projectId, task.value.id);
  link.download = "jmeter-parameters.tar.gz";
  link.click();
}

function show(result: ParameterExport, autoDownload: boolean) {
  if (disposed) return;
  task.value = result;
  error.value = result.error || "";
  if (result.status === "success") {
    if (autoDownload) download();
    timer = window.setTimeout(() => {
      task.value = undefined;
      sessionStorage.removeItem(storageKey);
      error.value = "下载已过期，请重新生成。";
    }, Date.parse(result.expiresAt!) - Date.now());
  } else if (result.status === "failed") {
    sessionStorage.removeItem(storageKey);
  } else {
    timer = window.setTimeout(() => refresh(result.id, autoDownload), 2000);
  }
}

async function refresh(id: string, autoDownload: boolean) {
  try {
    show(await getParameterExport(props.projectId, id), autoDownload);
  } catch (cause) {
    if (disposed) return;
    if (isAxiosError(cause) && cause.response?.status === 404) {
      sessionStorage.removeItem(storageKey);
      task.value = undefined;
      error.value = "任务不存在或已过期，请重新生成。";
    } else {
      error.value = "暂时无法读取进度，正在重试…";
      timer = window.setTimeout(() => refresh(id, autoDownload), 5000);
    }
  }
}

async function generate() {
  if (!databaseId.value || !sql.value.trim() || running.value) return;
  starting.value = true;
  error.value = "";
  try {
    const result = await startParameterExport(props.projectId, databaseId.value, sql.value.trim());
    window.clearTimeout(timer);
    sessionStorage.setItem(storageKey, result.id);
    show(result, true);
  } catch (cause) {
    error.value = (isAxiosError(cause) && cause.response?.data?.message) || "无法提交参数化数据任务";
  } finally {
    starting.value = false;
  }
}

onMounted(async () => {
  const id = sessionStorage.getItem(storageKey);
  if (!id) return;
  starting.value = true;
  await refresh(id, false);
  starting.value = false;
});
onUnmounted(() => {
  disposed = true;
  window.clearTimeout(timer);
});
</script>

<template>
  <div class="parameter-layout">
    <section>
      <div class="block-toolbar">
        <h2>按用户生成参数文件</h2>
        <el-button link type="primary" :disabled="running || !!sql.trim()" @click="sql = example">填入示例</el-button>
      </div>
      <el-alert v-if="!sources.length" type="info" :closable="false" show-icon>
        <template #title>请在<router-link :to="{ path: '/projects/' + projectId, query: { section: 'business' } }">项目管理</router-link>中配置并启用业务数据源。</template>
      </el-alert>
      <el-form label-position="top" :disabled="running" @submit.prevent="generate">
        <el-form-item label="业务数据源" required>
          <el-select v-model="databaseId" filterable placeholder="选择业务数据源" aria-label="业务数据源">
            <el-option v-for="source in sources" :key="source.id" :label="source.name + ' · ' + source.databaseType" :value="source.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="查询 SQL" required>
          <el-input v-model="sql" type="textarea" :rows="7" :placeholder="example" :maxlength="65536" spellcheck="false" />
        </el-form-item>
        <p>建议使用只读账号。请输入一条 SELECT，结果需包含非空的 <code>userid</code> 列。字段名不同时可写成 <code>user_id AS userid</code>。</p>
        <el-button type="primary" native-type="submit" :loading="running" :disabled="!databaseId || !sql.trim()">
          {{ running ? "正在生成" : "一键生成并下载" }}
        </el-button>
      </el-form>
      <el-alert v-if="error" type="error" :title="error" :closable="false" show-icon />
      <div v-if="task && task.status !== 'failed'" class="result" role="status">
        <strong v-if="task.status === 'reading'">已读取 {{ count.format(task.rows) }} 行</strong>
        <strong v-else-if="task.status === 'packing'">正在打包 {{ count.format(task.rows) }} 行，已写入 {{ count.format(task.files) }} 个文件</strong>
        <template v-else>
          <strong>已生成 {{ count.format(task.files) }} 个文件，共 {{ count.format(task.rows) }} 行</strong>
          <el-button type="primary" link @click="download">下载 .tar.gz</el-button>
          <div>下载有效至 {{ new Date(task.expiresAt!).toLocaleString("zh-CN", { hour12: false }) }}</div>
        </template>
      </div>
    </section>
    <aside>
      <h2>JMeter 配置</h2>
      <p>每个用户对应一个文件，按 <code>userid</code> 文本排序，从 <code>1.txt</code> 连续编号。组内保留查询顺序，其他列的 NULL 输出为空字段。</p>
      <dl>
        <dt>文件名</dt><dd><code>${__threadNum}.txt</code></dd>
        <dt>变量名{{ task?.columns.length ? "" : "示例" }}</dt>
        <dd><code>{{ task?.columns.length ? task.columns.join(",") : "userid,customerid,flowid" }}</code></dd>
        <dt>文件编码</dt><dd>UTF-8，无表头</dd>
        <dt>分隔符</dt><dd>英文逗号 <code>,</code></dd>
        <dt>允许带引号的数据</dt><dd>是</dd>
        <dt>共享模式</dt><dd>当前线程</dd>
      </dl>
      <p>将文件解压到 JMX 所在目录，在 CSV 数据文件设置中按上表填写。线程数不要超过文件数，多个线程组或压测机请分配不同的数据文件。</p>
    </aside>
  </div>
</template>

<style scoped>
.parameter-layout { display: grid; grid-template-columns: minmax(0, 1.6fr) minmax(285px, 1fr); gap: 32px; }
.parameter-layout p { color: var(--el-text-color-secondary); line-height: 1.7; }
.parameter-layout :deep(.el-textarea__inner), code { font-family: Consolas, monospace; }
.parameter-layout :deep(.el-textarea__inner) { line-height: 1.65; padding: 12px; }
.parameter-layout :deep(.el-alert) { margin: 12px 0; }
.parameter-layout aside { min-width: 0; padding-left: 24px; border-left: 1px solid var(--el-border-color-light); }
dl { display: grid; grid-template-columns: auto minmax(0, 1fr); gap: 12px 18px; font-size: 14px; }
dt { color: var(--el-text-color-secondary); }
dd { margin: 0; overflow-wrap: anywhere; }
.result { margin-top: 16px; font-size: 14px; line-height: 2; }
.result strong { margin-right: 12px; }
@media (max-width: 960px) {
  .parameter-layout { grid-template-columns: minmax(0, 1fr); }
  .parameter-layout aside { padding: 16px 0 0; border-left: 0; border-top: 1px solid var(--el-border-color-light); }
}
</style>
