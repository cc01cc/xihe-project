#!/usr/bin/env node
/**
 * mvp-verify.mjs — 按 `internal/A03-xihe/milestones/` 机械复核 XH MVP。
 *
 * 用法：
 *   node scripts/mvp-verify.mjs
 *   node scripts/mvp-verify.mjs --json
 *   node scripts/mvp-verify.mjs --allow-in-progress
 *
 * 行集只来自 milestones：MVP、M0–M4 gate、W1–W5 验收维度；A1–A5 与 `W4'`
 * 已退役，不再出现在输出里。证据目录按 `evidence/YYYY-MM-DD-*` 动态发现，
 * 不写死任何单日目录。W3/W4 接受统一验收根（如 `accept-current-head`）：
 * 发现按产物而非目录名，避免统一根不含 w3/w4 主题词时继续读旧证据。
 *
 * 判据：
 * - W1：journey-result.json 的 failure=null 且 checks 全 pass；
 * - W2：证据目录内 faces.json 覆盖 8 个核心面，每面若判 PASS 必须有 1920/1366 截图
 *       与一条 exit 0 的断言命令；缺面或证据不全记 UNMEASURED；
 * - W3：最新 run*-results.json 必须与当前 HEAD 同源（headSource 必须为 git 实测）、
 *       四门 exit 0 且全部 host 步 PASS 且 host 步必须真跑（cached === false）；
 *       四门在同 HEAD 下允许复用缓存步，但 reason 必须点名复用步并核对命令摘要；
 * - W4：human-review.json 证明真实 Agent 在真实栈完成 8 面取证；
 *       缺截图/操作记录/真实 run/问题去向记 FAIL；HEAD 不一致记 IN_PROGRESS；
 * - W5：human-review.json 证明用户在 W4 证据上逐面签字，并引用同一 HEAD 的 W4 清单与 SHA-256；
 * - M0–M4：gate status 必须 passed、前置 gate 已 passed、声明的证据存在；
 * - dirty tree / 读不出 HEAD：不得判 PASS；dirty 记 IN_PROGRESS，读不出记 UNMEASURED；
 * - 缺失或证据过期记 UNMEASURED/IN_PROGRESS，不按"目录非空"放行；
 * - 任一非 PASS ⇒ exit 1；--allow-in-progress 只放行 IN_PROGRESS。
 *
 * task-1394（用户裁定：**MVP 前只维护中文，定稿后统一翻译 en**）新增 `en-coverage` 轴：
 * - **默认 report-only**，不进 rows、不改 exit ⇒ 既有行的验收含义一字未动
 *   （翻译发生在定稿**之后**，若让它参与行判定，W3 会因为「还没译」永远红 —— 那是时序错置，不是验收）；
 * - 加 `--release` 才要求 coverage=100%，否则 exit 1 并点名缺篇；
 * - 覆盖率**只有一份实现**：调 `packages/xhkit/src/gates/check-dev-i18n-drift.mts --coverage --json`，
 *   本脚本不重复实现「怎么数册数」，避免两处口径分叉（runner 可注入，单测不跑子进程）。
 *
 * 本脚本不启动服务、不修改证据、不连接生产库；DB 查询通过可注入 runner，
 * 单测使用假 runner，不连真库。
 */

import { createHash } from "node:crypto";
import { execFileSync } from "node:child_process";
import {
  existsSync,
  readFileSync,
  readdirSync,
  statSync,
} from "node:fs";
import { dirname, isAbsolute, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import {
  GATE_STAGES,
  HOST_STAGES,
  STAGE_COMMANDS,
  STAGE_ORDER,
} from "../packages/xhkit/src/l2/stages.mts";

const HERE = dirname(fileURLToPath(import.meta.url));
const A03_ROOT = resolve(HERE, "..");
const ONE_ROOT = resolve(A03_ROOT, "..");

const CONTRACT_VERSION = "v1";
export const REQUIRED_GATE_IDS = ["M0", "M1", "M2", "M3", "M4"];
export const REQUIRED_DIMENSION_IDS = ["W1", "W2", "W3", "W4", "W5"];
export const REQUIRED_IDS = ["MVP", ...REQUIRED_GATE_IDS, ...REQUIRED_DIMENSION_IDS];
const MILESTONE_INDEX_SCHEMA = "xh-mvp-milestone-index-v2";
const DATE_EVIDENCE_DIR_RE = /^[0-9]{4}-[0-9]{2}-[0-9]{2}-/;
// task-1209: the stage source moved to xhkit. These exports are projections of
// that module, never a second hand-maintained list. The retired runner's git
// history is deliberately not consulted.
export const W3_REQUIRED_STEPS = [...GATE_STAGES];
export const W3_HOST_STEPS = [...HOST_STAGES];
const W2_REQUIRED_FACES = [
  "auth",
  "session-list",
  "chat",
  "to",
  "members",
  "settings",
  "approval",
  "run-status",
];
const W4_MANIFEST = "human-review.json";
const W4_REQUIRED_FACES = W2_REQUIRED_FACES;
// ── 「任一维度必须绑定 HEAD」的统一实现 ────────────────────────────────────────
// 背景：判据原先只有 W3 落实了「证据必须同源当前 HEAD」。W1 完全不读 HEAD、W2 只校验
// a03Head 的**格式**与脏树标志。于是「绿」与「绿而过期」在读数上完全同形 —— 这是
// task-887 修过的 `checkW3` host 步失明的同一家族。
//
// 修法不是逐行补 if，而是把「绑定与时效」抽成单一判据，全部维度经它：
//   snapshot（快照证据）：必须声明 a03Head 且与当前 A03 HEAD 一致；不一致 ⇒ IN_PROGRESS
// 缺少声明的 snapshot 行一律 UNMEASURED（缺失即红，禁止降级成「不校验就 PASS」）。
export const HEAD_BINDING_KINDS = {
  W1: "snapshot",
  W2: "snapshot",
  W3: "snapshot",
  W4: "snapshot",
  W5: "snapshot",
};

// 机器可读绑定只认这三类清单文件 + run<N>-results.json；不从 README 散文里猜 sha
// （工件 sha 与 commit sha 同形，散文解析会把前者误当后者）。
function shortHead(value) {
  return String(value || "").slice(0, 8);
}

function isHeadShaped(value) {
  return typeof value === "string" && /^[0-9a-f]{7,40}$/i.test(value.trim());
}

/**
 * 读取 A03 当前 HEAD。读不出返回 { head: null, error }，**不抛**：
 * 调用方必须把它当成「无法判定」而不是「干净」。
 */
export function readHeadState(headRunner) {
  try {
    const raw = String(headRunner() ?? "").trim();
    if (!isHeadShaped(raw)) {
      return { head: null, error: `git rev-parse 输出非法：${raw.slice(0, 40) || "<空>"}` };
    }
    return { head: raw, error: null };
  } catch (err) {
    return { head: null, error: String((err && err.message) || err).slice(0, 160) };
  }
}

/**
 * 证据 HEAD 到当前 HEAD 的漂移笔数（含仅 packages/ui 的笔数）。
 * 证据 sha 不可解析、或不在当前 HEAD 祖先链上 ⇒ 返回 null（不可归因，判 UNMEASURED）。
 * 这是判定侧的现算读数，与被测仓位置无关（同 currentL2StageCommands 的理由）。
 */
export function defaultDriftRunner(captured) {
  const repo = A03_ROOT;
  const git = (args) =>
    execFileSync("git", ["-C", repo, ...args], { encoding: "utf8", windowsHide: true }).trim();
  try {
    git(["merge-base", "--is-ancestor", captured, "HEAD"]);
    return {
      total: Number(git(["rev-list", "--count", `${captured}..HEAD`])),
      ui: Number(git(["rev-list", "--count", `${captured}..HEAD`, "--", "packages/ui"])),
    };
  } catch {
    return null;
  }
}

/**
 * 证据 HEAD 绑定的单一判据。
 *
 * @returns {{verdict: "CURRENT"|"STALE"|"UNBOUND"|"NO_HEAD"|"UNATTRIBUTABLE"|"N/A", reason: string}}
 *   CURRENT ⇒ 绑定成立（继续跑该行自己的内容判据）
 *   STALE   ⇒ 证据过期（业界通行做法：记 IN_PROGRESS，不判 PASS）
 *   UNBOUND / NO_HEAD / UNATTRIBUTABLE ⇒ 不可判定（UNMEASURED）
 *   N/A     ⇒ 未登记为 snapshot 的旧形态；新口径不应再出现
 */
export function assertEvidenceHeadCurrent({ rowId, kind, capturedHead, currentHead, drift }) {
  const id = String(rowId || "?");
  if (kind === "content") {
    return {
      verdict: "N/A",
      reason: `${id} 内容寻址（sha256 每次现算），不依赖历史 HEAD`,
    };
  }
  if (kind === "live") {
    return {
      verdict: "N/A",
      reason: `${id} 现查读数（verify 时刻重新查询），不存在陈旧形态`,
    };
  }
  if (kind !== "snapshot") {
    return {
      verdict: "UNBOUND",
      reason: `${id} 未登记 HEAD 绑定形态（HEAD_BINDING_KINDS 缺项）⇒ 不可判定`,
    };
  }
  const captured = typeof capturedHead === "string" ? capturedHead.trim() : "";
  if (!isHeadShaped(captured)) {
    return {
      verdict: "UNBOUND",
      reason: `${id} 证据未绑定 HEAD：缺 a03Head（或格式非法），不得按「目录非空」放行`,
    };
  }
  const current = typeof currentHead === "string" ? currentHead.trim() : "";
  if (!isHeadShaped(current)) {
    return {
      verdict: "NO_HEAD",
      reason: `${id} 读不出 A03 当前 HEAD ⇒ 无法判定证据时效，不得默认放行`,
    };
  }
  const same =
    current.toLowerCase().startsWith(captured.toLowerCase()) ||
    captured.toLowerCase().startsWith(current.toLowerCase());
  if (same) {
    return {
      verdict: "CURRENT",
      reason: `${id} 证据HEAD=${shortHead(captured)} 与现行HEAD一致`,
    };
  }
  const delta = typeof drift === "function" ? drift(captured) : null;
  const heads = `证据HEAD=${shortHead(captured)} 现行HEAD=${shortHead(current)}`;
  if (!delta) {
    return {
      verdict: "UNATTRIBUTABLE",
      reason: `${id} ${heads} 漂移=不可计（证据HEAD 在 A03 仓不可解析或不在现行 HEAD 祖先链上）`,
    };
  }
  return {
    verdict: "STALE",
    reason: `${id} ${heads} 漂移=${delta.total} 笔（ui=${delta.ui}）（证据过期）`,
  };
}

/**
 * 把通用判据落成行结果。绑定不成立时返回该行的最终结果，
 * 成立（或该行形态为 content/live）返回 null 表示「继续跑内容判据」。
 */
function applyHeadBinding(row, binding, headState, driftRunner, prefix = "") {
  const captured = binding ? binding.head : "";
  const verdict = assertEvidenceHeadCurrent({
    rowId: row.id,
    kind: HEAD_BINDING_KINDS[row.id],
    capturedHead: captured,
    currentHead: headState.head,
    drift: driftRunner,
  });
  if (verdict.verdict === "CURRENT" || verdict.verdict === "N/A") return null;
  // 只有「证据过期」沿用 W3 既有语义记 IN_PROGRESS；缺绑定 / 读不出 HEAD / 不可归因
  // 都是「无法判定」，记 UNMEASURED（UNMEASURED = 不通过）。
  const result = verdict.verdict === "STALE" ? "IN_PROGRESS" : "UNMEASURED";
  return { result, reason: prefix ? `${prefix}；${verdict.reason}` : verdict.reason };
}

export function parseContract(text) {
  const lines = text.split(/\r?\n/);
  const sectionStart = lines.findIndex((line) => /^##\s*2\./.test(line.trim()));
  if (sectionStart < 0) throw new Error("合同缺少 §2 验收行小节");

  const tableLines = [];
  for (let i = sectionStart + 1; i < lines.length; i += 1) {
    const line = lines[i].trim();
    if (!line) {
      if (tableLines.length) break;
      continue;
    }
    if (!line.startsWith("|")) {
      if (tableLines.length) break;
      continue;
    }
    tableLines.push(line);
  }
  if (tableLines.length < 3) throw new Error("合同 §2 表格行数不足");

  const header = splitRow(tableLines[0]).map((cell) => cell.toLowerCase());
  const idIndex = header.findIndex((cell) => cell === "id");
  const statusIndex = header.findIndex((cell) => cell === "状态");
  const evidenceIndex = header.findIndex((cell) => cell === "证据");
  if (idIndex < 0 || statusIndex < 0 || evidenceIndex < 0) {
    throw new Error("合同 §2 表头缺少 ID/证据/状态 列");
  }

  const rows = [];
  for (const line of tableLines.slice(2)) {
    const cells = splitRow(line);
    if (!cells) continue;
    const id = (cells[idIndex] || "").replace(/`/g, "").trim();
    if (!/^[AW]\d+(?:')$|^[AW]\d+$/.test(id)) continue;
    const evidenceCell = cells[evidenceIndex] || "";
    // A5 的 evidence 路径写在“命令 / 期望值”列；按整行扫描，避免把表格排版差异
    // 误判成证据缺失。
    const rowText = cells.join(" | ");
    rows.push({
      id,
      status: (cells[statusIndex] || "").replace(/`/g, "").trim().toUpperCase(),
      evidenceCell,
      evidencePaths: extractEvidencePaths(rowText),
    });
  }
  return { version: CONTRACT_VERSION, rows };
}

