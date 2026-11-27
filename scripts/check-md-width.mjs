#!/usr/bin/env node
// check-md-width.mjs — A03 公开仓 Markdown 行宽门（按「显示列」计宽，只减不增基线）
//
// 职责：对 A03 仓内指定 Markdown 文件的正文行宽做强制校验。
// 默认目标 = docs/api/inventory.md（task-1208 的首要对象）。
//
// 与 one/scripts/check-md-width.mjs 的差别（刻意并存，不合并）：
//   - one 侧按 JS 字符串长度（UTF-16 code unit）计宽，覆盖 A03 全量 docs+spec 总量基线；
//   - 本门按**显示列**计宽（CJK / 全角字符记 2 列），满足「单行 ≤200 显示列」的写作口径；
//   - 本门只守显式登记的文件，不做全仓扫描，避免与 one 侧双基线。
//
// 用法：
//   node scripts/check-md-width.mjs                    # 默认 enforce：超基线 exit 1
//   node scripts/check-md-width.mjs --enforce          # 显式声明（与默认等价）
//   node scripts/check-md-width.mjs --report-only      # 只报告，不设非零退出码
//   node scripts/check-md-width.mjs --list             # 逐文件列读数
//   node scripts/check-md-width.mjs --write-baseline   # 重算基线（只允许下调）
//   node scripts/check-md-width.mjs --path=docs/api/inventory.md   # 可重复，或逗号分隔
//   node scripts/check-md-width.mjs --root=<dir>       # 换扫描根（隔离副本 / 反证）
//
// 基线语义：每个文件允许的「超宽行数」上限。现读数高于基线 ⇒ 失败；低于基线 ⇒ 提示可收紧。
// 代码块（``` 围栏内）不计入行宽。`--write-baseline` 与 `--root` 互斥（基线只能由真实树生成）。
//
// 基线落盘走 `xh-baseline/v1`（`schema` / `generatedAt` / `entries`），由
// `scripts/check-baseline-schema.mjs` 统一校验；形状不对 ⇒ 本门按结构性失败处理，不猜。

import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { EXIT_CODES, parse, readJson, writeJson } from "../packages/devkit-core/src/kernel/index.mts";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(HERE, "..");
const BASELINE_PATH = path.join(ROOT, "scripts", "check-md-width.baseline.json");
const MAX_COLUMNS = 200;
const DEFAULT_PATHS = ["docs/api/inventory.md"];
const BASELINE_SCHEMA = "xh-baseline/v1";

// 声明式解析（devkit kernel）：`--root` / `--path` 都可重复、也都接受逗号分隔，
// 与改前的手写口径一致；未知参数由 kernel 抛错 ⇒ 按用法错（exit 2）处理，不静默忽略。
let values;
try {
  ({ values } = parse(process.argv.slice(2), {
    booleans: ["list", "report-only", "write-baseline", "enforce"],
    repeat: ["root", "path"],
  }));
} catch (err) {
  console.error(`[check-md-width] E_USAGE ${err.message} ⇒ 用法见文件头`);
  process.exit(EXIT_CODES.STRUCTURAL);
}

const splitList = (raw) =>
  (raw ?? [])
    .flatMap((v) => String(v).split(","))
    .map((s) => s.trim())
    .filter(Boolean);

const rootArg = splitList(values.root);
const pathArgs = splitList(values.path);
const list = values.list === true;
const reportOnly = values["report-only"] === true;
const writeBaseline = values["write-baseline"] === true;
const enforce = values.enforce === true;

if (rootArg.length > 1) {
  console.error("[check-md-width] --root 只接受一个值");
  process.exit(EXIT_CODES.STRUCTURAL);
}
if (writeBaseline && rootArg.length === 1) {
  console.error(
    "[check-md-width] --write-baseline 不接受 --root：基线必须由真实树生成，否则会覆盖仓库基线",
  );
  process.exit(EXIT_CODES.STRUCTURAL);
}

const scanRoot = rootArg.length === 1 ? path.resolve(rootArg[0]) : ROOT;
const targets = pathArgs.length > 0 ? pathArgs : DEFAULT_PATHS;

/** 显示列宽：CJK / 全角 / 制表等宽字符记 2，其余记 1。 */
function displayWidth(text) {
  let width = 0;
  for (const ch of text) {
    const cp = ch.codePointAt(0);
    const wide =
      (cp >= 0x1100 && cp <= 0x115f) || // Hangul Jamo
      (cp >= 0x2e80 && cp <= 0xa4cf) || // CJK 偏旁 ~ Yi
      (cp >= 0xac00 && cp <= 0xd7a3) || // Hangul 音节
      (cp >= 0xf900 && cp <= 0xfaff) || // CJK 兼容表意
      (cp >= 0xfe30 && cp <= 0xfe6f) || // CJK 兼容形式
      (cp >= 0xff00 && cp <= 0xff60) || // 全角 ASCII
      (cp >= 0xffe0 && cp <= 0xffe6); // 全角符号
    width += wide ? 2 : 1;
  }
  return width;
}

/**
 * 读基线：缺文件按「尚未生成」处理（seeding）。
 * 存在但形状不对：判定路径 ⇒ 结构性失败（不静默按 0 放行，也不兼容旧形状）；
 * `--write-baseline` 路径 ⇒ 按 seeding 重建（这正是修复入口，否则坏基线无法自愈）。
 */
