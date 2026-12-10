#!/usr/bin/env node
/**
 * check-api-types-drift.mjs -- 手写 UI 类型 vs openapi.yaml 生成物 漂移门（task-73）
 *
 * 对同名类型逐对发三条 tsc 断言，把红按断言前缀归因：
 *   EXACT_<N>       手写 == 生成（双向严格相等）
 *   HAND_TO_GEN_<N> 手写 extends 生成  -- 危险方向：UI 以为必有，契约说可空/可缺
 *   GEN_TO_HAND_<N> 生成 extends 手写  -- UI 丢了服务器在发的字段（功能面缺失、不报错）
 *
 * 判据出处：internal/A03-xihe/docs/ui-type-drift.md §6（task-242 原型：70 对 / 210 断言 / 1.4 s /
 * 44 红 / 32 条危险方向）。本脚本把原型正式化，不重写判据。
 *
 * 退出码（对齐本仓三态纪律：读不出 != ok => unknown，不许当绿）：
 *   0 = 绿；1 = 红（有新红，或基线条目转绿未收缩）；2 = 判不了（缺生成物 / 输入为空 / tsc 缺失或崩 / 基线坏）
 *
 * 四条铁律（改这个门之前先读）：
 *   ① 缺生成物 => exit 2，不是 0（分母恒 0 的门等于没有门，shard-report 事故 5af988e0）
 *   ② 扫不到文件 => exit 2（oxlint 对 gitignored 路径静默绿，第八族事故）
 *   ③ 纯字面量联合必须排除并计数打印（67 个假红会让人不再看这个门）
 *   ④ 门必须能失败：selftest 有必红夹具，且提交证据里贴红输出
 *
 * 本门不写仓库：probe/tsconfig 落 --workdir（默认 one/.tmp/xh/api-type-drift，gitignored）；
 * 基线只有显式 --update-baseline 才会被重写（同 tmp-signals.mjs）。
 */

