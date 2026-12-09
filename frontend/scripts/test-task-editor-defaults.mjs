import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";

const taskEditorPath = fileURLToPath(new URL("../src/views/TaskEditor.vue", import.meta.url));
const source = await readFile(taskEditorPath, "utf8");

assert.match(
  source,
  /form\.rampUpMinutes\s*=\s*minutesFromSeconds\(step\?\.rampUpSeconds\s*\?\?\s*60\)/,
  "预热分钟数回填必须保留 0，只能在值为空时使用默认 1 分钟"
);

assert.match(
  source,
  /rampUpSeconds:\s*secondsFromMinutes\(form\.rampUpMinutes\)/,
  "保存任务时必须将预热分钟数转换为接口使用的秒数"
);
