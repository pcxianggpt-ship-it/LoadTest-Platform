<script setup lang="ts">
import { isAxiosError } from "axios";
import { ElMessage, ElMessageBox } from "element-plus";
import { onMounted, reactive, ref } from "vue";
import {
  createBusinessDatabase, deleteBusinessDatabase, listBusinessDatabases, testBusinessDatabase,
  updateBusinessDatabase, type BusinessDatabase, type BusinessDatabasePayload, type BusinessDatabaseType,
} from "../api/businessDatabases";
import StatusTag from "./StatusTag.vue";

const props = defineProps<{ projectId: number }>();
const drivers: { value: BusinessDatabaseType; label: string; url: string }[] = [
  { value: "mysql", label: "MySQL", url: "jdbc:mysql://localhost:3306/database" },
  { value: "oracle", label: "Oracle", url: "jdbc:oracle:thin:@//localhost:1521/service" },
  { value: "tdsql", label: "TDSQL", url: "jdbc:mysql://localhost:3306/database" },
  { value: "oceanbase", label: "OceanBase", url: "jdbc:oceanbase://localhost:2883/database" },
  { value: "gaussdb", label: "GaussDB", url: "jdbc:gaussdb://localhost:8000/database" },
];
const databases = ref<BusinessDatabase[]>([]);
const loading = ref(false);
const saving = ref(false);
const testing = ref<number>();
const dialog = ref(false);
const editing = ref<number>();
const form = reactive({ name: "", databaseType: "mysql" as BusinessDatabaseType, jdbcUrl: "",
  username: "", passwordEncrypted: "", status: "active" as BusinessDatabase["status"] });

function message(error: unknown, fallback: string) {
  return isAxiosError(error) ? error.response?.data?.message || fallback : fallback;
}

function exampleUrl(databaseType: BusinessDatabaseType) {
  return drivers.find((driver) => driver.value === databaseType)?.url ?? "";
}

async function load() {
  loading.value = true;
  try {
    databases.value = await listBusinessDatabases(props.projectId);
  } catch (error) {
    ElMessage.error(message(error, "业务数据源加载失败"));
  } finally {
    loading.value = false;
  }
}

function open(row?: BusinessDatabase) {
  editing.value = row?.id;
  const databaseType = row?.databaseType ?? "mysql";
  Object.assign(form, { name: row?.name ?? "", databaseType,
    jdbcUrl: row?.jdbcUrl ?? exampleUrl(databaseType), username: row?.username ?? "", passwordEncrypted: "",
    status: row?.status ?? "active" });
  dialog.value = true;
}

function changeDatabaseType(databaseType: BusinessDatabaseType) {
  if (!form.jdbcUrl.trim() || (!editing.value && form.jdbcUrl === exampleUrl(form.databaseType))) {
    form.jdbcUrl = exampleUrl(databaseType);
  }
  form.databaseType = databaseType;
}

async function save() {
  const payload: BusinessDatabasePayload = { ...form, name: form.name.trim(), jdbcUrl: form.jdbcUrl.trim(),
    username: form.username.trim(), passwordEncrypted: form.passwordEncrypted || undefined };
  if (!payload.name || !payload.jdbcUrl) {
    ElMessage.warning("请填写名称和 JDBC URL");
    return;
  }
  saving.value = true;
  try {
    if (editing.value) await updateBusinessDatabase(props.projectId, editing.value, payload);
    else await createBusinessDatabase(props.projectId, payload);
    dialog.value = false;
    ElMessage.success("业务数据源已保存");
    await load();
  } catch (error) {
    ElMessage.error(message(error, "保存失败"));
  } finally {
    saving.value = false;
  }
}

async function test(row: BusinessDatabase) {
  testing.value = row.id;
  try {
    const result = await testBusinessDatabase(props.projectId, row.id);
    ElMessage({ type: result.connected ? "success" : "error", message: result.message });
  } catch (error) {
    ElMessage.error(message(error, "连接测试失败"));
  } finally {
    testing.value = undefined;
  }
}

async function remove(row: BusinessDatabase) {
  try {
    await ElMessageBox.confirm(`确认删除业务数据源“${row.name}”？`, "删除业务数据源", { type: "warning" });
  } catch {
    return;
  }
  try {
    await deleteBusinessDatabase(props.projectId, row.id);
    await load();
  } catch (error) {
    ElMessage.error(message(error, "删除失败"));
  }
}

onMounted(load);
</script>

<template>
  <div v-loading="loading">
    <div class="block-toolbar">
      <p class="config-description">数据清理、数据复制造数和参数化数据导出共用项目业务数据源。</p>
      <el-button type="primary" @click="open()">新增数据源</el-button>
    </div>
    <el-table :data="databases" border stripe empty-text="尚未配置业务数据源">
      <el-table-column prop="name" label="名称" min-width="140" />
      <el-table-column label="类型" width="115">
        <template #default="{ row }">{{ drivers.find((driver) => driver.value === row.databaseType)?.label }}</template>
      </el-table-column>
      <el-table-column prop="jdbcUrl" label="JDBC URL" min-width="240" show-overflow-tooltip />
      <el-table-column prop="username" label="用户名" min-width="110" />
      <el-table-column label="状态" width="80">
        <template #default="{ row }"><StatusTag :status="row.status" /></template>
      </el-table-column>
      <el-table-column label="操作" width="180" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" :loading="testing === row.id" :disabled="testing !== undefined" @click="test(row)">测试连接</el-button>
          <el-button link type="primary" @click="open(row)">编辑</el-button>
          <el-button link type="danger" @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-dialog v-model="dialog" :title="editing ? '编辑业务数据源' : '新增业务数据源'" width="min(640px, 94vw)">
      <el-form label-width="105px">
        <el-form-item label="名称" required><el-input v-model="form.name" maxlength="120" /></el-form-item>
        <el-form-item label="类型" required>
          <el-select :model-value="form.databaseType" @update:model-value="changeDatabaseType">
            <el-option v-for="driver in drivers" :key="driver.value" :label="driver.label" :value="driver.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="JDBC URL" required>
          <el-input v-model="form.jdbcUrl" :placeholder="exampleUrl(form.databaseType)" />
        </el-form-item>
        <el-form-item label="用户名"><el-input v-model="form.username" /></el-form-item>
        <el-form-item label="密码">
          <el-input v-model="form.passwordEncrypted" type="password" show-password autocomplete="new-password"
            :placeholder="editing ? '留空沿用已保存的密码' : ''" />
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="form.status">
            <el-option label="启用" value="active" />
            <el-option label="停用" value="inactive" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>
