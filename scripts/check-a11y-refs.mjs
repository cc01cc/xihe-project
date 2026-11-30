#!/usr/bin/env node
/**
 * Static gate for accessible-name literals in e2e specs.
 *
 * The UI localizes aria-label/title/placeholder; an e2e spec that still queries the old
 * literal (especially an English one whose key now has a Chinese value) breaks only when
 * the locale changes. This scans getByRole(name)/getByLabel()/getByTitle() literals and
 * compares them with the zh-CN/en-US values collected from the locale modules.
 *
 * Exit 0 = no findings; 1 = findings (only with `--enforce`); 2 = parser/config failure.
 * **Empty extraction is exit 1 regardless of report-only** (task-1035): a gate that scans
 * nothing must not look green. Locale values are read from `src/i18n/messages/*.ts` in the
 * order `src/i18n/index.ts` imports them (task-1027 split); a single-file index is still
 * supported for fixtures/legacy trees.
 * **task-1137**：域文件不再按旧文件名假设平铺，而是按 `i18n-scan.mjs` 的同一导出契约读
 * （普通域 `{messages}` / 分片 `{i18nRoot, shardMessages}`），合并复用 `shard-merge.ts` 的
 * `mergeMessages`、叶子集合复用 `flatten-keys.ts` 的 `flattenI18nKeys` 并逐项硬对齐 ——
 * 不在这份门里再造第三套解析器。抽取数（`keys`）必须等于 `flattenI18nKeys` 的总数。
 * `--min-keys` defaults to 0 (fixtures); the real tree wiring passes an explicit floor so a
 * silent empty extraction fails there too.
 * **Default is report-only**: findings are printed but exit stays 0;
 * pass `--enforce` to make findings fail the gate. This lets the window start report-only and tighten
 * to enforce after the WP cleanup reaches findings=0 for two consecutive windows.
 * Exemptions: getByTestId (not scanned), RegExp arguments, and `// a11y-literal-allow`.
 */
import fs from "node:fs";
import path from "node:path";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const DEFAULT_UI = path.resolve(HERE, "../packages/ui");
/** 真实树的抽取下限：task-1027 拆分后实测 zh/en 各 3,773 键，取整数 3,500 作地板。 */
const REAL_TREE_MIN_KEYS = 3500;

function parseArgs(argv) {
  const out = { ui: DEFAULT_UI, json: false, reportOnly: true, minKeys: null, i18nDir: null };
  for (let i = 0; i < argv.length; i += 1) {
    if (argv[i] === "--ui") out.ui = path.resolve(argv[++i]);
    else if (argv[i] === "--json") out.json = true;
    else if (argv[i] === "--enforce") out.reportOnly = false;
    else if (argv[i] === "--report-only") out.reportOnly = true;
    else if (argv[i] === "--min-keys") out.minKeys = Number(argv[++i]);
    else if (argv[i] === "--i18n-dir") out.i18nDir = path.resolve(argv[++i]);
    else throw new Error("unknown argument: " + argv[i]);
  }
  if (out.minKeys !== null && (!Number.isFinite(out.minKeys) || out.minKeys < 0)) {
    throw new Error("--min-keys 必须是非负数字");
  }
  // 真实树（未显式给 --ui 或指向主检出）跑真实下限；夹具树默认不设地板，由 --min-keys 显式开。
  if (out.minKeys === null && out.ui === DEFAULT_UI) out.minKeys = REAL_TREE_MIN_KEYS;
  return out;
}

/** TS 解析器优先从被测树取（隔离副本可能自带 package.json），取不到回退真实 UI 包。 */
function loadTypescript(uiDir) {
  for (const dir of [uiDir, DEFAULT_UI]) {
    try {
      return createRequire(path.join(dir, "package.json"))("typescript");
    } catch {
      /* 继续尝试下一个 */
    }
  }
  throw new Error("E_TS_MISSING: 找不到 typescript");
}

