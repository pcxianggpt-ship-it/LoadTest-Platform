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