import { spawnSync } from "node:child_process";
import { existsSync, mkdirSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { createHash } from "node:crypto";

const SCRIPT_DIR = dirname(fileURLToPath(import.meta.url));
export const WORKSPACE_ROOT = resolve(process.cwd(), "..");

export const DEFAULT_HANDWRITTEN = "A03-xihe/packages/ui/src/types";
export const DEFAULT_GENERATED = "A03-xihe/packages/ui/src/types/generated/openapi.d.ts";
export const DEFAULT_BASELINE = "A03-xihe/packages/xhkit/src/gates/api-type-drift-baseline.json";
export const DEFAULT_UI_TSCONFIG = "A03-xihe/packages/ui/tsconfig.json";
export const DEFAULT_TSC = "A03-xihe/packages/ui/node_modules/typescript/bin/tsc";
export const DEFAULT_WORKDIR = ".tmp/xh/api-type-drift";
// task-1276：生产者输入/工具。生成物由 `--generate` 产出（`node packages/xhkit/src/gates/check-api-types-drift.mts --generate`）。
export const DEFAULT_OPENAPI = "A03-xihe/spec/protocol/http/openapi.yaml";
export const OPENAPI_TS_CLI = "A03-xihe/packages/ui/node_modules/openapi-typescript/bin/cli.js";
export const OXFMT_BIN = "A03-xihe/packages/ui/node_modules/oxfmt/bin/oxfmt";
/** One migration-window fallback for the commit that moves OpenAPI into spec/. */
const MIGRATION_HEAD_OPENAPI = "spec/protocol/http/openapi.yaml";
const LEGACY_HEAD_OPENAPI_PATHS = [
  "docs/api/openapi.yaml", // A03-xihe repo root
  "A03-xihe/docs/api/openapi.yaml", // one workspace repo root
];
/** 生成物必须带的 lint 声明头，见 --generate 的注释。 */
export const OXLINT_DISABLE = "/* oxlint-disable typescript/consistent-indexed-object-style */";
export const KINDS = ["EXACT", "HAND_TO_GEN", "GEN_TO_HAND"];

/**
 * task-1276：产物 provenance。
 *
 * 本门**消费已提交的生成物**（`check` 模式从不读 openapi.yaml）。如果只比「手写类型 vs 产物」，
 * 那么「产物落后于契约」这条路完全看不见：任何人改了 openapi.yaml 不重生成，门照样绿 ——
 * 而把一份**用脏工作树生成**的产物单独提交进来（契约笔没入库），门也照样绿，还会把别人的
 * WIP 悄悄带进仓库。`lint-run.mjs:51` 明令「有产物依赖的门不得加进 registry.gates」，
 * 根因就是这个盲区；补上 provenance 之后本门变成「验新鲜度」的门（同 `check:config-schema`
 * 的 `--check` 语义），才有资格进 gates[]。
 *
 * 戳记写成产物里的注释行（跟着产物一起入库、diff 可见、可人工核对）。
 * 比对基准刻意取 **`git show HEAD:<openapi.yaml>`**（已提交的契约），不是工作树那份：
 *   - 工作树常被别的 lane 改脏，用它当基准会让本门在并发期恒红，读数不可判；
 *   - 用 HEAD 才表达真正的仓库不变式：「已提交产物 == 已提交契约的生成结果」，
 *     恰好挡住上面那种「只提交产物、不提交契约」的夹带。
 * 指向仓外文件（selftest / 反证夹具）时退回「直接按字节哈希」。
 */
export const STAMP_PREFIX = "// api-type-drift-source-sha256:";
export const GATE_PATHS_ENV = "ONEKIT_GATE_PATHS";

function sha256(buf) {
  return createHash("sha256").update(buf).digest("hex");
}

/** 该路径是否在某个 git 仓里；返回 {repo, rel} 或 null（仓外 ⇒ 按文件字节）。 */
function gitLocation(abs) {
  let dir = dirname(abs);
  for (let hop = 0; hop < 6; hop += 1) {
    if (existsSync(join(dir, ".git"))) return { repo: dir, rel: relative(dir, abs).split(/[\\/]/u).join("/") };
    const up = dirname(dir);
    if (up === dir) break;
    dir = up;
  }
  return null;
}

/**
 * 契约源的稳定标识：`{ ok, sha, how }`。
 * git 取不到（无 HEAD / 非仓库 / git 缺失）⇒ ok:false，调用方按「判不了」exit 2，不许当绿。
 */
export function sourceIdentity(abs) {
  const loc = gitLocation(abs);
  if (!loc) {
    if (!existsSync(abs)) return { ok: false, why: "契约源文件不存在: " + abs };
    return { ok: true, sha: sha256(readFileSync(abs)), how: "file-bytes(仓外路径)" };
  }
  try {
    const buf = spawnSync("git", ["-C", loc.repo, "show", "HEAD:" + loc.rel], { maxBuffer: 64 << 20, windowsHide: true });
    if (buf.error) {
      return { ok: false, why: `git show HEAD:${loc.rel} 失败于 ${loc.repo}: ${String(buf.stderr ?? buf.error?.message ?? "").trim().slice(0, 160)}` };
    }
    if (buf.status !== 0 && loc.rel === MIGRATION_HEAD_OPENAPI) {
      // Migration bootstrap: before the move commit, HEAD has only the old path. The worktree
      // remains authoritative for --generate and must still be the new path; this reads only the
      // already-committed legacy blob, so the fallback disappears as soon as HEAD has the new path.
      for (const legacyRel of LEGACY_HEAD_OPENAPI_PATHS) {
        const legacy = spawnSync("git", ["-C", loc.repo, "show", "HEAD:" + legacyRel], { maxBuffer: 64 << 20, windowsHide: true });
        if (!legacy.error && legacy.status === 0) {
          return { ok: true, sha: sha256(legacy.stdout), how: `git HEAD:${legacyRel} (legacy fallback)` };
        }
      }
    }
    if (buf.status !== 0) {
      return { ok: false, why: `git show HEAD:${loc.rel} 失败于 ${loc.repo}: ${String(buf.stderr ?? buf.error?.message ?? "").trim().slice(0, 160)}` };
    }
    return { ok: true, sha: sha256(buf.stdout), how: `git HEAD:${loc.rel}` };
  } catch (e) {
    return { ok: false, why: "git 不可用: " + String((e && e.message) || e) };
  }
}

/** 解析 onekit 传入的候选路径：JSON 数组优先，也接受换行/逗号分隔。 */
export function parseCandidatePaths(raw) {
  const values = Array.isArray(raw) ? raw : [raw];
  const paths = [];
  for (const value of values) {
    if (typeof value !== "string") continue;
    const text = value.trim();
    if (!text) continue;
    if (text.startsWith("[")) {
      try {
        const parsed = JSON.parse(text);
        if (Array.isArray(parsed)) {
          for (const item of parsed) {
            if (typeof item === "string" && item.trim()) paths.push(item.trim());
          }
          continue;
        }
      } catch {
        // 不是合法 JSON 时按普通路径列表继续解析。
      }
    }
    for (const item of text.split(/\r?\n|,/u)) {
      if (item.trim()) paths.push(item.trim());
    }
  }
  return [...new Set(paths)];
}

function pathKey(abs) {
  const value = resolve(abs).replace(/\\/gu, "/");
  return process.platform === "win32" ? value.toLowerCase() : value;
}

/** 候选集合是否同时包含契约与生成物；两者同批时 provenance 用候选树。 */
export function candidateTreeHas(candidatePaths, targets, workspaceRoot = WORKSPACE_ROOT) {
  if (!Array.isArray(candidatePaths) || candidatePaths.length === 0) return false;
  const selected = new Set(candidatePaths.map((path) => pathKey(resolve(workspaceRoot, path))));
  return targets.every((target) => selected.has(pathKey(resolve(workspaceRoot, target))));
}

export function worktreeIdentity(abs, label) {
  if (!existsSync(abs)) return { ok: false, why: "候选树契约源不存在: " + abs };
  return {
    ok: true,
    sha: sha256(readFileSync(abs)),
    how: `worktree:${label} (candidate tree)`,
  };
}

/** 从产物里抽戳记；没有 ⇒ null（老产物 / 手改产物，判不了而不是绿）。 */
export function readStamp(text) {
  // 注意：这里**不能**带 g 标志 —— `String.prototype.match` 带 g 时返回全匹配数组，取不到捕获组。
  const m = text.match(/^[ \t]*\/\/ api-type-drift-source-sha256:[ \t]*([0-9a-f]{64})[ \t]*$/mu);
  return m ? m[1] : null;
}

/**
 * 产物是否**已入库**（HEAD 里存在）。只有已入库产物才要求 provenance：
 * selftest / 反证夹具落在 `.tmp` 与 zeotmp 里（未跟踪），它们是本地实验件，
 * 不代表仓库状态，强行要求戳记会把 18 条夹具全打成红（噪声会让人忽略真信号）。
 */
export function trackedInHead(abs) {
  const loc = gitLocation(abs);
  if (!loc) return false;
  const r = spawnSync("git", ["-C", loc.repo, "cat-file", "-e", "HEAD:" + loc.rel], { encoding: "utf8", windowsHide: true });
  return !r.error && r.status === 0;
}

/** 纯字面量联合： a | b | null。生成器把 enum 内联到宿主属性 => 这类「仅手写有」是假缺失。 */
export function isLiteralUnion(body) {
  const t = body.replace(/\s+/gu, " ").trim();
  if (t === "") return false;
  if (/[{}]/u.test(t)) return false;
  if (/\b(extends|keyof|typeof|infer)\b/u.test(t)) return false;
  const parts = t.split("|").map((s) => s.trim());
  if (parts.length === 0) return false;
  return parts.every((s) => s === "null" || s === "undefined" || /^['"].*['"]$/u.test(s));
}

/** 抽 export type|interface NAME 的声明体（花括号/分号配平，零依赖）。 */
export function extractHandwrittenTypes(source) {
  const out = [];
  // interface 可以带 extends 子句（`export interface X extends Y {`）—— 漏了这类会静默少算（实测漏 2/205）
  const re = /export\s+(?:type|interface)\s+([A-Za-z_$][\w$]*)\s*(?:<[^>]*>)?\s*(?:extends\s+[^{=]*?)?\s*(=|\{)/gu;
  let m;
  while ((m = re.exec(source)) !== null) {
    const name = m[1];
    const from = m.index + m[0].length;
    let i = from;
    let body;
    if (m[2] === "{") {
      let depth = 1;
      while (i < source.length && depth > 0) {
        const ch = source[i];
        if (ch === "{") depth += 1;
        else if (ch === "}") depth -= 1;
        i += 1;
      }
      body = source.slice(from, i);
    } else {
      let depth = 0;
      while (i < source.length) {
        const ch = source[i];
        if (ch === "{" || ch === "(" || ch === "[") depth += 1;
        else if (ch === "}" || ch === ")" || ch === "]") depth -= 1;
        else if (ch === ";" && depth === 0) break;
        i += 1;
      }
      body = source.slice(from, i);
    }
    out.push({ name, body });
  }
  return out;
}

/** 从 openapi-typescript 产物抽 schemas 顶层名；找不到锚点返回 null（调用方判 2）。 */
export function extractGeneratedSchemaNames(source) {
  const anchor = /schemas:\s*\{/u.exec(source);
  if (!anchor) return null;
  const names = [];
  let depth = 1;
  let i = anchor.index + anchor[0].length;
  let atKey = true;
  while (i < source.length && depth > 0) {
    const ch = source[i];
    if (ch === "{") { depth += 1; atKey = false; }
    else if (ch === "}") { depth -= 1; atKey = false; }
    else if (ch === ";") atKey = true;
    else if (atKey && /[A-Za-z_$]/u.test(ch)) {
      const km = /^("?)([A-Za-z_$][\w$]*)\1\s*:/u.exec(source.slice(i));
      if (km) {
        if (depth === 1) names.push(km[2]);
        atKey = false;
        i += km[0].length;
        continue;
      }
      atKey = false;
    }
    i += 1;
  }
  return names;
}

/** 抽生成物里每个 schema 的声明体（顶层属性名提示用；tsc 仍是权威，这只是解释）。 */
export function extractGeneratedSchemaBodies(source) {
  const anchor = /schemas:\s*\{/u.exec(source);
  const out = new Map();
  if (!anchor) return out;
  let i = anchor.index + anchor[0].length;
  let depth = 1;
  let atKey = true;
  while (i < source.length && depth > 0) {
    const ch = source[i];
    if (ch === "{") { depth += 1; atKey = false; }
    else if (ch === "}") { depth -= 1; atKey = false; }
    else if (ch === ";") atKey = true;
    else if (atKey && /[A-Za-z_$]/u.test(ch)) {
      const km = /^("?)([A-Za-z_$][\w$]*)\1\s*:\s*/u.exec(source.slice(i));
      if (km) {
        const name = km[2];
        const from = i + km[0].length;
        let j = from;
        let d = 0;
        while (j < source.length) {
          const c = source[j];
          if (c === "{" || c === "(" || c === "[") d += 1;
          else if (c === "}" || c === ")" || c === "]") {
            if (d === 0) break;
            d -= 1;
          } else if (c === ";" && d === 0) break;
          j += 1;
        }
        if (depth === 1) out.set(name, source.slice(from, j));
        atKey = false;
        i = j;
        continue;
      }
      atKey = false;
    }
    i += 1;
  }
  return out;
}

/** 顶层属性名（只扫 depth 1，够做「缺哪个字段」提示）。 */
export function topLevelProps(body) {
  const out = [];
  const src = String(body || "");
  // body 是「花括号内部的内容」：depth 从 1 起算，跳过可能存在的开头 {
  let depth = 1;
  let i = 0;
  const open = src.indexOf("{");
  if (open >= 0 && src.slice(0, open).trim() === "") i = open + 1;
  while (i < src.length) {
    const ch = src[i];
    if (ch === "{" || ch === "(" || ch === "[") { depth += 1; i += 1; continue; }
    if (ch === "}" || ch === ")" || ch === "]") { depth -= 1; i += 1; continue; }
    if (depth === 1 && /[A-Za-z_$]/u.test(ch)) {
      const m = /^([A-Za-z_$][\w$]*)(\?)?\s*:/u.exec(src.slice(i));
      if (m) {
        out.push({ name: m[1], optional: Boolean(m[2]) });
        i += m[0].length;
        continue;
      }
    }
    i += 1;
  }
  return out;
}

export function parseTscOutput(text, lineMap) {
  const failures = [];
  for (const raw of text.split(/\r?\n/u)) {
    const m = /^(.+?)\((\d+),(\d+)\):\s+error\s+(TS\d+):\s*(.*)$/u.exec(raw.trim());
    if (!m) continue;
    const lineNo = Number(m[2]);
    const hit = lineMap[lineNo];
    failures.push({
      kind: hit ? hit.kind : "OTHER",
      id: hit ? hit.kind + ":" + hit.name : "OTHER:line" + lineNo,
      code: m[4],
      message: m[5],
    });
  }
  return failures;
}

export function classify(current, baseline) {
  const baseSet = new Set((baseline.failures || []).map((f) => f.id));
  const curSet = new Set(current.map((f) => f.id));
  return {
    newRed: current.filter((f) => !baseSet.has(f.id)),
    knownRed: current.filter((f) => baseSet.has(f.id)),
    staleBaseline: [...baseSet].filter((id) => !curSet.has(id)),
  };
}

export function collectHandwritten(target) {
  const abs = resolve(WORKSPACE_ROOT, target);
  if (!existsSync(abs)) return { files: [], types: [] };
  const files = [];
  const walk = (q) => {
    const st = statSync(q);
    if (st.isDirectory()) {
      for (const e of readdirSync(q)) {
        if (e === "generated" || e.startsWith(".")) continue;
        walk(join(q, e));
      }
    } else if (q.endsWith(".ts") && !q.endsWith(".test.ts")) files.push(q);
  };
  walk(abs);
  const types = [];
  // task-1276：必须记下每个类型**来自哪个文件**。此前探针把所有 import 都指向一个硬编码的
  // `<handwritten>/api.ts`，而本仓的手写类型分散在 index.ts / provider.ts / … ⇒ 那个文件不存在，
  // 所有 import 落空。落空后叠加下面的 tsc 中断（见 run() 的 E_GATE_BROKEN 判定），门会变成
  // 「一条错误都解析不到 ⇒ clean」的空跑恒绿。
  for (const f of files) for (const t of extractHandwrittenTypes(readFileSync(f, "utf8"))) types.push({ ...t, file: f });
  return { files, types };
}

/** 生成器版本：数字对不上时第一件事就是核它（原型钉的是 7.13.0）。 */
export function readGeneratorVersion() {
  const pkg = resolve(WORKSPACE_ROOT, "A03-xihe/packages/ui/package.json");
  if (!existsSync(pkg)) return "unknown(no package.json)";
  try {
    const j = JSON.parse(readFileSync(pkg, "utf8"));
    return (j.devDependencies && j.devDependencies["openapi-typescript"]) || (j.dependencies && j.dependencies["openapi-typescript"]) || "unknown(not installed)";
  } catch {
    return "unknown(unparsable package.json)";
  }
}

/**
 * `--generate`：生产者本体（task-1276）。运行本文件的 `--generate`，产物入库。
 *
 * 三步缺一步都会让下游判据失真：
 *   1. `openapi-typescript` 从 `spec/protocol/http/openapi.yaml` 生成 `.d.ts`；
 *   2. 顶部加 `oxlint-disable typescript/consistent-indexed-object-style`：生成物里大量
 *      `{ [k: string]: X }` 索引签名，该规则会出 769 条 warning，而 `check:lint-warnings --enforce`
 *      是按族棘轮（基线 0）⇒ 一提交就把 lint 带红。这是生成物的固有形状，写进文件声明而非改门；
 *   3. `oxfmt` 格式化：`lint:ui` 的 `oxfmt --check .` 会扫到它，不格式化直接 FAIL。
 */
function runGenerate(opts) {
  const openapiAbs = resolve(WORKSPACE_ROOT, opts.openapi);
  const cliAbs = resolve(WORKSPACE_ROOT, OPENAPI_TS_CLI);
  const oxfmtAbs = resolve(WORKSPACE_ROOT, OXFMT_BIN);
  const generatedAbs = resolve(WORKSPACE_ROOT, opts.generated);
  const candidateTree = candidateTreeHas(opts.candidatePaths, [openapiAbs, generatedAbs]);
  for (const [label, p] of [["openapi.yaml", openapiAbs], ["openapi-typescript", cliAbs], ["oxfmt", oxfmtAbs]]) {
    if (!existsSync(p)) {
      process.stderr.write(`[api-type-drift] --generate 判不了（exit 2）: E_ENV 找不到 ${label}: ${p}\n`);
      return 2;
    }
  }
  // ⚠️ 脏源检查必须**先于**生成：openapi-typescript 会直接覆盖产物。若放到生成之后，
  // 一次「被拒绝的生成」也已经把脏内容写进仓库文件了（本卡 08:01 实测踩过：拒绝退出，
  // 但产物已被脏内容覆盖，门随后给假读数）。所以先决条件全部前置。
  // 候选模式（onekit commit 同批提交契约 + 生成物）允许从工作树契约生成，戳记覆盖
  // 工作树字节；门随后用 candidate-tree 身份校验同一份字节，因此不会把脏内容夹带进
  // 已提交契约。非候选模式仍要求契约已在 HEAD，避免“脏契约配干净戳”。
  const useWorktree = candidateTree || (opts.worktree && opts.candidatePaths.length === 0);
  const ident = useWorktree
    ? worktreeIdentity(openapiAbs, opts.openapi)
    : sourceIdentity(openapiAbs);
  if (!ident.ok) {
    process.stderr.write(`[api-type-drift] --generate 判不了（exit 2）: E_SOURCE_IDENTITY ${ident.why}\n`);
    return 2;
  }
  if (!useWorktree && ident.how.startsWith("git ") && sha256(readFileSync(openapiAbs)) !== ident.sha) {
    process.stderr.write(
      `[api-type-drift] --generate 判不了（exit 2）: E_DIRTY_SOURCE 工作树的 ${opts.openapi} 与 ${ident.how} 不一致` +
        "（有未提交的契约改动）。先提交契约再生成，或用 --openapi 指向你想盖章的那份干净源；\n" +
        "  否则产物会用脏内容生成、却盖上已提交契约的戳 ⇒ 门看不出脏在哪，等于夹带。\n",
    );
    return 2;
  }
  // cwd 必须落在 `packages/ui`：openapi-typescript 会向上找 Redocly 配置，在 A03 根跑会命中
  // 别的配置并改判「APIs are specified both in Redocly Config and CLI argument」⇒ 生成失败。
  const uiRoot = resolve(WORKSPACE_ROOT, "A03-xihe/packages/ui");
  const gen = spawnSync(process.execPath, [cliAbs, openapiAbs, "-o", generatedAbs], {
    cwd: uiRoot,
    encoding: "utf8",
    maxBuffer: 32 << 20,
  });
  if (gen.error || gen.status !== 0) {
    process.stderr.write(`[api-type-drift] --generate 失败（exit 2）: E_GENERATE\n${String(gen.error?.message ?? "")}${gen.stdout ?? ""}${gen.stderr ?? ""}\n`);
    return 2;
  }
  const body = readFileSync(generatedAbs, "utf8");
  if (!body.startsWith(OXLINT_DISABLE)) writeFileSync(generatedAbs, `${OXLINT_DISABLE}\n${body}`, "utf8");
  const fmtOnce = () => spawnSync(process.execPath, [oxfmtAbs, generatedAbs], { encoding: "utf8", maxBuffer: 32 << 20 });
  const fmt = fmtOnce();
  if (fmt.error || fmt.status !== 0) {
    process.stderr.write(`[api-type-drift] --generate 失败（exit 2）: E_FORMAT\n${String(fmt.error?.message ?? "")}${fmt.stdout ?? ""}${fmt.stderr ?? ""}\n`);
    return 2;
  }
  // provenance 戳记（task-1276）：放在 oxlint-disable 之后、再跑一次 oxfmt 收敛格式。
  // 位置固定在第二行是为了保住 `startsWith(OXLINT_DISABLE)` 这条既有判据。
  {
    const withHeader = readFileSync(generatedAbs, "utf8").replace(/^[ \t]*\/\/ api-type-drift-source-sha256:.*\r?\n/mu, "");
    const nl = withHeader.indexOf("\n");
    const stamped = nl < 0 ? withHeader : `${withHeader.slice(0, nl + 1)}${STAMP_PREFIX} ${ident.sha}\n${withHeader.slice(nl + 1)}`;
    writeFileSync(generatedAbs, stamped, "utf8");
    const fmt2 = fmtOnce();
    if (fmt2.error || fmt2.status !== 0) {
      process.stderr.write(`[api-type-drift] --generate 失败（exit 2）: E_FORMAT(stamp)\n${String(fmt2.error?.message ?? "")}${fmt2.stdout ?? ""}${fmt2.stderr ?? ""}\n`);
      return 2;
    }
    const back = readStamp(readFileSync(generatedAbs, "utf8"));
    if (back !== ident.sha) {
      process.stderr.write(`[api-type-drift] --generate 失败（exit 2）: E_STAMP_LOST 戳记未存活（读回 ${String(back)}，期望 ${ident.sha}）\n`);
      return 2;
    }
  }
  const final = readFileSync(generatedAbs, "utf8");
  const anchors = (final.match(/schemas:\s*\{/gu) || []).length;
  if (anchors === 0) {
    rmSync(generatedAbs, { force: true });
    process.stderr.write("[api-type-drift] --generate 失败（exit 2）: E_BAD_ARTIFACT 产物里没有 `schemas: {` 锚点\n");
    return 2;
  }
  process.stdout.write(
    `[api-type-drift] 已生成 ${opts.generated}\n  bytes=${final.length} schemasAnchor=${anchors} oxlintDisable=${final.startsWith(OXLINT_DISABLE)}\n`,
  );
  return 0;
}

export function runMain(argv) {
  const opts = {
    handwritten: DEFAULT_HANDWRITTEN, generated: DEFAULT_GENERATED, baseline: DEFAULT_BASELINE,
    uiTsconfig: DEFAULT_UI_TSCONFIG, tsc: DEFAULT_TSC, workdir: DEFAULT_WORKDIR,
    json: false, emitOnly: false, updateBaseline: false, allowWiden: null, tscStub: null, exclude: [], openapi: DEFAULT_OPENAPI, generate: false, worktree: false,
    candidatePaths: parseCandidatePaths(process.env[GATE_PATHS_ENV]),
  };
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    const val = () => argv[(i += 1)];
    if (a === "--handwritten") opts.handwritten = val();
    else if (a === "--generated") opts.generated = val();
    else if (a === "--baseline") opts.baseline = val();
    else if (a === "--ui-tsconfig") opts.uiTsconfig = val();
    else if (a === "--tsc") opts.tsc = val();
    else if (a === "--workdir") opts.workdir = val();
    else if (a === "--tsc-stub") opts.tscStub = val();
    else if (a === "--exclude") opts.exclude.push(val());
    else if (a === "--emit-only") opts.emitOnly = true;
    else if (a === "--update-baseline") opts.updateBaseline = true;
    else if (a === "--allow-widen") opts.allowWiden = val();
    else if (a === "--openapi") opts.openapi = val();
    else if (a === "--candidate-paths") opts.candidatePaths = parseCandidatePaths(val());
    else if (a === "--candidate-path") opts.candidatePaths.push(val());
    else if (a === "--generate") opts.generate = true;
    else if (a === "--worktree") opts.worktree = true;
    else if (a === "--json") opts.json = true;
    else if (a === "--selftest") {
      const t = spawnSync(process.execPath, ["--test", join(SCRIPT_DIR, "check-api-types-drift.test.mts")], { stdio: "inherit" });
      return t.status === 0 ? 0 : 1;
    }
    else if (a === "--help" || a === "-h") { process.stdout.write(helpText()); return 0; }
    else { process.stderr.write("未知参数: " + a + "（--help 看用法）\n"); return 2; }
  }
  if (opts.generate) return runGenerate(opts);
  return run(opts);
}

function helpText() {
  return [
    "check-api-types-drift.mjs -- UI 手写类型 vs openapi.yaml 生成物 漂移门（task-73）",
    "",
    "用法: node packages/xhkit/src/gates/check-api-types-drift.mts [选项]",
    "",
    "  --handwritten <path>  手写类型文件或目录（默认 " + DEFAULT_HANDWRITTEN + "）",
    "  --generated <path>    生成物（默认 " + DEFAULT_GENERATED + "；由 task-39 产出）",
    "  --baseline <path>     已知红基线（默认 " + DEFAULT_BASELINE + "）",
    "  --ui-tsconfig <path>  生成 probe tsconfig 时 extends 的 UI tsconfig",
    "  --tsc <path>          tsc 可执行文件（默认 " + DEFAULT_TSC + "）",
    "  --workdir <dir>       probe/tsconfig 落点（默认 " + DEFAULT_WORKDIR + "，gitignored）",
    "  --exclude <Name>      额外排除某个同名对（可重复；理由写进基线的 exclude[].reason）",
    "  --emit-only           只生成 probe，不跑 tsc（selftest / 排障）",
    "  --tsc-stub <file>     用文件内容冒充 tsc 输出（仅 selftest；打印 WARN 且 JSON 带 tscStub:true）",
    "  --update-baseline     用当前红重写基线（只许缩小；门从不自动写仓库）",
    "  --allow-widen <理由>  仅配合 --update-baseline：显式放行**新增**基线条目（理由写进基线 widenReason）",
    "  --generate            生产者：openapi-typescript + lint 声明头 + oxfmt，产物带契约 sha256 戳记",
    "  --openapi <path>      契约源（默认 " + DEFAULT_OPENAPI + "；--generate 时工作树必须与 HEAD 一致）",
    "  --candidate-paths <列表>  本次提交候选集合（JSON 数组或逗号分隔；默认读 " + GATE_PATHS_ENV + "）",
    "  --json                机器可读输出",
    "  --selftest            跑本门的正负例自测（= node --test check-api-types-drift.test.mjs）",
    "",
    "退出码: 0 绿 / 1 红（新红或基线过期）/ 2 判不了（缺生成物、输入为空、tsc 缺失或崩、基线坏）",
  ].join("\n") + "\n";
}

function run(opts) {
  const emit = (payload, human) => {
    process.stdout.write(opts.json ? JSON.stringify(payload, null, 1) + "\n" : human.join("\n") + "\n");
  };
  const bail = (reason, detail) => {
    emit({ ok: false, state: "unknown", reason, detail, exitCode: 2 }, [
      "[api-type-drift] 判不了（exit 2）: " + reason,
      "  " + detail,
      "  => 缺输入或环境坏了不是「没漂移」。修好输入再跑，别把这条当绿。",
    ]);
    return 2;
  };
  const generatedAbs = resolve(WORKSPACE_ROOT, opts.generated);
  if (!existsSync(generatedAbs)) {
    return bail("E_NO_ARTIFACT", "生成物不存在: " + opts.generated + "（由 task-39 产出；未产出前本门无法判定，不是绿）");
  }
  // provenance（task-1276）：产物**已入库**时，必须证明它由**已提交的契约**生成。
  // 只对已入库产物强制，是因为 selftest / 反证夹具（.tmp、zeotmp）是本地实验件，
  // 不代表仓库状态；对它们强制只会制造噪声。已入库产物说谎的代价是「门恒绿但契约早变了」。
  const generatedText = readFileSync(generatedAbs, "utf8");
  const openapiAbs = resolve(WORKSPACE_ROOT, opts.openapi);
  const candidateTree = candidateTreeHas(opts.candidatePaths, [openapiAbs, generatedAbs]);
  const useWorktree = candidateTree || (opts.worktree && opts.candidatePaths.length === 0);
  let provenance = "not-required";
  if (trackedInHead(generatedAbs) || useWorktree) {
    provenance = candidateTree ? "candidate-tree" : useWorktree ? "worktree" : "head";
    const ident = useWorktree
      ? worktreeIdentity(openapiAbs, opts.openapi)
      : sourceIdentity(openapiAbs);
    if (!ident.ok) return bail("E_SOURCE_IDENTITY", ident.why);
    const stamp = readStamp(generatedText);
    if (!stamp) {
      return bail(
        "E_NO_STAMP",
        "已入库产物没有 provenance 戳记: " + opts.generated + "（无法证明它由当前已提交的 openapi.yaml 生成；跑 `node packages/xhkit/src/gates/check-api-types-drift.mts --generate` 重新生成）",
      );
    }
    if (stamp !== ident.sha) {
      return bail(
        "E_STALE_ARTIFACT",
        `${candidateTree ? "候选批次产物与工作树契约不一致" : "已入库产物落后于已提交契约"}: 产物戳 ${stamp.slice(0, 12)}… ≠ ${ident.how} ${ident.sha.slice(0, 12)}…（openapi.yaml 变了但没重生成；跑 \`node packages/xhkit/src/gates/check-api-types-drift.mts --generate\`，别手改产物）`,
      );
    }
  }
  const generatedNames = extractGeneratedSchemaNames(generatedText);
  if (generatedNames === null) return bail("E_BAD_ARTIFACT", "生成物里找不到 schemas: { 锚点: " + opts.generated + "（生成器版本或输出形态变了？）");
  if (generatedNames.length === 0) return bail("E_EMPTY_GENERATED", "生成物 schemas 为空: " + opts.generated);

  const { files, types } = collectHandwritten(opts.handwritten);
  if (files.length === 0) return bail("E_NO_SOURCE", "扫不到任何手写类型文件: " + opts.handwritten);
  if (types.length === 0) return bail("E_EMPTY_SOURCE", "手写类型里没有 export type/interface: " + opts.handwritten);

  const genSet = new Set(generatedNames);
  const excludedLiteral = [];
  const excludedExplicit = [];
  const pairs = [];
  const seen = new Set();
  const genBodies = extractGeneratedSchemaBodies(readFileSync(generatedAbs, "utf8"));
  const handBody = new Map();
  const handFileOf = new Map();
  for (const t of types) {
    if (seen.has(t.name) || !genSet.has(t.name)) continue;
    if (opts.exclude.includes(t.name)) { excludedExplicit.push(t.name); continue; }
    if (isLiteralUnion(t.body)) { excludedLiteral.push(t.name); continue; }
    seen.add(t.name);
    handBody.set(t.name, t.body);
    handFileOf.set(t.name, t.file);
    pairs.push(t.name);
  }
  pairs.sort();
  if (pairs.length === 0) {
    return bail("E_NO_PAIRS", "同名对为 0（手写 " + types.length + " / 生成 schema " + generatedNames.length + " / 排除字面量联合 " + excludedLiteral.length + "）=> 分母为 0 不能判绿");
  }

  const workdirAbs = resolve(WORKSPACE_ROOT, opts.workdir);
  mkdirSync(workdirAbs, { recursive: true });
  const handAbs = resolve(WORKSPACE_ROOT, opts.handwritten);
  const handEntry = statSync(handAbs).isDirectory() ? join(handAbs, "api.ts") : handAbs;
  // task-1276：每个类型从它**自己的**源文件 import。此前一律指向 `<handwritten>/api.ts`，
  // 而本仓根本没有该文件（手写类型分散在 index.ts / provider.ts / …）⇒ 全部 import 落空。
  const toSpecifier = (abs) => relative(workdirAbs, abs).replace(/\\/gu, "/").replace(/\.ts$/u, ".js");
  const handImport = toSpecifier(handEntry); // 仅当目标是单个文件时才用得上（保持旧行为）
  const genImport = relative(workdirAbs, generatedAbs).replace(/\\/gu, "/").replace(/\.d\.ts$|\.ts$/u, ".js");
  const lines = ["// 由 packages/xhkit/src/gates/check-api-types-drift.mts 生成，勿手改"];
  const lineMap = {};
  for (const name of pairs) {
    const src = handFileOf.get(name);
    lines.push("import type { " + name + " } from \"" + (src ? toSpecifier(src) : handImport) + "\";");
  }
  lines.push("import type { components } from \"" + genImport + "\";");
  lines.push("type Assert<T extends true> = T;");
  lines.push("type Eq<A, B> = [A] extends [B] ? ([B] extends [A] ? true : false) : false;");
  lines.push("type Gen<K extends keyof components[\"schemas\"]> = components[\"schemas\"][K];");
  for (const name of pairs) {
    const push = (kind, text) => {
      lines.push(text);
      lineMap[lines.length] = { kind, name };
    };
    push("EXACT", "type EXACT_" + name + " = Assert<Eq<" + name + ", Gen<\"" + name + "\">>>;");
    push("HAND_TO_GEN", "type HAND_TO_GEN_" + name + " = Assert<" + name + " extends Gen<\"" + name + "\"> ? true : false>;");
    push("GEN_TO_HAND", "type GEN_TO_HAND_" + name + " = Assert<Gen<\"" + name + "\"> extends " + name + " ? true : false>;");
  }
  const probePath = join(workdirAbs, "gate.ts");
  writeFileSync(probePath, lines.join("\n") + "\n", "utf8");
  const tsconfigPath = join(workdirAbs, "tsconfig.gate.json");
  // task-1276：UI 的 `import.meta.env` / `*.vue` 模块 / SpeechRecognition 等环境声明都在
  // `src/vite-env.d.ts` 里。探针 `include` 只有 gate.ts 时会把这些丢掉 ⇒ tsc 报
  // `TS2339 Property 'env' does not exist on type 'ImportMeta'`（3 条 OTHER）。
  // 那是探针缺环境、不是漂移，必须一起纳入。
  const uiDir = dirname(resolve(WORKSPACE_ROOT, opts.uiTsconfig));
  const viteEnvAbs = join(uiDir, "src", "vite-env.d.ts");
  const includeList = existsSync(viteEnvAbs) ? ["gate.ts", relative(workdirAbs, viteEnvAbs).replace(/\\/gu, "/")] : ["gate.ts"];
  writeFileSync(tsconfigPath, JSON.stringify({
    extends: relative(workdirAbs, resolve(WORKSPACE_ROOT, opts.uiTsconfig)).replace(/\\/gu, "/"),
    compilerOptions: {
      noEmit: true, skipLibCheck: true, incremental: false, composite: false,
      // UI tsconfig 开了 noUnusedLocals/noUnusedParameters；探针里的 `type EXACT_x = Assert<...>`
      // 天生「声明了没人引用」，会被判成 TS6196 —— 那是探针形状的噪声，不是漂移。
      noUnusedLocals: false, noUnusedParameters: false,
      // task-1276：探针 tsconfig 在 `one/.tmp/` 下，extends UI tsconfig 会继承 `types: ["node"]`，
      // 而 @types/node 只装在 A03-xihe/packages/ui/node_modules/ ⇒ tsc 以 TS2688 直接中断：
      // 一条断言都不求值、输出又解析不到任何 `file(line,col): error` ⇒ 门报 clean（空跑恒绿）。
      // typeRoots 指回 UI 包的 @types，让 tsc 真的把探针编译起来。
      typeRoots: [
        relative(workdirAbs, join(dirname(resolve(WORKSPACE_ROOT, opts.uiTsconfig)), "node_modules", "@types")).replace(/\\/gu, "/"),
      ],
    },
    include: includeList,
  }, null, 1) + "\n", "utf8");

  const stats = {
    handwrittenFiles: files.length, handwrittenTypes: types.length, generatedSchemas: generatedNames.length,
    pairs: pairs.length, assertions: pairs.length * KINDS.length,
    excludedLiteralUnion: excludedLiteral.length, excludedExplicit,
    generatorVersion: readGeneratorVersion(),
    probe: relative(WORKSPACE_ROOT, probePath).replace(/\\/gu, "/"),
  };
  if (opts.emitOnly) {
    emit({ ok: true, state: "emitted", stats, exitCode: 0 }, ["[api-type-drift] 已生成 probe（--emit-only）", JSON.stringify(stats, null, 1)]);
    return 0;
  }

  let tscOut = "";
  if (opts.tscStub) {
    const stubAbs = resolve(WORKSPACE_ROOT, opts.tscStub);
    if (!existsSync(stubAbs)) return bail("E_BAD_STUB", "--tsc-stub 文件不存在: " + opts.tscStub);
    tscOut = readFileSync(stubAbs, "utf8");
  } else {
    const tscAbs = resolve(WORKSPACE_ROOT, opts.tsc);
    if (!existsSync(tscAbs)) return bail("E_TSC_MISSING", "找不到 tsc: " + opts.tsc + "（先装 UI 依赖，或 --tsc 指定）");
    const r = spawnSync(process.execPath, [tscAbs, "-p", tsconfigPath], { cwd: WORKSPACE_ROOT, encoding: "utf8", windowsHide: true });
    if (r.error) return bail("E_TSC_CRASH", String(r.error.message || r.error));
    if (r.status !== 0 && r.status !== 1 && r.status !== 2) {
      return bail("E_TSC_CRASH", "tsc 退出码 " + r.status + ": " + String(r.stdout || "").slice(0, 300) + String(r.stderr || "").slice(0, 300));
    }
    tscOut = String(r.stdout || "") + String(r.stderr || "");
  }

  const current = parseTscOutput(tscOut, lineMap);
  const other = current.filter((f) => f.kind === "OTHER");
  if (current.length > 0 && other.length === current.length) {
    return bail("E_GATE_BROKEN", "tsc 只报与断言无关的错误 => 门本身不干净，不能判红也不能判绿:\n" + tscOut.slice(0, 500));
  }
  // task-1276：tsc 明明报了错，却一条都解析不到（典型：TS2688 这类无 `file(line,col)` 前缀的
  // 程序级错误）。旧逻辑此时 current.length === 0 ⇒ 直接当 clean，等于「门恒绿 = 门失明」。
  // 解析不到不等于没漂移：一律判「判不了」。
  if (current.length === 0 && /(^|\n)\s*error\s+TS\d+/u.test(tscOut)) {
    return bail(
      "E_GATE_BROKEN",
      "tsc 报了错但没有一条能对上断言行 => 门空跑，不能判绿（典型：探针没编译起来）:\n" + tscOut.slice(0, 500),
    );
  }

  let baseline = { failures: [] };
  const baselineAbs = resolve(WORKSPACE_ROOT, opts.baseline);
  if (existsSync(baselineAbs)) {
    try { baseline = JSON.parse(readFileSync(baselineAbs, "utf8")); }
    catch (e) { return bail("E_BAD_BASELINE", "基线不是合法 JSON: " + opts.baseline + " (" + e.message + ")"); }
    if (!Array.isArray(baseline.failures)) return bail("E_BAD_BASELINE", "基线缺 failures 数组: " + opts.baseline);
  }
  const { newRed, knownRed, staleBaseline } = classify(current, baseline);
  const byKind = Object.fromEntries(KINDS.map((k) => [k, current.filter((f) => f.kind === k).length]));
  const human = [
    "[api-type-drift] " + (newRed.length === 0 && staleBaseline.length === 0 ? "绿" : "红") + "（生成物 " + opts.generated + "）· provenance " + provenance + (opts.tscStub ? "  WARN --tsc-stub 生效（仅 selftest）" : ""),
    "  同名对 " + stats.pairs + " / 断言 " + stats.assertions + "（手写 " + stats.handwrittenTypes + " 类型 · 生成 " + stats.generatedSchemas + " schema）",
    "  排除字面量联合 " + stats.excludedLiteralUnion + " 个（生成器把 enum 内联到宿主属性 => 假缺失，不算红）" + (excludedExplicit.length ? " · 显式排除 " + excludedExplicit.join(",") : ""),
    "  本轮红 " + current.length + "（EXACT " + byKind.EXACT + " / HAND_TO_GEN " + byKind.HAND_TO_GEN + " / GEN_TO_HAND " + byKind.GEN_TO_HAND + "）· 基线内 " + knownRed.length + " · 新红 " + newRed.length + " · 基线过期 " + staleBaseline.length,
  ];
  const fieldHint = (f) => {
    const name = f.id.split(":")[1];
    const hand = topLevelProps(handBody.get(name));
    const gen = topLevelProps(genBodies.get(name));
    const handSet = new Set(hand.map((x) => x.name));
    const genSet2 = new Set(gen.map((x) => x.name));
    const missing = gen.filter((x) => !handSet.has(x.name)).map((x) => x.name + (x.optional ? "?" : ""));
    const extra = hand.filter((x) => !genSet2.has(x.name)).map((x) => x.name + (x.optional ? "?" : ""));
    const bits = [];
    if (missing.length) bits.push("生成有手写缺[" + missing.slice(0, 6).join(",") + (missing.length > 6 ? ",..." : "") + "]");
    if (extra.length) bits.push("手写有生成无[" + extra.slice(0, 6).join(",") + (extra.length > 6 ? ",..." : "") + "]");
    return bits.length ? "  · 提示(文本级,非权威): " + bits.join(" / ") : "";
  };
  for (const f of newRed.slice(0, 20)) human.push("  x [新红] " + f.kind + " " + f.id.split(":")[1] + " -> " + f.code + " " + f.message.slice(0, 110) + fieldHint(f));
  if (newRed.length > 20) human.push("  ... 还有 " + (newRed.length - 20) + " 条新红（--json 取全量）");
  for (const id of staleBaseline.slice(0, 10)) human.push("  ! [基线过期] " + id + " 已转绿 => 基线只许缩小，请 --update-baseline 收缩");
  if (staleBaseline.length > 10) human.push("  ... 还有 " + (staleBaseline.length - 10) + " 条基线过期");

  if (opts.updateBaseline) {
    // task-1276：文档写的是「只许缩小」，旧实现却能把基线从小改大还 exit 0
    // —— 那等于一条命令就能把新红洗成已知红，门恒绿。放宽必须是**显式**动作：
    // 新增条目要求 --allow-widen <理由>，理由原样写进基线（可审计），否则红。
    const prevIds = new Set((baseline.failures || []).map((f) => f.id));
    const next = current.filter((f) => f.kind !== "OTHER");
    const added = next.filter((f) => !prevIds.has(f.id));
    if (added.length > 0 && !opts.allowWiden) {
      const detail = added.slice(0, 8).map((f) => f.id + " (" + f.code + ")").join(", ") + (added.length > 8 ? `, ... +${added.length - 8}` : "");
      emit({ ok: false, state: "refuse-widen", added: added.length, sample: added.slice(0, 8).map((f) => f.id), exitCode: 1 }, [
        "[api-type-drift] 拒绝写基线：本次会**新增** " + added.length + " 条已知红（基线只许缩小）",
        "  " + detail,
        "  => 新增基线条目必须显式放行：--update-baseline --allow-widen \"为什么这些是已知且可接受的\"",
        "     理由会原样写进基线文件的 widenReason 字段，供复核。",
      ]);
      return 1;
    }
    const payload = {
      // Shared baseline envelope (check-baseline-schema requires schema +
      // generatedAt + entries). The drift rows live under `entries.failures`
      // and the read path below accepts both layouts, so a rewrite cannot
      // silently produce a non-compliant baseline again.
      schema: "xh-baseline/v1",
      generatedAt: new Date().toISOString(),
      reviewedAt: new Date().toISOString().slice(0, 10),
      generatedFrom: "internal/A03-xihe/docs/ui-type-drift.md §6（task-242 原型）+ packages/xhkit/src/gates/check-api-types-drift.mts",
      note: "由 --update-baseline 生成；只许缩小（转绿条目必须删）。exclude 每条必须有 reason。",
      stats: { pairs: stats.pairs, assertions: stats.assertions, excludedLiteralUnion: stats.excludedLiteralUnion },
      entries: {
        failures: next.map((f) => ({ id: f.id, kind: f.kind, code: f.code, message: f.message.slice(0, 300) })),
        exclude: (baseline.exclude || []).concat(excludedExplicit.map((name) => ({ name, reason: "TODO 填理由：说明这个同名对为什么不算漂移" }))),
      },
      // Read-side compatibility: existing code paths index `baseline.failures`.
      failures: next.map((f) => ({ id: f.id, kind: f.kind, code: f.code, message: f.message.slice(0, 300) })),
      exclude: (baseline.exclude || []).concat(excludedExplicit.map((name) => ({ name, reason: "TODO 填理由：说明这个同名对为什么不算漂移" }))),
      ...(added.length > 0 ? { widenReason: String(opts.allowWiden), widenedBy: added.length } : {}),
    };
    writeFileSync(baselineAbs, JSON.stringify(payload, null, 1) + "\n", "utf8");
    human.push("  => 已重写基线（" + current.length + " 条）: " + opts.baseline);
    emit({ ok: true, state: "baseline-updated", stats, failures: current.length, exitCode: 0 }, human);
    return 0;
  }

  const red = newRed.length > 0 || staleBaseline.length > 0;
  emit({
    ok: !red, state: red ? "drift" : "clean", tscStub: Boolean(opts.tscStub), provenance, stats, byKind,
    counts: { current: current.length, known: knownRed.length, newRed: newRed.length, staleBaseline: staleBaseline.length },
    newRed, staleBaseline, exitCode: red ? 1 : 0,
  }, human);
  return red ? 1 : 0;
}

const invokedDirectly = process.argv[1] && resolve(process.argv[1]) === resolve(fileURLToPath(import.meta.url));
if (invokedDirectly) process.exitCode = runMain(process.argv.slice(2));