function parseFrontmatter(raw, file) {
  const text = String(raw).replace(/\r\n?/g, "\n");
  const match = text.match(/^---\n([\s\S]*?)\n---(?:\n|$)/);
  if (!match) throw new Error(`${file}: 缺 frontmatter（--- ... ---）`);
  const fields = new Map();
  for (const line of (match[1] ?? "").split("\n")) {
    if (!line.trim() || line.trimStart().startsWith("#")) continue;
    if (/^\s/.test(line)) throw new Error(`${file}: frontmatter 不支持嵌套行：${line}`);
    const field = line.match(/^([A-Za-z][A-Za-z0-9_-]*):(?:\s*(.*))?$/);
    if (!field) throw new Error(`${file}: frontmatter 行格式无效：${line}`);
    const name = field[1] ?? "";
    if (fields.has(name)) throw new Error(`${file}: frontmatter 字段重复：${name}`);
    fields.set(name, oneLineScalar(field[2] ?? ""));
  }
  return fields;
}

function oneLineScalar(value) {
  const trimmed = String(value).trim();
  if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
    return trimmed.slice(1, -1).replace(/\\"/g, "\"").replace(/\\\\/g, "\\");
  }
  if (trimmed.startsWith("'") && trimmed.endsWith("'")) return trimmed.slice(1, -1).replace(/''/g, "'");
  return trimmed;
}

function inlineList(value, field, file) {
  const trimmed = String(value).trim();
  if (trimmed === "[]") return [];
  if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
    throw new Error(`${file}: ${field} 必须是行内数组，例如 [] 或 [M0, M1]`);
  }
  const body = trimmed.slice(1, -1).trim();
  if (!body) return [];
  return body.split(",").map((entry) => oneLineScalar(entry)).filter(Boolean);
}

function requiredField(fields, name, file) {
  const value = fields.get(name);
  if (value === undefined || !value) throw new Error(`${file}: 缺必填字段 ${name}`);
  return value;
}

export function parseMilestoneFrontmatter(raw, file = "<memory>") {
  const fields = parseFrontmatter(raw, file);
  const recordType = requiredField(fields, "record_type", file);
  const base = {
    file,
    id: requiredField(fields, "id", file),
    name: requiredField(fields, "name", file),
    status: requiredField(fields, "status", file),
    owner: requiredField(fields, "owner", file),
  };
  if (recordType === "milestone") {
    return {
      ...base,
      record_type: "milestone",
      gates: inlineList(fields.get("gates") ?? "", "gates", file),
      acceptance_dimensions: inlineList(
        fields.get("acceptance_dimensions") ?? "",
        "acceptance_dimensions",
        file,
      ),
    };
  }
  if (recordType === "gate") {
    return {
      ...base,
      record_type: "gate",
      milestone: requiredField(fields, "milestone", file),
      depends_on: inlineList(fields.get("depends_on") ?? "", "depends_on", file),
    };
  }
  throw new Error(`${file}: record_type=${recordType}，只允许 milestone|gate`);
}

