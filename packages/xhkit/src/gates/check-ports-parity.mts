#!/usr/bin/env node
import { existsSync, readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { A03_ROOT } from "../paths.mts";

const projectRoot = A03_ROOT;
const args = process.argv.slice(2);
const json = args.includes("--json");
const requireMirror = args.includes("--require-mirror");

function findOneRoot(start) {
  let current = resolve(start);
  for (let depth = 0; depth < 12; depth += 1) {
    if (existsSync(join(current, "config", "ports.mjs")) && existsSync(join(current, "scripts", "ports.mjs"))) {
      return current;
    }
    const parent = dirname(current);
    if (parent === current) break;
    current = parent;
  }
  return null;
}

function parseEnvPorts(filePath) {
  if (!existsSync(filePath)) return {};
  const keys = ["XIHE_UI_PORT", "XIHE_CP_PORT", "XIHE_AGENT_PORT", "XIHE_RUNTIME_PORT", "XIHE_PG_PORT"];
  const parsed = {};
  for (const line of readFileSync(filePath, "utf8").split(/\r?\n/)) {
    const match = /^\s*([A-Z][A-Z0-9_]*)\s*=\s*(.*)\s*$/.exec(line);
    if (!match || !keys.includes(match[1])) continue;
    parsed[match[1]] = match[2].trim().replace(/^["']|["']$/g, "");
  }
  return parsed;
}

const { STACK_IDS, deriveStack } = await import(
  pathToFileURL(join(projectRoot, "packages/xhkit/src/lib/stack-ports.mts")).href
);

const envDevPorts = parseEnvPorts(join(projectRoot, ".env.dev"));
const envPortDiffs = [];
for (const [key, expected] of Object.entries(deriveStack("stack-1").env)) {
  if (!key.endsWith("_PORT")) continue;
  if (!(key in envDevPorts)) {
    envPortDiffs.push(`.env.dev missing ${key} (expected ${expected})`);
  } else if (envDevPorts[key] !== expected) {
    envPortDiffs.push(`.env.dev ${key}=${envDevPorts[key]} != built-in ${expected}`);
  }
}

const oneRoot = findOneRoot(projectRoot);
if (!oneRoot || !existsSync(join(oneRoot, "config", "ports.mjs"))) {
  const reason = `no ONE workspace (config/ports.mjs) found above ${projectRoot}`;
  const ok = envPortDiffs.length === 0 && !requireMirror;
  const result = {
    ok,
    skipped: true,
    mode: "standalone",
    requireMirror,
    reason: requireMirror
      ? `${reason}; --require-mirror 要求 A03↔ONE 端口镜像比对，但找不到 ONE 工作区 ⇒ 拒绝放行（fail-closed）`
      : `${reason}; ports mirror not applicable (standalone)`,
    envDevPortDiffs: envPortDiffs,
  };
  if (json) {
    process.stdout.write(`${JSON.stringify(result, null, 2)}\n`);
  } else {
    if (requireMirror) {
      console.log(`[ports-parity] FAIL (standalone): --require-mirror set, but ${reason}`);
      console.log("[ports-parity] 处置：在 ONE 工作区内运行（或在门禁里保留 --require-mirror 并修好检出布局），不许静默认绿");
    } else if (ok) {
      console.log("[ports-parity] SKIP (standalone: no ONE workspace, ports mirror not applicable)");
    } else {
      console.log("[ports-parity] FAIL (standalone): .env.dev drift, see DIFF lines");
    }
    for (const diff of envPortDiffs) console.log(`[ports-parity] DIFF: ${diff}`);
    console.log(`[ports-parity] env.dev self-consistency: ${envPortDiffs.length === 0 ? "ok" : "drift"}`);
  }
  process.exit(envPortDiffs.length > 0 ? 1 : requireMirror ? 2 : 0);
}

const oneConfig = await import(pathToFileURL(join(oneRoot, "config", "ports.mjs")).href);
const onePorts = await import(pathToFileURL(join(oneRoot, "scripts", "ports.mjs")).href);
const slots = oneConfig.ports?.projects?.xihe?.stackSlots;
if (!Array.isArray(slots)) {
  console.error(`[ports-parity] ERROR: ${join(oneRoot, "config", "ports.mjs")} has no projects.xihe.stackSlots`);
  process.exit(1);
}

const diffs = [];
const rows = [];
for (const stackId of STACK_IDS) {
  const a03 = deriveStack(stackId);
  const one = onePorts.deriveStack(stackId);
  for (const field of [
    "ports",
    "base",
    "composeProject",
    "containerPrefix",
    "database",
    "hostRoot",
    "logDir",
    "runtimeStateDir",
    "env",
  ]) {
    const left = JSON.stringify(a03[field]);
    const right = JSON.stringify(one[field]);
    if (left !== right) diffs.push(`${stackId}.${field}: a03=${left} one=${right}`);
  }
  const slot = slots.find((entry) => entry.id === stackId);
  if (!slot) {
    diffs.push(`${stackId}: missing from one stackSlots`);
  } else if (JSON.stringify(slot.ports) !== JSON.stringify(a03.ports)) {
    diffs.push(`${stackId}.oneStackSlots: ${JSON.stringify(slot.ports)} != ${JSON.stringify(a03.ports)}`);
  }
  rows.push({ stackId, ports: a03.ports });
}

const result = {
  ok: diffs.length === 0 && envPortDiffs.length === 0,
  skipped: false,
  oneRoot,
  stacksChecked: rows.length,
  diffs,
  envDevPortDiffs: envPortDiffs,
  rows,
};
if (json) {
  process.stdout.write(`${JSON.stringify(result, null, 2)}\n`);
} else {
  console.log(`[ports-parity] one root: ${oneRoot}`);
  console.log(`[ports-parity] stacks checked: ${rows.length} × 5 ports + derived fields`);
  for (const row of rows) {
    console.log(`  ${row.stackId}: ui=${row.ports.ui} cp=${row.ports.cp} agent=${row.ports.agent} runtime=${row.ports.runtime} pg=${row.ports.postgres}`);
  }
  for (const diff of [...diffs, ...envPortDiffs]) console.log(`[ports-parity] DIFF: ${diff}`);
  console.log(`[ports-parity] ${result.ok ? "OK (no drift)" : `FAIL (${diffs.length + envPortDiffs.length} diff(s))`}`);
}
process.exit(result.ok ? 0 : 1);