function walkDir(dir, out) {
  if (!fs.existsSync(dir)) return;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) walkDir(full, out);
    else if (entry.name.endsWith(".ts")) out.push(full);
  }
}

function propertyName(node) {
  return node?.name && typeof node.name.text === "string" ? node.name.text : null;
}

function flatten(ts, value, prefix, locale, records) {
  const K = ts.SyntaxKind;
  if (!value || value.kind !== K.ObjectLiteralExpression) return;
  for (const prop of value.properties) {
    if (prop.kind !== K.PropertyAssignment) continue;
    const key = propertyName(prop);
    if (!key) continue;
    const next = prefix ? prefix + "." + key : key;
    const init = prop.initializer;
    if (init.kind === K.ObjectLiteralExpression) flatten(ts, init, next, locale, records);
    else if (init.kind === K.StringLiteral || init.kind === K.NoSubstitutionTemplateLiteral) {
      records.push({ key: next, locale, value: init.text });
    }
  }
}

function collectMessages(ts, file) {
  const text = fs.readFileSync(file, "utf8");
  const source = ts.createSourceFile(file, text, ts.ScriptTarget.Latest, true);
  const K = ts.SyntaxKind;
  const locales = {};
  function visit(node) {
    if (
      node.kind === K.VariableDeclaration &&
      node.name?.text === "messages" &&
      node.initializer?.kind === K.ObjectLiteralExpression
    ) {
      for (const prop of node.initializer.properties) {
        if (prop.kind !== K.PropertyAssignment) continue;
        const locale = propertyName(prop);
        if (locale !== "zh-CN" && locale !== "en-US") continue;
        if (!locales[locale]) locales[locale] = [];
        flatten(ts, prop.initializer, "", locale, locales[locale]);
      }
    }
    ts.forEachChild(node, visit);
  }
  visit(source);
  return locales;
}

/**
 * task-1137：域文件导出契约，与 `A03-xihe/scripts/i18n-scan.mjs` 的 `SHARD_CONTRACT` 同口径。
 * 普通域 = 只导出 `messages`；分片 = 导出 `i18nRoot` + `shardMessages`；两者都不像就点名文件报错。
 */
const PLAIN_CONTRACT = ["messages"];
const SHARD_CONTRACT = ["i18nRoot", "shardMessages"];

function requireModule(file) {
  return createRequire(import.meta.url)(file);
}

function sameNames(a, b) {
  return a.length === b.length && a.every((value, index) => value === b[index]);
}

/** 校验域文件导出契约，返回 `{ rel, root, payload }`；不合契约即点名文件报错。 */
function readDomainContract(file, rel) {
  let mod;
  try {
    mod = requireModule(file);
  } catch (error) {
    throw new Error("E_TREE: 加载域文件失败 " + rel + " —— " + (error instanceof Error ? error.message : String(error)));
  }
  const names = Object.keys(mod).sort();
  if (sameNames(names, PLAIN_CONTRACT.slice().sort())) {
    if (!mod.messages || typeof mod.messages !== "object") {
      throw new Error("E_TREE: 域文件 " + rel + " 的 messages 不是对象");
    }
    return { rel, root: undefined, payload: mod.messages };
  }
  if (sameNames(names, SHARD_CONTRACT.slice().sort())) {
    if (typeof mod.i18nRoot !== "string" || mod.i18nRoot === "") {
      throw new Error("E_TREE: 分片 " + rel + " 的 i18nRoot 必须是非空字符串");
    }
    if (!mod.shardMessages || typeof mod.shardMessages !== "object") {
      throw new Error("E_TREE: 分片 " + rel + " 的 shardMessages 不是对象");
    }
    return { rel, root: mod.i18nRoot, payload: mod.shardMessages };
  }
  throw new Error(
    "E_TREE: 域文件导出契约不符：" + rel + " 实际导出 [" + names.join(",") + "]；"
      + "允许 {messages} 或 {i18nRoot, shardMessages}（改名/新增导出都必须同批更新本门）",
  );
}

