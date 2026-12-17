import { http, type ApiResponse } from "./http";

export interface GenerationRule {
  column: string;
  additionalColumns?: string[];
  primaryKey?: boolean;
  kind: "sequence" | "enum" | "default";
  prefix?: string;
  digits?: number;
  values?: string[];
}

export interface GenerationLink {
  column: string;
  parentTable: string;
  parentDatabaseId?: number;
  parentColumn: string;
}

export interface GenerationSharedField {
  rule: GenerationRule;
}

export interface GenerationTable {
  databaseId?: number;
  name: string;
  query: string;
  count?: number;
  rules: GenerationRule[];
  links: GenerationLink[];
}

export interface GenerationSpec {
  name: string;
  transactionCode?: string;
  databaseId?: number;
  count?: number;
  batchSize: number;
  tables: GenerationTable[];
  sharedFields?: GenerationSharedField[];
}

export interface GenerationTemplate {
  id: number;
  config: GenerationSpec;
}

export interface GenerationArchive {
  version: number;
  configs: GenerationSpec[];
}

export interface CaseFolder {
  id: number;
  name: string;
  parentId: number | null;
}

export type FolderNode = { value: number; label: string; children: FolderNode[] };

export function caseFolderTree(folders: CaseFolder[], exclude?: number) {
  const nodes = new Map<number, FolderNode>();
  const roots: FolderNode[] = [];
  for (const item of folders) {
    nodes.set(item.id, { value: item.id, label: item.name, children: [] });
  }
  for (const item of folders) {
    if (item.id === exclude) continue;
    const parent = item.parentId ? nodes.get(item.parentId) : undefined;
    (parent?.children ?? roots).push(nodes.get(item.id)!);
  }
  return roots;
}

export interface GenerationScene {
  id: number;
  folderId: number | null;
  name: string;
  description: string;
  config: GenerationSpec;
  updatedAt: string;
}

export interface GenerationInspection {
  databaseId: number;
  table: string;
  columns: string[];
  primaryKeys: string[];
  sampleRows: number;
}

export interface GenerationDeletion {
  databaseId: number;
  table: string;
  prefixes: Record<string, string>;
  deleteRows: number;
  plannedRows: number;
}

export interface GenerationPreview {
  deletions: GenerationDeletion[];
  totalRows: number;
  batchSize: number;
  tables: {
    databaseId: number;
    table: string;
    sampleRows: number;
    plannedRows: number;
    sharedFields: string[];
    examples: Record<string, string | null>[];
  }[];
}

export interface GenerationJob {
  id: number;
  name: string;
  transactionCode?: string;
  databaseName: string;
  status: "queued" | "running" | "committing" | "paused" | "success" | "failed" | "uncertain";
  totalGroups: number;
  completedGroups: number;
  totalRows: number;
  completedRows: number;
  pendingGroups?: number;
  pendingRows?: number;
  pendingSource?: string;
  pauseRequested: boolean;
  error?: string;
  createdAt: string;
  updatedAt: string;
}

function base(projectId: number) {
  return `/api/projects/${projectId}/data-generation`;
}

export interface ParameterExport {
  id: string;
  status: "reading" | "packing" | "success" | "failed";
  rows: number;
  files: number;
  columns: string[];
  error?: string;
  expiresAt?: string;
}

export async function startParameterExport(projectId: number, databaseId: number, sql: string) {
  const response = await http.post<ApiResponse<ParameterExport>>(`${base(projectId)}/parameters`, { databaseId, sql });
  return response.data.data;
}

export async function getParameterExport(projectId: number, id: string) {
  const response = await http.get<ApiResponse<ParameterExport>>(`${base(projectId)}/parameters/${id}`);
  return response.data.data;
}

export function parameterDownloadUrl(projectId: number, id: string) {
  return http.getUri({ url: `${base(projectId)}/parameters/${id}/download` });
}

export async function inspectGeneration(projectId: number, spec: GenerationSpec) {
  const response = await http.post<ApiResponse<GenerationInspection[]>>(`${base(projectId)}/inspect`, spec, { timeout: 90000 });
  return response.data.data;
}

