<script setup lang="ts">
import { isAxiosError } from "axios";
import { ElMessage, ElMessageBox } from "element-plus";
import { computed, onMounted, ref } from "vue";
import { useRouter } from "vue-router";
import type { BusinessDatabase } from "../api/businessDatabases";
import {
  caseFolderTree, deleteCaseFolder, listCaseFolders, saveCaseFolder, type CaseFolder, type FolderNode,
  deleteGenerationScene, exportGenerationTemplates, importGenerationTemplates, listGenerationScenes, saveTemplateAsCase,
  type GenerationArchive, type GenerationRule, type GenerationScene, type GenerationSpec, type GenerationTemplate,
} from "../api/dataGeneration";

const router = useRouter();
const props = withDefaults(defineProps<{
  projectId?: number;
  templates?: GenerationTemplate[];
  sources?: BusinessDatabase[];
  scenes: boolean;
  disabled: boolean;
}>(), { templates: () => [], sources: () => [] });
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
const folders = ref<CaseFolder[]>([]);
const folderId = ref(0);
const picker = ref(false);
const folderEditor = ref<{ id?: number; parentId?: number; name: string }>();
const currentFolder = computed(() => folders.value.find((item) => item.id === folderId.value));

const folderTree = computed(() => caseFolderTree(folders.value));
const parentTree = computed(() => caseFolderTree(folders.value, folderEditor.value?.id));
const browserTree = computed(() => [
  { value: 0, label: "全部案例" }, { value: -1, label: "未分类" }, ...folderTree.value,
]);
const paths = computed(() => {
  const results = new Map<number, string>();
  function visit(nodes: FolderNode[], path: string) {
    for (const item of nodes) {
      const label = path + item.label;
      results.set(item.value, label);
      visit(item.children, label + " / ");
    }
  }
  visit(folderTree.value, "");
  return results;
});
const visibleScenes = computed(() => {
  const search = keyword.value.trim().toLowerCase();
  const parents = new Map(folders.value.map((folder) => [folder.id, folder.parentId]));
  return library.value.filter((scene) => {
    if (folderId.value === -1 && scene.folderId != null) return false;
    if (folderId.value > 0) {
      let id = scene.folderId;
      while (id && id !== folderId.value) id = parents.get(id) ?? null;
      if (!id) return false;
    }
    return [scene.name, scene.description, scene.config.transactionCode, scene.config.name,
      ...scene.config.tables.map((table) => table.name)].join(" ").toLowerCase().includes(search);
  });
});

async function loadLibrary() {
  busy.value = true;
  try {
    [folders.value, library.value] = await Promise.all([listCaseFolders(), listGenerationScenes()]);
    return true;
  } catch (error) {
    ElMessage.error(message(error, "读取案例库失败"));
    return false;
  } finally {
    busy.value = false;
  }
}

async function openPicker() {
  keyword.value = "";
  folderId.value = 0;
  if (await loadLibrary()) picker.value = true;
}

function useScene(scene: GenerationScene) {
  picker.value = false;
  beginImport({ version: 1, configs: [scene.config] }, scene.name);
}

function editFolder(item?: CaseFolder) {
  folderEditor.value = item ? { id: item.id, parentId: item.parentId ?? undefined, name: item.name }
    : { parentId: currentFolder.value?.id, name: "" };
}

async function saveFolder() {
  const draft = folderEditor.value;
  if (!draft?.name.trim()) return ElMessage.warning("请填写目录名称");
  busy.value = true;
  try {
    const result = await saveCaseFolder({ ...draft, parentId: draft.parentId ?? null, name: draft.name.trim() });
    folders.value = [...folders.value.filter((item) => item.id !== result.id), result]
      .sort((a, b) => a.name.localeCompare(b.name, "zh-CN"));
    folderId.value = result.id;
    folderEditor.value = undefined;
    ElMessage.success("已保存案例目录");
  } catch (error) {
    ElMessage.error(message(error, "保存目录失败"));
  } finally {
    busy.value = false;
  }
}

async function removeFolder() {
  const folder = currentFolder.value;
  if (!folder) return;
  try {
    await ElMessageBox.confirm("删除全局目录「" + folder.name + "」？仅可删除空目录。", "删除目录", { type: "warning" });
  } catch {
    return;
  }
  busy.value = true;
  try {
    await deleteCaseFolder(folder.id);
    folders.value = folders.value.filter((item) => item.id !== folder.id);
    folderId.value = folder.parentId ?? 0;
    ElMessage.success("目录已删除");
  } catch (error) {
    ElMessage.error(message(error, "删除目录失败"));
  } finally {
    busy.value = false;
  }
}

