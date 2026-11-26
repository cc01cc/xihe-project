#!/usr/bin/env node
/**
 * task-1196: runtime artifact lifecycle.
 *
 * Three budgets, all dry-run by default:
 *   1. `target*` under the A03 checkout: non-bare `target*` older than 7 days.
 *      The bare `target` is the active build tree and is never a deletion candidate.
 *   2. `one/.tmp`: 2 GB cap, 90-day retention. Over-budget entries are reclaimed
 *      oldest-first, but never something touched in the last 7 days.
 *   3. `cargo-target` (or `XH_CARGO_TARGET_ROOT`): 8 GB cap; over-cap only reports
 *      an oldest-first reclaim list. Cargo artifacts are only removed with the
 *      explicit `--apply-cargo` switch.
 *
 * Deletion uses the Windows recycle bin (`VisualBasic.FileIO.FileSystem`) and is
 * verified with `Test-Path` afterwards. Before a directory is touched the script
 * probes occupancy by renaming it; an open handle makes the rename fail, and the
 * directory is skipped instead of being ripped out from under a running build.
 *
 * Usage:
 *   node scripts/reclaim-targets.mjs                  # dry-run, human report
 *   node scripts/reclaim-targets.mjs --json           # machine report
 *   node scripts/reclaim-targets.mjs --apply          # targets + .tmp plan
 *   node scripts/reclaim-targets.mjs --apply --apply-cargo
 *   node scripts/reclaim-targets.mjs --selftest
 *
 * Exit codes: 0 = inside every budget and nothing to do; 1 = over budget or a
 * planned action; 2 = usage error; 3 = a budget could not be measured.
 */
import fs from "node:fs";
import path from "node:path";
import os from "node:os";
import { fileURLToPath } from "node:url";
// 本模块自己的 `run(opts)` 是对外导出的预算计算入口，故 kernel 的子进程原语取别名引入。
// 退出码沿用本文件头声明的合同（0/1/2/3），不换成 kernel 常量名，避免改变对外语义。
import { parse, run as runProc } from "../packages/devkit-core/src/kernel/index.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const A03_ROOT = path.resolve(HERE, "..");
const ONE_ROOT = path.resolve(A03_ROOT, "..");
const MB = 1024 * 1024;
const DAY_MS = 24 * 60 * 60 * 1000;

export const DEFAULTS = Object.freeze({
  targetMaxAgeDays: 7,
  tmpBudgetMb: 2048,
  tmpRetentionDays: 90,
  tmpMinAgeDays: 7,
  cargoBudgetMb: 8192,
  cargoMinAgeDays: 7,
});

const PRUNE_DIRS = new Set([
  "node_modules",
  ".git",
  ".venv",
  "target",
  "dist",
  ".next",
  ".turbo",
  ".cache",
]);

// 声明式解析走 devkit kernel；`out.error` 的语义与改前一致（首个错误即 E_USAGE，
// 由 main 转 exit 2），未知参数不再静默通过。数值校验保留本仓自己的整数/越界判据。
const STRING_FLAGS = [
  "root",
  "tmp-root",
  "cargo-root",
  "target-max-age-days",
  "tmp-budget-mb",
  "tmp-retention-days",
  "tmp-min-age-days",
  "cargo-budget-mb",
  "cargo-min-age-days",
];
const BOOLEAN_FLAGS = ["apply", "apply-cargo", "json", "selftest", "help", "strict"];