function parseEvidenceSection(raw) {
  const text = String(raw).replace(/\r\n?/g, "\n");
  const match = text.match(/^##\s*证据\s*\n([\s\S]*?)(?=\n##\s|\n#\s|$)/m);
  if (!match) return [];
  const paths = [];
  for (const line of match[1].split("\n")) {
    const item = line.match(/^\s*-\s+`([^`]+)`/);
    if (item) paths.push(item[1].trim());
  }
  return [...new Set(paths)];
}

export function loadMilestoneState(rootDir, options = {}) {
  const base = join(rootDir, "internal", "A03-xihe");
  const milestoneDir = join(base, "milestones");
  const indexPath = options.indexPath || join(milestoneDir, "index.json");
  if (!existsSync(indexPath)) {
    throw new Error(`里程碑索引缺失：${relative(rootDir, indexPath).replace(/\\/g, "/")}`);
  }
  let index;
  try {
    index = JSON.parse(readFileSync(indexPath, "utf8"));
  } catch (err) {
    throw new Error(`index.json 解析失败：${err.message}`);
  }
  if (index?.schema !== MILESTONE_INDEX_SCHEMA || !index.milestone || !Array.isArray(index.gates)) {
    throw new Error(`index.json 不是 ${MILESTONE_INDEX_SCHEMA}`);
  }
  const records = new Map();
  const readRecord = (id, relPath) => {
    const abs = join(rootDir, relPath);
    if (!existsSync(abs)) throw new Error(`里程碑记录缺失：${relPath}`);
    const raw = readFileSync(abs, "utf8");
    const record = parseMilestoneFrontmatter(raw, relPath);
    if (record.id !== id) throw new Error(`里程碑记录 id 不一致：index=${id} file=${record.id}`);
    records.set(id, { ...record, evidencePaths: parseEvidenceSection(raw), path: relPath });
  };
  readRecord(index.milestone.id, index.milestone.path);
  for (const gate of index.gates) readRecord(gate.id, gate.path);

  const milestone = records.get(index.milestone.id);
  const gates = index.gates.map((gate) => records.get(gate.id));
  if (milestone.id !== "MVP") throw new Error(`唯一 milestone 必须是 MVP，实际 ${milestone.id}`);
  if (JSON.stringify(milestone.gates) !== JSON.stringify(REQUIRED_GATE_IDS)) {
    throw new Error(`MVP gates 必须覆盖 ${REQUIRED_GATE_IDS.join("/")}，实际 [${milestone.gates.join(", ")}]`);
  }
  if (JSON.stringify(milestone.acceptance_dimensions) !== JSON.stringify(REQUIRED_DIMENSION_IDS)) {
    throw new Error(
      `MVP acceptance_dimensions 必须覆盖 ${REQUIRED_DIMENSION_IDS.join("/")}，实际 [${milestone.acceptance_dimensions.join(", ")}]`,
    );
  }
  if (JSON.stringify(gates.map((gate) => gate.id)) !== JSON.stringify(REQUIRED_GATE_IDS)) {
    throw new Error(`index.gates 必须按 M0–M4 顺序覆盖，实际 [${gates.map((gate) => gate.id).join(", ")}]`);
  }
  if (JSON.stringify(milestone.gates) !== JSON.stringify(index.milestone.gates)) {
    throw new Error("MVP.md gates 与 index.json 不一致；先跑 onekit a03 milestones rebuild-index");
  }
  if (JSON.stringify(milestone.acceptance_dimensions) !== JSON.stringify(index.milestone.acceptance_dimensions)) {
    throw new Error("MVP.md acceptance_dimensions 与 index.json 不一致");
  }
  return { milestone, gates, records, indexPath, milestoneDir };
}

function statusCheck(status, id) {
  const normalized = String(status || "").trim().toLowerCase();
  if (normalized === "passed") return { ok: true, reason: `${id} status=passed` };
  if (normalized === "pending" || normalized === "active") {
    return { ok: false, result: "IN_PROGRESS", reason: `${id} status=${normalized}（未 passed）` };
  }
  if (normalized === "failed" || normalized === "superseded") {
    return { ok: false, result: "FAIL", reason: `${id} status=${normalized}` };
  }
  return { ok: false, result: "FAIL", reason: `${id} status=${normalized || "<空>"} 非法` };
}

export function readWorktreeState(rootDir, statusRunner) {
  const run = statusRunner ||
    (() =>
      execFileSync("git", ["-C", join(rootDir, "A03-xihe"), "status", "--porcelain"], {
        encoding: "utf8",
        windowsHide: true,
      }));
  try {
    const raw = String(run() ?? "").trim();
    return { clean: raw === "", dirtyCount: raw ? raw.split(/\r?\n/).filter(Boolean).length : 0, error: null };
  } catch (err) {
    return { clean: null, dirtyCount: null, error: String((err && err.message) || err).slice(0, 160) };
  }
}

function worktreeBlocksPass(worktree) {
  if (worktree.error) {
    return {
      result: "UNMEASURED",
      reason: `读不出 A03 工作树状态（git status 失败：${worktree.error}）⇒ 不得判 PASS`,
    };
  }
  if (!worktree.clean) {
    return {
      result: "IN_PROGRESS",
      reason: `A03 工作树 dirty（${worktree.dirtyCount} 个变更）⇒ 证据不可归因到 clean HEAD`,
    };
  }
  return null;
}

function listDatedEvidence(base) {
  const evidenceDir = join(base, "evidence");
  let entries;
  try {
    entries = readdirSync(evidenceDir, { withFileTypes: true });
  } catch {
    return [];
  }
  return entries
    .filter((entry) => entry.isDirectory() && DATE_EVIDENCE_DIR_RE.test(entry.name))
    .map((entry) => entry.name)
    .sort()
    .reverse();
}

export function findLatestDateEvidence(base, rel) {
  if (!rel.startsWith("internal/A03-xihe/evidence/")) return null;
  const prefix = rel.slice("internal/A03-xihe/evidence/".length);
  const names = listDatedEvidence(base);
  if (names.includes(prefix)) return prefix;
  const key = prefix.replace(/^[0-9]{4}-[0-9]{2}-[0-9]{2}-/, "");
  return names.find((name) => name.replace(/^[0-9]{4}-[0-9]{2}-[0-9]{2}-/, "") === key) || null;
}

function datePrefixedEvidencePresent(base, rel) {
  if (!rel.startsWith("internal/A03-xihe/evidence/")) return false;
  const prefix = rel.slice("internal/A03-xihe/evidence/".length);
  return listDatedEvidence(base).includes(prefix);
}

function resolveDatedEvidence(rootDir, rel) {
  if (!rel.startsWith("internal/A03-xihe/evidence/")) return join(rootDir, rel);
  const exact = join(rootDir, rel);
  if (existsSync(exact)) return exact;
  const base = join(rootDir, "internal", "A03-xihe");
  const found = findLatestDateEvidence(base, rel.replace(/\/+$/, ""));
  return found ? join(base, "evidence", found) : exact;
}

function gateEvidenceCheck(gate, rootDir) {
  if (!gate.evidencePaths.length) {
    return { result: "PASS", reason: `${gate.id} 无文件证据（判据由 gate status 与条令读数承担）` };
  }
  const base = join(rootDir, "internal", "A03-xihe");
  for (const rel of gate.evidencePaths) {
    const abs = resolveDatedEvidence(rootDir, rel);
    const dates = datePrefixedEvidencePresent(base, rel);
    const generic = existsSync(abs);
    if (!dates && !generic) {
      return { result: "UNMEASURED", reason: `${gate.id} 证据缺失：${rel}` };
    }
  }
  const missing = gate.evidencePaths.filter((rel) => {
    if (!rel.startsWith("internal/A03-xihe/evidence/")) return !existsSync(join(rootDir, rel));
    return !datePrefixedEvidencePresent(base, rel) && !existsSync(join(rootDir, rel));
  });
  if (missing.length) return { result: "UNMEASURED", reason: `${gate.id} 证据缺失：${missing.join(", ")}` };
  return { result: "PASS", reason: `${gate.id} 证据路径存在：${gate.evidencePaths.join(", ")}` };
}

function dimensionEvidencePaths(base, id) {
  const readManifest = (dir, name) => {
    const file = join(dir, name);
    if (!existsSync(file)) return null;
    try {
      return JSON.parse(readFileSync(file, "utf8"));
    } catch {
      return null;
    }
  };
  const isW4Manifest = (dir) => {
    const manifest = readManifest(dir, W4_MANIFEST);
    if (!manifest) return false;
    const isW5Shape = Array.isArray(manifest.reviewedFaces) && manifest.w4Evidence;
    return !isW5Shape && Boolean(manifest.realRun || manifest.screenshots);
  };
  const isW5Manifest = (dir) => {
    const manifest = readManifest(dir, W4_MANIFEST);
    return Boolean(manifest && Array.isArray(manifest.reviewedFaces) && manifest.w4Evidence);
  };
  const artifactByDimension = {
    W1: (dir) => existsSync(join(dir, "journey-result.json")),
    W2: (dir) => existsSync(join(dir, "faces.json")),
    W3: (dir) => Boolean(findLatestRun(dir)),
    W4: isW4Manifest,
    W5: isW5Manifest,
  };
  const evidenceDir = join(base, "evidence");
  for (const name of listDatedEvidence(base)) {
    if (artifactByDimension[id]?.(join(evidenceDir, name))) {
      return [`internal/A03-xihe/evidence/${name}`];
    }
  }
  const suffix = id.slice(1);
  const names = listDatedEvidence(base);
  for (const name of names) {
    const slug = name.replace(/^[0-9]{4}-[0-9]{2}-[0-9]{2}-/, "");
    if (new RegExp(`(^|[-_])w${suffix}([-_]|$)`).test(slug)) {
      return [`internal/A03-xihe/evidence/${name}`];
    }
  }
  return [];
}

function inheritedDimensionEvidence(milestone, id) {
  const suffix = id.slice(1);
  return (milestone.evidencePaths || []).filter((rel) => {
    if (!rel.startsWith("internal/A03-xihe/evidence/")) return false;
    const slug = rel.replace(/^internal\/A03-xihe\/evidence\/[0-9]{4}-[0-9]{2}-[0-9]{2}-/, "");
    return new RegExp(`(^|[-_])w${suffix}([-_]|$)`).test(slug);
  });
}

function milestoneRow(record, check) {
  return {
    id: record.id,
    kind: record.record_type === "milestone" ? "milestone" : "gate",
    declaredStatus: record.status,
    result: check.result,
    blocking: check.result !== "PASS",
    reason: check.reason,
    evidencePaths: record.evidencePaths || [],
  };
}

function evidenceRow(id, kind, evidencePaths, declaredStatus, check) {
  return {
    id,
    kind,
    declaredStatus,
    result: check.result,
    blocking: check.result !== "PASS",
    reason: check.reason,
    evidencePaths,
    evidenceDirs: check.evidence || [],
  };
}

function splitRow(line) {
  const trimmed = line.trim();
  if (!trimmed.startsWith("|")) return null;
  const parts = trimmed.split("|");
  if (parts.length < 2) return null;
  return parts.slice(1, -1).map((cell) => cell.trim());
}

function extractEvidencePaths(cell) {
  const matches = cell.match(/evidence\/[A-Za-z0-9._\-\/]+/g) || [];
  return [
    ...new Set(
      matches.map((path) => {
        const normalized = path.replace(/\/+$/, "");
        return normalized.startsWith("evidence/")
          ? `internal/A03-xihe/${normalized}`
          : normalized;
      }),
    ),
  ];
}

function evidenceState(absDir) {
  if (!existsSync(absDir)) return { exists: false, entries: 0 };
  try {
    if (!statSync(absDir).isDirectory()) return { exists: false, entries: 0 };
    return { exists: true, entries: readdirSync(absDir).length };
  } catch {
    return { exists: false, entries: 0 };
  }
}

function evidenceCheck(row, rootDir) {
  if (!row.evidencePaths.length) {
    return {
      result: row.id.startsWith("W") ? "UNMEASURED" : "FAIL",
      reason: `${row.id} 未给出 evidence/ 路径`,
      evidence: [],
    };
  }
  // 新口径路径以 one/ 根为基准（internal/A03-xihe/evidence/...）；旧合同夹具
  // 仍传 evidence/...，两者都只拼一次 rootDir，避免 internal/A03-xihe 重复。
  const evidence = row.evidencePaths.map((rel) =>
    isAbsolute(rel) ? rel : resolveDatedEvidence(rootDir, rel),
  );
  for (let i = 0; i < evidence.length; i += 1) {
    const state = evidenceState(evidence[i]);
    if (!state.exists) {
      return {
        result: row.id.startsWith("W") ? "UNMEASURED" : "FAIL",
        reason: `证据目录缺失：${row.evidencePaths[i]}`,
        evidence,
      };
    }
    if (state.entries === 0) {
      return {
        result: row.id.startsWith("W") ? "UNMEASURED" : "FAIL",
        reason: `证据目录为空：${row.evidencePaths[i]}`,
        evidence,
      };
    }
  }
  return {
    result: "PASS",
    reason: `证据目录存在且非空（${evidenceState(evidence[0]).entries} 个顶层条目）`,
    evidence,
  };
}

function findLatestRun(dir) {
  let names;
  try {
    names = readdirSync(dir);
  } catch {
    return null;
  }
  const runs = [];
  for (const name of names) {
    const match = /^run(\d+)-results\.json$/.exec(name);
    if (match) runs.push({ num: Number(match[1]), path: join(dir, name) });
  }
  if (!runs.length) return null;
  runs.sort((a, b) => b.num - a.num);
  return runs[0];
}

function checkW1(row, rootDir, headState, driftRunner) {
  const base = evidenceCheck(row, rootDir);
  if (base.result !== "PASS") return base;
  const resultPath = join(base.evidence[0], "journey-result.json");
  if (!existsSync(resultPath)) {
    return {
      ...base,
      result: "UNMEASURED",
      reason: "缺 journey-result.json，无法机械复核人类旅程",
    };
  }
  let data;
  try {
    data = JSON.parse(readFileSync(resultPath, "utf8"));
  } catch (err) {
    return { ...base, result: "FAIL", reason: `journey-result.json 解析失败：${err.message}` };
  }
  const checks = Array.isArray(data.checks) ? data.checks : [];
  if (!checks.length) {
    return { ...base, result: "UNMEASURED", reason: "journey-result.json 无 checks" };
  }
  const failed = checks.filter((item) => item.pass !== true);
  if (data.failure) {
    return { ...base, result: "FAIL", reason: `旅程失败：${String(data.failure).slice(0, 120)}` };
  }
  if (failed.length) {
    const names = failed.slice(0, 3).map((item) => item.name).join("；");
    return {
      ...base,
      result: "FAIL",
      reason: `${failed.length}/${checks.length} checks 未通过：${names}`,
    };
  }
  // 内容判据先跑：旅程真红比「证据过期」更能指路（与 W3 的失败优先级一致）。
  // 只有旅程本身全过，才轮到「这份全过的证据是不是当前 HEAD 的」。
  // 缺失字段要单列（不能把「没写」说成「脏」）：两者都是 UNMEASURED，但修复动作不同。
  const missingAttribution = [];
  if (data.worktreeDirty !== false) {
    missingAttribution.push(
      data.worktreeDirty === undefined
        ? "缺 worktreeDirty（不能默认干净）"
        : `worktreeDirty=${String(data.worktreeDirty)}`,
    );
  }
  if (!isHeadShaped(data.a03Head)) missingAttribution.push("缺 a03Head（或格式非法）");
  if (missingAttribution.length) {
    return {
      ...base,
      result: "UNMEASURED",
      reason:
        `W1 ${checks.length}/${checks.length} checks 通过；` +
        `journey-result.json 未绑定 HEAD：${missingAttribution.join("；")}（证据不可归因到 commit）`,
    };
  }
  const blocked = applyHeadBinding(
    row,
    { head: data.a03Head },
    headState,
    driftRunner,
    `W1 ${checks.length}/${checks.length} checks 通过`,
  );
  if (blocked) return { ...base, ...blocked };
  return {
    ...base,
    result: "PASS",
    reason: `W1 旅程 ${checks.length}/${checks.length} checks 通过（证据HEAD=${shortHead(data.a03Head)} 与现行HEAD一致）`,
  };
}

function checkW3(row, rootDir, headState, driftRunner) {
  const base = evidenceCheck(row, rootDir);
  if (base.result !== "PASS") return base;
  const latest = findLatestRun(base.evidence[0]);
  if (!latest) {
    return {
      ...base,
      result: "UNMEASURED",
      reason: "缺 run*-results.json，无法机械复核 L2/host 结果",
    };
  }
  let data;
  try {
    data = JSON.parse(readFileSync(latest.path, "utf8"));
  } catch (err) {
    return { ...base, result: "FAIL", reason: `run${latest.num}-results.json 解析失败：${err.message}` };
  }
  const steps = Array.isArray(data.steps) ? data.steps : [];
  if (!steps.length) {
    return { ...base, result: "UNMEASURED", reason: `run${latest.num} 无 steps 记录` };
  }

  const recorded = String(data.head || "").trim();
  if (!recorded) {
    return { ...base, result: "UNMEASURED", reason: `run${latest.num} 未记录 head` };
  }
  // 与其余 7 行共用同一判据；本行独有的 headSource/cached 三重校验在下方照旧保留。
  const headBlocked = applyHeadBinding(
    row,
    { head: recorded },
    headState,
    driftRunner,
    `run${latest.num} 基于 ${recorded.slice(0, 8)}`,
  );
  if (headBlocked) return { ...base, ...headBlocked };

  const byName = new Map(steps.map((step) => [String(step.name || "").toLowerCase(), step]));
  // 四门 + STAGE_ORDER 中全部 host 步都必须在场；缺任一步不得判 PASS。
  const required = [...W3_REQUIRED_STEPS, ...W3_HOST_STEPS];
  const missing = required.filter((name) => !byName.has(name));
  if (missing.length) {
    return {
      ...base,
      result: "UNMEASURED",
      reason: `run${latest.num} 缺步骤记录：${missing.join("/")}`,
    };
  }

  const isFailed = (step) => step.verdict !== "PASS" || Number(step.exit) !== 0;
  const nonHostFailed = steps.filter(
    (step) => !/host/i.test(String(step.name || "")) && isFailed(step),
  );
  if (nonHostFailed.length) {
    const detail = nonHostFailed
      .slice(0, 4)
      .map((step) => `${step.name}=exit${step.exit}`)
      .join(", ");
    return { ...base, result: "FAIL", reason: `run${latest.num} 步骤未全绿：${detail}` };
  }
  // 所有 host 类步骤逐条判定；run 文件里出现的其它 host 步也 fail-closed，
  // 不允许出现「被 host 过滤豁免但没人判它」的步骤。
  const hostFailed = steps.filter(
    (step) => /host/i.test(String(step.name || "")) && isFailed(step),
  );
  if (hostFailed.length) {
    const detail = hostFailed
      .map((step) => `${step.name}=${step.verdict || "NOT_RUN"} exit=${step.exit ?? "-"}`)
      .join(", ");
    return {
      ...base,
      result: "IN_PROGRESS",
      reason: `run${latest.num} ${detail}`,
    };
  }

  // 步级 provenance：`cached` 缺失按「不可证明来源」处理，绝不默认当 false 放行
  // （存量 run2–run12 正是这种形状 ⇒ 本就该判不可复核；task-889 要求 5 禁止加兼容分支）。
  // 本节整体排在 FAIL/IN_PROGRESS/缺步判定之后、PASS 之前：
  // 失败读数比 provenance 更能指路，而本节唯一职责是拦住「一切冒充 PASS」。
  //
  // task-889：runner 已写出 headSource / cached 两个 provenance 字段，判定器必须消费。
  // 划线判据不是「有没有复用」，而是「能否证明缓存条目来自同一个 git 实测 HEAD」：
  // RUN13-RUNBOOK §同 HEAD 复用 与 task-858 卡面都认可「已通过项走缓存」
  // （task-882 实测同 HEAD 第二次 6/6 命中、省 12.2 min），一刀切禁复用会逼人绕门（BL-637 教训）；
  // 但 headSource=override 时缓存文件名跟着 `--head` 给的假 head 走
  // （旧执行器的缓存文件名本是 `<head>.json`）⇒ 别的树的通过记录会被当成本 HEAD 的复用，
  // override 之下复用一律不可信。`--head` 自述是「缓存失效验证」的反证钩子，
  // 却没有任何闸禁止取证时带上它（task-882 探针 C4 实测判 PASS）。
  const headSource = typeof data.headSource === "string" ? data.headSource.trim() : "";
  if (headSource !== "git") {
    const src = headSource ? `head 来源是 ${headSource}` : "未记录 headSource";
    return {
      ...base,
      result: "UNMEASURED",
      reason:
        `run${latest.num} ${src}，非 git 实测：无法证明 head 来自 rev-parse` +
        `（--head 是缓存失效反证钩子，取证轮不得带）`,
    };
  }
  const noFlag = steps
    .filter((step) => typeof step.cached !== "boolean")
    .map((step) => String(step.name ?? "?"));
  if (noFlag.length) {
    return {
      ...base,
      result: "UNMEASURED",
      reason:
        `run${latest.num} 步骤未记录 cached 来源（${noFlag.join("/")}）：` +
        `无法区分真跑与缓存复用，证据不可复核`,
    };
  }
  // host 步必须真跑：它们读的是运行时全栈，而 dev-stack 重建发生在 host 步之前
  // ⇒ 复用 host 记录等于没验当前栈（task-882 实测 run12-host.log 的
  // 177 passed / 5 failed / 133 skipped 依赖源码之外的状态）。四门允许复用。
  const reusedHost = steps
    .filter((step) => /host/i.test(String(step.name || "")) && step.cached === true)
    .map((step) => String(step.name));
  if (reusedHost.length) {
    return {
      ...base,
      result: "UNMEASURED",
      reason:
        `run${latest.num} host 步走缓存复用（${reusedHost.join("/")}）：` +
        `host 读运行时全栈，复用等于没验当前栈 ⇒ 收口轮 host 必须真跑`,
    };
  }
  const reusedSteps = steps.filter((step) => step.cached === true);
  if (reusedSteps.length) {
    // 能校验的强度以实测为准：runner 三处 steps.push 的键集是
    // name,exit,verdict,seconds,cached,command,log —— **没有 key**，
    // 且 commandKey 不含 HEAD（只哈希 argv）⇒ 判定器只能验到「命令摘要一致」这一层，
    // 禁止在这里重算 sha256(argv) 去比一个不存在的字段。
    const stageCommands = currentL2StageCommands();
    if (!stageCommands) {
      return {
        ...base,
        result: "UNMEASURED",
        reason:
          `run${latest.num} 有 ${reusedSteps.length} 步复用缓存，但读不到 ` +
          `packages/xhkit/src/l2/stages.mts 的 STAGE_COMMANDS ⇒ 无法对账命令摘要`,
      };
    }
    const mismatched = reusedSteps.filter(
      (step) => String(step.command ?? "").trim() !== stageCommands.get(String(step.name)),
    );
    if (mismatched.length) {
      const detail = mismatched
        .map(
          (step) =>
            `${step.name} 记录=「${String(step.command ?? "")}」` +
            ` 现行=「${stageCommands.get(String(step.name)) ?? "未登记"}」`,
        )
        .join("，");
      return {
        ...base,
        result: "IN_PROGRESS",
        reason: `run${latest.num} 复用步的命令摘要与现行配置不一致 ⇒ 缓存来自别的命令：${detail}`,
      };
    }
  }

  const sourceNote = "；STAGE_COMMANDS 取自 xhkit 单一阶段源（packages/xhkit/src/l2/stages.mts）";
  const reuseText = reusedSteps.length
    ? `；复用步 ${reusedSteps.map((step) => step.name).join("/")}（同 HEAD 且命令摘要一致）`
    : "";
  return {
    ...base,
    result: "PASS",
    reason:
      `W3 run${latest.num} 四门 + host 全 exit 0（${W3_HOST_STEPS.join(" + ")}；` +
      `head ${recorded.slice(0, 8)}；head 来源 git 实测${reuseText}${sourceNote}）`,
  };
}

// 判定器侧的「现行配置」投影：直接读 xhkit 的单一阶段源，复算 commandSummary
// 的产物（非 shell spec = [command, ...args].join(" ")）。
export function currentL2StageCommands() {
  const commands = new Map();
  for (const name of STAGE_ORDER) {
    commands.set(name, STAGE_COMMANDS[name].join(" "));
  }
  return commands;
}

function defaultHeadRunner(rootDir) {
  return () =>
    execFileSync("git", ["-C", join(rootDir, "A03-xihe"), "rev-parse", "HEAD"], {
      encoding: "utf8",
      windowsHide: true,
    });
}

/**
 * task-1394：en 覆盖率取数。**委托给 `check-dev-i18n-drift.mts --coverage --json`**，
 * 本脚本不自己数册数 —— 两处实现必然分叉（哪算一篇、是否递归子目录）。
 *
 * 该脚本在 onekit cutover 后已迁入 `packages/xhkit/src/gates/check-dev-i18n-drift.mts`；
 * 新落点不存在时直接抛错，由调用方按 unknown 处理，**不**假装覆盖已满，也不回退旧路径。
 *
 * 失败（脚本缺失 / 非 0 / JSON 不合法）⇒ 返回 null，调用方按 unknown 处理，
 * **绝不按 100% 放行**（拿不到读数不是「覆盖已满」）。
 */
export function defaultCoverageRunner(rootDir) {
  return () => {
    const modern = join(
      rootDir,
      "A03-xihe",
      "packages",
      "xhkit",
      "src",
      "gates",
      "check-dev-i18n-drift.mts",
    );
    if (!existsSync(modern)) {
      throw new Error("找不到 check-dev-i18n-drift 新落点：" + modern);
    }
    const out = execFileSync(process.execPath, ["--experimental-strip-types", modern, "--coverage", "--json"], {
      encoding: "utf8",
      windowsHide: true,
      maxBuffer: 64 * 1024 * 1024,
      cwd: join(rootDir, "A03-xihe"),
    });
    return JSON.parse(out).coverage;
  };
}

/**
 * task-1394：把覆盖率折成一行结论。
 *
 * @returns {{state: "OK"|"GAP"|"UNKNOWN", percent: number|null, missing: string[], reason: string}}
 */
export function evaluateEnCoverage(coverage) {
  if (!coverage || typeof coverage.bookCount?.percent !== "number") {
    return {
      state: "UNKNOWN",
      percent: null,
      missing: [],
      reason: "en 覆盖率取不到（check-dev-i18n-drift --coverage 无输出）⇒ 不按 100% 放行",
    };
  }
  const percent = coverage.bookCount.percent;
  const missing = coverage.missingOnEn ?? [];
  if (percent === 100 && !missing.length) {
    return {
      state: "OK",
      percent,
      missing,
      reason: `en 覆盖 ${coverage.bookCount.count}/${coverage.bookCount.total} = 100%${coverage.oldestLagDays === null ? "" : `（最老滞后 ${coverage.oldestLagDays} 天）`}`,
    };
  }
  return {
    state: "GAP",
    percent,
    missing,
    reason:
      `en 覆盖 ${coverage.bookCount.count}/${coverage.bookCount.total} = ${percent}%（缺 ${missing.length} 份）：` +
      (missing.length ? missing.join(", ") : "(清单空但 percent<100)"),
  };
}

export function checkW2(row, rootDir, headState = { head: null, error: "未注入 HEAD" }, driftRunner = null) {
  const base = evidenceCheck(row, rootDir);
  if (base.result !== "PASS") return base;
  const manifestPath = join(base.evidence[0], "faces.json");
  if (!existsSync(manifestPath)) {
    return {
      ...base,
      result: "UNMEASURED",
      reason: "缺 faces.json（8 面清单 + 每面截图/断言），无机械判据",
    };
  }
  let manifest;
  try {
    manifest = JSON.parse(readFileSync(manifestPath, "utf8"));
  } catch (err) {
    return { ...base, result: "FAIL", reason: `faces.json 解析失败：${err.message}` };
  }
  // task-852：证据必须绑定一个干净的提交。脏树的截图/断言无法归因到 commit，
  // 即便 8 面都 PASS 也不是可复核证据。缺失同样不足以判定，记 UNMEASURED。
  const capturedHead = typeof manifest.a03Head === "string" ? manifest.a03Head.trim() : "";
  if (!/^[0-9a-f]{7,40}$/i.test(capturedHead)) {
    return {
      ...base,
      result: "UNMEASURED",
      reason: "faces.json 缺 a03Head（或格式非法），无法把截图/断言归因到提交",
    };
  }
  // task-1172：不再接受 `a03Dirty` 别名。W1 的生产者已同批改写成 `worktreeDirty`，
  // 两套键名并存只会再造一个「字段在但没人读」的口径分叉（task-889 的 provenance 教训）。
  const dirty = manifest.worktreeDirty;
  if (dirty !== false) {
    return {
      ...base,
      result: "UNMEASURED",
      reason: `faces.json 绑定的工作树不干净（worktreeDirty=${String(dirty)}），证据不可归因到 commit`,
    };
  }
  // task-1172：格式与脏树只证明「证据自称绑了某个 commit」，不证明它绑的是**当前** HEAD。
  const blocked = applyHeadBinding(row, { head: capturedHead }, headState, driftRunner);
  if (blocked) return { ...base, ...blocked };
  const faces = Array.isArray(manifest.faces) ? manifest.faces : [];
  const byId = new Map(faces.map((face) => [String(face.face || "").toLowerCase(), face]));
  const missing = W2_REQUIRED_FACES.filter((face) => !byId.has(face));
  if (missing.length) {
    return { ...base, result: "UNMEASURED", reason: `faces.json 缺核心面：${missing.join("/")}` };
  }

  const problems = [];
  let declaredFail = false;
  let contradiction = false;
  for (const face of W2_REQUIRED_FACES) {
    const entry = byId.get(face);
    const status = String(entry.status || "").toUpperCase();
    if (status === "FAIL") declaredFail = true;
    if (status !== "PASS") {
      problems.push(`${face}=${entry.status || "MISSING"}`);
      continue;
    }
    const shots = [entry.shot1920, entry.shot1366].filter(Boolean);
    if (shots.length < 2) {
      problems.push(`${face}:截图不足`);
      contradiction = true;
    }
    for (const shot of shots) {
      if (!existsSync(join(base.evidence[0], shot))) {
        problems.push(`${face}:缺 ${shot}`);
        contradiction = true;
      }
    }
    if (!entry.assertion) {
      problems.push(`${face}:无断言`);
      contradiction = true;
    } else if (Number(entry.assertionExit) !== 0) {
      problems.push(`${face}:断言 exit=${entry.assertionExit}`);
      contradiction = true;
    }
  }
  if (problems.length) {
    return {
      ...base,
      result: declaredFail || contradiction ? "FAIL" : "UNMEASURED",
      reason: `W2 面清单不全：${problems.slice(0, 5).join(", ")}`,
    };
  }
  return {
    ...base,
    result: "PASS",
    reason:
      `W2 8 个核心面各有 2 张截图 + 断言 exit 0；` +
      `证据HEAD=${shortHead(capturedHead)} 与现行HEAD一致`,
  };
}

function issueDispositionProblems(issues) {
  const noDisposition = [];
  for (const issue of issues) {
    const disposition = issue?.disposition && typeof issue.disposition === "object" ? issue.disposition : {};
    const kind = String(disposition.kind || "").trim().toLowerCase();
    const value = String(disposition.value || "").trim();
    const repairedByCard = /^(task|D)-\d+$/i.test(value);
    const accepted = kind === "accepted" && Boolean(disposition.reason?.trim?.());
    if (!((kind === "fixed" && repairedByCard) || accepted)) {
      noDisposition.push(String(issue?.id || issue?.face || "?").slice(0, 60));
    }
  }
  return noDisposition;
}

/**
 * W4：Agent 实跑验收（milestones `MVP.md` W4 维度）。
 *
 * 证据清单固定为 `<W4 证据目录>/human-review.json`：
 *   - `a03Head` + `worktreeDirty:false`：绑定一份干净提交；
 *   - `screenshots[]`：覆盖 8 个核心面，路径必须是证据目录内相对文件；
 *   - `faces[].operation`（兼容旧清单的 `steps`）：每面有真实操作步骤与结论；
 *   - `realRun`：真实 provider/model、runId、非空回复与 terminalStatus=succeeded；
 *   - `issues[].disposition`：每个问题都有修复卡号或明示接受。
 */
export function checkW4(
  row,
  rootDir,
  headState = { head: null, error: "未注入 HEAD" },
  driftRunner = null,
) {
  const base = evidenceCheck(row, rootDir);
  if (base.result !== "PASS") return base;
  const manifestPath = join(base.evidence[0], W4_MANIFEST);
  if (!existsSync(manifestPath)) {
    return { ...base, result: "UNMEASURED", reason: `缺 ${W4_MANIFEST}，无法机械复核 W4` };
  }
  let manifest;
  try {
    manifest = JSON.parse(readFileSync(manifestPath, "utf8"));
  } catch (err) {
    return { ...base, result: "FAIL", reason: `${W4_MANIFEST} 解析失败：${err.message}` };
  }

  const capturedHead = typeof manifest.a03Head === "string" ? manifest.a03Head.trim() : "";
  if (!isHeadShaped(capturedHead)) {
    return {
      ...base,
      result: "UNMEASURED",
      reason: `${W4_MANIFEST} 缺 a03Head（或格式非法），无法把实跑归因到提交`,
    };
  }
  if (manifest.worktreeDirty !== false) {
    return {
      ...base,
      result: "IN_PROGRESS",
      reason: `${W4_MANIFEST} 绑定的工作树不干净（worktreeDirty=${String(manifest.worktreeDirty)}）⇒ 需在 clean HEAD 重跑`,
    };
  }

  const shots = Array.isArray(manifest.screenshots) ? manifest.screenshots : [];
  const shotProblems = [];
  for (const face of W4_REQUIRED_FACES) {
    const entries = shots.filter((shot) => String(shot?.face || "").toLowerCase() === face);
    if (!entries.length) {
      shotProblems.push(`${face}:无截图`);
      continue;
    }
    let usable = false;
    for (const shot of entries) {
      const rel = typeof shot.path === "string" ? shot.path.trim() : "";
      if (!rel || isAbsolute(rel) || rel.includes("..")) continue;
      if (existsSync(join(base.evidence[0], rel))) usable = true;
    }
    if (!usable) shotProblems.push(`${face}:截图文件不存在`);
  }
  if (shotProblems.length) {
    return {
      ...base,
      result: "FAIL",
      reason: `W4 真实截图不足：${shotProblems.slice(0, 6).join(", ")}`,
    };
  }

  const faces = Array.isArray(manifest.faces) ? manifest.faces : [];
  const operationProblems = [];
  for (const face of W4_REQUIRED_FACES) {
    const entry = faces.find((item) => String(item?.face || "").toLowerCase() === face);
    const operation = String(entry?.operation ?? entry?.steps ?? "").trim();
    if (!entry || !operation) {
      operationProblems.push(`${face}:缺操作步骤`);
      continue;
    }
    const status = String(entry.status || "").toLowerCase();
    if (!["pass", "fail", "accepted"].includes(status)) {
      operationProblems.push(`${face}:状态非 pass/fail/accepted`);
    }
  }
  if (operationProblems.length) {
    return {
      ...base,
      result: "FAIL",
      reason: `W4 走查记录不足：${operationProblems.slice(0, 6).join(", ")}`,
    };
  }

  const realRun = manifest.realRun && typeof manifest.realRun === "object" ? manifest.realRun : {};
  const realRunProblems = [];
  for (const field of ["runId", "provider", "model", "assistantText"]) {
    if (!String(realRun[field] ?? "").trim()) realRunProblems.push(`realRun.${field} 为空`);
  }
  if (String(realRun.terminalStatus || "").toLowerCase() !== "succeeded") {
    realRunProblems.push(`realRun.terminalStatus=${String(realRun.terminalStatus)}`);
  }
  if (realRunProblems.length) {
    return {
      ...base,
      result: "FAIL",
      reason: `W4 缺真实 Agent 执行证据：${realRunProblems.join(", ")}`,
    };
  }

  const issues = Array.isArray(manifest.issues) ? manifest.issues : [];
  const noDisposition = issueDispositionProblems(issues);
  if (noDisposition.length) {
    return {
      ...base,
      result: "FAIL",
      reason: `W4 发现问题未处置：${noDisposition.join(", ")}`,
    };
  }

  const blocked = applyHeadBinding(row, { head: capturedHead }, headState, driftRunner);
  if (blocked) return { ...base, ...blocked };

  return {
    ...base,
    result: "PASS",
    reason:
      `W4 Agent 实跑 ${String(realRun.runId).slice(0, 8)} provider=${realRun.provider}；` +
      `8 个核心面真实截图 + 操作步骤；${issues.length} 个问题均有去向；` +
      `证据HEAD=${shortHead(capturedHead)} 与现行HEAD一致`,
  };
}

function resolveEvidenceRef(baseDir, rootDir, ref) {
  const rel = typeof ref === "string" ? ref.trim() : "";
  if (!rel || isAbsolute(rel) || rel.includes("..")) return null;
  for (const candidate of [
    join(baseDir, rel),
    join(rootDir, rel),
    join(rootDir, "internal", "A03-xihe", rel),
  ]) {
    if (existsSync(candidate)) return candidate;
  }
  return null;
}

/**
 * W5：人机协同签字（milestones `MVP.md` W5 维度）。
 *
 * 用户在 W4 证据上逐面签字，不重新截图；`w4Evidence.path` + `sha256`
 * 必须指向同一 `a03Head` 的 W4 `human-review.json`。
 */
export function checkW5(
  row,
  rootDir,
  headState = { head: null, error: "未注入 HEAD" },
  driftRunner = null,
) {
  const base = evidenceCheck(row, rootDir);
  if (base.result !== "PASS") return base;
  const manifestPath = join(base.evidence[0], "human-review.json");
  if (!existsSync(manifestPath)) {
    return { ...base, result: "UNMEASURED", reason: "缺 human-review.json，无法机械复核 W5 签字" };
  }
  let manifest;
  try {
    manifest = JSON.parse(readFileSync(manifestPath, "utf8"));
  } catch (err) {
    return { ...base, result: "FAIL", reason: `W5 human-review.json 解析失败：${err.message}` };
  }

  const session = manifest.session && typeof manifest.session === "object" ? manifest.session : {};
  const startedAt = typeof session.startedAt === "string" ? session.startedAt.trim() : "";
  const endedAt = typeof session.endedAt === "string" ? session.endedAt.trim() : "";
  const sessionStarted = startedAt ? Date.parse(startedAt) : Number.NaN;
  const sessionEnded = endedAt ? Date.parse(endedAt) : Number.NaN;
  if (manifest.present !== true || session.present !== true) {
    return { ...base, result: "FAIL", reason: "W5 缺用户在场记录（present:true）" };
  }
  if (!Number.isFinite(sessionStarted) || !Number.isFinite(sessionEnded) || sessionEnded < sessionStarted) {
    return { ...base, result: "FAIL", reason: "W5 用户在场时间窗缺失或非法" };
  }

  const reviewedFaces = Array.isArray(manifest.reviewedFaces) ? manifest.reviewedFaces : [];
  const reviewed = new Set(reviewedFaces.map((face) => String(face).toLowerCase()));
  const missingFaces = W4_REQUIRED_FACES.filter((face) => !reviewed.has(face));
  if (missingFaces.length) {
    return {
      ...base,
      result: "FAIL",
      reason: `W5 签字未覆盖核心面：${missingFaces.join("/")}`,
    };
  }

  const issues = Array.isArray(manifest.issues) ? manifest.issues : [];
  const noDisposition = issueDispositionProblems(issues);
  if (noDisposition.length) {
    return { ...base, result: "FAIL", reason: `W5 发现问题未处置：${noDisposition.join(", ")}` };
  }

  const capturedHead = typeof manifest.a03Head === "string" ? manifest.a03Head.trim() : "";
  if (!isHeadShaped(capturedHead)) {
    return { ...base, result: "UNMEASURED", reason: "W5 缺 a03Head（或格式非法），无法归因签字" };
  }
  if (manifest.worktreeDirty !== false) {
    return {
      ...base,
      result: "IN_PROGRESS",
      reason: `W5 绑定的工作树不干净（worktreeDirty=${String(manifest.worktreeDirty)}）⇒ 需在 clean HEAD 重签`,
    };
  }

  const w4Evidence = manifest.w4Evidence && typeof manifest.w4Evidence === "object"
    ? manifest.w4Evidence
    : {};
  // 先证明引用的是同一 HEAD 的 W4 清单，再谈文件哈希；否则“重跑”会被误报成“篡改”。
  const w4RefPath = resolveEvidenceRef(base.evidence[0], rootDir, w4Evidence.path);
  if (!w4RefPath) {
    return { ...base, result: "FAIL", reason: "W5 w4Evidence.path 缺失、越界或指向不存在的文件" };
  }
  let w4Manifest;
  try {
    w4Manifest = JSON.parse(readFileSync(w4RefPath, "utf8"));
  } catch (err) {
    return { ...base, result: "FAIL", reason: `W5 引用的 W4 清单解析失败：${err.message}` };
  }
  if (!isHeadShaped(w4Manifest.a03Head) || String(w4Manifest.a03Head).slice(0, 8) !== capturedHead.slice(0, 8)) {
    return {
      ...base,
      result: "FAIL",
      reason: `W5 引用的 W4 a03Head=${shortHead(w4Manifest.a03Head)} 与 W5 a03Head=${shortHead(capturedHead)} 不同`,
    };
  }
  if (w4Manifest.worktreeDirty !== false) {
    return {
      ...base,
      result: "FAIL",
      reason: `W5 引用的 W4 清单不是 clean HEAD（worktreeDirty=${String(w4Manifest.worktreeDirty)}）`,
    };
  }
  const blocked = applyHeadBinding(row, { head: capturedHead }, headState, driftRunner);
  if (blocked) return { ...base, ...blocked };

  const w4Path = w4RefPath;
  const expectedSha = String(w4Evidence.sha256 || "").trim().toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(expectedSha)) {
    return { ...base, result: "FAIL", reason: "W5 w4Evidence.sha256 缺失或不是 64 位 hex" };
  }
  const actualSha = createHash("sha256").update(readFileSync(w4Path)).digest("hex");
  if (actualSha !== expectedSha) {
    return {
      ...base,
      result: "FAIL",
      reason: `W5 w4Evidence SHA-256 不符：期望 ${expectedSha.slice(0, 8)}…，实际 ${actualSha.slice(0, 8)}…`,
    };
  }
  return {
    ...base,
    result: "PASS",
    reason:
      `W5 用户签字 ${startedAt}–${endedAt}；8 面 reviewedFaces 齐；` +
      `W4 证据 SHA-256 匹配；证据HEAD=${shortHead(capturedHead)} 与现行HEAD一致`,
  };
}

export function verify(options = {}) {
  const rootDir = resolve(options.rootDir || ONE_ROOT);
  const headRunner = options.headRunner || defaultHeadRunner(rootDir);
  // 全行共用一份 HEAD 读数：分开读会在跨提交窗口里出现「同一份报告两行不同 HEAD」。
  const headState = readHeadState(headRunner);
  const driftRunner = options.driftRunner || defaultDriftRunner;
  const allowInProgress = Boolean(options.allowInProgress);
  const coverageRunner = options.coverageRunner || defaultCoverageRunner(rootDir);
  const release = Boolean(options.release);
  const milestoneState = loadMilestoneState(rootDir, options);
  const worktree = readWorktreeState(rootDir, options.worktreeRunner);
  const passGate = worktreeBlocksPass(worktree);
  const base = join(rootDir, "internal", "A03-xihe");
  const gatesById = new Map(milestoneState.gates.map((gate) => [gate.id, gate]));
  const dimensionIds = milestoneState.milestone.acceptance_dimensions;
  const rows = [];

  for (const gate of milestoneState.gates) {
    const status = statusCheck(gate.status, gate.id);
    if (!status.ok) {
      rows.push(milestoneRow(gate, { result: status.result, reason: status.reason }));
      continue;
    }
    const missingPrereq = gate.depends_on.filter((id) => gatesById.get(id)?.status !== "passed");
    if (missingPrereq.length) {
      rows.push(
        milestoneRow(gate, {
          result: "IN_PROGRESS",
          reason: `${gate.id} 前置 gate 未 passed：${missingPrereq.join("/")}`,
        }),
      );
      continue;
    }
    const evidence = gateEvidenceCheck(gate, rootDir);
    if (evidence.result !== "PASS") {
      rows.push(milestoneRow(gate, evidence));
      continue;
    }
    rows.push(
      milestoneRow(gate, {
        result: passGate ? passGate.result : "PASS",
        reason: passGate ? `${status.reason}；${passGate.reason}` : `${status.reason}；${evidence.reason}`,
      }),
    );
  }

  for (const id of dimensionIds) {
    const inherited = inheritedDimensionEvidence(milestoneState.milestone, id);
    const discovered = dimensionEvidencePaths(base, id);
    const record = {
      id,
      status: "pending",
      evidencePaths:
        options.dimensionEvidence?.[id] ?? (discovered.length ? discovered : inherited),
    };
    let check;
    if (id === "W1") check = checkW1(record, rootDir, headState, driftRunner);
    else if (id === "W2") check = checkW2(record, rootDir, headState, driftRunner);
    else if (id === "W3") check = checkW3(record, rootDir, headState, driftRunner);
    else if (id === "W4") check = checkW4(record, rootDir, headState, driftRunner);
    else if (id === "W5") check = checkW5(record, rootDir, headState, driftRunner);
    else {
      check = { result: "UNMEASURED", reason: `${id} 无判定实现（milestones 新增维度须同步 verifier）` };
    }
    let final = check;
    if (check.result === "PASS" && passGate) {
      final = { ...check, result: passGate.result, reason: `${check.reason}；${passGate.reason}` };
    }
    rows.push(evidenceRow(id, "dimension", record.evidencePaths, record.status, final));
  }

  const status = statusCheck(milestoneState.milestone.status, "MVP");
  let milestoneCheck;
  if (!status.ok) {
    milestoneCheck = { result: status.result, reason: status.reason };
  } else {
    const failingGates = milestoneState.gates.filter((gate) => gate.status !== "passed");
    const failedDims = rows.filter((row) => row.kind === "dimension" && row.result !== "PASS");
    if (failingGates.length) {
      milestoneCheck = {
        result: "IN_PROGRESS",
        reason: `MVP status=passed 但 gate 未全 passed：${failingGates.map((gate) => gate.id).join("/")}`,
      };
    } else if (failedDims.length || passGate) {
      milestoneCheck = {
        result: passGate ? passGate.result : "FAIL",
        reason:
          `${failedDims.length ? failedDims.map((row) => `${row.id}=${row.result}`).join(", ") : "维度全 PASS"}` +
          `${passGate ? `；${passGate.reason}` : ""}`,
      };
    } else {
      milestoneCheck = { result: "PASS", reason: "MVP 全部 gate 与 W1–W5 均 PASS" };
    }
  }
  const finalRows = [milestoneRow(milestoneState.milestone, milestoneCheck), ...rows];
  for (const row of finalRows) {
    row.blocking = !(row.result === "PASS" || (allowInProgress && row.result === "IN_PROGRESS"));
  }
  const orderedIds = ["MVP", ...milestoneState.gates.map((gate) => gate.id), ...dimensionIds];
  const byId = new Map(finalRows.map((row) => [row.id, row]));
  const orderedRows = orderedIds.map((id) =>
    byId.get(id) || {
      id,
      kind: id === "MVP" ? "milestone" : id.startsWith("M") ? "gate" : "dimension",
      declaredStatus: "MISSING",
      result: "FAIL",
      blocking: true,
      reason: `${id} 不在 milestones 记录或验收维度里`,
      evidencePaths: [],
    },
  );

  const exitCode = orderedRows.some((row) => row.blocking) ? 1 : 0;
  let finalExit = exitCode;
  let enCoverage;
  try {
    enCoverage = evaluateEnCoverage(coverageRunner());
  } catch (err) {
    enCoverage = evaluateEnCoverage(null);
    enCoverage.reason += `（原因：${err.message}）`;
  }
  enCoverage.blocking = release && enCoverage.state !== "OK";
  if (enCoverage.blocking) finalExit = 1;
  return {
    schema: "mvp-verify/2",
    generatedAt: new Date().toISOString(),
    milestonePath: milestoneState.milestone.path,
    milestoneIndexPath: relative(rootDir, milestoneState.indexPath).replace(/\\/g, "/"),
    worktree,
    allowInProgress,
    release,
    rows: orderedRows,
    enCoverage,
    ok: finalExit === 0,
    exitCode: finalExit,
  };
}

export function formatText(report) {
  const lines = report.rows.map((row) => {
    const suffix = row.result === "IN_PROGRESS" && !row.blocking ? " [allowed]" : "";
    return `${row.result} ${row.id} [${row.kind}] ${row.reason}${suffix}`;
  });
  const counts = report.rows.reduce(
    (acc, row) => {
      acc[row.result] = (acc[row.result] || 0) + 1;
      return acc;
    },
    {},
  );
  // task-1394：en 覆盖只作**一行附注**，不占 rows、不进 counts ——
  // 否则「MVP + M0–M4 + W1–W5」会被读成 12 项，等于悄悄改了既有结论的含义。
  const tag = report.release ? "release-hard" : "report-only";
  lines.push(`[en-coverage][${tag}] ${enCoverageLine(report.enCoverage)}`);
  lines.push(
    `[worktree] clean=${String(report.worktree.clean)} dirty=${String(report.worktree.dirtyCount)}` +
      `${report.worktree.error ? ` error=${report.worktree.error}` : ""}`,
  );
  lines.push(
    `SUMMARY ok=${report.ok} exit=${report.exitCode} ` +
      `pass=${counts.PASS || 0} fail=${counts.FAIL || 0} ` +
      `unmeasured=${counts.UNMEASURED || 0} in_progress=${counts.IN_PROGRESS || 0}`,
  );
  return `${lines.join("\n")}\n`;
}

function enCoverageLine(coverage) {
  if (!coverage) return "(未取数)";
  const mark = coverage.blocking ? "FAIL" : coverage.state;
  return `${mark} ${coverage.reason}`;
}

function parseArgs(argv) {
  const opts = {
    json: false,
    allowInProgress: false,
    release: false,
    rootDir: null,
    help: false,
  };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === "--json") opts.json = true;
    else if (arg === "--allow-in-progress") opts.allowInProgress = true;
    else if (arg === "--release") opts.release = true;
    else if (arg === "--root") {
      opts.rootDir = argv[i + 1];
      i += 1;
    } else if (arg === "--help" || arg === "-h") opts.help = true;
    else throw new Error(`未知参数：${arg}（合同已退役；--contract 不再接受，判定入口固定为 milestones）`);
  }
  return opts;
}

export function runCli(argv, deps = {}) {
  const stdout = deps.stdout || ((text) => process.stdout.write(text));
  const stderr = deps.stderr || ((text) => process.stderr.write(text));
  let opts;
  try {
    opts = parseArgs(argv);
  } catch (err) {
    stderr(`[mvp-verify] ${err.message}\n`);
    return { code: 2, report: null };
  }
  if (opts.help) {
    stdout(
      [
        "usage: mvp-verify.mjs [--json] [--allow-in-progress] [--release] [--root <dir>]",
        "  判定入口固定为 internal/A03-xihe/milestones/index.json + MVP.md/M0-M4 frontmatter；",
        "  行集 = MVP + M0-M4 + W1-W5；A1-A5 与 W4' 已退役，不再输出。",
        "  证据按 evidence/YYYY-MM-DD-* 发现，不写死日期；A03 dirty tree 的 PASS 会被降级。",
        "  --json    输出机读报告（与文本摘要共用同一 rows）",
        "  --allow-in-progress  只放行 IN_PROGRESS（UNMEASURED/FAIL 仍 exit 1）",
        "  --release  把 en 覆盖率从 report-only 翻成硬判据（coverage<100% ⇒ exit 1 并点名缺篇）",
        "  --root <dir>  以给定 one/ 根运行（默认当前仓）",
        "",
      ].join("\n"),
    );
    return { code: 0, report: null };
  }
  let report;
  try {
    report = verify({
      rootDir: opts.rootDir,
      allowInProgress: opts.allowInProgress,
      release: opts.release,
      headRunner: deps.headRunner,
      driftRunner: deps.driftRunner,
      worktreeRunner: deps.worktreeRunner,
      coverageRunner: deps.coverageRunner,
    });
  } catch (err) {
    stderr(`[mvp-verify] 里程碑/配置错误：${err.message}\n`);
    return { code: 1, report: null };
  }
  stdout(opts.json ? `${JSON.stringify(report, null, 2)}\n` : formatText(report));
  return { code: report.exitCode, report };
}

const isMain =
  process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  process.exitCode = runCli(process.argv.slice(2)).code;
}
