// vendored — 禁止手改
// upstream: .agents/skills/doc/scripts/check-md-width.mjs
// sha256: 8bdf5110727406639b346734a2136949725d8893cfe18f21a1e77f979f55649d  synced: 2026-11-30
// 改上游后跑: node scripts/sync-vendored.mjs --repo <repo> --skill doc --file check-md-width.mjs
// check-md-width.mjs — Markdown 行宽 + 段落级判据（单算法：显示列，CJK/全角记 2）
//
// 上游唯一实现（task-1313）：one 侧 scripts/check-md-width.mjs 与 A03 侧
// packages/xhkit/src/checks/markdown/vendored/check-md-width.mjs 都从这里派生/委派。
//
// 两条判据轴：
//   1. 行宽：逐行显示列 > 阈值（默认 200）计入「超宽行」，按文件基线只减不增；
//   2. 段落级：连续非空行按 doc-design §2.5 合并成逻辑段落（硬换行不断段），
//      > 400 列 WARN、> 600 列 ERROR；门是否红按「分组基线 maxBlock 只减不增」判定。
//
// 合并规则（与 `.agents/skills/doc/references/doc-design/SKILL.md` §2.5 同一口径）：
//   - 空行断段；
//   - 后一行以 `#` / `-` / `|` / ``` 起头 ⇒ 新块，不与上段合并；
//   - 前一行以这些块级标记起头 ⇒ 该行本身不向外合并；
//   - 行尾两个及以上空格或反斜杠是硬换行：照旧合并、长度照算，只额外计入硬换行指纹；
//   - 代码围栏内不参与合并、不计列宽。
//
// 用法：
//   node .agents/skills/doc/scripts/check-md-width.mjs [--repo=<dir>] [--config=<file>]
//        [--baseline=<file>] [--root=<dir>] [--list] [--report-only] [--write-baseline]
//        [--allow-metric-migration --reason=<text>] [--json]
//
// 默认：repo = cwd；配置 = <repo>/scripts/skills-audit.config.json（存在时），
//       否则基线 = <repo>/scripts/check-md-width.baseline.json（xh-baseline/v1）。
// `--root` 只换扫描根（隔离副本 / 反证），基线仍从 repo 读。
// `--write-baseline` 与 `--root` 互斥（基线只能由真实树生成）。

import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { execFileSync } from "node:child_process";

export const DEFAULT_MAX_COLUMNS = 200;
export const PARAGRAPH_WARN_COLUMNS = 400;
export const PARAGRAPH_ERROR_COLUMNS = 600;
export const BASELINE_SCHEMA = "xh-baseline/v1";
export const VENDOR_EXCLUDE_GLOB = "vendor/**";
export const VENDOR_SNAPSHOT_FILES = [
  ".agents/skills/html-visual-production/references/diagrams.md",
  ".agents/skills/html-visual-production/references/extras.md",
  ".agents/skills/html-visual-production/references/kit.md",
  ".agents/skills/html-visual-production/references/machines.md",
  ".agents/skills/html-visual-production/references/motion.md",
  ".agents/skills/html-visual-production/references/plans.md",
  ".agents/skills/html-visual-production/references/slides.md",
  ".agents/skills/html-visual-production/references/style-guide.md",
  ".agents/skills/html-visual-production/references/themes.md",
  ".agents/skills/html-visual-production/references/video.md",
];

const HERE = path.dirname(fileURLToPath(import.meta.url));

/** A file under any third-party `vendor/` subtree is a verbatim snapshot, not one-authored prose. */
export function isVendorSnapshot(relativePath) {
  const normalized = relativePath.replace(/\\/g, "/");
  if (VENDOR_SNAPSHOT_FILES.includes(normalized)) return true;
  const parts = normalized.split("/");
  return parts.some((part) => part === "vendor");
}

/** 显示列宽：CJK / 全角 / 制表等宽字符记 2，其余记 1。 */
export function displayWidth(text) {
  let width = 0;
  for (const ch of text) {
    const cp = ch.codePointAt(0);
    const wide =
      (cp >= 0x1100 && cp <= 0x115f) ||
      (cp >= 0x2e80 && cp <= 0xa4cf) ||
      (cp >= 0xac00 && cp <= 0xd7a3) ||
      (cp >= 0xf900 && cp <= 0xfaff) ||
      (cp >= 0xfe30 && cp <= 0xfe6f) ||
      (cp >= 0xff00 && cp <= 0xff60) ||
      (cp >= 0xffe0 && cp <= 0xffe6);
    width += wide ? 2 : 1;
  }
  return width;
}