function loadBaselineEntries({ repair = false } = {}) {
  if (!fs.existsSync(BASELINE_PATH)) return { seeding: true, entries: {} };
  let doc;
  try {
    doc = readJson(BASELINE_PATH);
  } catch (err) {
    console.error(`[check-md-width] 基线 JSON 解析失败：${BASELINE_PATH} — ${err.message}`);
    process.exit(EXIT_CODES.STRUCTURAL);
  }
  const entries = doc?.entries;
  const malformed =
    doc?.schema !== BASELINE_SCHEMA ||
    typeof doc.generatedAt !== "string" ||
    entries === null ||
    typeof entries !== "object" ||
    Array.isArray(entries);
  if (malformed) {
    if (!repair) {
      console.error(
        `[check-md-width] 基线不是 ${BASELINE_SCHEMA}（需 schema/generatedAt/entries）：${BASELINE_PATH}`,
      );
      process.exit(EXIT_CODES.STRUCTURAL);
    }
    console.log(`[check-md-width] NOTE 现有基线不符合 ${BASELINE_SCHEMA}，本次按重建处理：${BASELINE_PATH}`);
    return { seeding: true, entries: {} };
  }
  return { seeding: false, entries };
}

function scanFile(absPath) {
  const lines = fs.readFileSync(absPath, "utf8").split("\n");
  let inFence = false;
  let over = 0;
  let max = 0;
  let maxLine = 0;
  const offenders = [];
  lines.forEach((line, index) => {
    if (/^\s*(```|~~~)/.test(line)) {
      inFence = !inFence;
      return;
    }
    if (inFence) return;
    const width = displayWidth(line);
    if (width > max) {
      max = width;
      maxLine = index + 1;
    }
    if (width > MAX_COLUMNS) {
      over += 1;
      if (offenders.length < 10) offenders.push({ line: index + 1, width });
    }
  });
  return { over, max, maxLine, offenders };
}

const { seeding, entries: baseline } = loadBaselineEntries({ repair: writeBaseline });

const rows = [];
for (const rel of targets) {
  const key = rel.replace(/\\/g, "/").replace(/^\.\//, "");
  const abs = path.resolve(scanRoot, key);
  if (!fs.existsSync(abs)) {
    console.error(`[check-md-width] 目标不存在：${key}（root=${scanRoot}）`);
    process.exit(EXIT_CODES.STRUCTURAL);
  }
  const { over, max, maxLine, offenders } = scanFile(abs);
  rows.push({ file: key, over, max, maxLine, offenders, allowed: baseline[key] ?? 0 });
}

const violations = rows.filter((r) => r.over > r.allowed);
const tighten = rows.filter((r) => r.over < r.allowed);
const totalOver = rows.reduce((sum, r) => sum + r.over, 0);
const totalAllowed = rows.reduce((sum, r) => sum + r.allowed, 0);

if (writeBaseline) {
  const next = {};
  let lowered = 0;
  for (const r of rows) {
    const prev = baseline[r.file] ?? 0;
    if (!seeding && r.over > prev) {
      console.error(`[check-md-width] 拒绝抬高基线：${r.file} ${prev} → ${r.over}`);
      process.exit(EXIT_CODES.FAIL);
    }
    if (r.over < prev) lowered += 1;
    if (r.over > 0) next[r.file] = r.over;
  }
  writeJson(BASELINE_PATH, {
    schema: BASELINE_SCHEMA,
    generatedAt: new Date().toISOString(),
    entries: next,
  });
  console.log(
    `[check-md-width] 基线已重算：条目 ${Object.keys(next).length}，收紧 ${lowered}，总超宽行 ${totalOver}`,
  );
  process.exit(EXIT_CODES.OK);
}

if (list) {
  console.log(`md-width（A03，显示列）：${rows.length} 个文件，阈值 ${MAX_COLUMNS} 列（root=${scanRoot}）`);
  for (const r of rows) {
    console.log(`${r.file}\t超宽 ${r.over}\t基线 ${r.allowed}\t最长 ${r.max}（L${r.maxLine}）`);
  }
  process.exit(EXIT_CODES.OK);
}

console.log(`=== A03 Markdown 行宽（显示列，阈值 ${MAX_COLUMNS}；代码块不计）===`);
console.log(`  文件 ${rows.length} 个；超宽行合计 ${totalOver}，基线允许 ${totalAllowed}`);
for (const r of rows) {
  console.log(`  ${r.file}: 超宽 ${r.over} / 基线 ${r.allowed}；最长 ${r.max} 列（L${r.maxLine}）`);
  for (const o of r.offenders) console.log(`    L${o.line} ${o.width} 列`);
}
if (violations.length) {
  for (const r of violations) console.log(`  FAIL ${r.file}  超宽 ${r.over} > 基线 ${r.allowed}`);
} else {
  console.log("  无超基线文件");
}
for (const r of tighten) console.log(`  可收紧 ${r.file}: 基线 ${r.allowed} → 现 ${r.over}`);

if (violations.length && !reportOnly) {
  console.error(`\n[check-md-width] FAIL：${violations.length} 个文件超出行宽基线`);
  process.exitCode = EXIT_CODES.FAIL;
} else if (enforce && !violations.length) {
  console.log("  enforce：通过");
}
