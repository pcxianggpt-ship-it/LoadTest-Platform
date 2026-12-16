<script setup lang="ts">
import { isAxiosError } from "axios";
import { ElMessage, ElMessageBox } from "element-plus";
import { computed, onMounted, ref } from "vue";
import type { BusinessDatabase } from "../api/businessDatabases";
import {
  deleteGenerationScene, exportGenerationTemplates, importGenerationTemplates, listGenerationScenes, saveGenerationScene,
  type GenerationArchive, type GenerationRule, type GenerationScene, type GenerationSpec, type GenerationTemplate,
} from "../api/dataGeneration";

const props = defineProps<{
  projectId: number;
  templates: GenerationTemplate[];
  sources: BusinessDatabase[];
  scenes: boolean;
  disabled: boolean;
}>();
const emit = defineEmits<{
  open: [id: string];
  remove: [template: GenerationTemplate];
  imported: [items: GenerationTemplate[]];
}>();

const selected = ref<GenerationTemplate[]>([]);
const fileInput = ref<HTMLInputElement>();
const library = ref<GenerationScene[]>([]);
const keyword = ref("");
const busy = ref(false);
const disabled = computed(() => busy.value || props.disabled);
const activeSources = computed(() => props.sources.filter((source) => source.status === "active"));
const visibleScenes = computed(() => library.value.filter((scene) => {
  const text = [scene.name, scene.description, scene.config.transactionCode, scene.config.name,
    ...scene.config.tables.map((table) => table.name)].join(" ");
  return text.toLowerCase().includes(keyword.value.trim().toLowerCase());
}));

function message(error: unknown, fallback: string) {
  return isAxiosError(error) ? error.response?.data?.message || fallback : fallback;
}

function sourceNames(config: GenerationSpec) {
  return [...new Set(config.tables.map((table) => table.databaseId ?? config.databaseId))]
    .map((id) => props.sources.find((source) => source.id === id)?.name ?? "已删除").join("、");
}

const editor = ref<{ id?: number; templateId?: number; name: string; description: string }>();
function editScene(template?: GenerationTemplate, scene?: GenerationScene) {
  editor.value = { id: scene?.id, templateId: template?.id, name: scene?.name ?? template?.config.name ?? "",
    description: scene?.description ?? "" };
}

async function saveScene() {
  const draft = editor.value;
  if (!draft?.name.trim()) return ElMessage.warning("请填写场景名称");
  if (!draft.id && !draft.templateId) return ElMessage.warning("请选择来源交易");
  busy.value = true;
  try {
    const saved = await saveGenerationScene(props.projectId, {
      name: draft.name.trim(), description: draft.description.trim(), templateId: draft.templateId,
    }, draft.id);
    library.value = [saved, ...library.value.filter((item) => item.id !== saved.id)];
    editor.value = undefined;
    ElMessage.success("已保存到当前项目的场景模板");
  } catch (error) {
    ElMessage.error(message(error, "保存场景模板失败"));
  } finally {
    busy.value = false;
  }
}

async function removeScene(scene: GenerationScene) {
  try {
    await ElMessageBox.confirm("删除场景模板「" + scene.name + "」？已创建的交易配置会保留。", "删除场景模板", { type: "warning" });
  } catch {
    return;
  }
  busy.value = true;
  try {
    await deleteGenerationScene(props.projectId, scene.id);
    library.value = library.value.filter((item) => item.id !== scene.id);
    ElMessage.success("已删除场景模板");
  } catch (error) {
    ElMessage.error(message(error, "删除场景模板失败"));
  } finally {
    busy.value = false;
  }
}

async function download(scene?: GenerationScene) {
  const rows = selected.value.length ? selected.value : props.templates;
  const count = scene ? 1 : rows.length;
  try {
    await ElMessageBox.confirm("导出 " + count + " 条交易配置。文件包含取样条件和字段固定值，请留意敏感信息。"
      + "不包含数据库连接、账号、密码或样本记录。", "导出 JSON 配置", { confirmButtonText: "导出", cancelButtonText: "取消" });
  } catch {
    return;
  }
  busy.value = true;
  try {
    const bundle = scene ? { version: 1, configs: [scene.config] }
      : await exportGenerationTemplates(props.projectId, rows.map((row) => row.id));
    const blob = new Blob([JSON.stringify(bundle, null, 2) + "\n"], { type: "application/json" });
    const link = document.createElement("a");
    link.href = URL.createObjectURL(blob);
    const code = count === 1 ? bundle.configs[0].transactionCode : count + "条";
    link.download = "造数配置-" + (code || "交易").replace(/[^\p{L}\p{N}._-]/gu, "_") + ".json";
    link.click();
    window.setTimeout(() => URL.revokeObjectURL(link.href), 1000);
  } catch (error) {
    ElMessage.error(message(error, "导出配置失败"));
  } finally {
    busy.value = false;
  }
}

