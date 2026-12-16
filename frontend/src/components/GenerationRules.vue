<script lang="ts">
import type { GenerationRule } from "../api/dataGeneration";

export type DraftRule = Pick<GenerationRule, "kind" | "prefix" | "digits"> & { columns: string[]; enumText?: string };

export function sequenceRule(columns: string[] = []): DraftRule {
  return { columns, kind: "sequence", prefix: "", digits: 8 };
}

export function enumValues(text?: string) {
  return (text ?? "").split(/[\n,，]/).map((value) => value.trim()).filter(Boolean);
}
</script>

<script setup lang="ts">
import { ElMessage, type FormItemRule } from "element-plus";
import { computed, nextTick, ref } from "vue";

const props = defineProps<{ rules: DraftRule[]; path: string; columns: string[]; shared?: boolean; primary?: boolean; excluded?: string[] }>();
const grid = ref<HTMLElement>();
const keywords = ref<Record<number, string>>({});
const bulk = ref(false);
const names = ref("");
const required = (message: string): FormItemRule => ({ required: true, whitespace: true, message, trigger: ["blur", "change"] });
const validation = {
  columns: [{
    required: true, type: "array", min: 1, message: "请选择或输入字段名", trigger: "change",
  }],
  kind: [required("请选择取值方式")],
  prefix: [required("请填写前缀")],
  digits: [{ required: true, type: "integer", min: 1, max: 1000, message: "请填 1 至 1000", trigger: ["blur", "change"] }],
  enumText: [{
    required: true,
    validator(_rule, value, callback) {
      callback(enumValues(value).length ? undefined : new Error("请填写至少一个枚举值"));
    },
    trigger: ["blur", "change"],
  }],
} satisfies Record<string, FormItemRule[]>;

const options = computed(() => {
  const excluded = new Set(props.excluded?.map((name) => name.trim().toLowerCase()));
  const owners = new Map<string, number>();
  props.rules.forEach((rule, index) => {
    for (const name of rule.columns) owners.set(name.trim().toLowerCase(), index);
  });
  return props.rules.map((_, index) => {
    const keyword = keywords.value[index]?.trim().toLowerCase() ?? "";
    return props.columns.filter((name) => {
      const key = name.toLowerCase();
      return !excluded.has(key) && (owners.get(key) ?? index) === index && key.includes(keyword);
    });
  });
});

function enterField(event: KeyboardEvent, index: number) {
  if (event.isComposing || options.value[index].length || !(event.target instanceof HTMLInputElement)) return;
  const name = event.target.value.trim();
  if (!name) return;
  event.preventDefault();
  event.stopPropagation();
  const selected = props.rules[index].columns;
  if (!selected.some((item) => item.toLowerCase() === name.toLowerCase())) selected.push(name);
  event.target.blur();
}

async function append(columns: string[], separate = false) {
  const start = props.rules.length;
  if (separate) props.rules.push(...columns.map((name) => sequenceRule([name])));
  else props.rules.push(sequenceRule(columns));
  await nextTick();
  const row = grid.value?.querySelectorAll<HTMLElement>(".rule-row")[start];
  if (row && grid.value) grid.value.scrollTop = row.offsetTop - row.offsetHeight;
  row?.querySelectorAll("input")[columns[0] ? 2 : 0]?.focus();
}

function addFields(separate: boolean) {
  const used = new Set([...(props.excluded ?? []), ...props.rules.flatMap((rule) => rule.columns)].map((name) => name.trim().toLowerCase()));
  const fields: string[] = [];
  for (const name of names.value.split(/[\s,，]+/)) {
    if (!name || used.has(name.toLowerCase())) continue;
    fields.push(name);
    used.add(name.toLowerCase());
  }
  if (!fields.length) {
    ElMessage.warning("请填写尚未添加的字段名");
    return;
  }
  bulk.value = false;
  names.value = "";
  void append(fields, separate);
}
</script>