export function parseArgs(argv) {
  const out = {
    apply: false,
    applyCargo: false,
    json: false,
    selftest: false,
    help: false,
    strict: false,
    root: A03_ROOT,
    tmpRoot: path.join(ONE_ROOT, ".tmp"),
    cargoRoot: process.env.XH_CARGO_TARGET_ROOT || path.join(ONE_ROOT, ".tmp", "cargo-target"),
    targetMaxAgeDays: DEFAULTS.targetMaxAgeDays,
    tmpBudgetMb: DEFAULTS.tmpBudgetMb,
    tmpRetentionDays: DEFAULTS.tmpRetentionDays,
    tmpMinAgeDays: DEFAULTS.tmpMinAgeDays,
    cargoBudgetMb: DEFAULTS.cargoBudgetMb,
    cargoMinAgeDays: DEFAULTS.cargoMinAgeDays,
    error: null,
  };
  const num = (name, value, { min = 0 } = {}) => {
    if (!/^\d+$/.test(value)) {
      out.error = `${name} 需要整数，收到 ${JSON.stringify(value)}`;
      return null;
    }
    const n = Number(value);
    if (!Number.isSafeInteger(n) || n < min) {
      out.error = `${name} 越界：${value}`;
      return null;
    }
    return n;
  };
  let values;
  try {
    const parsed = parse(argv, {
      strings: STRING_FLAGS,
      booleans: BOOLEAN_FLAGS,
      aliases: { h: "help" },
    });
    values = parsed.values;
    // 改前对任何多余 token 一律报 E_USAGE，这里保持同等严格：位置参数不静默丢弃。
    if (parsed.positionals.length > 0) {
      out.error = `未知参数 ${parsed.positionals[0]}（值参数用 --x=值，不接受位置参数）`;
      return out;
    }
  } catch (err) {
    out.error = `${err.message}（值参数用 --x=值，未知参数不接受）`;
    return out;
  }
  if (values.apply) out.apply = true;
  if (values["apply-cargo"]) out.applyCargo = true;
  if (values.json) out.json = true;
  if (values.selftest) out.selftest = true;
  if (values.help) out.help = true;
  if (values.strict) out.strict = true;
  if (values.root !== undefined) out.root = path.resolve(values.root);
  if (values["tmp-root"] !== undefined) out.tmpRoot = path.resolve(values["tmp-root"]);
  if (values["cargo-root"] !== undefined) out.cargoRoot = path.resolve(values["cargo-root"]);
  const numeric = [
    ["target-max-age-days", "targetMaxAgeDays"],
    ["tmp-budget-mb", "tmpBudgetMb"],
    ["tmp-retention-days", "tmpRetentionDays"],
    ["tmp-min-age-days", "tmpMinAgeDays"],
    ["cargo-budget-mb", "cargoBudgetMb"],
    ["cargo-min-age-days", "cargoMinAgeDays"],
  ];
  for (const [flag, key] of numeric) {
    if (values[flag] === undefined) continue;
    const n = num(`--${flag}`, values[flag]);
    if (n === null) return out;
    out[key] = n;
  }
  return out;
}

export const USAGE = [
  "用法：node scripts/reclaim-targets.mjs [--json] [--apply] [--apply-cargo]",
  "",
  "预算（默认值，可用 --x=值 覆盖）：",
  "  --target-max-age-days=7     非裸 target* 回收年龄门槛",
  "  --tmp-budget-mb=2048        one/.tmp 容量上限",
  "  --tmp-retention-days=90     one/.tmp 保留期",
  "  --tmp-min-age-days=7        超预算时也绝不回收最近 N 天动过的条目",
  "  --cargo-budget-mb=8192      cargo-target 上限（超限只报清单，--apply-cargo 才动）",
  "  --cargo-min-age-days=7      cargo-target 候选最小年龄",
  "  --root=<A03 根> --tmp-root=<one/.tmp> --cargo-root=<cargo target>",
  "",
  "退出码：0 全部在预算内且无可做动作 / 1 超预算或存在计划动作 / 2 用法错 / 3 测量失败",
];

function walkDirs(root, visit) {
  let entries;
  try {
    entries = fs.readdirSync(root, { withFileTypes: true });
  } catch {
    return;
  }
  for (const ent of entries) {
    if (!ent.isDirectory()) continue;
    if (PRUNE_DIRS.has(ent.name)) continue;
    const abs = path.join(root, ent.name);
    visit(abs, ent.name);
    walkDirs(abs, visit);
  }
}