const archive = ref<GenerationArchive>();
const sceneName = ref("");
const bindings = ref<Record<number, number>>({});
const importError = ref("");
const slots = computed(() => {
  const names = new Map<number, Set<string>>();
  for (const config of archive.value?.configs ?? []) {
    for (const table of config.tables) {
      const id = (table.databaseId ?? config.databaseId)!;
      if (!names.has(id)) names.set(id, new Set());
      names.get(id)!.add(table.name);
    }
  }
  return [...names].map(([id, tables]) => ({ id, label: [...tables].join("、") }));
});

function beginImport(bundle: GenerationArchive, scene = "") {
  sceneName.value = scene;
  bindings.value = {};
  importError.value = "";
  archive.value = { version: bundle.version, configs: bundle.configs.map((config) => ({
    ...config, name: config.name, transactionCode: scene ? "" : config.transactionCode ?? "",
  })) };
}

async function readFile(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  if (!file) return;
  try {
    const data: GenerationArchive = JSON.parse(await file.text());
    if (data.version !== 1 || !Array.isArray(data.configs) || !data.configs.length) {
      return ElMessage.error("请选择平台导出的造数配置 JSON 文件（版本 1）");
    }
    for (const [index, config] of data.configs.entries()) {
      if (typeof config.name !== "string" || !Number.isSafeInteger(config.databaseId) || !config.databaseId
        || (config.transactionCode != null && typeof config.transactionCode !== "string")
        || !Array.isArray(config.tables) || !config.tables.length || !config.tables.every((table) =>
          typeof table.name === "string" && typeof table.query === "string"
          && Number.isSafeInteger(table.databaseId ?? config.databaseId) && (table.databaseId ?? config.databaseId!) > 0)) {
        return ElMessage.error("第 " + (index + 1) + " 条交易或样本表配置不完整，请检查导入文件");
      }
    }
    beginImport(data);
  } catch {
    ElMessage.error("无法读取配置，请选择有效的 JSON 文件");
  }
}

const conflicts = computed(() => {
  const codes = new Set(props.templates.map((row) => row.config.transactionCode?.trim().toUpperCase()));
  const errors = new Set<string>();
  for (const config of archive.value?.configs ?? []) {
    const code = config.transactionCode?.trim().toUpperCase();
    if (!code) continue;
    if (codes.has(code)) errors.add(code);
    codes.add(code);
  }
  return errors;
});

async function importConfigs() {
  if (!archive.value) return;
  if (archive.value.configs.some((cfg) => !cfg.name.trim() || !cfg.transactionCode?.trim())) {
    return ElMessage.warning("请填写每条交易的编码和名称");
  }
  if (conflicts.value.size) return ElMessage.warning("请修改重复的交易编码");
  if (slots.value.some((slot) => !bindings.value[slot.id])) return ElMessage.warning("请为每个数据源选择目标库");
  busy.value = true;
  importError.value = "";
  try {
    const items = await importGenerationTemplates(props.projectId, archive.value, bindings.value);
    archive.value = undefined;
    emit("imported", items);
    ElMessage.success("已新增 " + items.length + " 条交易配置，可进入详情检查并预览");
  } catch (error) {
    importError.value = message(error, "导入失败，请检查配置文件及数据源");
  } finally {
    busy.value = false;
  }
}

function ruleText(rule: GenerationRule) {
  const columns = [rule.column, ...(rule.additionalColumns ?? [])].join("、");
  const value = rule.kind === "sequence" ? (rule.primaryKey ? "递增 " : "循环递增 ") + rule.prefix + " + " + rule.digits + " 位"
    : rule.kind === "enum" ? "枚举 " + rule.values?.join("、") : "数据库默认值";
  return columns + " · " + value;
}

onMounted(async () => {
  if (!props.scenes) return;
  busy.value = true;
  try {
    library.value = await listGenerationScenes(props.projectId);
  } catch (error) {
    ElMessage.error(message(error, "读取场景模板失败"));
  } finally {
    busy.value = false;
  }
});
</script>