/** 从被测树取 `mergeMessages`；夹具树没有该模块时回退到本仓实现（同一份代码，不复制）。 */
function loadMergeMessages(uiDir) {
  const rel = "src/i18n/shard-merge.ts";
  for (const base of [uiDir, DEFAULT_UI]) {
    const file = path.join(base, rel);
    if (!fs.existsSync(file)) continue;
    const mod = requireModule(file);
    if (typeof mod.mergeMessages !== "function") {
      throw new Error("E_TREE: " + rel + " 不再导出 mergeMessages ⇒ 合并口径已分叉");
    }
    return mod.mergeMessages;
  }
  throw new Error("E_TREE: 读不到共享合并实现 " + rel);
}

function flattenTree(tree, prefix = "", out = new Map()) {
  for (const [key, value] of Object.entries(tree ?? {})) {
    const next = prefix ? prefix + "." + key : key;
    if (value && typeof value === "object" && !Array.isArray(value)) flattenTree(value, next, out);
    else out.set(next, String(value));
  }
  return out;
}

/**
 * 与 `flatten-keys.ts` 逐项对齐叶子集合（task-1137 要求 2）：总数必须 ±0 相等。
 * 夹具树没有该模块时返回 `checked:false`，由 `--min-keys` 负责地板。
 */
function assertFlattenKeysParity(uiDir, i18nDir, merged) {
  const file = path.join(uiDir, "src/i18n/flatten-keys.ts");
  if (!fs.existsSync(file)) return { checked: false, reason: "flatten-keys.ts 不存在（夹具树）" };
  const mod = requireModule(file);
  if (typeof mod.flattenI18nKeys !== "function") {
    throw new Error("E_TREE: src/i18n/flatten-keys.ts 不再导出 flattenI18nKeys ⇒ 聚合口径已分叉");
  }
  let authoritative;
  try {
    authoritative = mod.flattenI18nKeys(i18nDir);
  } catch (error) {
    throw new Error("E_TREE: flatten-keys 求值失败：" + (error instanceof Error ? error.message : String(error)));
  }
  const mine = Object.values(merged).flatMap((map) => [...map.keys()]).sort();
  const theirs = [...authoritative].sort();
  if (mine.length !== theirs.length || mine.some((key, index) => key !== theirs[index])) {
    const theirsSet = new Set(theirs);
    const mineSet = new Set(mine);
    throw new Error(
      "E_FLATTEN_PARITY: 叶子键集合与 flatten-keys 不一致：本门 " + mine.length
        + " 条 / flatten-keys " + theirs.length + " 条"
        + "（仅本门有：" + (mine.filter((key) => !theirsSet.has(key)).slice(0, 5).join(",") || "-") + "；"
        + "仅 flatten-keys 有：" + (theirs.filter((key) => !mineSet.has(key)).slice(0, 5).join(",") || "-") + "）",
    );
  }
  return { checked: true, leaves: mine.length };
}

/**
 * task-1035 / task-1137：按 `index.ts` 的 `./messages/<域>` import 顺序读域文件并合并 locale 记录。
 * 读法不再自带第三套解析器：导出契约与 `i18n-scan.mjs` 相同，合并调用 `shard-merge.ts` 的
 * `mergeMessages`，叶子集合与 `flatten-keys.ts` 的 `flattenI18nKeys` 逐项对齐。
 * 单文件形态（拆分类之前 / 夹具）仍用 TS-AST 读取 `index.ts` 内的 `const messages = {...}`。
 * 返回 { merged, sources, emptyDomains, split, i18nDir, parity }。
 */