export function measureDir(root) {
  let files = 0;
  let bytes = 0;
  let newestMs = 0;
  const stack = [root];
  while (stack.length) {
    const dir = stack.pop();
    let entries;
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
      return { ok: false, error: `读不出 ${dir}` };
    }
    for (const ent of entries) {
      const abs = path.join(dir, ent.name);
      let st;
      try {
        st = fs.lstatSync(abs);
      } catch {
        continue;
      }
      if (st.mtimeMs > newestMs) newestMs = st.mtimeMs;
      if (ent.isDirectory()) stack.push(abs);
      else if (ent.isFile()) {
        files += 1;
        bytes += st.size;
      }
    }
  }
  const rootStat = fs.statSync(root);
  return {
    ok: true,
    path: root,
    files,
    bytes,
    mb: Math.round((bytes / MB) * 10) / 10,
    mtimeMs: Math.max(newestMs, rootStat.mtimeMs),
  };
}

function ageDays(mtimeMs, nowMs) {
  return Math.floor((nowMs - mtimeMs) / DAY_MS);
}

export function planTargets({ root, maxAgeDays, nowMs = Date.now() }) {
  const found = [];
  const protectedDirs = [];
  walkDirs(root, (abs, name) => {
    if (!name.startsWith("target")) return;
    const bare = name === "target" || name === "target-lint";
    const measured = measureDir(abs);
    if (!measured.ok) {
      found.push({ path: abs, name, kind: "unknown", error: measured.error });
      return;
    }
    const entry = {
      ...measured,
      name,
      ageDays: ageDays(measured.mtimeMs, nowMs),
      bare,
    };
    if (bare) {
      protectedDirs.push(entry);
    } else if (entry.ageDays >= maxAgeDays) {
      found.push(entry);
    }
  });
  return { candidates: found, protected: protectedDirs };
}

export function planTmp({ tmpRoot, budgetMb, retentionDays, minAgeDays, nowMs = Date.now() }) {
  if (!fs.existsSync(tmpRoot)) {
    return { ok: false, error: `不存在：${tmpRoot}` };
  }
  const entries = [];
  for (const ent of fs.readdirSync(tmpRoot, { withFileTypes: true })) {
    const abs = path.join(tmpRoot, ent.name);
    if (ent.name === "cargo-target") continue;
    const measured = ent.isDirectory()
      ? measureDir(abs)
      : (() => {
          const st = fs.statSync(abs);
          return { ok: true, path: abs, files: 1, bytes: st.size, mb: Math.round((st.size / MB) * 10) / 10, mtimeMs: st.mtimeMs };
        })();
    if (!measured.ok) return { ok: false, error: measured.error };
    entries.push({ ...measured, name: ent.name, ageDays: ageDays(measured.mtimeMs, nowMs) });
  }
  const totalBytes = entries.reduce((sum, e) => sum + e.bytes, 0);
  const overBudget = totalBytes > budgetMb * MB;
  const candidates = entries
    .filter((e) => e.ageDays >= retentionDays)
    .sort((a, b) => a.mtimeMs - b.mtimeMs);
  let remaining = totalBytes - candidates.reduce((sum, e) => sum + e.bytes, 0);
  if (remaining > budgetMb * MB) {
    const extra = entries
      .filter((e) => e.ageDays >= minAgeDays && !candidates.includes(e))
      .sort((a, b) => a.mtimeMs - b.mtimeMs);
    for (const e of extra) {
      if (remaining <= budgetMb * MB) break;
      candidates.push(e);
      remaining -= e.bytes;
    }
    candidates.sort((a, b) => a.mtimeMs - b.mtimeMs);
  }
  return {
    ok: true,
    totalBytes,
    totalMb: Math.round((totalBytes / MB) * 10) / 10,
    budgetMb,
    overBudget,
    entries: entries.sort((a, b) => b.bytes - a.bytes),
    candidates,
  };
}