<template>
  <template v-if="!scenes">
    <div class="block-toolbar catalog-header">
      <h2>交易列表</h2>
      <div class="toolbar-actions">
        <input ref="fileInput" type="file" accept=".json,application/json" hidden @change="readFile" />
        <el-button :disabled="disabled" @click="fileInput?.click()">导入配置</el-button>
        <el-button :disabled="disabled || !templates.length" @click="download()">
          {{ selected.length ? "导出所选（" + selected.length + "）" : "导出全部" }}
        </el-button>
        <el-button type="primary" :disabled="disabled" @click="emit('open', 'new')">新增交易</el-button>
      </div>
    </div>
    <el-table :data="templates" row-key="id" border stripe empty-text="暂无交易造数配置" @selection-change="selected = $event">
      <el-table-column type="selection" width="44" />
      <el-table-column label="交易编码" min-width="120" show-overflow-tooltip>
        <template #default="{ row }">{{ row.config.transactionCode || "待填写" }}</template>
      </el-table-column>
      <el-table-column prop="config.name" label="交易名称" min-width="160" show-overflow-tooltip />
      <el-table-column label="业务数据源" min-width="140" show-overflow-tooltip>
        <template #default="{ row }">{{ sourceNames(row.config) }}</template>
      </el-table-column>
      <el-table-column label="样本表数" width="100">
        <template #default="{ row }">{{ row.config.tables.length }}</template>
      </el-table-column>
      <el-table-column label="操作" width="232" fixed="right">
        <template #default="{ row }">
          <el-button type="primary" link :disabled="disabled" @click="emit('open', String(row.id))">详情</el-button>
          <el-button type="primary" link :disabled="disabled" @click="editScene(row)">存为场景模板</el-button>
          <el-button type="danger" link :disabled="disabled" @click="emit('remove', row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
  </template>

  <template v-else>
    <div class="block-toolbar catalog-header">
      <h2>场景模板</h2>
      <div class="toolbar-actions">
        <el-input v-model="keyword" clearable placeholder="搜索场景、交易或表名" aria-label="搜索场景" class="search" />
        <el-button type="primary" :disabled="disabled || !templates.length" @click="editScene()">新增模板</el-button>
      </div>
    </div>
    <el-table v-loading="busy" :data="visibleScenes" row-key="id" border stripe
      :empty-text="keyword ? '没有符合条件的场景' : '暂无场景模板，可在交易列表中将已配置的交易存为模板'">
      <el-table-column type="expand">
        <template #default="{ row }: { row: GenerationScene }">
          <div class="scene-content">
            <div>{{ row.description || "暂无场景说明" }}</div>
            <div>来源交易 {{ row.config.transactionCode }} · {{ row.config.name }}　每批 {{ row.config.batchSize }} 条主表记录</div>
            <div v-for="field in row.config.sharedFields" :key="field.rule.column">共享字段　{{ ruleText(field.rule) }}</div>
            <div v-for="(table, i) in row.config.tables" :key="i" class="scene-table">
              <strong>{{ table.name }}</strong> · 数据源 {{ table.databaseId }} ·
              {{ table.count || (i === 0 && row.config.count) ? "主表 " + (table.count ?? row.config.count) + " 条" : "关联表" }}
              <div>取样　<code>{{ table.query }}</code></div>
              <div v-for="rule in table.rules" :key="rule.column">{{ rule.primaryKey ? "主键" : "字段" }}　{{ ruleText(rule) }}</div>
              <div v-for="link in table.links" :key="link.column">关联　{{ link.column }} → {{ link.parentTable }}.{{ link.parentColumn }}{{ link.parentDatabaseId ? "（数据源 " + link.parentDatabaseId + "）" : "" }}</div>
            </div>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="name" label="场景名称" min-width="155" show-overflow-tooltip />
      <el-table-column prop="description" label="场景说明" min-width="170" show-overflow-tooltip />
      <el-table-column label="样本表" min-width="150" show-overflow-tooltip>
        <template #default="{ row }: { row: GenerationScene }">{{ row.config.tables.map(table => table.name).join("、") }}</template>
      </el-table-column>
      <el-table-column label="更新时间" width="184">
        <template #default="{ row }">{{ new Date(row.updatedAt).toLocaleString("zh-CN", { hour12: false }) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="254" fixed="right">
        <template #default="{ row }">
          <el-button type="primary" link :disabled="disabled" @click="beginImport({version: 1, configs: [row.config]}, row.name)">使用模板</el-button>
          <el-button type="primary" link :disabled="disabled" @click="editScene(undefined, row)">编辑</el-button>
          <el-button type="primary" link :disabled="disabled" @click="download(row)">导出</el-button>
          <el-button type="danger" link :disabled="disabled" @click="removeScene(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
  </template>

  <el-dialog :model-value="!!editor" :title="editor?.id ? '编辑场景模板' : '存为场景模板'" width="min(540px, 94vw)"
    :close-on-click-modal="false" @close="editor = undefined">
    <el-form v-if="editor" label-position="top" :disabled="busy" @submit.prevent>
      <el-form-item label="场景名称" required>
        <el-input v-model="editor.name" maxlength="120" placeholder="例如 企业客户开户与工作流" />
      </el-form-item>
      <el-form-item :label="editor.id ? '更新配置（可选）' : '来源交易'" :required="!editor.id">
        <el-select v-model="editor.templateId" filterable clearable :placeholder="editor.id ? '不选择则保留原配置' : '选择已保存的交易'">
          <el-option v-for="item in templates" :key="item.id" :value="item.id"
            :label="(item.config.transactionCode || '未编码') + ' · ' + item.config.name" />
        </el-select>
      </el-form-item>
      <el-form-item label="场景说明">
        <el-input v-model="editor.description" type="textarea" :rows="3" maxlength="1000" show-word-limit
          placeholder="说明适用范围、关联关系和使用前需要调整的参数" />
      </el-form-item>
      <div class="catalog-note">仅当前项目可见。保存后，来源交易的修改不会同步到模板。</div>
    </el-form>
    <template #footer>
      <el-button :disabled="busy" @click="editor = undefined">取消</el-button>
      <el-button type="primary" :loading="busy" @click="saveScene">保存模板</el-button>
    </template>
  </el-dialog>

  <el-dialog :model-value="!!archive" :title="sceneName ? '使用模板 · ' + sceneName : '导入交易配置'" width="min(760px, 94vw)"
    :close-on-click-modal="false" @close="archive = undefined">
    <div v-if="archive" class="import-panel">
      <div class="catalog-note">仅新增交易配置，不覆盖已有交易，也不会执行造数。请核对取样条件及字段值。</div>
      <el-table :data="archive.configs" size="small" max-height="260" border>
        <el-table-column type="expand">
          <template #default="{ row }">
            <div v-for="(table, i) in row.tables" :key="i" class="sample-line">
              数据源 {{ table.databaseId ?? row.databaseId }} · <strong>{{ table.name }}</strong>　<code>{{ table.query }}</code>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="交易编码" min-width="140">
          <template #default="{ row }"><el-input v-model="row.transactionCode" maxlength="120" aria-label="目标交易编码" placeholder="输入新编码" /></template>
        </el-table-column>
        <el-table-column label="交易名称" min-width="160">
          <template #default="{ row }"><el-input v-model="row.name" maxlength="120" aria-label="目标交易名称" /></template>
        </el-table-column>
        <el-table-column label="样本表数" width="105"><template #default="{ row }">{{ row.tables.length }}</template></el-table-column>
      </el-table>
      <div v-if="conflicts.size" class="catalog-error">交易编码重复，请修改 {{ [...conflicts].join("、") }}</div>
      <strong>绑定当前项目的数据源</strong>
      <div v-if="!activeSources.length" class="catalog-error">请先在项目管理中配置并启用业务数据源。</div>
      <div v-for="slot in slots" :key="slot.id" class="binding">
        <div>数据源 {{ slot.id }}<div class="catalog-note">{{ slot.label }}</div></div>
        <el-select v-model="bindings[slot.id]" filterable :aria-label="'目标数据源 ' + slot.id" placeholder="选择目标数据源">
          <el-option v-for="db in activeSources" :key="db.id" :label="db.name + ' · ' + db.databaseType" :value="db.id" />
        </el-select>
      </div>
      <el-alert v-if="importError" :title="importError" type="error" :closable="false" />
    </div>
    <template #footer>
      <el-button :disabled="busy" @click="archive = undefined">取消</el-button>
      <el-button type="primary" :loading="busy" :disabled="!activeSources.length || !!conflicts.size" @click="importConfigs">
        {{ sceneName ? "创建交易" : "确认导入" }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.catalog-header, .catalog-header .toolbar-actions { flex-wrap: wrap; gap: 10px; }
.search { width: 250px; }
.scene-content, .sample-line { padding: 8px 24px; line-height: 1.85; overflow-wrap: anywhere; white-space: pre-wrap; }
.scene-table { border-top: 1px solid var(--el-border-color-lighter); margin-top: 8px; padding-top: 8px; }
.catalog-note { color: var(--el-text-color-secondary); font-size: 13px; }
.catalog-error { color: var(--el-color-danger); }
.import-panel { display: grid; grid-template-columns: minmax(0, 1fr); gap: 14px; max-height: 62vh; overflow: auto; }
.binding { display: grid; grid-template-columns: minmax(0, 1fr) minmax(160px, 42%); gap: 12px; align-items: center; overflow-wrap: anywhere; }
</style>