function openCase(id: number | "new") {
  const folderId = id === "new" ? currentFolder.value?.id : undefined;
  void router.push({ name: "generation-case-detail", params: { templateId: id }, query: { folderId } });
}

function message(error: unknown, fallback: string) {
  return isAxiosError(error) ? error.response?.data?.message || fallback : fallback;
}

function sourceNames(config: GenerationSpec) {
  return [...new Set(config.tables.map((table) => table.databaseId ?? config.databaseId))]
    .map((id) => props.sources.find((source) => source.id === id)?.name ?? "已删除").join("、");
}

const editor = ref<{ folderId?: number; templateId: number; name: string; description: string }>();
async function editScene(template: GenerationTemplate) {
  busy.value = true;
  try {
    folders.value = await listCaseFolders();
    editor.value = { templateId: template.id, name: template.config.name, description: "" };
  } catch (error) {
    ElMessage.error(message(error, "读取案例目录失败"));
  } finally {
    busy.value = false;
  }
}

async function saveScene() {
  const draft = editor.value;
  if (!props.projectId) return;
  if (!draft?.name.trim()) return ElMessage.warning("请填写案例名称");
  busy.value = true;
  try {
    await saveTemplateAsCase(props.projectId, {
      name: draft.name.trim(), description: draft.description.trim(), templateId: draft.templateId, folderId: draft.folderId ?? null,
    });
    editor.value = undefined;
    ElMessage.success("已保存到全局案例库");
  } catch (error) {
    ElMessage.error(message(error, "保存案例失败"));
  } finally {
    busy.value = false;
  }
}

