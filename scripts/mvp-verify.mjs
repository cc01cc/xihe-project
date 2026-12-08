#!/usr/bin/env node
/**
 * mvp-verify.mjs — 按合同 §2 表格机械复核 XH MVP 验收行。
 *
 * 用法：
 *   node A03-xihe/scripts/mvp-verify.mjs
 *   node A03-xihe/scripts/mvp-verify.mjs --json
 *   node A03-xihe/scripts/mvp-verify.mjs --allow-in-progress
 *
 * 判据：
 * - A1/A4/A5：证据目录存在且非空；
 * - A2：derived-artifact.md 的 sha256 必须匹配合同指定的工件；
 * - A3：只读查询 stack-2 PostgreSQL，核对 run 字段与 tool_count=38；
 * - W1：journey-result.json 的 failure=null 且 checks 全 pass；
 * - W2：证据目录内 faces.json 覆盖 8 个核心面，每面若判 PASS 必须有 1920/1366 截图
 *       与一条 exit 0 的断言命令；缺面或证据不全记 UNMEASURED；
 * - W3：最新 run*-results.json 必须与当前 HEAD 同源（headSource 必须为 git 实测）、
 *       四门 exit 0 且全部 host 步 PASS 且 host 步必须真跑（cached === false）；
 *       四门在同 HEAD 下允许复用缓存步，但 reason 必须点名复用步并核对命令摘要；
 * - W4：human-review.json 证明用户本人有头走查；缺用户在场/截图/问题去向记 FAIL，
 *       HEAD 不一致记 IN_PROGRESS，尚未留痕默认 IN_PROGRESS；
 * - 缺失或证据过期记 UNMEASURED/IN_PROGRESS，不按"目录非空"放行；
 * - 任一非 PASS ⇒ exit 1；--allow-in-progress 只放行 IN_PROGRESS。
 *
 * task-1394（用户裁定：**MVP 前只维护中文，定稿后统一翻译 en**）新增 `en-coverage` 轴：
 * - **默认 report-only**，不进 rows、不改 exit ⇒ 既有行的验收含义一字未动
 *   （翻译发生在定稿**之后**，若让它参与行判定，W3 会因为「还没译」永远红 —— 那是时序错置，不是验收）；
 * - 加 `--release` 才要求 coverage=100%，否则 exit 1 并点名缺篇；
 * - 覆盖率**只有一份实现**：调 `A03-xihe/scripts/check-dev-i18n-drift.mjs --coverage --json`，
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
const EXPECTED_A2_SHA =
  "432bb6d53c54d4b56b3695edf4907f6ad355c8988a69865088d1d40629b08feb";
// task-1256: the A3 evidence row lives in one dev database, but the acceptance
// stack may be rebuilt into a clean database (xihe_2 is kept intact because it
// holds the historical A3 run). Env wins, defaults keep the pre-task-1256
// reading byte for byte when nothing is set.
const A3_RUN_ID =
  process.env.XIHE_A3_RUN_ID ?? "b5f684f5-0a47-40c6-9dee-8a2b62ef2cfe";
const A3_EXPECTED_TOOL_COUNT = Number(process.env.XIHE_A3_TOOL_COUNT ?? 38);
const A3_CONTAINER = process.env.XIHE_A3_CONTAINER ?? "xihe-stack-2-postgres-1";
const A3_DATABASE = process.env.XIHE_A3_DATABASE ?? "xihe_2";
const A3_USER = "xihe";
const REQUIRED_IDS = ["A1", "A2", "A3", "A4", "A5", "W1", "W2", "W3", "W4", "W4'"];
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
const W4_PRIME_MANIFEST = "human-review.json";
// ── 合同 §0-1「任一行必须绑定 HEAD」的统一实现（task-1172）────────────────────
// 背景：判据原先只有 W3 落实了「证据必须同源当前 HEAD」。W1 完全不读 HEAD、W2 只校验
// a03Head 的**格式**与脏树标志、A1/A4/A5 只校「证据目录非空」。于是「绿」与「绿而过期」
// 在读数上完全同形 —— 这是 task-887 修过的 `checkW3` host 步失明的同一家族。
//
// 本卡的修法不是逐行补 if，而是把「绑定与时效」抽成单一判据，8 行全部经它：
//   snapshot（快照证据）：必须声明 a03Head 且与当前 A03 HEAD 一致；不一致 ⇒ IN_PROGRESS
//   content （内容寻址）：工件由合同常量 sha256 逐次现算（A2），不随 HEAD 漂移失效
//   live    （现查读数）：verify 时刻重新查询（A3 读 stack-2 DB），不存在「陈旧」形态
// 后两类不是豁免：content 行的 sha256 与 live 行的 DB 读数是每次运行都重算的硬判据，
// 比「绑一个历史 commit」更强；它们只是不需要历史 HEAD 归因。缺少声明的 snapshot 行
// 一律 UNMEASURED（缺失即红，禁止降级成「不校验就 PASS」）。
export const HEAD_BINDING_KINDS = {
  A1: "snapshot",
  A2: "content",
  A3: "live",
  A4: "snapshot",
  A5: "snapshot",
  W1: "snapshot",
  W2: "snapshot",
  W3: "snapshot",
  W4: "snapshot",
  "W4'": "snapshot",
};

// 机器可读绑定只认这三类清单文件 + run<N>-results.json；不从 README/合同散文里猜 sha
// （A2 行的 `432bb6d5…b08feb` 正是会被散文解析误当成 commit 的反例）。
const HEAD_MANIFEST_FILES = ["journey-result.json", "faces.json", "head-binding.json"];
const HEAD_MANIFEST_FIELDS = ["a03Head", "headCommit", "head"];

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
 * 合同 §0-1 的单一判据。
 *
 * @returns {{verdict: "CURRENT"|"STALE"|"UNBOUND"|"NO_HEAD"|"UNATTRIBUTABLE"|"N/A", reason: string}}
 *   CURRENT ⇒ 绑定成立（继续跑该行自己的内容判据）
 *   STALE   ⇒ 证据过期（业界通行做法：记 IN_PROGRESS，不判 PASS）
 *   UNBOUND / NO_HEAD / UNATTRIBUTABLE ⇒ 不可判定（UNMEASURED）
 *   N/A     ⇒ 该行的绑定形态是内容寻址 / 现查读数，不受 HEAD 漂移影响
 */
