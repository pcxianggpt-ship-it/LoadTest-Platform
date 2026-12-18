<script setup lang="ts">
import { isAxiosError } from "axios";
import { ElMessage, ElMessageBox, type FormInstance, type FormItemRule } from "element-plus";
import { computed, h, nextTick, onMounted, onUnmounted, reactive, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { listBusinessDatabases, type BusinessDatabase } from "../api/businessDatabases";
import {
  caseFolderTree, getGenerationScene, listCaseFolders, saveGenerationScene, type CaseFolder,
  controlGenerationJob, deleteGenerationTemplate, inspectGeneration, listGenerationJobs,
  listGenerationTemplates, previewGeneration, saveGenerationTemplate, startGeneration,
  type GenerationDeletion, type GenerationInspection, type GenerationJob, type GenerationPreview, type GenerationRule,
  type GenerationSpec, type GenerationTable, type GenerationTemplate,
} from "../api/dataGeneration";
import { listProjects, type Project } from "../api/projects";
import GenerationCatalog from "../components/GenerationCatalog.vue";
import ParameterData from "../components/ParameterData.vue";
import GenerationRules, { enumValues, sequenceRule, type DraftRule } from "../components/GenerationRules.vue";
import { resolveProjectId, setCurrentProjectId } from "../stores/currentProject";

type DraftTable = Omit<GenerationTable, "databaseId" | "rules" | "links"> & {
  uid: number;
  keyRules: DraftRule[];
  rules: DraftRule[];
  links: { column: string; parentUid?: number; parentColumn: string }[];
};
type DraftGroup = {
  databaseId?: number;
  tables: DraftTable[];
  previousSources?: string;
};
let nextUid = 1;
const selectedTabs = ref<Record<number, number>>({});
const collapsed = reactive(new Set<number>());
const statusLabels: Record<GenerationJob["status"], string> = {
  queued: "排队中", running: "运行中", committing: "提交中", paused: "已暂停",
  success: "已完成", failed: "失败", uncertain: "待核对",
};
const route = useRoute();
const router = useRouter();
const detailId = computed(() => String(route.params.templateId ?? ""));
const projects = ref<Project[]>([]);
const projectId = ref<number>();
const sources = ref<BusinessDatabase[]>([]);
const templates = ref<GenerationTemplate[]>([]);
const jobs = ref<GenerationJob[]>([]);
const activeTab = ref("config");
const isLibrary = computed(() => route.path.startsWith("/tools/cases"));
const caseFolders = ref<CaseFolder[]>([]);
const folderTree = computed(() => caseFolderTree(caseFolders.value));
const caseInfo = reactive({ name: "", description: "", folderId: undefined as number | undefined });
const isParameters = computed(() => route.name === "parameter-files");
const editingTemplateId = ref<number>();
const inspection = ref<GenerationInspection[]>([]);
const preview = ref<GenerationPreview>();
const writeMode = ref("全部表");
const selectedTables = ref<string[]>([]);
const busy = ref("");
const runningAction = ref<number>();
const loading = ref(false);
const errorText = ref("");
const loadError = ref("");
const detailsForm = ref<FormInstance>();
let timer: number | undefined;
let refreshingJobs = false;

const requiredText = (message: string): FormItemRule => ({ required: true, whitespace: true, message, trigger: ["blur", "change"] });
const ruleValidation = {
  linkColumn: [requiredText("请填写当前表字段")],
  parentTable: [{ required: true, type: "number", message: "请选择父表", trigger: "change" }],
  parentColumn: [requiredText("请填写父表字段")],
} satisfies Record<string, FormItemRule[]>;

const activeSources = computed(() => sources.value.filter((source) => source.status === "active"));
const sourcesById = computed(() => new Map(sources.value.map((source) => [source.id, source.name])));
const detailMissing = computed(() => !!loadError.value || (detailId.value !== "new" && !editingTemplateId.value && !loading.value));
const pageTitle = computed(() => {
  if (isLibrary.value) return detailId.value === "new" ? "新增案例" : detailId.value ? "编辑案例" : "案例库";
  if (isParameters.value) return "参数化文件";
  return detailId.value === "new" ? "新增交易造数配置" : detailId.value ? "交易造数详情" : "数据配置";
});
const DEFAULT_BATCH_SIZE = 2000;
const form = reactive({
  name: "",
  transactionCode: "",
  batchSize: DEFAULT_BATCH_SIZE,
  groups: [] as DraftGroup[],
  sharedFields: [] as DraftRule[],
});
const dbLink = computed(() => ({ path: "/projects/" + projectId.value, query: { section: "business" } }));
const countFormat = new Intl.NumberFormat("zh-CN");

const tableCount = computed(() => form.groups.reduce((sum, group) => sum + group.tables.length, 0));
const mainTables = computed(() => form.groups.map((group) => group.tables[0]));

const writeOptions = computed(() => form.groups.flatMap((group) => group.tables.map((table) => ({
  value: [group.databaseId, table.uid, table.name.trim()].join("/"),
  label: (sourcesById.value.get(group.databaseId ?? 0) ?? "未选数据源") + " · " + (table.name.trim() || "未命名表"),
}))));

function newTable(): DraftTable {
  return { uid: nextUid++, name: "", query: "", keyRules: [], rules: [], links: [] };
}

function newGroup(): DraftGroup {
  const databaseId = isLibrary.value ? 1 : activeSources.value.length === 1 ? activeSources.value[0].id : undefined;
  return { databaseId, tables: [{ ...newTable(), count: 100 }] };
}

function selectTable(group: DraftGroup, index: number) {
  collapsed.delete(group.tables[0].uid);
  selectedTabs.value[group.tables[0].uid] = group.tables[index].uid;
}

function toggleGroup(uid: number) {
  if (collapsed.has(uid)) collapsed.delete(uid);
  else collapsed.add(uid);
}

function showGroup(group: DraftGroup, index = 0) {
  selectTable(group, index);
  void nextTick(() => document.getElementById("group-" + group.tables[0].uid)?.scrollIntoView({ block: "start" }));
}

function addGroup() {
  const group = newGroup();
  form.groups.push(group);
  showGroup(group);
}

function addRelated(group: DraftGroup) {
  group.tables.push(newTable());
  selectTable(group, group.tables.length - 1);
}

async function removeGroup(group: DraftGroup) {
  if (form.groups.length <= 1) return;
  const main = group.tables[0];
  try {
    await ElMessageBox.confirm("将移除主表「" + (main.name || "未命名") + "」和组内 " + (group.tables.length - 1)
      + " 张关联表的配置。", "移除分组", { type: "warning", confirmButtonText: "移除分组", cancelButtonText: "取消" });
  } catch {
    return;
  }
  form.groups = form.groups.filter((item) => item !== group);
  delete selectedTabs.value[main.uid];
  collapsed.delete(main.uid);
  clearParent(main.uid);
}

function removeRelated(group: DraftGroup, index: number) {
  const [removed] = group.tables.splice(index, 1);
  clearParent(removed.uid);
  selectTable(group, Math.min(index, group.tables.length - 1));
}

function clearParent(uid: number) {
  for (const group of form.groups) {
    for (const table of group.tables) {
      for (const link of table.links) {
        if (link.parentUid === uid) link.parentUid = undefined;
      }
    }
  }
}

function databaseNames(spec: GenerationSpec) {
  return [...new Set(spec.tables.map((table) => table.databaseId ?? spec.databaseId))]
    .map((id) => sourcesById.value.get(id!) ?? "已删除");
}

function groupFor(uid?: number) {
  return form.groups.find((group) => group.tables.some((table) => table.uid === uid));
}

function parentFor(uid?: number) {
  return groupFor(uid)?.tables.find((table) => table.uid === uid);
}

function parentOptions(group: DraftGroup, index: number) {
  const candidates = index === 0 ? mainTables.value : group.tables;
  return candidates.filter((table) => table.uid !== group.tables[index].uid && table.name.trim());
}

function parentLabel(parent: DraftTable) {
  const id = groupFor(parent.uid)?.databaseId;
  return parent.name + " · " + (id ? sourceLabel(id) : "未选择数据源");
}

function sourceLabel(id: number) {
  return isLibrary.value ? "数据源 " + id : sourcesById.value.get(id) ?? "已删除";
}

function draftRule(rule: GenerationRule): DraftRule {
  return {
    columns: [rule.column, ...(rule.additionalColumns ?? [])],
    kind: rule.kind, prefix: rule.prefix, digits: rule.digits || 8, enumText: rule.values?.join(", "),
  };
}

function rulePayload(rule: DraftRule, primaryKey = false): GenerationRule {
  const [column, ...additionalColumns] = rule.columns.map((name) => name.trim());
  return {
    column, additionalColumns, primaryKey,
    kind: rule.kind,
    ...(rule.kind === "sequence" ? { prefix: rule.prefix?.trim(), digits: rule.digits } : {}),
    ...(rule.kind === "enum" ? { values: enumValues(rule.enumText) } : {}),
  };
}

function sampleCondition(table: GenerationTable) {
  const sql = table.query.trim();
  const match = /^select\s+\*\s+from\s+([\w.$#]+)\s+where\s+([\s\S]+)$/i.exec(sql);
  return match && match[1].toLowerCase() === table.name.trim().toLowerCase()
    ? match[2].replace(/;$/, "") : sql;
}

function applyPrimaryKeys(table: DraftTable, keys: string[]) {
  if (!keys.length) return;
  const normalized = keys.map((key) => key.toLowerCase());
  const configured = table.rules;
  table.rules = [];
  for (const rule of configured) {
    const primary = rule.columns.filter((column) => normalized.includes(column.trim().toLowerCase()));
    const other = rule.columns.filter((column) => !primary.includes(column));
    if (primary.length) table.keyRules.push({ ...rule, columns: primary });
    if (other.length || !rule.columns.length) table.rules.push({ ...rule, columns: other });
  }
  const used = new Set([...table.keyRules.flatMap((rule) => rule.columns), ...table.links.map((link) => link.column)]
    .map((column) => column.trim().toLowerCase()));
  for (const key of keys) {
    if (!used.has(key.toLowerCase())) table.keyRules.push(sequenceRule([key]));
  }
}

function ruleConflict(rules: DraftRule[], reserved: string[] = []) {
  const used = new Set<string>();
  for (const name of [...reserved, ...rules.flatMap((rule) => rule.columns)]) {
    const key = name.trim().toLowerCase();
    if (!key) continue;
    if (used.has(key)) return name;
    used.add(key);
  }
}

function explain(error: unknown, fallback: string) {
  return isAxiosError(error) ? error.response?.data?.message || fallback : fallback;
}

async function refreshJobs(id: number, notify = false) {
  if (refreshingJobs) return;
  refreshingJobs = true;
  try {
    const data = await listGenerationJobs(id);
    if (projectId.value === id) jobs.value = data;
  } catch (error) {
    if (notify) ElMessage.error(explain(error, "生成记录加载失败"));
  } finally {
    refreshingJobs = false;
  }
}

function reset() {
  writeMode.value = "全部表";
  selectedTables.value = [];
  loadError.value = "";
  selectedTabs.value = {};
  collapsed.clear();
  detailsForm.value?.clearValidate();
  editingTemplateId.value = undefined;
  inspection.value = [];
  form.name = "";
  form.transactionCode = "";
  form.batchSize = DEFAULT_BATCH_SIZE;
  form.groups = [newGroup()];
  selectTable(form.groups[0], 0);
  form.sharedFields = [];
}

async function loadProject(id?: number) {
  const parametersOnly = isParameters.value;
  sources.value = [];
  templates.value = [];
  jobs.value = [];
  reset();
  if (!id) return;
  setCurrentProjectId(id);
  loading.value = true;
  try {
    const [sourceList, templateList, jobList] = await Promise.all([
      listBusinessDatabases(id),
      parametersOnly ? [] : listGenerationTemplates(id),
      parametersOnly ? [] : listGenerationJobs(id),
    ]);
    if (projectId.value !== id || parametersOnly !== isParameters.value) return;
    sources.value = sourceList;
    templates.value = templateList;
    jobs.value = jobList;
    loadDetail();
  } catch (error) {
    if (projectId.value === id && parametersOnly === isParameters.value) {
      ElMessage.error(explain(error, parametersOnly ? "加载业务数据源失败" : "项目造数配置加载失败"));
    }
  } finally {
    if (projectId.value === id && parametersOnly === isParameters.value) loading.value = false;
  }
}

async function loadCase() {
  loading.value = true;
  reset();
  try {
    const [folders, scene] = await Promise.all([
      listCaseFolders(), detailId.value === "new" ? undefined : getGenerationScene(Number(detailId.value)),
    ]);
    caseFolders.value = folders;
    caseInfo.folderId = folders.find((item) => item.id === (scene ? scene.folderId : Number(route.query.folderId)))?.id;
    if (scene) {
      caseInfo.name = scene.name;
      caseInfo.description = scene.description;
      populateForm(scene);
      if (form.name === scene.name) form.name = "";
    }
  } catch (error) {
    loadError.value = explain(error, "加载案例失败");
  } finally {
    loading.value = false;
  }
}

function loadDetail() {
  reset();
  const template = templates.value.find((item) => String(item.id) === detailId.value);
  if (template) populateForm(template);
}

function populateForm(template: GenerationTemplate) {
  editingTemplateId.value = template.id;
  const config = template.config;
  form.name = config.name;
  form.transactionCode = config.transactionCode ?? "";
  form.batchSize = config.batchSize;
  form.sharedFields = (config.sharedFields ?? []).map((entry) => draftRule(entry.rule));
  const ids = config.tables.map(() => nextUid++);
  const databaseIds = config.tables.map((table) => table.databaseId ?? config.databaseId);
  const tables: DraftTable[] = config.tables.map((table, index) => ({
    uid: ids[index],
    name: table.name,
    query: sampleCondition(table),
    count: table.count ?? (index === 0 ? config.count ?? undefined : undefined),
    keyRules: (table.rules ?? []).filter((rule) => rule.primaryKey).map(draftRule),
    rules: (table.rules ?? []).filter((rule) => !rule.primaryKey).map(draftRule),
    links: (table.links ?? []).map((link) => {
      const parent = config.tables.findIndex((item, i) => item.name.trim().toLowerCase() === link.parentTable.trim().toLowerCase()
        && (!link.parentDatabaseId || databaseIds[i] === link.parentDatabaseId));
      return { column: link.column, parentColumn: link.parentColumn, parentUid: ids[parent] };
    }),
  }));
  const groups: DraftGroup[] = tables.filter((table) => table.count != null).map((main) => ({ tables: [main] }));
  if (!groups.length) {
    editingTemplateId.value = undefined;
    loadError.value = "当前配置缺少主表";
    return;
  }
  for (const table of tables) {
    if (table.count != null) continue;
    let parent: DraftTable | undefined = table;
    const visited = new Set<number>();
    while (parent && parent.count == null && !visited.has(parent.uid)) {
      visited.add(parent.uid);
      parent = tables[ids.indexOf(parent.links[0]?.parentUid ?? -1)];
    }
    const group = groups.find((item) => item.tables[0] === parent);
    if (!group) {
      editingTemplateId.value = undefined;
      loadError.value = "无法确定 " + table.name + " 所属的主表，请检查父表关联";
      return;
    }
    group.tables.push(table);
  }
  for (const group of groups) {
    const sources = group.tables.map((table) => databaseIds[ids.indexOf(table.uid)]);
    if (new Set(sources).size === 1) {
      group.databaseId = sources[0];
    } else {
      group.previousSources = group.tables.map((table, i) => table.name + "（" + sourceLabel(sources[i]!) + "）").join("、");
    }
  }
  form.groups = groups;
  for (const group of groups) selectTable(group, 0);
}

function payload(forInspection = false): GenerationSpec | undefined {
  const name = form.name.trim() || (isLibrary.value ? caseInfo.name.trim() : "");
  const transactionCode = form.transactionCode.trim();
  if (!isLibrary.value && !projectId.value) return;
  if (!isLibrary.value && !forInspection && (!name || !transactionCode)) {
    ElMessage.warning("请填写交易编码和交易名称");
    return;
  }
  if (!Number.isInteger(form.batchSize) || form.batchSize < 1 || form.batchSize > 10000) {
    ElMessage.warning("每批主表记录数应为 1 至 10000");
    return;
  }
  const sharedConflict = !forInspection && ruleConflict(form.sharedFields);
  if (sharedConflict) {
    ElMessage.warning("共享字段 " + sharedConflict + " 配置重复");
    return;
  }
  for (const [groupIndex, group] of form.groups.entries()) {
    const label = "第 " + (groupIndex + 1) + " 组";
    const validSource = isLibrary.value
      ? Number.isSafeInteger(group.databaseId) && (group.databaseId ?? 0) > 0
      : activeSources.value.some((source) => source.id === group.databaseId);
    if (!validSource) {
      showGroup(group);
      ElMessage.warning("请为" + label + (isLibrary.value ? "填写有效的数据源编号" : "选择已启用的数据源"));
      return;
    }
    for (const [index, table] of group.tables.entries()) {
      if (!table.name.trim() || !table.query.trim()) {
        showGroup(group, index);
        const field = !table.name.trim() ? "目标表名" : "取样条件";
        ElMessage.warning("请填写" + label + (index === 0 ? "主表" : "关联表 " + index) + " 的" + field);
        return;
      }
      if (forInspection) continue;
      const conflict = ruleConflict([...table.keyRules, ...table.rules], table.links.map((link) => link.column));
      if (conflict) {
        showGroup(group, index);
        ElMessage.warning(table.name + "." + conflict + " 重复配置，请检查主键、字段规则和关联");
        return;
      }
      if (index > 0 && !table.links.length) {
        showGroup(group, index);
        ElMessage.warning("请为关联表 " + table.name + " 添加父表关联");
        return;
      }
      if (index === 0 && (!Number.isSafeInteger(table.count) || (table.count ?? 0) < 1)) {
        showGroup(group);
        ElMessage.warning("请填写主表 " + table.name + " 的生成数量");
        return;
      }
    }
  }
  if (!forInspection && !Number.isSafeInteger(mainTables.value.reduce((sum, table) => sum + (table.count ?? 0), 0))) {
    ElMessage.warning("主表生成总量超出任务容量");
    return;
  }
  return {
    name: name || "取样",
    transactionCode,
    databaseId: form.groups[0].databaseId,
    batchSize: form.batchSize,
    tables: form.groups.flatMap((group) => group.tables.map((table, index) => ({
      databaseId: group.databaseId,
      name: table.name.trim(),
      query: table.query.trim(),
      count: !forInspection && index === 0 ? table.count : undefined,
      rules: forInspection ? [] : [
        ...table.keyRules.map((rule) => rulePayload(rule, true)),
        ...table.rules.map((rule) => rulePayload(rule)),
      ],
      links: forInspection ? [] : table.links.map((link) => ({
        column: link.column.trim(), parentTable: parentFor(link.parentUid)?.name.trim() ?? "",
        parentDatabaseId: groupFor(link.parentUid)?.databaseId, parentColumn: link.parentColumn.trim(),
      })),
    }))),
    sharedFields: forInspection ? [] : form.sharedFields.map((rule) => ({ rule: rulePayload(rule) })),
  };
}

async function validatedConfig() {
  const spec = payload();
  if (!spec || !detailsForm.value) return;
  try {
    await detailsForm.value.validate();
  } catch (fields) {
    const first = Object.keys(fields ?? {})[0];
    const match = /^groups\.(\d+)\.tables\.(\d+)\./.exec(first);
    if (match) selectTable(form.groups[Number(match[1])], Number(match[2]));
    await nextTick();
    if (first) detailsForm.value?.scrollToField(first);
    ElMessage.warning("请检查表单中标红的配置项");
    return;
  }
  return spec;
}

function inspected(table?: DraftTable) {
  if (!table) return;
  return inspection.value.find((item) => item.table === table.name.trim()
    && item.databaseId === groupFor(table.uid)?.databaseId);
}

const sharedColumns = computed(() => {
  const columns = new Map<string, string>();
  for (const item of inspection.value) {
    for (const column of item.columns) columns.set(column.toLowerCase(), column);
  }
  return [...columns.values()];
});

const sampleWarning = computed(() => {
  const rows = preview.value?.tables ?? inspection.value;
  const unusual = rows.filter((item) => item.sampleRows !== 1);
  if (!unusual.length) return "";
  const names = unusual.map((item) => item.table + "（" + sourcesById.value.get(item.databaseId) + "）" + item.sampleRows + " 条");
  const hint = unusual.some((item) => item.sampleRows > 1) ? "多条样本会按配置参与造数。" : "请检查取样条件。";
  return "请核对取样数量，" + names.join("、") + "。" + hint;
});

function columnSuggestions(table?: DraftTable) {
  return (query: string, done: (suggestions: { value: string }[]) => void) => {
    const keyword = query.trim().toLowerCase();
    const columns = inspected(table)?.columns ?? [];
    done(columns.filter((column) => column.toLowerCase().includes(keyword)).map((value) => ({ value })));
  };
}

async function inspect() {
  const spec = payload(true);
  const id = projectId.value;
  if (!spec || !id) return;
  busy.value = "inspect";
  errorText.value = "";
  try {
    preview.value = undefined;
    inspection.value = [];
    inspection.value = await inspectGeneration(id, spec);
    for (const group of form.groups) {
      for (const table of group.tables) applyPrimaryKeys(table, inspected(table)?.primaryKeys ?? []);
    }
    if (!sampleWarning.value) ElMessage.success("已读取样本字段和主键信息");
  } catch (error) {
    errorText.value = explain(error, "读取样本失败");
  } finally {
    busy.value = "";
  }
}

async function executionConfig() {
  const id = projectId.value;
  const spec = await validatedConfig();
  if (!spec || !id) return;
  const indexes = writeMode.value === "按表重造"
    ? writeOptions.value.flatMap((option, i) => selectedTables.value.includes(option.value) ? [i] : [])
    : undefined;
  if (indexes && !indexes.length) {
    ElMessage.warning("请至少选择一张要重造的表");
    return;
  }
  return { id, spec, indexes };
}

let revision = 0;

function deleteSummary(item: GenerationDeletion) {
  const keys = Object.entries(item.prefixes).map(([column, prefix]) => column + " 以 " + JSON.stringify(prefix) + " 开头");
  return sourcesById.value.get(item.databaseId) + " · " + item.table + "（" + keys.join(" 且 ") + "）"
    + "删除 " + countFormat.format(item.deleteRows) + " 行，写入 " + countFormat.format(item.plannedRows) + " 行";
}

async function showPreview() {
  const config = await executionConfig();
  if (!config) return;
  const { id, spec, indexes } = config;
  busy.value = "preview";
  errorText.value = "";
  try {
    const current = revision;
    preview.value = undefined;
    const result = await previewGeneration(id, spec, indexes);
    if (current !== revision) return;
    preview.value = result;
    if (sampleWarning.value) ElMessage.warning(sampleWarning.value);
  } catch (error) {
    errorText.value = explain(error, "生成预览失败");
  } finally {
    busy.value = "";
  }
}

async function saveCase() {
  if (!caseInfo.name.trim()) return ElMessage.warning("请填写案例名称");
  const config = await validatedConfig();
  if (!config) return;
  busy.value = "save";
  errorText.value = "";
  try {
    await saveGenerationScene({
      name: caseInfo.name.trim(), description: caseInfo.description.trim(), folderId: caseInfo.folderId ?? null, config,
    }, editingTemplateId.value);
    ElMessage.success("案例已保存");
    await router.replace({ name: "generation-cases" });
  } catch (error) {
    errorText.value = explain(error, "保存案例失败");
  } finally {
    busy.value = "";
  }
}

async function saveTemplate() {
  const spec = await validatedConfig();
  const id = projectId.value;
  if (!spec || !id) return;
  busy.value = "save";
  errorText.value = "";
  try {
    await persistTemplate(id, spec);
    ElMessage.success("交易造数配置已保存");
  } catch (error) {
    errorText.value = explain(error, "保存交易配置失败");
  } finally {
    busy.value = "";
  }
}

async function persistTemplate(id: number, spec: GenerationSpec) {
  const saved = await saveGenerationTemplate(id, spec, editingTemplateId.value);
  const position = templates.value.findIndex((item) => item.id === saved.id);
  if (position < 0) templates.value.unshift(saved);
  else templates.value[position] = saved;
  editingTemplateId.value = saved.id;
  if (detailId.value === "new") await router.replace(detailRoute(String(saved.id)));
}

function detailRoute(id: string) {
  return { name: "data-generation-detail", params: { templateId: id }, query: { projectId: projectId.value } };
}

function listRoute(tab?: "jobs") {
  return { name: "data-generation", query: { projectId: projectId.value, tab } };
}

function addImported(items: GenerationTemplate[]) {
  templates.value = [...items, ...templates.value];
  activeTab.value = "config";
}

async function removeTemplate(template: GenerationTemplate) {
  const id = projectId.value;
  if (!id) return;
  try {
    await ElMessageBox.confirm("确认删除「" + template.config.name + "」的造数配置？", "删除交易配置", { type: "warning" });
  } catch {
    return;
  }
  busy.value = "delete";
  try {
    await deleteGenerationTemplate(id, template.id);
    templates.value = templates.value.filter((item) => item.id !== template.id);
    ElMessage.success("交易配置已删除");
  } catch (error) {
    ElMessage.error(explain(error, "删除交易配置失败"));
  } finally {
    busy.value = "";
  }
}

async function start() {
  if (writeMode.value === "按表重造" && !preview.value?.deletions?.length) {
    await showPreview();
    if (!preview.value?.deletions?.length) return;
  }
  const config = await executionConfig();
  if (!config) return;
  const { id, spec, indexes } = config;
  const names = databaseNames(indexes ? { ...spec, tables: indexes.map((i) => spec.tables[i]) } : spec);
  const totalMainRows = spec.tables.reduce((sum, table) => sum + (table.count ?? 0), 0);
  const deletions = indexes ? preview.value?.deletions : undefined;
  if (indexes && deletions?.length !== indexes.length) {
    ElMessage.warning("重造范围已变化，请重新预览");
    return;
  }
  const warning = names.length > 1 ? "各数据源分开提交，已提交的库无法自动回滚。" : "";
  try {
    if (deletions) {
      await ElMessageBox.confirm(h("div", [
        h("strong", "先删除以下主键前缀匹配的全部记录，再从 1 开始造数。"),
        h("div", { style: "max-height:36vh;overflow:auto;margin:12px 0;overflow-wrap:anywhere" },
          deletions.map((item) => h("p", { style: "margin:6px 0" }, deleteSummary(item)))),
        h("div", "删除范围不受取样条件或生成数量限制。请确认没有模板或其他业务数据使用相同前缀。"),
        h("div", { style: "margin-top:8px" }, "每个数据源一次提交，暂停或失败会回滚未提交的数据，继续时重新生成。" + warning),
      ]), "确认按表重造", { type: "warning", confirmButtonClass: "el-button--danger",
        confirmButtonText: "确认删除并重造", cancelButtonText: "取消" });
    } else {
      await ElMessageBox.confirm(
        "向数据源「" + names.join("、") + "」写入 " + countFormat.format(totalMainRows) + " 条主表记录及关联数据"
        + (preview.value ? "，预计 " + countFormat.format(preview.value.totalRows) + " 行" : "") + "？"
        + "编号从 1 开始，主键冲突将报错，已提交的批次会保留。" + warning,
        "开始写入数据库", { type: "warning", confirmButtonText: "开始造数", cancelButtonText: "取消" },
      );
    }
  } catch {
    return;
  }
  busy.value = "start";
  errorText.value = "";
  try {
    await persistTemplate(id, spec);
    const job = await startGeneration(id, spec, indexes, deletions);
    jobs.value = [job, ...jobs.value.filter((item) => item.id !== job.id)];
    await router.push(listRoute("jobs"));
    ElMessage.success("造数任务已提交");
  } catch (error) {
    errorText.value = explain(error, "提交任务失败");
  } finally {
    busy.value = "";
  }
}

async function control(job: GenerationJob, action: "pause" | "resume" | "resolve", committed?: boolean) {
  const id = projectId.value;
  if (!id) return;
  if (action === "resolve") {
    try {
      await ElMessageBox.confirm(
        "请先在「" + (job.pendingSource || job.databaseName) + "」核对本批数据。确认该库已" + (committed ? "提交" : "回滚") + "？",
        "确认批次状态", { type: "warning" },
      );
    } catch {
      return;
    }
  }
  runningAction.value = job.id;
  try {
    const updated = await controlGenerationJob(id, job.id, action, committed);
    if (projectId.value === id) jobs.value = jobs.value.map((item) => item.id === updated.id ? updated : item);
  } catch (error) {
    ElMessage.error(explain(error, "任务操作失败"));
  } finally {
    runningAction.value = undefined;
  }
}

watch([projectId, isParameters], ([id]) => loadProject(id));
watch(detailId, loadDetail);
watch(() => [route.name, route.query.tab], () => {
  activeTab.value = route.query.tab === "jobs" ? "jobs" : "config";
}, { immediate: true });
watch(() => route.query.projectId, (id) => {
  if (projects.value.some((project) => project.id === Number(id))) projectId.value = Number(id);
});
watch(errorText, (message) => {
  if (message) void nextTick(() => document.getElementById("generation-error")?.scrollIntoView({ block: "center" }));
});
watch([form, writeMode, selectedTables], () => { revision++; preview.value = undefined; errorText.value = ""; });
watch(writeOptions, (options) => {
  selectedTables.value = selectedTables.value.filter((key) => options.some((option) => option.value === key));
});
watch(() => form.groups.flatMap((group) => [group.databaseId, ...group.tables.flatMap((table) => [table.name, table.query])]).join("\0"),
  () => { inspection.value = []; });
onMounted(async () => {
  if (isLibrary.value) {
    if (detailId.value) await loadCase();
    return;
  }
  try {
    projects.value = await listProjects();
    projectId.value = resolveProjectId(projects.value, Number(route.query.projectId));
  } catch (error) {
    ElMessage.error(explain(error, "项目列表加载失败"));
  }
  timer = window.setInterval(() => {
    if (route.name === "data-generation" && activeTab.value === "jobs" && projectId.value) void refreshJobs(projectId.value);
  }, 2000);
});
onUnmounted(() => window.clearInterval(timer));
</script>

<template>
  <section v-loading="loading" class="page-section">
    <div class="page-toolbar" :class="{ 'detail-toolbar': detailId }">
      <div>
        <h1>{{ pageTitle }}</h1>
      </div>
      <el-select v-if="!isLibrary && !detailId" v-model="projectId" placeholder="选择项目" aria-label="选择项目" class="project-select" :disabled="!!busy">
        <el-option v-for="project in projects" :key="project.id" :label="project.name" :value="project.id" />
      </el-select>
      <div v-else-if="detailId" class="toolbar-actions">
        <el-button :disabled="!!busy" @click="router.push(isLibrary ? { name: 'generation-cases' } : listRoute())">返回列表</el-button>
        <el-button v-if="isLibrary && !detailMissing" type="primary" :loading="busy === 'save'" :disabled="loading" @click="saveCase">保存案例</el-button>
        <el-button v-else-if="!isLibrary && !detailMissing" type="primary" :loading="busy === 'inspect'" :disabled="!!busy || !activeSources.length"
          @click="inspect">读取样本字段</el-button>
      </div>
    </div>

    <section v-if="isLibrary && !detailId" class="settings-block">
      <GenerationCatalog scenes :disabled="!!busy" />
    </section>
    <el-empty v-else-if="!isLibrary && !projectId" description="请先创建或选择项目" />
    <section v-else-if="isParameters && projectId" class="settings-block">
      <ParameterData :key="projectId" :project-id="projectId" :sources="activeSources" />
    </section>
    <section v-else-if="detailId" class="settings-block detail-panel">
      <el-empty v-if="detailMissing" :description="loadError || '当前项目中找不到该交易造数配置'" />
      <template v-else>
          <el-alert v-if="!isLibrary && activeSources.length === 0 && !loading" type="info" :closable="false" show-icon>
            <template #title>请在<router-link :to="dbLink">项目管理</router-link>中配置并启用业务数据源。</template>
          </el-alert>
          <el-alert v-if="sampleWarning" class="sample-warning" type="warning" show-icon :closable="false" :title="sampleWarning" />
          <el-alert v-if="errorText" id="generation-error" type="error" show-icon :closable="false" :title="errorText" />
          <el-form ref="detailsForm" :model="form" label-position="top" size="small" :disabled="!!busy">
            <template v-if="isLibrary">
              <el-alert type="info" :closable="false" show-icon title="案例全系统可见、可编辑。请检查取样条件和固定值，避免写入敏感信息。" />
              <div class="generation-grid">
                <el-form-item label="案例目录">
                  <el-tree-select v-model="caseInfo.folderId" :data="folderTree" filterable clearable check-strictly default-expand-all
                    placeholder="未分类" aria-label="案例目录" />
                </el-form-item>
                <el-form-item label="案例名称" required>
                  <el-input v-model="caseInfo.name" maxlength="120" placeholder="例如 企业客户开户与审批" />
                </el-form-item>
                <el-form-item label="每批主表记录数" required>
                  <el-input-number v-model="form.batchSize" :min="1" :max="10000" :precision="0" :controls="false" />
                </el-form-item>
              </div>
              <el-form-item label="案例说明">
                <el-input v-model="caseInfo.description" type="textarea" :autosize="{ minRows: 1, maxRows: 6 }" maxlength="1000"
                  placeholder="说明适用场景、关联关系和需要调整的参数" />
              </el-form-item>
            </template>
            <div v-else class="generation-grid">
              <el-form-item label="交易编码" required><el-input v-model="form.transactionCode" maxlength="120" placeholder="例如 BA_APPLY" /></el-form-item>
              <el-form-item label="交易名称" required><el-input v-model="form.name" maxlength="120" placeholder="例如 业务申请" /></el-form-item>
              <el-form-item label="每批主表记录数" required>
                <el-input-number v-model="form.batchSize" :min="1" :max="10000" :precision="0" :controls="false" />
              </el-form-item>
            </div>

            <div class="generation-table-card">
              <GenerationRules :rules="form.sharedFields" path="sharedFields" :columns="sharedColumns" shared />
            </div>

            <div class="block-toolbar sample-bar">
              <h2>样本表 <small>{{ form.groups.length }} 组 · {{ tableCount }} 张表</small></h2>
              <span v-if="isLibrary" class="rule-hint">相同编号共用一个数据源，引用案例时再绑定实际数据库。</span>
              <div class="toolbar-actions">
                <el-button type="primary" plain :disabled="tableCount >= 30" @click="addGroup">添加主表</el-button>
              </div>
            </div>
            <section v-for="(group, groupIndex) in form.groups" :key="group.tables[0].uid"
              :id="'group-' + group.tables[0].uid" class="generation-table-card sample-group" :aria-label="'第 ' + (groupIndex + 1) + ' 组'">
              <div class="group-bar">
                <strong>第 {{ groupIndex + 1 }} 组</strong>
                <el-form-item :label="isLibrary ? '数据源编号' : '数据源'" required label-position="left" class="group-source">
                  <el-input-number v-if="isLibrary" v-model="group.databaseId" :min="1" :max="Number.MAX_SAFE_INTEGER" :precision="0"
                    :aria-label="'第 ' + (groupIndex + 1) + ' 组数据源编号'" />
                  <el-select v-else v-model="group.databaseId" filterable placeholder="选择组内数据源" :aria-label="'第 ' + (groupIndex + 1) + ' 组数据源'">
                    <el-option v-for="source in sources" :key="source.id" :value="source.id" :disabled="source.status !== 'active'"
                      :label="source.name + ' · ' + source.databaseType" />
                  </el-select>
                </el-form-item>
                <span v-if="collapsed.has(group.tables[0].uid)" class="group-summary">
                  {{ group.tables[0].name || "未命名主表" }} · {{ group.tables.length - 1 }} 张关联表
                </span>
                <div class="toolbar-actions">
                  <el-button link type="primary" :aria-expanded="!collapsed.has(group.tables[0].uid)" @click="toggleGroup(group.tables[0].uid)">
                    {{ collapsed.has(group.tables[0].uid) ? "展开" : "收起" }}
                  </el-button>
                  <el-button :disabled="tableCount >= 30" @click="addRelated(group)">添加关联表</el-button>
                  <el-button v-if="form.groups.length > 1" link type="danger" @click="removeGroup(group)">移除分组</el-button>
                </div>
              </div>
              <el-alert v-if="group.previousSources && !group.databaseId" type="warning" :closable="false" show-icon
                :title="'原配置使用多个数据源，请为本组统一选择。原配置为 ' + group.previousSources" />
              <el-tabs v-show="!collapsed.has(group.tables[0].uid)" v-model="selectedTabs[group.tables[0].uid]" class="sample-tabs">
                <el-tab-pane v-for="(table, index) in group.tables" :key="table.uid" :name="table.uid">
                  <template #label>
                    <span>{{ index === 0 ? "主表" : "关联表 " + index }}{{ table.name.trim() ? " · " + table.name.trim() : "" }}</span>
                  </template>
                  <div class="table-options">
                    <el-form-item label="目标表名" required>
                      <el-input v-model="table.name" />
                    </el-form-item>
                    <GenerationRules :rules="table.keyRules" :path="'groups.' + groupIndex + '.tables.' + index + '.keyRules'"
                      :columns="inspected(table)?.columns ?? []" :excluded="[...table.rules.flatMap((rule) => rule.columns), ...table.links.map((link) => link.column)]" primary>
                      <small v-if="!inspected(table) && !table.keyRules.length">{{ isLibrary ? "可手动添加主键字段" : "读取样本字段后自动识别" }}</small>
                      <small v-else-if="inspected(table) && !inspected(table)?.primaryKeys?.length">未识别到主键，可手动添加</small>
                      <small v-else-if="!table.keyRules.length">{{ inspected(table)?.primaryKeys?.join("、") }}</small>
                    </GenerationRules>
                    <el-form-item v-if="index === 0" label="生成数量" required>
                      <el-input-number v-model="table.count" :min="1" :max="Number.MAX_SAFE_INTEGER" :precision="0" :controls="false" />
                    </el-form-item>
                    <el-button v-else class="remove-table" link type="danger" @click="removeRelated(group, index)">移除关联表</el-button>
                  </div>
                  <el-form-item class="sample-query" required>
                    <template #label>
                      {{ /^select\b/i.test(table.query.trim()) ? "取样 SQL" : "取样条件（WHERE 后的内容）" }}
                      <small v-if="inspected(table)" :class="{ 'count-warning': inspected(table)?.sampleRows !== 1 }">
                        {{ inspected(table)?.sampleRows }} 条样本
                      </small>
                    </template>
                    <el-input v-model="table.query" aria-label="取样条件" type="textarea" :autosize="{ minRows: 1, maxRows: 8 }"
                      class="code-input" placeholder="例如 serialno='BA111'" />
                  </el-form-item>
                  <GenerationRules :rules="table.rules" :path="'groups.' + groupIndex + '.tables.' + index + '.rules'" :columns="inspected(table)?.columns ?? []"
                    :excluded="[...table.keyRules.flatMap((rule) => rule.columns), ...table.links.map((link) => link.column)]" />

                  <div class="block-toolbar link-bar">
                    <strong>{{ index === 0 ? "复用其他主表数据" : "引用父表新值" }} <small>{{ table.links.length }}</small></strong>
                    <span class="rule-hint">{{ index === 0 ? "轮流引用本次生成的父表记录" : "按关联字段匹配样本并引用新值" }}</span>
                    <el-button @click="table.links.push({ column: '', parentColumn: '' })">添加关联</el-button>
                  </div>
                  <div v-if="table.links.length" class="link-grid">
                    <div class="table-link link-head"><span>当前表字段</span><span>父表 · 数据源</span><span>父表字段</span><span>操作</span></div>
                    <div v-for="(link, linkIndex) in table.links" :key="linkIndex" class="table-link">
                      <el-form-item :prop="'groups.' + groupIndex + '.tables.' + index + '.links.' + linkIndex + '.column'" :rules="ruleValidation.linkColumn">
                        <el-autocomplete v-model="link.column" aria-label="当前表字段" placeholder="输入或选择字段"
                          :fetch-suggestions="columnSuggestions(table)" />
                      </el-form-item>
                      <el-form-item :prop="'groups.' + groupIndex + '.tables.' + index + '.links.' + linkIndex + '.parentUid'" :rules="ruleValidation.parentTable">
                        <el-select v-model="link.parentUid" filterable aria-label="父表" placeholder="选择父表" @change="link.parentColumn = ''">
                          <el-option v-for="parent in parentOptions(group, index)"
                            :key="parent.uid" :label="parentLabel(parent)" :value="parent.uid" />
                        </el-select>
                      </el-form-item>
                      <el-form-item :prop="'groups.' + groupIndex + '.tables.' + index + '.links.' + linkIndex + '.parentColumn'" :rules="ruleValidation.parentColumn">
                        <el-autocomplete v-model="link.parentColumn" aria-label="父表字段" placeholder="输入或选择字段"
                          :fetch-suggestions="columnSuggestions(parentFor(link.parentUid))" />
                      </el-form-item>
                      <el-button link type="danger" @click="table.links.splice(linkIndex, 1)">移除</el-button>
                    </div>
                  </div>
                </el-tab-pane>
              </el-tabs>
            </section>
          </el-form>

          <div v-if="!isLibrary" class="toolbar-actions generation-actions">
            <el-segmented v-model="writeMode" :options="['全部表', '按表重造']" :disabled="!!busy" aria-label="写入范围" />
            <el-select v-if="writeMode === '按表重造'" v-model="selectedTables" class="write-selection"
              aria-label="重造表" multiple filterable reserve-keyword collapse-tags collapse-tags-tooltip
              clearable :disabled="!!busy" placeholder="选择按主键前缀删除并重造的表">
              <el-option v-for="option in writeOptions" :key="option.value" :label="option.label" :value="option.value" />
            </el-select>
            <span v-else class="rule-hint">新任务从 1 开始编号</span>
            <el-button :loading="busy === 'save'" :disabled="!!busy || !activeSources.length" @click="saveTemplate">保存配置</el-button>
            <el-button :loading="busy === 'preview'" :disabled="!!busy || !activeSources.length" @click="showPreview">预览</el-button>
            <el-button :type="writeMode === '按表重造' ? 'danger' : 'primary'" :loading="busy === 'start'" :disabled="!!busy || !activeSources.length" @click="start">{{ writeMode === '按表重造' ? "开始重造" : "开始造数" }}</el-button>
          </div>
          <section v-if="preview" class="generation-preview">
            <div class="block-toolbar">
              <h2>{{ writeMode === '按表重造' ? "重造预览 · 先删除再写入" : "生成预览" }}</h2>
              <span>共 {{ countFormat.format(preview.totalRows) }} 行 · 每批最多 {{ countFormat.format(preview.batchSize) }} 条主表记录</span>
            </div>
            <el-alert v-if="preview.deletions?.length" type="warning" :closable="false" title="按主键前缀删除所有匹配记录，不受取样条件和本次造数数量限制">
              <div v-for="item in preview.deletions" :key="item.databaseId + item.table">{{ deleteSummary(item) }}</div>
            </el-alert>
            <el-collapse>
              <el-collapse-item v-for="table in preview.tables" :key="table.databaseId + table.table"
                :title="table.table + ' · ' + sourcesById.get(table.databaseId) + ' · ' + table.sampleRows + ' 行样本 · 预计写入 ' + countFormat.format(table.plannedRows) + ' 行'">
                <el-table :data="table.examples" border stripe empty-text="当前生成范围内无记录">
                  <el-table-column v-for="column in Object.keys(table.examples[0] ?? {})" :key="column" :prop="column"
                    :label="table.sharedFields?.includes(column) ? column + '（共享）' : column" min-width="150" show-overflow-tooltip>
                    <template #default="{ row }">{{ row[column] ?? "NULL" }}</template>
                  </el-table-column>
                </el-table>
              </el-collapse-item>
            </el-collapse>
          </section>
      </template>
    </section>

    <section v-else class="settings-block">
      <el-tabs v-model="activeTab">
        <el-tab-pane label="交易造数配置" name="config">
          <GenerationCatalog :key="projectId" :project-id="projectId" :templates="templates"
            :sources="sources" :scenes="false" :disabled="!!busy"
            @open="router.push(detailRoute($event))" @remove="removeTemplate" @imported="addImported" />
        </el-tab-pane>

        <el-tab-pane label="生成记录" name="jobs">
          <div class="block-toolbar">
            <h2>生成记录</h2>
            <el-button @click="projectId && refreshJobs(projectId, true)">刷新</el-button>
          </div>
          <el-table :data="jobs" border stripe empty-text="暂无生成记录">
            <el-table-column prop="name" label="交易 / 数据源" min-width="160">
              <template #default="{ row }">
                <strong>#{{ row.id }} {{ row.name }}</strong>
                <div class="rule-hint">{{ row.transactionCode ? row.transactionCode + " · " : "" }}{{ row.databaseName }}</div>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="105">
              <template #default="{ row }">
                <el-tag :type="row.status === 'success' ? 'success' : row.status === 'failed' ? 'danger'
                    : row.status === 'uncertain' ? 'warning' : 'info'">
                  {{ row.pauseRequested && ['running', 'committing'].includes(row.status) ? "暂停中" : statusLabels[row.status as GenerationJob["status"]] }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="已提交 / 计划" min-width="220">
              <template #default="{ row }">
                <el-progress :percentage="Math.floor(row.completedGroups / row.totalGroups * 100)" :show-text="false" />
                <div>{{ countFormat.format(row.completedGroups) }} / {{ countFormat.format(row.totalGroups) }} 组</div>
                <div class="rule-hint">{{ countFormat.format(row.completedRows) }} / {{ countFormat.format(row.totalRows) }} 行</div>
              </template>
            </el-table-column>
            <el-table-column label="详情" min-width="210">
              <template #default="{ row }">
                <div v-if="row.error">{{ row.error }}</div>
                <div v-if="row.status === 'uncertain'">待核对「{{ row.pendingSource || row.databaseName }}」第 {{ row.completedGroups + 1 }} 至 {{ row.completedGroups + row.pendingGroups }} 组</div>
                <div class="rule-hint">{{ new Date(row.updatedAt).toLocaleString("zh-CN", { hour12: false }) }}</div>
              </template>
            </el-table-column>
            <el-table-column label="操作" min-width="154">
              <template #default="{ row }">
                <el-button v-if="['queued', 'running', 'committing'].includes(row.status)" link type="primary"
                  :disabled="row.pauseRequested || runningAction !== undefined" @click="control(row, 'pause')">暂停</el-button>
                <el-button v-if="['paused', 'failed'].includes(row.status)" link type="primary"
                  :disabled="runningAction !== undefined" @click="control(row, 'resume')">继续</el-button>
                <template v-if="row.status === 'uncertain'">
                  <el-button link type="primary" :disabled="runningAction !== undefined" @click="control(row, 'resolve', true)">已提交</el-button>
                  <el-button link type="primary" :disabled="runningAction !== undefined" @click="control(row, 'resolve', false)">已回滚</el-button>
                </template>
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>
      </el-tabs>
    </section>
  </section>
</template>

<style scoped>
.detail-toolbar { margin-bottom: 14px; align-items: center; }
.detail-toolbar h1 { font-size: 23px; }
.detail-panel { margin-top: 0; padding: 16px 18px; }
.detail-panel :deep(.el-form--small .el-input__wrapper),
.detail-panel :deep(.el-form--small .el-select__wrapper) { min-height: 28px; height: 28px; font-size: 13px; }
.detail-panel :deep(.el-form--small .el-button) { min-height: 28px; }
.detail-panel :deep(.el-form--small .el-form-item__label) { font-size: 13px; }
.detail-panel :deep(.el-form--small .el-textarea__inner) { padding: 5px 10px; }
.detail-panel :deep(.el-tab-pane) { padding-bottom: 2px; }
.generation-grid, .table-options, .table-link { display: grid; gap: 0 12px; align-items: end; }
.generation-grid { grid-template-columns: 1fr 1.5fr .7fr; }
.table-options { grid-template-columns: minmax(150px, 1.4fr) minmax(575px, 4fr) minmax(95px, .8fr); align-items: start; }
.table-options .key-editor { min-width: 0; margin-bottom: 10px; }
.table-options .key-editor :deep(.key-bar .el-button.is-link) { min-height: 18px; }
.table-options .key-editor :deep(.el-form-item) { margin-bottom: 0; }
.table-options .key-editor :deep(.el-form-item.is-error) { margin-bottom: 16px; }
.detail-panel :deep(.el-alert) { margin-bottom: 10px; }
.count-warning { color: var(--el-color-warning-dark-2); font-weight: 600; }
.detail-panel :deep(.el-select__wrapper.is-filterable) { height: auto; }
.table-options > *, .generation-grid > * { min-width: 0; }
.generation-grid :deep(.el-form-item), .table-options :deep(.el-form-item), .sample-query { margin-bottom: 10px; }
:deep(.el-form--small .el-form-item__label) { margin-bottom: 3px; line-height: 18px; }
:deep(.el-input-number), .table-link :deep(.el-autocomplete) { width: 100%; }
.remove-table { justify-self: end; align-self: end; margin-bottom: 10px; }
.generation-table-card { border: 1px solid var(--el-border-color); border-radius: 6px; padding: 8px 12px; margin: 2px 0 12px; }
.sample-bar, .link-bar { margin-bottom: 0; flex-wrap: wrap; }
.sample-bar { margin-bottom: 8px; }
.sample-bar h2 { font-size: 16px; }
.sample-group { scroll-margin-top: 80px; min-width: 0; }
.group-bar { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 18px; background: var(--el-fill-color-lighter); margin: -8px -12px 0; padding: 8px 12px; border-radius: 6px 6px 0 0; font-size: 14px; }
.group-bar .toolbar-actions { margin-left: auto; }
.group-summary { font-size: 13px; color: var(--el-text-color-regular); overflow-wrap: anywhere; }
.group-bar .group-source { margin: 0; width: min(320px, 100%); align-items: center; }
.group-bar .group-source :deep(.el-form-item__label) { margin: 0; line-height: 28px; height: 28px; }
small { color: var(--el-text-color-secondary); font-weight: normal; margin-left: 5px; }
.sample-tabs :deep(.el-tabs__header) { margin-bottom: 10px; }
.sample-tabs :deep(.el-tabs__item) { height: 36px; padding: 0 12px; }
.link-bar { border-top: 1px solid var(--el-border-color-lighter); margin-top: 8px; padding-top: 8px; font-size: 14px; }
.link-bar .rule-hint { margin-right: auto; font-size: 12px; }
.link-grid { margin-top: 6px; max-height: 220px; overflow: auto; scroll-padding-top: 34px; }
.table-link { grid-template-columns: 1fr 1.3fr 1fr 42px; min-width: 535px; align-items: center; padding: 3px 8px; border-bottom: 1px solid var(--el-border-color-lighter); }
.link-head { position: sticky; top: 0; z-index: 3; background: var(--el-fill-color-light); font-size: 12px; color: var(--el-text-color-secondary); }
.link-head span:last-child { text-align: center; }
.table-link :deep(.el-form-item) { margin-bottom: 0; min-width: 0; }
.table-link :deep(.el-form-item.is-error) { margin-bottom: 16px; }
.rule-hint { color: var(--el-text-color-secondary); font-size: 13px; }
.generation-actions .write-selection { flex: 1 1 270px; min-width: 250px; max-width: 440px; }
.generation-actions .rule-hint, .generation-actions .write-selection { margin-right: auto; }
.generation-actions { flex-wrap: wrap; position: sticky; bottom: 0; z-index: 5; justify-content: flex-end; margin-top: 12px; border-top: 1px solid var(--el-border-color); padding: 12px 0 4px; background: var(--color-surface); }
.generation-preview { margin-top: 12px; }
@media (max-width: 1200px) {
  .table-options { grid-template-columns: 2fr 1fr; }
  .table-options .key-editor { grid-column: 1 / -1; grid-row: 2; }
}
@media (max-width: 600px) {
  .generation-grid, .table-options { grid-template-columns: 1fr; }
  .detail-toolbar .toolbar-actions { flex-wrap: wrap; max-width: 100%; }
}
</style>