async function removeScene(scene: GenerationScene) {
  try {
    await ElMessageBox.confirm("删除全局案例「" + scene.name + "」？已创建的交易配置会保留。", "删除案例", { type: "warning" });
  } catch {
    return;
  }
  busy.value = true;
  try {
    await deleteGenerationScene(scene.id);
    library.value = library.value.filter((item) => item.id !== scene.id);
    ElMessage.success("已删除案例");
  } catch (error) {
    ElMessage.error(message(error, "删除案例失败"));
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
      : await exportGenerationTemplates(props.projectId!, rows.map((row) => row.id));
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
  if (!archive.value || !props.projectId) return;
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

onMounted(() => {
  if (props.scenes) void loadLibrary();
});
</script>

<template>
  <template v-if="!scenes">
    <div class="block-toolbar catalog-header">
      <h2>交易列表</h2>
      <div class="toolbar-actions">
        <el-button :disabled="disabled" @click="openPicker">引用案例</el-button>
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
          <el-button type="primary" link :disabled="disabled" @click="editScene(row)">存为案例</el-button>
          <el-button type="danger" link :disabled="disabled" @click="emit('remove', row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
  </template>

  <div v-else class="case-layout">
    <aside class="case-folders">
      <div class="folder-header">
        <strong>案例目录</strong>
        <el-button type="primary" link :disabled="disabled" @click="editFolder()">新增目录</el-button>
      </div>
      <el-tree :data="browserTree" node-key="value" :current-node-key="folderId" highlight-current
        default-expand-all :expand-on-click-node="false" @node-click="folderId = $event.value">
        <template #default="{ data }"><span class="folder-name" :title="data.label">{{ data.label }}</span></template>
      </el-tree>
      <div v-if="currentFolder" class="folder-actions">
        <el-button link type="primary" :disabled="disabled" @click="editFolder(currentFolder)">编辑目录</el-button>
        <el-button link type="danger" :disabled="disabled" @click="removeFolder">删除目录</el-button>
      </div>
    </aside>
    <div class="case-list">
      <div class="block-toolbar catalog-header">
        <h2>{{ currentFolder?.name || (folderId === -1 ? "未分类" : "全部案例") }} <small>{{ visibleScenes.length }}</small></h2>
        <div class="toolbar-actions">
          <el-input v-model="keyword" clearable placeholder="搜索案例、交易或表名" aria-label="搜索案例" class="search" />
          <el-button type="primary" :disabled="disabled" @click="openCase('new')">新增案例</el-button>
        </div>
      </div>
      <p class="catalog-note">案例全系统可见、可编辑。在「数据配置」中引用案例后，生成的交易配置独立保存。</p>
      <el-table v-loading="busy" :data="visibleScenes" row-key="id" border stripe
        :empty-text="keyword ? '没有符合条件的案例' : '暂无案例，点击「新增案例」开始配置'">
        <el-table-column type="expand">
          <template #default="{ row }: { row: GenerationScene }">
            <div class="scene-content">
              <div>{{ row.description || "暂无案例说明" }}</div>
              <div>交易 {{ row.config.name }}　每批 {{ row.config.batchSize }} 条主表记录</div>
              <div v-for="field in row.config.sharedFields" :key="field.rule.column">共享字段　{{ ruleText(field.rule) }}</div>
              <div v-for="(table, i) in row.config.tables" :key="i" class="scene-table">
                <strong>{{ table.name }}</strong> · 数据源 {{ table.databaseId ?? row.config.databaseId }} ·
                {{ table.count || (i === 0 && row.config.count) ? "主表 " + (table.count ?? row.config.count) + " 条" : "关联表" }}
                <div>取样　<code>{{ table.query }}</code></div>
                <div v-for="rule in table.rules" :key="rule.column">{{ rule.primaryKey ? "主键" : "字段" }}　{{ ruleText(rule) }}</div>
                <div v-for="link in table.links" :key="link.column">关联　{{ link.column }} → {{ link.parentTable }}.{{ link.parentColumn }}{{ link.parentDatabaseId ? "（数据源 " + link.parentDatabaseId + "）" : "" }}</div>
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="案例名称" min-width="180">
          <template #default="{ row }">
            <strong>{{ row.name }}</strong>
            <div class="catalog-note folder-path" :title="paths.get(row.folderId)">{{ paths.get(row.folderId) || "未分类" }}</div>
          </template>
        </el-table-column>
        <el-table-column label="案例说明" prop="description" min-width="130" show-overflow-tooltip />
        <el-table-column label="更新时间" width="180">
          <template #default="{ row }">{{ new Date(row.updatedAt).toLocaleString("zh-CN", { hour12: false }) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="172" fixed="right">
          <template #default="{ row }">
            <el-button type="primary" link :disabled="disabled" @click="openCase(row.id)">编辑</el-button>
            <el-button type="primary" link :disabled="disabled" @click="download(row)">导出</el-button>
            <el-button type="danger" link :disabled="disabled" @click="removeScene(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>
  </div>

  <el-dialog v-model="picker" title="引用案例" width="min(860px, 94vw)" :close-on-click-modal="false">
    <div class="picker-filters">
      <el-tree-select v-model="folderId" :data="browserTree" check-strictly filterable default-expand-all
        placeholder="选择目录" aria-label="选择案例目录" />
      <el-input v-model="keyword" clearable placeholder="搜索案例、交易或表名" aria-label="搜索案例" />
    </div>
    <el-table :data="visibleScenes" border max-height="420" row-key="id" empty-text="当前目录没有匹配的案例">
      <el-table-column type="expand">
        <template #default="{ row }">
          <div v-for="table in row.config.tables" :key="table.name + table.databaseId" class="sample-line">
            数据源 {{ table.databaseId ?? row.config.databaseId }} · <strong>{{ table.name }}</strong>　<code>{{ table.query }}</code>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="案例名称" min-width="170">
        <template #default="{ row }">
          <strong>{{ row.name }}</strong>
          <div class="catalog-note folder-path" :title="paths.get(row.folderId)">{{ paths.get(row.folderId) || "未分类" }}</div>
        </template>
      </el-table-column>
      <el-table-column label="案例说明" prop="description" min-width="160" show-overflow-tooltip />
      <el-table-column label="交易名称" min-width="140" show-overflow-tooltip>
        <template #default="{ row }">{{ row.config.name }}</template>
      </el-table-column>
      <el-table-column label="操作" width="94" fixed="right">
        <template #default="{ row }"><el-button type="primary" link @click="useScene(row)">引用</el-button></template>
      </el-table-column>
    </el-table>
  </el-dialog>

  <el-dialog :model-value="!!folderEditor" :title="folderEditor?.id ? '编辑目录' : '新增目录'" width="min(455px, 94vw)"
    :close-on-click-modal="false" @close="folderEditor = undefined">
    <el-form v-if="folderEditor" label-position="top" :disabled="busy" @submit.prevent="saveFolder">
      <el-form-item label="上级目录">
        <el-tree-select v-model="folderEditor.parentId" :data="parentTree" filterable check-strictly default-expand-all
          clearable placeholder="顶级目录" aria-label="上级目录" />
      </el-form-item>
      <el-form-item label="目录名称" required>
        <el-input v-model="folderEditor.name" maxlength="120" aria-label="目录名称" placeholder="例如 企业客户" />
      </el-form-item>
      <div class="catalog-note">目录对全系统生效。清空上级目录可移到顶层。</div>
    </el-form>
    <template #footer>
      <el-button :disabled="busy" @click="folderEditor = undefined">取消</el-button>
      <el-button type="primary" :loading="busy" @click="saveFolder">保存目录</el-button>
    </template>
  </el-dialog>

  <el-dialog :model-value="!!editor" title="存为案例" width="min(540px, 94vw)"
    :close-on-click-modal="false" @close="editor = undefined">
    <el-form v-if="editor" label-position="top" :disabled="busy" @submit.prevent>
      <el-form-item label="案例名称" required>
        <el-input v-model="editor.name" maxlength="120" placeholder="例如 企业客户开户与工作流" />
      </el-form-item>
      <el-form-item label="案例目录">
        <el-tree-select v-model="editor.folderId" :data="folderTree" filterable clearable check-strictly default-expand-all
          placeholder="未分类" aria-label="案例目录" />
      </el-form-item>
      <el-form-item label="案例说明">
        <el-input v-model="editor.description" type="textarea" :rows="3" maxlength="1000" show-word-limit
          placeholder="说明适用范围、关联关系和使用前需要调整的参数" />
      </el-form-item>
      <div class="catalog-note">全系统可见。发布前请检查取样条件和固定值是否含敏感信息。来源交易的修改不会同步到案例。</div>
    </el-form>
    <template #footer>
      <el-button :disabled="busy" @click="editor = undefined">取消</el-button>
      <el-button type="primary" :loading="busy" @click="saveScene">保存案例</el-button>
    </template>
  </el-dialog>

  <el-dialog :model-value="!!archive" :title="sceneName ? '引用案例 · ' + sceneName : '导入交易配置'" width="min(760px, 94vw)"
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
.case-layout { display: grid; grid-template-columns: clamp(190px, 19vw, 250px) minmax(0, 1fr); gap: 20px; }
.case-folders { border-right: 1px solid var(--el-border-color); padding-right: 14px; min-width: 0; }
.folder-header, .folder-actions { display: flex; justify-content: space-between; align-items: center; min-height: 40px; margin-bottom: 8px; }
.folder-actions { margin-top: 12px; border-top: 1px solid var(--el-border-color-lighter); }
.case-folders :deep(.el-tree-node__content) { min-height: 34px; border-radius: 5px; }
.folder-name, .folder-path { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.case-list { min-width: 0; }
.case-list h2 { overflow-wrap: anywhere; }
.case-list h2 small { color: var(--el-text-color-secondary); font-size: 14px; }
.case-list .block-toolbar { margin-bottom: 8px; }
.picker-filters { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 12px; margin-bottom: 14px; }
@media (max-width: 950px) {
  .case-layout { grid-template-columns: minmax(0, 1fr); }
  .case-folders { max-height: 270px; overflow: auto; border-right: none; padding: 0; }
}
.catalog-header, .catalog-header .toolbar-actions { flex-wrap: wrap; gap: 10px; }
.search { width: 250px; }
.scene-content, .sample-line { padding: 8px 24px; line-height: 1.85; overflow-wrap: anywhere; white-space: pre-wrap; }
.scene-table { border-top: 1px solid var(--el-border-color-lighter); margin-top: 8px; padding-top: 8px; }
.catalog-note { color: var(--el-text-color-secondary); font-size: 13px; }
.catalog-error { color: var(--el-color-danger); }
.import-panel { display: grid; grid-template-columns: minmax(0, 1fr); gap: 14px; max-height: 62vh; overflow: auto; }
.binding { display: grid; grid-template-columns: minmax(0, 1fr) minmax(160px, 42%); gap: 12px; align-items: center; overflow-wrap: anywhere; }
</style>