const FENCE = /^\s*(```|~~~)/;
const BLOCK_START = /^\s*(#|-|\||```|~~~)/;
const HARD_BREAK = /(  +|\\)$/;
/** 行尾硬换行标记（两空格 / 反斜杠）不参与渲染宽度：测段落宽度前先剥掉。 */
const TRAILING_HARD_BREAK = /[ \\]+$/;

/** 行宽扫描：返回超宽行数、最长行、最长行号。 */
export function scanLines(text, maxColumns = DEFAULT_MAX_COLUMNS) {
  let inFence = false;
  let over = 0;
  let max = 0;
  let maxLine = 0;
  const offenders = [];
  text.split("\n").forEach((line, index) => {
    if (FENCE.test(line)) {
      inFence = !inFence;
      return;
    }
    if (inFence) return;
    const width = displayWidth(line);
    if (width > max) {
      max = width;
      maxLine = index + 1;
    }
    if (width > maxColumns) {
      over += 1;
      if (offenders.length < 10) offenders.push({ line: index + 1, width });
    }
  });
  return { over, max, maxLine, offenders };
}

/**
 * 按 doc-design §2.5 合并逻辑段落。
 * 返回 [{ width, hardBreaks, startLine, lineCount }]；硬换行只计数、不断段。
 */
export function mergeParagraphs(text) {
  const lines = text.split("\n");
  const blocks = [];
  let inFence = false;
  let current = [];
  let hardBreaks = 0;
  let startLine = 0;

  const flush = () => {
    if (current.length === 0) return;
    const width = current.reduce((sum, item) => sum + item.width, 0) + (current.length - 1);
    blocks.push({ width, hardBreaks, startLine, lineCount: current.length });
    current = [];
    hardBreaks = 0;
    startLine = 0;
  };

  lines.forEach((line, index) => {
    if (FENCE.test(line)) {
      inFence = !inFence;
      flush();
      return;
    }
    if (inFence) return;
    if (line.trim() === "") {
      flush();
      return;
    }
    if (BLOCK_START.test(line)) {
      flush();
      blocks.push({
        width: displayWidth(line.replace(TRAILING_HARD_BREAK, "")),
        hardBreaks: 0,
        startLine: index + 1,
        lineCount: 1,
      });
      return;
    }
    if (current.length === 0) startLine = index + 1;
    if (HARD_BREAK.test(line)) hardBreaks += 1;
    current.push({ width: displayWidth(line.replace(TRAILING_HARD_BREAK, "")) });
  });
  flush();
  return blocks;
}

/** 段落级读数：最宽块、>400 / >600 计数、硬换行指纹。 */
export function scanParagraphs(text) {
  const blocks = mergeParagraphs(text);
  let maxBlock = 0;
  let hardBreaks = 0;
  let overWarn = 0;
  let overError = 0;
  for (const block of blocks) {
    if (block.width > maxBlock) maxBlock = block.width;
    hardBreaks += block.hardBreaks;
    if (block.width > PARAGRAPH_WARN_COLUMNS) overWarn += 1;
    if (block.width > PARAGRAPH_ERROR_COLUMNS) overError += 1;
  }
  return { maxBlock, hardBreaks, overWarn, overError, blocks: blocks.length };
}

function splitList(raw) {
  return (raw ?? [])
    .flatMap((value) => String(value).split(","))
    .map((item) => item.trim())
    .filter(Boolean);
}

export function parseArgs(argv) {
  const values = { flags: new Set(), options: new Map() };
  for (const arg of argv) {
    if (!arg.startsWith("--")) {
      values.flags.add(arg);
      continue;
    }
    const eq = arg.indexOf("=");
    if (eq < 0) {
      values.flags.add(arg.slice(2));
      continue;
    }
    const key = arg.slice(2, eq);
    const value = arg.slice(eq + 1);
    const list = values.options.get(key) ?? [];
    list.push(value);
    values.options.set(key, list);
  }
  return values;
}

function readJson(file) {
  try {
    return JSON.parse(fs.readFileSync(file, "utf8"));
  } catch (error) {
    throw new Error(`读不到合法 JSON：${file} — ${error.message}`);
  }
}