export async function previewGeneration(projectId: number, spec: GenerationSpec, tableIndexes?: number[]) {
  const url = `${base(projectId)}/preview`;
  const response = await http.post<ApiResponse<GenerationPreview>>(tableIndexes ? url + "/rebuild" : url,
    tableIndexes ? { config: spec, tableIndexes } : spec, { timeout: 90000 });
  return response.data.data;
}

export async function listGenerationTemplates(projectId: number) {
  const response = await http.get<ApiResponse<GenerationTemplate[]>>(`${base(projectId)}/templates`);
  return response.data.data;
}

export async function saveGenerationTemplate(projectId: number, spec: GenerationSpec, id?: number) {
  const url = `${base(projectId)}/templates`;
  const response = id === undefined
    ? await http.post<ApiResponse<GenerationTemplate>>(url, spec)
    : await http.put<ApiResponse<GenerationTemplate>>(`${url}/${id}`, spec);
  return response.data.data;
}

export async function deleteGenerationTemplate(projectId: number, id: number) {
  await http.delete(`${base(projectId)}/templates/${id}`);
}

export async function exportGenerationTemplates(projectId: number, ids: number[]) {
  const response = await http.post<ApiResponse<GenerationArchive>>(`${base(projectId)}/templates/export`, { ids });
  return response.data.data;
}

export async function importGenerationTemplates(projectId: number, archive: GenerationArchive, bindings: Record<number, number>) {
  const response = await http.post<ApiResponse<GenerationTemplate[]>>(`${base(projectId)}/templates/import`,
    { version: archive.version, configs: archive.configs, bindings });
  return response.data.data;
}

export async function listCaseFolders() {
  const response = await http.get<ApiResponse<CaseFolder[]>>("/api/data-generation/folders");
  return response.data.data;
}

export async function saveCaseFolder(folder: { id?: number; name: string; parentId: number | null }) {
  const url = "/api/data-generation/folders";
  const response = folder.id
    ? await http.put<ApiResponse<CaseFolder>>(url + "/" + folder.id, folder)
    : await http.post<ApiResponse<CaseFolder>>(url, folder);
  return response.data.data;
}

export async function deleteCaseFolder(id: number) {
  await http.delete("/api/data-generation/folders/" + id);
}

export async function listGenerationScenes() {
  const response = await http.get<ApiResponse<GenerationScene[]>>("/api/data-generation/scenes");
  return response.data.data;
}

export async function getGenerationScene(id: number) {
  const response = await http.get<ApiResponse<GenerationScene>>(`/api/data-generation/scenes/${id}`);
  return response.data.data;
}

type CaseInput = Pick<GenerationScene, "name" | "description" | "folderId">;

export async function saveTemplateAsCase(projectId: number, input: CaseInput & { templateId: number }) {
  await http.post(`${base(projectId)}/scenes`, input);
}

export async function saveGenerationScene(input: CaseInput & { config: GenerationSpec }, id?: number) {
  const url = "/api/data-generation/scenes";
  if (id == null) await http.post(url, input);
  else await http.put(`${url}/${id}`, input);
}

export async function deleteGenerationScene(id: number) {
  await http.delete(`/api/data-generation/scenes/${id}`);
}

export async function listGenerationJobs(projectId: number) {
  const response = await http.get<ApiResponse<GenerationJob[]>>(`${base(projectId)}/jobs`);
  return response.data.data;
}

export async function startGeneration(projectId: number, spec: GenerationSpec, tableIndexes?: number[], deletions?: GenerationDeletion[]) {
  const url = `${base(projectId)}/jobs`;
  const response = await http.post<ApiResponse<GenerationJob>>(tableIndexes ? url + "/rebuild" : url,
    tableIndexes ? { config: spec, tableIndexes, deletions } : spec, { timeout: 90000 });
  return response.data.data;
}

export async function controlGenerationJob(projectId: number, id: number, action: "pause" | "resume" | "resolve", committed?: boolean) {
  const response = await http.post<ApiResponse<GenerationJob>>(`${base(projectId)}/jobs/${id}/${action}`, null, { params: { committed } });
  return response.data.data;
}