function collectLocaleRecords(ts, uiDir, i18nDirOverride) {
  const i18nDir = i18nDirOverride ?? path.join(uiDir, "src/i18n");
  const indexFile = path.join(i18nDir, "index.ts");
  if (!fs.existsSync(indexFile)) throw new Error("E_TREE: missing " + indexFile);
  const indexSource = fs.readFileSync(indexFile, "utf8");
  const order = [...indexSource.matchAll(/from\s+"\.\/messages\/([^"]+)"/g)].map((m) => m[1]);

  const merged = {}; // locale -> Map(key -> value)
  const split = order.length > 0;
  let sources = 0;
  const emptyDomains = [];
  let parity = { checked: false, reason: "单文件形态" };

  if (split) {
    const loaded = order.map((domain) => {
      const file = path.join(i18nDir, "messages", domain + ".ts");
      if (!fs.existsSync(file)) throw new Error("E_TREE: index.ts 引用的域文件不存在 " + file);
      sources += 1;
      return readDomainContract(file, "src/i18n/messages/" + domain + ".ts");
    });
    const mergeMessages = loadMergeMessages(uiDir);
    const locales = [];
    for (const mod of loaded) {
      for (const locale of Object.keys(mod.payload)) {
        if (!locales.includes(locale)) locales.push(locale);
      }
    }
    for (const locale of locales) {
      const tree = mergeMessages(
        loaded.map((mod) => ({ root: mod.root, messages: mod.payload[locale] ?? {} })),
      );
      merged[locale] = flattenTree(tree);
    }
    for (const mod of loaded) {
      let contributed = 0;
      for (const locale of Object.keys(mod.payload)) {
        contributed += flattenTree(mod.payload[locale] ?? {}).size;
      }
      if (contributed === 0) emptyDomains.push(mod.rel);
    }
    parity = assertFlattenKeysParity(uiDir, i18nDir, merged);
  } else {
    // 单文件形态（HEAD 或夹具）：index.ts 自己就是字面量源。
    for (const [locale, records] of Object.entries(collectMessages(ts, indexFile))) {
      merged[locale] = new Map(records.map((record) => [record.key, record.value]));
    }
    sources = 1;
  }
  return { merged, sources, emptyDomains, split, i18nDir, parity };
}

function literalValues(ts, node) {
  const K = ts.SyntaxKind;
  if (!node) return [];
  if (node.kind === K.StringLiteral || node.kind === K.NoSubstitutionTemplateLiteral) return [node.text];
  if (node.kind === K.ArrayLiteralExpression) return node.elements.flatMap((el) => literalValues(ts, el));
  return [];
}

function hasAllowComment(lines, line) {
  return (lines[line - 1] ?? "").includes("a11y-literal-allow")
    || (lines[line - 2] ?? "").includes("a11y-literal-allow");
}

function scanSpec(ts, file, uiDir, byValue, byKey) {
  const text = fs.readFileSync(file, "utf8");
  const lines = text.split(/\r?\n/);
  const source = ts.createSourceFile(file, text, ts.ScriptTarget.Latest, true);
  const K = ts.SyntaxKind;
  const findings = [];
  function record(node, literal) {
    const { line } = source.getLineAndCharacterOfPosition(node.getStart(source));
    if (hasAllowComment(lines, line + 1)) return;
    // Default locale is zh-CN, so Chinese literals are stable for existing specs. Flag the
    // drift direction this gate exists for: an English literal whose key now has a Chinese value.
    const hit = (byValue.get(literal) ?? []).find((entry) => {
      const values = byKey.get(entry.key) ?? {};
      return values["en-US"] === literal && values["zh-CN"] !== literal;
    });
    if (!hit) return;
    findings.push({ file: path.relative(uiDir, file), line: line + 1, literal, key: hit.key });
  }
  function visit(node) {
    if (node.kind === K.CallExpression) {
      const callee = node.expression;
      const name = callee.kind === K.PropertyAccessExpression ? callee.name?.text : null;
      if (name === "getByRole") {
        const second = node.arguments?.[1];
        if (second?.kind === K.ObjectLiteralExpression) {
          for (const prop of second.properties) {
            if (prop.kind !== K.PropertyAssignment || propertyName(prop) !== "name") continue;
            for (const literal of literalValues(ts, prop.initializer)) record(prop.initializer, literal);
          }
        }
      } else if (name === "getByLabel" || name === "getByTitle") {
        for (const literal of literalValues(ts, node.arguments?.[0])) record(node, literal);
      }
    }
    ts.forEachChild(node, visit);
  }
  visit(source);
  return findings;
}