function walk(root, entry, pruneDirs, out) {
  const abs = path.resolve(root, entry);
  if (entry.toLowerCase().endsWith(".md")) {
    if (fs.existsSync(abs)) out.push(abs);
    return;
  }
  const stack = [abs];
  while (stack.length) {
    const dir = stack.pop();
    let entries;
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
      continue;
    }
    for (const dirent of entries) {
      const full = path.join(dir, dirent.name);
      if (dirent.isDirectory()) {
        if (!pruneDirs.has(dirent.name)) stack.push(full);
      } else if (dirent.name.toLowerCase().endsWith(".md")) {
        out.push(full);
      }
    }
  }
}

function collect(root, entries, pruneDirs) {
  const files = [];
  for (const entry of entries) walk(root, entry, pruneDirs, files);
  return [...new Set(files.map((file) => path.resolve(file)))].sort();
}

/** 单文件 hook 没有全量基线：以 HEAD 同名文件为基线，只拦新增/变宽的超宽行。 */
function headLineBaseline(scanRoot, rel, maxColumns) {
  try {
    const text = execFileSync("git", ["-C", scanRoot, "show", `HEAD:${rel}`], {
      encoding: "utf8",
      maxBuffer: 32 * 1024 * 1024,
      windowsHide: true,
    });
    return scanLines(text, maxColumns).over;
  } catch {
    return 0;
  }
}