export function planCargo({ cargoRoot, budgetMb, minAgeDays, nowMs = Date.now() }) {
  if (!fs.existsSync(cargoRoot)) {
    return { ok: false, error: `不存在：${cargoRoot}` };
  }
  const measured = measureDir(cargoRoot);
  if (!measured.ok) return measured;
  const overBudget = measured.bytes > budgetMb * MB;
  const children = [];
  for (const ent of fs.readdirSync(cargoRoot, { withFileTypes: true })) {
    if (!ent.isDirectory()) continue;
    const abs = path.join(cargoRoot, ent.name);
    const m = measureDir(abs);
    if (!m.ok) return m;
    children.push({ ...m, name: ent.name, ageDays: ageDays(m.mtimeMs, nowMs) });
  }
  const candidates = overBudget
    ? children
        .filter((c) => c.ageDays >= minAgeDays)
        .sort((a, b) => a.mtimeMs - b.mtimeMs)
    : [];
  let projectedBytes = measured.bytes;
  const reclaimToBudget = [];
  for (const candidate of candidates) {
    if (projectedBytes <= budgetMb * MB) break;
    reclaimToBudget.push(candidate);
    projectedBytes -= candidate.bytes;
  }
  return {
    ok: true,
    path: cargoRoot,
    bytes: measured.bytes,
    mb: measured.mb,
    projectedMb: Math.round((projectedBytes / MB) * 10) / 10,
    budgetMb,
    overBudget,
    children: children.sort((a, b) => b.bytes - a.bytes),
    candidates,
    reclaimToBudget,
  };
}

export function probeOccupied(dir) {
  const parent = path.dirname(dir);
  const probe = path.join(parent, `${path.basename(dir)}.reclaim-probe-${process.pid}`);
  try {
    fs.renameSync(dir, probe);
  } catch (err) {
    if (["EPERM", "EBUSY", "EACCES"].includes(err.code)) return { occupied: true, code: err.code };
    return { occupied: false, error: err.message };
  }
  try {
    fs.renameSync(probe, dir);
  } catch (err) {
    return { occupied: false, error: `探针改名回滚失败：${err.message}（目录停在 ${probe}）` };
  }
  return { occupied: false };
}

function psQuote(value) {
  return `'${String(value).replace(/'/g, "''")}'`;
}

export function recyclePath(abs) {
  const isDir = fs.statSync(abs).isDirectory();
  const call = isDir ? "DeleteDirectory" : "DeleteFile";
  const script = [
    "Add-Type -AssemblyName Microsoft.VisualBasic;",
    "$p=" + psQuote(abs) + ";",
    `[Microsoft.VisualBasic.FileIO.FileSystem]::${call}($p,'OnlyErrorDialogs','SendToRecycleBin');`,
    "if (Test-Path -LiteralPath $p) { 'RECYCLE_FAIL' } else { 'RECYCLE_OK' }",
  ].join(" ");
  try {
    const res = runProc(
      "powershell",
      ["-NoProfile", "-NonInteractive", "-Command", script],
      { timeoutMs: 120_000 },
    );
    const out = String(res.stdout ?? "").trim();
    const ok =
      res.error === null && res.code === 0 && out.includes("RECYCLE_OK") && !fs.existsSync(abs);
    return { ok, output: res.error !== null ? `${res.error.message} ${out}` : out };
  } catch (err) {
    return { ok: false, output: err.message };
  }
}

function applyPlan(items, { dryRun, label }) {
  const actions = [];
  for (const item of items) {
    if (dryRun) {
      actions.push({ path: item.path, mb: item.mb, action: "dry-run" });
      continue;
    }
    const probe = probeOccupied(item.path);
    if (probe.occupied) {
      actions.push({ path: item.path, mb: item.mb, action: "skipped-occupied", code: probe.code });
      continue;
    }
    if (probe.error) {
      actions.push({ path: item.path, mb: item.mb, action: "skipped-probe-error", error: probe.error });
      continue;
    }
    const recycled = recyclePath(item.path);
    actions.push({
      path: item.path,
      mb: item.mb,
      action: recycled.ok ? "recycled" : "failed",
      output: recycled.output,
    });
  }
  const failed = actions.filter((a) => a.action === "failed" || a.action.startsWith("skipped-probe-error"));
  return { label, actions, ok: failed.length === 0 };
}