function main() {
  let options;
  try {
    options = parseArgs(process.argv.slice(2));
  } catch (error) {
    console.error("[check-a11y-label-refs] " + error.message);
    return 2;
  }
  let ts;
  try {
    ts = loadTypescript(options.ui);
  } catch (error) {
    console.error("[check-a11y-label-refs] " + (error instanceof Error ? error.message : String(error)));
    return 2;
  }
  let extracted;
  try {
    extracted = collectLocaleRecords(ts, options.ui, options.i18nDir);
  } catch (error) {
    console.error("[check-a11y-label-refs] " + (error instanceof Error ? error.message : String(error)));
    return 2;
  }
  const byKey = new Map();
  for (const locale of ["zh-CN", "en-US"]) {
    for (const [key, value] of extracted.merged[locale] ?? []) {
      if (!byKey.has(key)) byKey.set(key, {});
      byKey.get(key)[locale] = value;
    }
  }
  // task-1035 本质判据：抽取为空/过少 ⇒ 报错退出（report-only 也不例外）。
  // 绿门只能背书「扫到了东西且没有命中」，不能背书「什么都没扫到」。
  // task-1137：`keyCount` 口径改为「与 flattenI18nKeys 对齐的叶子记录总数」（zh + en，当前 7588），
  // 不再是去重键数；去重数单独报 `unique=`，地板仍按去重数判（不因口径变化而放宽）。
  const keyCount = Object.values(extracted.merged).reduce((sum, map) => sum + map.size, 0);
  const uniqueKeys = [...byKey.values()].filter((values) => values["zh-CN"] || values["en-US"]).length;
  // 任一域文件抽空都是结构问题：该域要么读法失效、要么被搬走，不能只靠「别的域还有键」蒙混过关。
  const hasEmptyDomain = extracted.split && extracted.emptyDomains.length > 0;
  const belowFloor = options.minKeys !== null && uniqueKeys < options.minKeys;
  if (keyCount === 0 || hasEmptyDomain || belowFloor) {
    console.error(
      "[check-a11y-label-refs] E_EMPTY_EXTRACTION: locale 抽取到 " + keyCount + " 个键"
        + "（unique " + uniqueKeys + "，来源文件 " + extracted.sources + " 个，空域 "
        + extracted.emptyDomains.length + " 个"
        + (extracted.emptyDomains.length > 0 ? "：" + extracted.emptyDomains.slice(0, 5).join(",") : "")
        + "，min-keys=" + (options.minKeys === null ? "(未设)" : options.minKeys) + "）。"
        + "门必须能区分「扫到 0 命中」与「根本没扫到东西」——先修读取源再跑。",
    );
    if (options.json) console.log(JSON.stringify([]));
    return 1;
  }
  const byValue = new Map();
  for (const [key, values] of byKey) {
    for (const locale of ["zh-CN", "en-US"]) {
      const value = values[locale];
      if (!value) continue;
      if (!byValue.has(value)) byValue.set(value, []);
      byValue.get(value).push({ key, locale });
    }
  }
  const files = [];
  walkDir(path.join(options.ui, "e2e"), files);
  const findings = [];
  for (const file of files) findings.push(...scanSpec(ts, file, options.ui, byValue, byKey));
  if (options.json) console.log(JSON.stringify(findings));
  for (const finding of findings) {
    console.error(
      "E_A11Y_LABEL_LITERAL:" + finding.file + ":" + finding.line + " "
        + JSON.stringify(finding.literal) + " ~~ " + finding.key,
    );
  }
  console.error(
    "[check-a11y-label-refs] e2e files=" + files.length + " locale sources=" + extracted.sources
      + " keys=" + keyCount + " unique=" + uniqueKeys + " findings=" + findings.length,
  );
  return findings.length > 0 && !options.reportOnly ? 1 : 0;
}

process.exit(main());