export function runGate(options) {
  const {
    repoRoot,
    scanRoot = repoRoot,
    configPath = null,
    baselinePath = null,
    list = false,
    reportOnly = false,
    writeBaseline = false,
    allowMigration = false,
    json = false,
    stdout = process.stdout,
    stderr = process.stderr,
  } = options;

  const config = configPath && fs.existsSync(configPath) ? readJson(configPath) : null;
  const maxColumns = config?.mdWidthMaxColumns ?? DEFAULT_MAX_COLUMNS;
  const roots = options.rootsOverride?.length
    ? options.rootsOverride
    : (config?.mdWidthRoots ?? ["A03-xihe/docs", "A03-xihe/spec"]);
  const paragraphRoots = config?.mdParagraphRoots ?? null;
  const warnAt = config?.mdParagraphWarnColumns ?? PARAGRAPH_WARN_COLUMNS;
  const errorAt = config?.mdParagraphErrorColumns ?? PARAGRAPH_ERROR_COLUMNS;
  const pruneDirs = new Set(config?.pruneDirNames ?? ["node_modules", ".git", ".venv", "target", "dist", "tmp", ".local"]);

  // 基线：config 模式读 mdWidthBaseline/mdParagraphBaseline；entries 模式读 xh-baseline/v1。
  let seeding = false;
  let lineBaseline = {};
  let paragraphBaseline = {};
  let baselineDoc = null;
  if (config) {
    seeding = config.mdWidthBaseline === undefined;
    lineBaseline = config.mdWidthBaseline ?? {};
    paragraphBaseline = config.mdParagraphBaseline ?? {};
  } else if (baselinePath) {
    if (fs.existsSync(baselinePath)) {
      baselineDoc = readJson(baselinePath);
      const malformed =
        baselineDoc?.schema !== BASELINE_SCHEMA ||
        typeof baselineDoc.generatedAt !== "string" ||
        typeof baselineDoc.entries !== "object" ||
        baselineDoc.entries === null ||
        Array.isArray(baselineDoc.entries);
      if (malformed && !writeBaseline) {
        stderr.write(`[check-md-width] 基线不是 ${BASELINE_SCHEMA}：${baselinePath}\n`);
        return 2;
      }
      seeding = malformed;
      lineBaseline = malformed ? {} : baselineDoc.entries;
    } else {
      seeding = true;
    }
  } else {
    stderr.write("[check-md-width] 缺配置：既没有 --config，也没有 --baseline\n");
    return 2;
  }

  const files = collect(scanRoot, roots, pruneDirs);
  const targeted = options.rootsOverride?.length === 1 && options.rootsOverride[0].toLowerCase().endsWith(".md");
  const rows = files.map((abs) => {
    const rel = path.relative(scanRoot, abs).replace(/\\/g, "/");
    const text = fs.readFileSync(abs, "utf8");
    const line = scanLines(text, maxColumns);
    const allowed = lineBaseline[rel] ?? (targeted ? headLineBaseline(scanRoot, rel, maxColumns) : 0);
    return { file: rel, abs, ...line, allowed, vendor: isVendorSnapshot(rel) };
  });
  rows.sort((a, b) => b.over - a.over || a.file.localeCompare(b.file));

  const lineViolations = rows.filter((row) => row.over > row.allowed && !row.vendor);
  const lineTighten = rows.filter((row) => row.over < row.allowed);
  const vendorRows = rows.filter((row) => row.vendor);
  const totalOver = rows.reduce((sum, row) => sum + row.over, 0);
  const totalAllowed = rows.reduce((sum, row) => sum + row.allowed, 0);

  const groups = [];
  if (paragraphRoots && Object.keys(paragraphRoots).length) {
    for (const [name, groupRoots] of Object.entries(paragraphRoots)) {
      let maxBlock = 0;
      let hardBreaks = 0;
      let overWarn = 0;
      let overError = 0;
      let worst = null;
      for (const abs of collect(scanRoot, groupRoots, pruneDirs)) {
        const reading = scanParagraphs(fs.readFileSync(abs, "utf8"));
        hardBreaks += reading.hardBreaks;
        overWarn += reading.overWarn;
        overError += reading.overError;
        if (reading.maxBlock > maxBlock) {
          maxBlock = reading.maxBlock;
          worst = path.relative(scanRoot, abs).replace(/\\/g, "/");
        }
      }
      const base = paragraphBaseline[name];
      const baselineMax = typeof base === "number" ? base : base?.maxBlock;
      groups.push({ name, maxBlock, hardBreaks, overWarn, overError, worst, baselineMax });
    }
  }
  const paragraphViolations = groups.filter(
    (group) => typeof group.baselineMax === "number" && group.maxBlock > group.baselineMax,
  );
  const unseededErrors = groups.filter(
    (group) => typeof group.baselineMax !== "number" && group.maxBlock > errorAt,
  );
  const paragraphTighten = groups.filter(
    (group) => typeof group.baselineMax === "number" && group.maxBlock < group.baselineMax,
  );
  const warnBlocks = groups.reduce((sum, group) => sum + group.overWarn, 0);
  const errorBlocks = groups.reduce((sum, group) => sum + group.overError, 0);
  const hardBreakTotal = groups.reduce((sum, group) => sum + group.hardBreaks, 0);

  if (writeBaseline) {
    const nextLines = {};
    let lowered = 0;
    for (const row of rows) {
      const prev = lineBaseline[row.file] ?? 0;
      if (!seeding && row.over > prev && !allowMigration) {
        stderr.write(`[check-md-width] 拒绝抬高基线：${row.file} ${prev} → ${row.over}`
          + "（度量迁移需 --allow-metric-migration --reason=...）\n");
        return 1;
      }
      if (row.over < prev) lowered += 1;
      if (row.over > 0) nextLines[row.file] = row.over;
    }
    const nextParagraph = {};
    for (const group of groups) {
      nextParagraph[group.name] = { maxBlock: group.maxBlock, hardBreaks: group.hardBreaks };
    }
    if (config) {
      config.mdWidthBaseline = nextLines;
      config.mdParagraphBaseline = nextParagraph;
      fs.writeFileSync(configPath, `${JSON.stringify(config, null, 2)}\n`, "utf8");
    } else {
      fs.writeFileSync(baselinePath, `${JSON.stringify({
        schema: BASELINE_SCHEMA,
        generatedAt: new Date().toISOString(),
        entries: nextLines,
      }, null, 2)}\n`, "utf8");
    }
    stdout.write(`[check-md-width] 基线已重算：行条目 ${Object.keys(nextLines).length}，`
      + `段落组 ${Object.keys(nextParagraph).length}，收紧 ${lowered}，总超宽行 ${totalOver}\n`);
    return 0;
  }

  if (list) {
    stdout.write(`md-width（显示列）：${rows.length} 个文件，阈值 ${maxColumns} 列（root=${scanRoot}）\n`);
    for (const row of rows) {
      stdout.write(`${row.file}\t超宽 ${row.over}\t基线 ${row.allowed}\t最长 ${row.max}（L${row.maxLine}）\n`);
    }
    for (const group of groups) {
      stdout.write(`# ${group.name}\tmaxBlock ${group.maxBlock}\t基线 ${group.baselineMax ?? "-"}`
        + `\t>400 ${group.overWarn}\t>600 ${group.overError}\thardBreaks ${group.hardBreaks}\n`);
    }
    return 0;
  }

  if (json) {
    stdout.write(`${JSON.stringify({
      files: rows.map((row) => ({
        file: row.file, over: row.over, allowed: row.allowed, max: row.max, maxLine: row.maxLine, vendor: row.vendor,
      })),
      paragraphs: groups,
      totals: {
        over: totalOver, allowed: totalAllowed, warnBlocks, errorBlocks, hardBreaks: hardBreakTotal,
        vendorFiles: vendorRows.length, vendorOver: vendorRows.reduce((sum, row) => sum + row.over, 0),
      },
    }, null, 2)}\n`);
  } else {
    stdout.write(`=== Markdown 行宽（显示列；${rows.length} 文件；阈值 ${maxColumns}；代码块不计）===\n`);
    stdout.write(`  超宽行合计 ${totalOver}，基线允许 ${totalAllowed}\n`);
    if (lineViolations.length) {
      for (const row of lineViolations) {
        stdout.write(`  FAIL ${row.file}  超宽 ${row.over} > 基线 ${row.allowed}（最长 ${row.max} 列）\n`);
      }
    } else {
      stdout.write("  无超基线文件\n");
    }
    if (vendorRows.length) {
      stdout.write(`  排除面: ${VENDOR_EXCLUDE_GLOB} + ${VENDOR_SNAPSHOT_FILES.length} 份 references 快照 ×${vendorRows.length} 文件`
        + `（${vendorRows.reduce((sum, row) => sum + row.over, 0)} 条超宽未计入）\n`);
    }
    for (const row of lineTighten.slice(0, 20)) {
      stdout.write(`  可收紧 ${row.file}: 基线 ${row.allowed} → 现 ${row.over}\n`);
    }
    if (groups.length) {
      stdout.write(`=== 段落级（合并软换行；> ${warnAt} WARN / > ${errorAt} ERROR；显示列）===\n`);
      for (const group of groups) {
        const verdict = typeof group.baselineMax === "number"
          ? (group.maxBlock > group.baselineMax ? "FAIL" : "OK")
          : (group.maxBlock > errorAt ? "FAIL" : "OK");
        stdout.write(`  ${verdict} ${group.name}  maxBlock ${group.maxBlock} / 基线 `
          + `${group.baselineMax ?? "-"}；>400 ${group.overWarn}，>600 ${group.overError}，`
          + `hardBreaks ${group.hardBreaks}${group.worst ? `（worst ${group.worst}）` : ""}\n`);
      }
      for (const group of paragraphTighten) {
        stdout.write(`  可收紧 ${group.name}: 段落基线 ${group.baselineMax} → 现 ${group.maxBlock}\n`);
      }
    }
  }

  const failed = lineViolations.length + paragraphViolations.length + unseededErrors.length;
  if (failed > 0) {
    if (!reportOnly) {
      stderr.write(`\n[check-md-width] FAIL：行宽 ${lineViolations.length} 文件，`
        + `段落 ${paragraphViolations.length + unseededErrors.length} 组\n`);
      return 1;
    }
  }
  if (options.enforce) stdout.write("  enforce：通过\n");
  return 0;
}