function fmtMb(mb) {
  return mb >= 1024 ? `${(mb / 1024).toFixed(2)} GB` : `${mb} MB`;
}

export function run(opts) {
  const nowMs = Date.now();
  const targets = planTargets({
    root: opts.root,
    maxAgeDays: opts.targetMaxAgeDays,
    nowMs,
  });
  const tmp = planTmp({
    tmpRoot: opts.tmpRoot,
    budgetMb: opts.tmpBudgetMb,
    retentionDays: opts.tmpRetentionDays,
    minAgeDays: opts.tmpMinAgeDays,
    nowMs,
  });
  const cargo = planCargo({
    cargoRoot: opts.cargoRoot,
    budgetMb: opts.cargoBudgetMb,
    minAgeDays: opts.cargoMinAgeDays,
    nowMs,
  });
  const report = {
    generatedAt: new Date(nowMs).toISOString(),
    dryRun: !opts.apply,
    budgets: {
      targetMaxAgeDays: opts.targetMaxAgeDays,
      tmpBudgetMb: opts.tmpBudgetMb,
      tmpRetentionDays: opts.tmpRetentionDays,
      tmpMinAgeDays: opts.tmpMinAgeDays,
      cargoBudgetMb: opts.cargoBudgetMb,
      cargoMinAgeDays: opts.cargoMinAgeDays,
    },
    targets,
    tmp,
    cargo,
    actions: [],
  };
  if (opts.apply) {
    report.actions.push(
      applyPlan(targets.candidates, { dryRun: false, label: "targets" }),
      applyPlan(tmp.ok ? tmp.candidates : [], { dryRun: false, label: "tmp" }),
    );
    if (opts.applyCargo && cargo.ok) {
      report.actions.push(applyPlan(cargo.candidates, { dryRun: false, label: "cargo" }));
    }
  }
  const unknown = [targets.candidates.some((c) => c.kind === "unknown"), !tmp.ok, !cargo.ok].some(Boolean);
  const over =
    targets.candidates.some((c) => c.kind !== "unknown") ||
    (tmp.ok && tmp.overBudget) ||
    (cargo.ok && cargo.overBudget);
  report.exitCode = unknown ? 3 : over || !report.actions.every((a) => a.ok) ? 1 : 0;
  return report;
}