<template>
  <section class="rule-editor" :class="{ 'key-editor': primary }" :aria-label="primary ? '主键规则' : shared ? '共享字段' : '字段规则'">
    <div v-if="primary" class="key-bar">
      <span>主键规则</span>
      <slot />
      <el-button link type="primary" @click="append([])">添加主键</el-button>
    </div>
    <div v-else class="rule-bar">
      <strong>{{ shared ? "共享字段" : "字段规则" }} <small>{{ rules.length }}</small></strong>
      <span v-if="shared" class="hint">适用于所有分组的同名字段，表内规则和关联优先</span>
      <el-popover v-model:visible="bulk" trigger="click" :width="310" placement="bottom-end">
        <template #reference><el-button link type="primary">批量添加</el-button></template>
        <el-input v-model="names" type="textarea" :rows="5" aria-label="批量字段名" placeholder="粘贴字段名，用逗号、空格或换行分隔，重复字段自动跳过" />
        <div class="bulk-actions">
          <el-button size="small" @click="bulk = false">取消</el-button>
          <el-button size="small" @click="addFields(true)">分别添加</el-button>
          <el-button size="small" type="primary" @click="addFields(false)">添加为一条规则</el-button>
        </div>
      </el-popover>
      <el-button type="primary" plain @click="append([])">{{ shared ? "添加共享字段" : "添加规则" }}</el-button>
    </div>
    <div v-if="rules.length" ref="grid" class="rule-grid">
      <div v-if="!primary" class="rule-line rule-head">
        <span>字段名（可多选）</span><span>取值方式</span><span class="wide">规则参数</span><span>操作</span>
      </div>
      <div v-for="(rule, i) in rules" :key="i" class="rule-line rule-row">
        <el-form-item :prop="path + '.' + i + '.columns'" :rules="validation.columns">
          <el-select v-model="rule.columns" multiple filterable default-first-option reserve-keyword
            :allow-create="!options[i].length"
            :filter-method="(text: string) => keywords[i] = text"
            @keydown.enter.capture="enterField($event, i)"
            @visible-change="(open: boolean) => { if (!open) delete keywords[i]; }"
            collapse-tags collapse-tags-tooltip :max-collapse-tags="primary ? 1 : 2" :aria-label="primary ? '主键字段' : '字段名'"
            placeholder="选择或输入后回车">
            <el-option v-for="name in options[i]" :key="name" :value="name" :label="name" />
          </el-select>
        </el-form-item>
        <el-form-item :prop="path + '.' + i + '.kind'" :rules="validation.kind">
          <el-select v-model="rule.kind" aria-label="取值方式">
            <el-option :label="primary ? '递增编号' : '循环递增'" value="sequence" />
            <el-option label="枚举轮询" value="enum" />
            <el-option label="由数据库赋值" value="default" />
          </el-select>
        </el-form-item>
        <template v-if="rule.kind === 'sequence'">
          <el-form-item :prop="path + '.' + i + '.prefix'" :rules="validation.prefix">
            <el-input v-model="rule.prefix" aria-label="前缀" placeholder="例如 BA"><template #prepend>前缀</template></el-input>
          </el-form-item>
          <el-form-item :prop="path + '.' + i + '.digits'" :rules="validation.digits">
            <el-input-number v-model="rule.digits" aria-label="数字位数" :min="1" :max="1000" :precision="0" :controls="false">
              <template #suffix>位数字</template>
            </el-input-number>
          </el-form-item>
        </template>
        <el-form-item v-else-if="rule.kind === 'enum'" class="wide" :prop="path + '.' + i + '.enumText'" :rules="validation.enumText">
          <el-input v-model="rule.enumText" aria-label="枚举值" placeholder="枚举值，用逗号分隔，例如 ind01, ind02" />
        </el-form-item>
        <span v-else class="wide hint">写入时忽略此列</span>
        <el-button link type="danger" @click="rules.splice(i, 1)">移除</el-button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.rule-bar { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 12px; min-height: 28px; }
.rule-bar strong { font-size: 14px; }
.rule-bar small { color: var(--el-text-color-secondary); margin-left: 4px; font-weight: normal; }
.rule-bar :deep(.el-button + .el-button) { margin: 0; }
.rule-bar :deep(.el-button.is-link) { margin-left: auto; }
.hint { color: var(--el-text-color-secondary); font-size: 12px; }
.bulk-actions { display: flex; justify-content: flex-end; margin-top: 10px; }
.rule-grid { position: relative; margin-top: 6px; max-height: min(30vh, 274px); overflow: auto; scroll-padding-top: 34px; }
.rule-line { display: grid; grid-template-columns: minmax(145px, 1.4fr) minmax(122px, .9fr) minmax(136px, 1fr) minmax(108px, .7fr) 42px; gap: 8px; align-items: center; padding: 3px 8px; min-width: 596px; border-bottom: 1px solid var(--el-border-color-lighter); }
.rule-head { position: sticky; top: 0; min-height: 28px; z-index: 3; font-size: 12px; color: var(--el-text-color-secondary); background: var(--el-fill-color-light); }
.rule-head span:last-child { text-align: center; }
.rule-row:hover { background: var(--el-fill-color-lighter); }
.rule-line :deep(.el-form-item) { min-width: 0; margin: 0; }
.rule-line :deep(.el-form-item.is-error) { margin-bottom: 16px; }
.rule-line :deep(.el-input-number) { width: 100%; }
.rule-line :deep(.el-input-group__prepend) { padding: 0 8px; }
.wide { grid-column: span 2; }
.key-bar { display: flex; align-items: center; gap: 8px; line-height: 18px; font-size: 13px; margin-bottom: 3px; }
.key-bar :deep(.el-button.is-link) { min-height: 18px; height: 18px; margin-left: auto; }
.key-editor .rule-grid { margin: 0; }
.key-editor .rule-line { padding: 0; border: 0; min-width: 568px; }
.key-editor .rule-line + .rule-line { margin-top: 5px; }
.rule-line :deep(.el-select__wrapper.is-filterable) { height: auto; }
</style>
