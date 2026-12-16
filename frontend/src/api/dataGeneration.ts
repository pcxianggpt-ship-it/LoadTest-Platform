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

export interface GenerationScene {
  id: number;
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

export async function listGenerationScenes(projectId: number) {
  const response = await http.get<ApiResponse<GenerationScene[]>>(`${base(projectId)}/scenes`);
  return response.data.data;
}

export async function saveGenerationScene(projectId: number, input: { name: string; description: string; templateId?: number }, id?: number) {
  const url = `${base(projectId)}/scenes`;
  const response = id === undefined
    ? await http.post<ApiResponse<GenerationScene>>(url, input)
    : await http.put<ApiResponse<GenerationScene>>(`${url}/${id}`, input);
  return response.data.data;
}

export async function deleteGenerationScene(projectId: number, id: number) {
  await http.delete(`${base(projectId)}/scenes/${id}`);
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