function printHuman(report) {
  const lines = [];
  lines.push(`[reclaim] ${report.generatedAt} ${report.dryRun ? "DRY-RUN" : "APPLY"}`);
  lines.push(
    `[reclaim] target*: 候选 ${report.targets.candidates.length} 项 / 受保护 ${report.targets.protected.length} 项` +
      `（裸 target 与 target-lint 永不作为候选，年龄门槛 ${report.budgets.targetMaxAgeDays} 天）`,
  );
  for (const c of report.targets.candidates) {
    lines.push(`  - ${c.kind === "unknown" ? "UNKNOWN " : ""}${c.path} ${c.kind === "unknown" ? c.error : fmtMb(c.mb)} age=${c.ageDays}d`);
  }
  for (const p of report.targets.protected) {
    lines.push(`  = 受保护 ${p.path} ${fmtMb(p.mb)} age=${p.ageDays}d`);
  }
  if (!report.tmp.ok) {
    lines.push(`[reclaim] .tmp: UNKNOWN ${report.tmp.error}`);
  } else {
    lines.push(
      `[reclaim] .tmp: ${fmtMb(report.tmp.totalMb)} / 预算 ${fmtMb(report.tmp.budgetMb)}` +
        `（${report.tmp.overBudget ? "超预算" : "预算内"}，保留期 ${report.budgets.tmpRetentionDays} 天，` +
        `候选 ${report.tmp.candidates.length} 项 ${fmtMb(report.tmp.candidates.reduce((s, c) => s + c.mb, 0))}）`,
    );
    for (const c of report.tmp.candidates) {
      lines.push(`  - ${c.path} ${fmtMb(c.mb)} age=${c.ageDays}d`);
    }
    lines.push(
      `[reclaim] .tmp 基线收缩通道不变：node internal/A03-xihe/scripts/tmp-signals.mjs --update-baseline` +
        "（预算判定以本脚本为准，monitor 的『新欠账』仍按基线增量报告）",
    );
  }
  if (!report.cargo.ok) {
    lines.push(`[reclaim] cargo-target: UNKNOWN ${report.cargo.error}`);
  } else {
    lines.push(
      `[reclaim] cargo-target: ${report.cargo.path} ${fmtMb(report.cargo.mb)} / 预算 ${fmtMb(report.cargo.budgetMb)}` +
        `（${report.cargo.overBudget ? "超预算" : "预算内"}，>${report.budgets.cargoMinAgeDays} 天候选 ${report.cargo.candidates.length} 项；` +
        `${report.cargo.candidates.length ? "需 --apply-cargo 才会动作" : "无需动作"}）`,
    );
    if (report.cargo.overBudget) {
      lines.push(
        `[reclaim] cargo-target 降到预算需要回收 ${report.cargo.reclaimToBudget.length} 个最旧目录，` +
          `回收后预计 ${fmtMb(report.cargo.projectedMb)}` +
          `${report.cargo.projectedMb > report.cargo.budgetMb ? "（仍超预算 ⇒ 需要人工裁定，脚本不自动扩面）" : ""}`,
      );
    }
    for (const c of report.cargo.candidates) {
      lines.push(`  - ${c.path} ${fmtMb(c.mb)} age=${c.ageDays}d`);
    }
  }
  for (const action of report.actions) {
    lines.push(`[reclaim] 动作 ${action.label}: ${action.ok ? "OK" : "有失败"}`);
    for (const a of action.actions) {
      lines.push(`  * ${a.action} ${a.path} ${fmtMb(a.mb)}${a.code ? " " + a.code : ""}${a.error ? " " + a.error : ""}`);
    }
  }
  lines.push(`[reclaim] exit=${report.exitCode}${report.dryRun ? "（DRY：未动盘）" : ""}`);
  console.log(lines.join(os.EOL));
}