export function main(argv = process.argv.slice(2), cwd = process.cwd()) {
  const parsed = parseArgs(argv);
  const opt = (name) => splitList(parsed.options.get(name));
  const flag = (name) => parsed.flags.has(name);
  const repoRoot = path.resolve(cwd, opt("repo")[0] ?? ".");
  const configArg = opt("config")[0];
  const baselineArg = opt("baseline")[0];
  const rootsOverride = opt("roots");
  const configPath = configArg
    ? path.resolve(cwd, configArg)
    : path.join(repoRoot, "scripts", "skills-audit.config.json");
  const baselinePath = baselineArg
    ? path.resolve(cwd, baselineArg)
    : path.join(repoRoot, "scripts", "check-md-width.baseline.json");
  const hasConfig = fs.existsSync(configPath);
  const rootArg = opt("root")[0];
  if (flag("write-baseline") && rootArg) {
    process.stderr.write("[check-md-width] --write-baseline 不接受 --root\n");
    return 2;
  }
  return runGate({
    repoRoot,
    scanRoot: rootArg ? path.resolve(cwd, rootArg) : repoRoot,
    configPath: hasConfig ? configPath : null,
    baselinePath: hasConfig ? null : baselinePath,
    rootsOverride,
    list: flag("list"),
    reportOnly: flag("report-only"),
    writeBaseline: flag("write-baseline"),
    allowMigration: flag("allow-metric-migration"),
    json: flag("json"),
    enforce: flag("enforce"),
  });
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  process.exitCode = main();
}

export const __internals = { HERE, pathToFileURL };
