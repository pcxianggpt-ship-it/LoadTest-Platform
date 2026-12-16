import { http, type ApiResponse } from "./http";

export type BusinessDatabaseType = "mysql" | "oracle" | "tdsql" | "oceanbase" | "gaussdb";
export type BusinessDatabaseStatus = "active" | "inactive";

export interface BusinessDatabase {
  id: number;
  projectId: number;
  name: string;
  databaseType: BusinessDatabaseType;
  jdbcUrl: string;
  username?: string;
  status: BusinessDatabaseStatus;
  createdAt: string;
  updatedAt: string;
}

export interface BusinessDatabasePayload {
  name: string;
  databaseType: BusinessDatabaseType;
  jdbcUrl: string;
  username?: string;
  passwordEncrypted?: string;
  status?: BusinessDatabaseStatus;
}

export async function listBusinessDatabases(projectId: number) {
  const response = await http.get<ApiResponse<BusinessDatabase[]>>(`/api/projects/${projectId}/business-databases`);
  return response.data.data;
}

export async function createBusinessDatabase(projectId: number, payload: BusinessDatabasePayload) {
  const response = await http.post<ApiResponse<BusinessDatabase>>(`/api/projects/${projectId}/business-databases`, payload);
  return response.data.data;
}

export async function updateBusinessDatabase(projectId: number, databaseId: number, payload: BusinessDatabasePayload) {
  const response = await http.put<ApiResponse<BusinessDatabase>>(
    `/api/projects/${projectId}/business-databases/${databaseId}`,
    payload
  );
  return response.data.data;
}

export async function deleteBusinessDatabase(projectId: number, databaseId: number) {
  await http.delete<ApiResponse<null>>(`/api/projects/${projectId}/business-databases/${databaseId}`);
}

export async function testBusinessDatabase(projectId: number, databaseId: number) {
  const response = await http.post<ApiResponse<{ connected: boolean; message: string }>>(
    `/api/projects/${projectId}/business-databases/${databaseId}/test`,
  );
  return response.data.data;
}