function selftest() {
  const base = fs.mkdtempSync(path.join(os.tmpdir(), "xh-reclaim-selftest-"));
  const old = new Date(Date.now() - 100 * DAY_MS);
  const results = [];
  const check = (name, cond, detail = "") => {
    results.push({ name, cond, detail });
    console.log(`${cond ? "PASS" : "FAIL"} ${name}${detail ? " — " + detail : ""}`);
  };
  try {
    const targetRoot = path.join(base, "targets");
    fs.mkdirSync(path.join(targetRoot, "target"), { recursive: true });
    fs.mkdirSync(path.join(targetRoot, "target-lint"), { recursive: true });
    fs.mkdirSync(path.join(targetRoot, "pkg", "target-old"), { recursive: true });
    fs.writeFileSync(path.join(targetRoot, "pkg", "target-old", "a.bin"), Buffer.alloc(1024));
    fs.writeFileSync(path.join(targetRoot, "target", "live.bin"), Buffer.alloc(1024));
    fs.utimesSync(path.join(targetRoot, "pkg", "target-old"), old, old);
    fs.utimesSync(path.join(targetRoot, "pkg", "target-old", "a.bin"), old, old);
    const tp = planTargets({ root: targetRoot, maxAgeDays: 7 });
    check("裸 target 不进候选", tp.candidates.every((c) => c.name !== "target"));
    check("target-lint 不进候选", tp.candidates.every((c) => c.name !== "target-lint"));
    check("超龄 target-old 进候选", tp.candidates.some((c) => c.name === "target-old"));

    const tmpRoot = path.join(base, "tmp");
    fs.mkdirSync(path.join(tmpRoot, "old-task"), { recursive: true });
    fs.writeFileSync(path.join(tmpRoot, "old-task", "x.bin"), Buffer.alloc(3 * MB));
    fs.utimesSync(path.join(tmpRoot, "old-task"), old, old);
    fs.utimesSync(path.join(tmpRoot, "old-task", "x.bin"), old, old);
    const retained = planTmp({ tmpRoot, budgetMb: 8, retentionDays: 90, minAgeDays: 7 });
    check("超过保留期即进候选（即使预算内）", retained.ok && retained.candidates.some((c) => c.name === "old-task"));
    const under = planTmp({ tmpRoot, budgetMb: 8, retentionDays: 200, minAgeDays: 7 });
    check("预算内且未到保留期 ⇒ 无候选", under.ok && !under.overBudget && under.candidates.length === 0);
    const mid = path.join(tmpRoot, "mid-task");
    fs.mkdirSync(mid, { recursive: true });
    fs.writeFileSync(path.join(mid, "m.bin"), Buffer.alloc(3 * MB));
    const midAge = new Date(Date.now() - 10 * DAY_MS);
    fs.utimesSync(mid, midAge, midAge);
    fs.utimesSync(path.join(mid, "m.bin"), midAge, midAge);
    const over = planTmp({ tmpRoot, budgetMb: 1, retentionDays: 90, minAgeDays: 7 });
    check("超预算按最旧优先补候选", over.ok && over.overBudget && over.candidates.some((c) => c.name === "mid-task"));
    const fresh = path.join(tmpRoot, "fresh-task");
    fs.mkdirSync(fresh, { recursive: true });
    fs.writeFileSync(path.join(fresh, "y.bin"), Buffer.alloc(3 * MB));
    const freshPlan = planTmp({ tmpRoot, budgetMb: 2, retentionDays: 90, minAgeDays: 7 });
    check("超预算也不回收 7 天内动过的条目", freshPlan.ok && freshPlan.candidates.every((c) => c.name !== "fresh-task"));

    const cargoRoot = path.join(base, "cargo");
    fs.mkdirSync(path.join(cargoRoot, "debug"), { recursive: true });
    fs.writeFileSync(path.join(cargoRoot, "debug", "z.bin"), Buffer.alloc(2 * MB));
    fs.utimesSync(path.join(cargoRoot, "debug"), old, old);
    fs.utimesSync(path.join(cargoRoot, "debug", "z.bin"), old, old);
    const cargo = planCargo({ cargoRoot, budgetMb: 1, minAgeDays: 7 });
    check("cargo 超预算时给清单", cargo.ok && cargo.overBudget && cargo.candidates.some((c) => c.name === "debug"));
  } finally {
    for (const entry of fs.readdirSync(base)) {
      const abs = path.join(base, entry);
      const r = recyclePath(abs);
      if (!r.ok) console.log(`WARN selftest 清理失败 ${abs}: ${r.output}`);
    }
    try {
      fs.rmdirSync(base);
    } catch {
      console.log(`WARN selftest 根目录未删（回收站占用）：${base}`);
    }
  }
  const failed = results.filter((r) => !r.cond);
  console.log(`[selftest] ${results.length - failed.length}/${results.length} pass`);
  process.exitCode = failed.length ? 1 : 0;
}

function main() {
  const opts = parseArgs(process.argv.slice(2));
  if (opts.help) {
    console.log(USAGE.join(os.EOL));
    return;
  }
  if (opts.error) {
    console.error(`[reclaim] E_USAGE ${opts.error} ⇒ 用法见 --help`);
    process.exitCode = 2;
    return;
  }
  if (opts.selftest) {
    selftest();
    return;
  }
  const report = run(opts);
  if (opts.json) console.log(JSON.stringify(report, null, 2));
  else printHuman(report);
  process.exitCode = report.exitCode;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main();
}