export function assertEvidenceHeadCurrent({ rowId, kind, capturedHead, currentHead, drift }) {
  const id = String(rowId || "?");
  if (kind === "content") {
    return {
      verdict: "N/A",
      reason: `${id} 内容寻址（合同常量 sha256 每次现算），不依赖历史 HEAD`,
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
 * 从行证据目录里读机器可读的 HEAD 绑定。只认清单文件 + 固定字段名，
 * 不做散文解析（见 HEAD_MANIFEST_FILES 上方注释）。
 */
export function readEvidenceHeadBinding(dirs) {
  for (const dir of dirs || []) {
    const latest = findLatestRun(dir);
    const candidates = HEAD_MANIFEST_FILES.map((name) => join(dir, name));
    if (latest) candidates.push(latest.path);
    for (const file of candidates) {
      if (!existsSync(file)) continue;
      let data;
      try {
        data = JSON.parse(readFileSync(file, "utf8"));
      } catch {
        continue;
      }
      for (const field of HEAD_MANIFEST_FIELDS) {
        if (isHeadShaped(data?.[field])) {
          return { head: String(data[field]).trim(), field, file };
        }
      }
    }
  }
  return null;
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
  // 都是「无法判定」，记 UNMEASURED（合同 §0-2：UNMEASURED = 不通过）。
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

function splitRow(line) {
  const trimmed = line.trim();
  if (!trimmed.startsWith("|")) return null;
  const parts = trimmed.split("|");
  if (parts.length < 2) return null;
  return parts.slice(1, -1).map((cell) => cell.trim());
}

function extractEvidencePaths(cell) {
  const matches = cell.match(/evidence\/[A-Za-z0-9._\-\/]+/g) || [];
  return [...new Set(matches.map((path) => path.replace(/\/+$/, "")))];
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
  const base = join(rootDir, "internal", "A03-xihe");
  if (!row.evidencePaths.length) {
    return {
      result: row.id.startsWith("W") ? "UNMEASURED" : "FAIL",
      reason: "合同证据列未给出 evidence/ 路径",
      evidence: [],
    };
  }
  const evidence = row.evidencePaths.map((rel) => join(base, rel));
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

/**
 * A1/A4/A5 这类「快照证据」行的统一入口：目录非空只说明有东西，
 * 必须再经合同 §0-1 的绑定判据才算可复核。缺声明 ⇒ UNMEASURED（不是 PASS）。
 */
function checkEvidenceBound(row, rootDir, headState, driftRunner) {
  const base = evidenceCheck(row, rootDir);
  if (base.result !== "PASS") return base;
  const binding = readEvidenceHeadBinding(base.evidence);
  const blocked = applyHeadBinding(row, binding, headState, driftRunner, base.reason);
  if (blocked) return { ...base, ...blocked };
  return {
    ...base,
    reason: `${base.reason}；证据HEAD=${shortHead(binding.head)}（${binding.field}@${binding.file.split(/[\\/]/).pop()}）与现行HEAD一致`,
  };
}

function checkA2(row, rootDir) {
  const baseCheck = evidenceCheck(row, rootDir);
  if (baseCheck.result !== "PASS") return baseCheck;
  const artifact = join(baseCheck.evidence[0], "derived-artifact.md");
  if (!existsSync(artifact)) {
    return { ...baseCheck, result: "FAIL", reason: `A2 工件缺失：${artifact}` };
  }
  const actual = createHash("sha256").update(readFileSync(artifact)).digest("hex");
  if (actual !== EXPECTED_A2_SHA) {
    return {
      ...baseCheck,
      result: "FAIL",
      reason: `A2 sha256 不符：期望 ${EXPECTED_A2_SHA}，实际 ${actual}`,
    };
  }
  return {
    ...baseCheck,
    result: "PASS",
    reason:
      `A2 工件 sha256 匹配（${actual.slice(0, 8)}…${actual.slice(-6)}）；` +
      `${assertEvidenceHeadCurrent({ rowId: "A2", kind: HEAD_BINDING_KINDS.A2 }).reason}`,
  };
}

function checkA3(row, rootDir, psqlRunner) {
  const baseCheck = evidenceCheck(row, rootDir);
  if (baseCheck.result !== "PASS") return baseCheck;

  let runLine;
  try {
    runLine = psqlRunner(
      `SELECT status, origin, trigger_source, COALESCE(parent_run_id::text,''), assistant_chars ` +
        `FROM chat_runs WHERE id='${A3_RUN_ID}';`,
    ).trim();
  } catch (err) {
    return { ...baseCheck, result: "FAIL", reason: `A3 DB 查询失败：${err.message}` };
  }
  const line = runLine.split(/\r?\n/).find(Boolean);
  if (!line) return { ...baseCheck, result: "FAIL", reason: `A3 run 不存在：${A3_RUN_ID}` };

  const [status, origin, trigger, parentRunId, assistantChars] = line.split("|");
  const failures = [];
  if (status !== "succeeded") failures.push(`status=${status}`);
  if (origin !== "scheduled") failures.push(`origin=${origin}`);
  if (trigger !== "chain") failures.push(`trigger_source=${trigger}`);
  if (!parentRunId) failures.push("parent_run_id 为空");
  if (!(Number(assistantChars) > 0)) failures.push(`assistant_chars=${assistantChars}`);

  let toolCount;
  try {
    toolCount = Number(
      psqlRunner(
        `SELECT COALESCE(MAX(tool_count), -1) FROM chat_run_provider_requests ` +
          `WHERE run_id='${A3_RUN_ID}';`,
      ).trim(),
    );
  } catch (err) {
    return { ...baseCheck, result: "FAIL", reason: `A3 tool_count 查询失败：${err.message}` };
  }
  if (toolCount !== A3_EXPECTED_TOOL_COUNT) {
    failures.push(`tool_count=${toolCount}`);
  }

  if (failures.length) {
    return {
      ...baseCheck,
      result: "FAIL",
      reason: `A3 run 读数不符：${failures.join(", ")}`,
    };
  }
  return {
    ...baseCheck,
    result: "PASS",
    reason:
      `A3 ${A3_RUN_ID.slice(0, 8)}… ` +
      `status=${status} origin=${origin} trigger=${trigger} ` +
      `parent=${parentRunId.slice(0, 8)}… assistant_chars=${assistantChars} tool_count=${toolCount}；` +
      `${assertEvidenceHeadCurrent({ rowId: "A3", kind: HEAD_BINDING_KINDS.A3 }).reason}`,
  };
}

function applyContractStatus(row, check) {
  if (row.status === "SUPERSEDED") {
    return { result: "PASS", reason: `${check.reason}；合同行 SUPERSEDED（不计入）` };
  }
  if (check.result === "FAIL") return { result: "FAIL", reason: check.reason };
  if (check.result === "UNMEASURED") {
    return { result: "UNMEASURED", reason: check.reason };
  }
  if (row.status === "PASS") {
    return check.result === "PASS"
      ? { result: "PASS", reason: check.reason }
      : { result: check.result, reason: check.reason };
  }
  if (row.status === "IN_PROGRESS") {
    return { result: "IN_PROGRESS", reason: `${check.reason}；合同状态 IN_PROGRESS` };
  }
  if (row.status === "UNMEASURED") {
    return { result: "UNMEASURED", reason: `${check.reason}；合同状态 UNMEASURED` };
  }
  if (row.status === "FAIL") {
    return { result: "FAIL", reason: `${check.reason}；合同状态 FAIL` };
  }
  return { result: "FAIL", reason: `${check.reason}；未知合同状态 ${row.status}` };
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
 * task-1394：en 覆盖率取数。**委托给 `check-dev-i18n-drift.mjs --coverage --json`**，
 * 本脚本不自己数册数 —— 两处实现必然分叉（哪算一篇、是否递归子目录）。
 *
 * 该脚本在 onekit cutover 后已迁入 `packages/xhkit/src/gates/check-dev-i18n-drift.mts`，
 * 旧 `scripts/check-dev-i18n-drift.mjs` 只作为历史检出的回退；两者都不存在时按 unknown
 * 处理，**不**假装覆盖已满。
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
    const legacy = join(rootDir, "A03-xihe", "scripts", "check-dev-i18n-drift.mjs");
    let script = null;
    let args = [];
    if (existsSync(modern)) {
      script = modern;
      args = ["--coverage", "--json"];
    } else if (existsSync(legacy)) {
      script = legacy;
      args = ["--coverage", "--json"];
    }
    if (!script) {
      throw new Error("找不到 check-dev-i18n-drift（新落点与旧脚本均不存在）");
    }
    const out = execFileSync(process.execPath, ["--experimental-strip-types", script, ...args], {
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

/**
 * W4：人机协同验收（task-1342）。
 *
 * 与 W1/W2 的区别：这里证明的不是「脚本能跑通」，而是「用户本人在有头浏览器里逐面看过」。
 * 证据清单固定为 `<W4 证据目录>/human-review.json`：
 *   - `a03Head` + `worktreeDirty:false`：绑定一份干净提交；
 *   - `present:true` + `session.by/startedAt/endedAt`：用户在场的时间窗；
 *   - `session.faces[]`：逐面 `已看过 / 发现问题`；
 *   - `reviewedFaces[]`：覆盖 8 个 MVP 核心面；
   - `issues[].disposition`：每个问题都有修复卡号或明示接受。
 *
 * 结果语义（与合同 §3.2 一致）：
   - 尚未留痕（目录/清单不存在）⇒ **IN_PROGRESS**，不是 FAIL；
   - 缺用户在场记录 / 截图 / 问题去向 ⇒ **FAIL**；
   - `a03Head` 与当前 HEAD 不一致 ⇒ **IN_PROGRESS**（要重跑，不是「没点过」）；
 *   - 四条齐全 ⇒ **PASS**。
 */
export function checkW4(
  row,
  rootDir,
  headState = { head: null, error: "未注入 HEAD" },
  driftRunner = null,
) {
  const base = evidenceCheck(row, rootDir);
  if (base.result !== "PASS") {
    return {
      ...base,
      result: "IN_PROGRESS",
      reason: `${base.reason}（W4 尚未留痕；默认 IN_PROGRESS，不是 FAIL）`,
    };
  }
  const manifestPath = join(base.evidence[0], W4_MANIFEST);
  if (!existsSync(manifestPath)) {
    return {
      ...base,
      result: "IN_PROGRESS",
      reason: `缺 ${W4_MANIFEST}：用户尚未完成人机协同走查（默认 IN_PROGRESS，不是 FAIL）`,
    };
  }
  let manifest;
  try {
    manifest = JSON.parse(readFileSync(manifestPath, "utf8"));
  } catch (err) {
    return { ...base, result: "FAIL", reason: `${W4_MANIFEST} 解析失败：${err.message}` };
  }

  // ① 用户在场的会话记录：present 必须是显式 true，且时间窗可解析。
  const session = manifest.session && typeof manifest.session === "object" ? manifest.session : {};
  const present = manifest.present === true && session.present === true;
  const startedAt = typeof session.startedAt === "string" ? session.startedAt.trim() : "";
  const endedAt = typeof session.endedAt === "string" ? session.endedAt.trim() : "";
  const sessionStarted = startedAt ? Date.parse(startedAt) : Number.NaN;
  const sessionEnded = endedAt ? Date.parse(endedAt) : Number.NaN;
  const windowOk =
    Number.isFinite(sessionStarted) &&
    Number.isFinite(sessionEnded) &&
    sessionEnded >= sessionStarted;
  if (!present || !windowOk) {
    return {
      ...base,
      result: "FAIL",
      reason:
        "缺用户在场会话记录（present:true + session.startedAt/endedAt 时间窗）⇒ FAIL",
    };
  }

  // ② 逐面「已看过」：reviewedFaces 覆盖 8 个核心面，且每面都有记录。
  const reviewedFaces = Array.isArray(manifest.reviewedFaces) ? manifest.reviewedFaces : [];
  const reviewed = new Set(reviewedFaces.map((face) => String(face).toLowerCase()));
  const missingFaces = W4_REQUIRED_FACES.filter((face) => !reviewed.has(face));
  const sessionFaces = Array.isArray(session.faces) ? session.faces : [];
  const reviewedSessionFaces = new Set(
    sessionFaces
      .filter((entry) => entry && String(entry.status || "").toLowerCase() === "reviewed")
      .map((entry) => String(entry.face || "").toLowerCase()),
  );
  const missingSessionFaces = W4_REQUIRED_FACES.filter((face) => !reviewedSessionFaces.has(face));
  if (missingFaces.length || missingSessionFaces.length) {
    return {
      ...base,
      result: "FAIL",
      reason:
        `用户在场记录未覆盖核心面：${[...new Set([...missingFaces, ...missingSessionFaces])].join("/")}`,
    };
  }

  // ③ 每面 ≥1 张用户操作时刻的截图。
  const shots = Array.isArray(manifest.screenshots) ? manifest.screenshots : [];
  const shotProblems = [];
  for (const face of W4_REQUIRED_FACES) {
    const entries = shots.filter((shot) => String(shot?.face || "").toLowerCase() === face);
    if (!entries.length) {
      shotProblems.push(`${face}:无截图`);
      continue;
    }
    for (const shot of entries) {
      const rel = typeof shot.path === "string" ? shot.path.trim() : "";
      const takenAt = typeof shot.takenAt === "string" ? Date.parse(shot.takenAt) : Number.NaN;
      const insideWindow = Number.isFinite(takenAt) && takenAt >= sessionStarted && takenAt <= sessionEnded;
      if (!insideWindow) shotProblems.push(`${face}:截图时间不在用户在场窗口`);
      if (!rel) {
        shotProblems.push(`${face}:截图路径为空`);
        continue;
      }
      if (isAbsolute(rel) || rel.includes("..")) {
        shotProblems.push(`${face}:截图必须是证据目录内的相对路径`);
        continue;
      }
      if (!existsSync(join(base.evidence[0], rel))) {
        shotProblems.push(`${face}:缺 ${rel}`);
      }
    }
  }
  if (shotProblems.length) {
    return {
      ...base,
      result: "FAIL",
      reason: `用户操作截图不足：${shotProblems.slice(0, 6).join(", ")}`,
    };
  }

  // ④ 问题全部有去向：修复卡号（task-/D-）或明示接受（accepted 且带 reason）。
  const issues = Array.isArray(manifest.issues) ? manifest.issues : [];
  const noDisposition = [];
  for (const issue of issues) {
    const disposition = issue?.disposition && typeof issue.disposition === "object" ? issue.disposition : {};
    const kind = String(disposition.kind || "").trim().toLowerCase();
    const value = String(disposition.value || "").trim();
    const repairedByCard = /^(task|D)-\d+$/i.test(value);
    const accepted = kind === "accepted" && Boolean(disposition.reason?.trim?.());
    const hasDisposition =
      (kind === "fixed" && repairedByCard) ||
      (kind === "accepted" && accepted);
    if (!hasDisposition) {
      noDisposition.push(String(issue?.id || issue?.face || "?").slice(0, 60));
    }
  }
  if (noDisposition.length) {
    return {
      ...base,
      result: "FAIL",
      reason: `发现问题未处置（既无修复卡号也无明示接受）：${noDisposition.join(", ")}`,
    };
  }

  // ④ HEAD 绑定：缺 a03Head / 脏树 / HEAD 漂移都属于「要重跑」，记 IN_PROGRESS。
  const capturedHead = typeof manifest.a03Head === "string" ? manifest.a03Head.trim() : "";
  if (!isHeadShaped(capturedHead)) {
    return {
      ...base,
      result: "UNMEASURED",
      reason: `${W4_MANIFEST} 缺 a03Head（或格式非法），无法把用户走查归因到提交`,
    };
  }
  if (manifest.worktreeDirty !== false) {
    return {
      ...base,
      result: "IN_PROGRESS",
      reason: `${W4_MANIFEST} 绑定的工作树不干净（worktreeDirty=${String(manifest.worktreeDirty)}）⇒ 需重跑`,
    };
  }
  const blocked = applyHeadBinding(row, { head: capturedHead }, headState, driftRunner);
  if (blocked) return { ...base, ...blocked };

  return {
    ...base,
    result: "PASS",
    reason:
      `W4 用户在场 ${startedAt}–${endedAt}；8 个核心面逐面看过 + 截图；` +
      `${issues.length} 个问题均有去向；证据HEAD=${shortHead(capturedHead)} 与现行HEAD一致`,
  };
}

/**
 * W4'：Lead 实跑 + 真实截图审阅（合同 v1.9 §3.3；用户 2026-12-08 裁定）。
 *
 * 证据清单固定为 `<W4' 证据目录>/human-review.json`：
 *   - `a03Head` + `worktreeDirty:false`：绑定一份干净提交；
 *   - `screenshots[]`：覆盖 8 个核心面，路径必须是证据目录内相对文件；
 *   - `faces[]`：每面至少有 operation 记录；`issues[].disposition` 全部有去向。
 *
 * 与 W4 的差异：不再要求 `present:true` / 用户在场时间窗；
 * 这是范围收窄，不是等价替代。
 */
export function checkW4Prime(
  row,
  rootDir,
  headState = { head: null, error: "未注入 HEAD" },
  driftRunner = null,
) {
  const base = evidenceCheck(row, rootDir);
  if (base.result !== "PASS") {
    return {
      ...base,
      result: "IN_PROGRESS",
      reason: `${base.reason}（W4' 尚未留痕；默认 IN_PROGRESS，不是 FAIL）`,
    };
  }
  const manifestPath = join(base.evidence[0], W4_PRIME_MANIFEST);
  if (!existsSync(manifestPath)) {
    return {
      ...base,
      result: "IN_PROGRESS",
      reason: `缺 ${W4_PRIME_MANIFEST}：Lead 尚未完成真实栈走查（默认 IN_PROGRESS，不是 FAIL）`,
    };
  }
  let manifest;
  try {
    manifest = JSON.parse(readFileSync(manifestPath, "utf8"));
  } catch (err) {
    return { ...base, result: "FAIL", reason: `${W4_PRIME_MANIFEST} 解析失败：${err.message}` };
  }

  // ① 8 个核心面：每面有 shots[]、且至少一张真实存在的截图。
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
      reason: `W4' 真实截图不足：${shotProblems.slice(0, 6).join(", ")}`,
    };
  }

  // ② 每面有操作步骤与结论（faces[]），不能用空对象冒充已走查。
  const faces = Array.isArray(manifest.faces) ? manifest.faces : [];
  const operationProblems = [];
  for (const face of W4_REQUIRED_FACES) {
    const entry = faces.find((item) => String(item?.face || "").toLowerCase() === face);
    if (!entry || !String(entry.operation || "").trim()) {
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
      reason: `W4' 走查记录不足：${operationProblems.slice(0, 6).join(", ")}`,
    };
  }

  // ③ 问题全部有去向：修复卡号（task-/D-）或明示接受（accepted 且带 reason）。
  const issues = Array.isArray(manifest.issues) ? manifest.issues : [];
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
  if (noDisposition.length) {
    return {
      ...base,
      result: "FAIL",
      reason: `W4' 发现问题未处置：${noDisposition.join(", ")}`,
    };
  }

  // ④ HEAD 绑定：缺 a03Head / 脏树 / HEAD 漂移都属于「要重跑」，记 IN_PROGRESS。
  const capturedHead = typeof manifest.a03Head === "string" ? manifest.a03Head.trim() : "";
  if (!isHeadShaped(capturedHead)) {
    return {
      ...base,
      result: "UNMEASURED",
      reason: `${W4_PRIME_MANIFEST} 缺 a03Head（或格式非法），无法把走查归因到提交`,
    };
  }
  if (manifest.worktreeDirty !== false) {
    return {
      ...base,
      result: "IN_PROGRESS",
      reason: `${W4_PRIME_MANIFEST} 绑定的工作树不干净（worktreeDirty=${String(manifest.worktreeDirty)}）⇒ 需重跑`,
    };
  }
  const blocked = applyHeadBinding(row, { head: capturedHead }, headState, driftRunner);
  if (blocked) return { ...base, ...blocked };

  return {
    ...base,
    result: "PASS",
    reason:
      `W4' Lead 实跑：8 个核心面真实截图 + 操作步骤；` +
      `${issues.length} 个问题均有去向；证据HEAD=${shortHead(capturedHead)} 与现行HEAD一致`,
  };
}

function defaultPsqlRunner(sql) {
  return execFileSync(
    "docker",
    [
      "exec",
      A3_CONTAINER,
      "psql",
      "-U",
      A3_USER,
      "-d",
      A3_DATABASE,
      "-At",
      "-F",
      "|",
      "-c",
      sql,
    ],
    { encoding: "utf8", windowsHide: true },
  ).trim();
}

export function verify(options = {}) {
  const rootDir = resolve(options.rootDir || ONE_ROOT);
  const contractPath = resolve(options.contractPath || join(rootDir, "internal", "A03-xihe", "docs", "xh-mvp-acceptance-contract-v1.md"));
  const psqlRunner = options.psqlRunner || defaultPsqlRunner;
  const headRunner = options.headRunner || defaultHeadRunner(rootDir);
  // 全行共用一份 HEAD 读数与漂移计算器：既避免 8 次 git 调用，也保证 8 行看到同一个快照
  // （分开读会在跨提交窗口里出现「同一份报告两行不同 HEAD」的不可复核读数）。
  const headState = readHeadState(headRunner);
  const driftRunner = options.driftRunner || defaultDriftRunner;
  const allowInProgress = Boolean(options.allowInProgress);
  const coverageRunner = options.coverageRunner || defaultCoverageRunner(rootDir);
  // task-1394：`--release` 才把 en 覆盖率从「只读附注」翻成硬判据。
  // 默认关闭 ⇒ 既有 8/8 的 exit 语义一字未改（翻译发生在定稿之后，参与 8/8 会让 W3 恒红）。
  const release = Boolean(options.release);
  const text = readFileSync(contractPath, "utf8");
  const contract = parseContract(text);

  const byId = new Map(contract.rows.map((row) => [row.id, row]));
  const rows = [];
  for (const id of REQUIRED_IDS) {
    const row = byId.get(id);
    if (!row) {
      rows.push({
        id,
        contractStatus: "MISSING",
        result: "FAIL",
        blocking: true,
        reason: "合同 §2 缺行",
        evidencePaths: [],
      });
      continue;
    }
    let check;
    if (id === "A2") check = checkA2(row, rootDir);
    else if (id === "A3") check = checkA3(row, rootDir, psqlRunner);
    else if (id === "W1") check = checkW1(row, rootDir, headState, driftRunner);
    else if (id === "W2") check = checkW2(row, rootDir, headState, driftRunner);
    else if (id === "W3") check = checkW3(row, rootDir, headState, driftRunner);
    else if (id === "W4") check = checkW4(row, rootDir, headState, driftRunner);
    else if (id === "W4'") check = checkW4Prime(row, rootDir, headState, driftRunner);
    else check = checkEvidenceBound(row, rootDir, headState, driftRunner);
    const final = applyContractStatus(row, check);
    const blocking = !(
      final.result === "PASS" || (allowInProgress && final.result === "IN_PROGRESS")
    );
    rows.push({
      id,
      contractStatus: row.status,
      result: final.result,
      blocking,
      reason: final.reason,
      evidencePaths: row.evidencePaths,
    });
  }

  const exitCode = rows.some((row) => row.blocking) ? 1 : 0;
  let finalExit = exitCode;
  // 覆盖率取数失败 ⇒ UNKNOWN，**不按 100% 放行**；但默认不改变 exit（report-only）。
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
    schema: "mvp-verify/1",
    generatedAt: new Date().toISOString(),
    contractPath,
    allowInProgress,
    release,
    rows,
    enCoverage,
    ok: finalExit === 0,
    exitCode: finalExit,
  };
}

export function formatText(report) {
  const lines = report.rows.map((row) => {
    const suffix = row.result === "IN_PROGRESS" && !row.blocking ? " [allowed]" : "";
    return `${row.result} ${row.id} ${row.reason}${suffix}`;
  });
  const counts = report.rows.reduce(
    (acc, row) => {
      acc[row.result] = (acc[row.result] || 0) + 1;
      return acc;
    },
    {},
  );
  // task-1394：en 覆盖只作**一行附注**，不占 rows、不进 counts ——
  // 否则「8/8」会被读成 9 项，等于悄悄改了既有结论的含义。
  const tag = report.release ? "release-hard" : "report-only";
  lines.push(`[en-coverage][${tag}] ${enCoverageLine(report.enCoverage)}`);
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
    contractPath: null,
    rootDir: null,
    help: false,
  };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === "--json") opts.json = true;
    else if (arg === "--allow-in-progress") opts.allowInProgress = true;
    else if (arg === "--release") opts.release = true;
    else if (arg === "--contract") {
      opts.contractPath = argv[i + 1];
      i += 1;
    } else if (arg === "--root") {
      opts.rootDir = argv[i + 1];
      i += 1;
    } else if (arg === "--help" || arg === "-h") opts.help = true;
    else throw new Error(`未知参数：${arg}`);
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
        "usage: mvp-verify.mjs [--json] [--allow-in-progress] [--release] [--contract <path>] [--root <dir>]",
        "  --release  把 en 覆盖率从 report-only 翻成硬判据（coverage<100% ⇒ exit 1 并点名缺篇）",
        "",
      ].join("\n"),
    );
    return { code: 0, report: null };
  }
  let report;
  try {
    report = verify({
      rootDir: opts.rootDir,
      contractPath: opts.contractPath,
      allowInProgress: opts.allowInProgress,
      release: opts.release,
      psqlRunner: deps.psqlRunner,
      headRunner: deps.headRunner,
      driftRunner: deps.driftRunner,
      coverageRunner: deps.coverageRunner,
    });
  } catch (err) {
    stderr(`[mvp-verify] 合同/配置错误：${err.message}\n`);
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
