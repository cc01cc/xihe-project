#!/usr/bin/env node
import { existsSync, readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { A03_ROOT } from "../paths.mts";

/** `one/config/ports.mjs` 里被本门读取的最小形状。 */
interface OneConfigService {
  env: string;
  port: number | string;
}

interface OneConfig {
  ports?: { projects?: { xihe?: { services?: OneConfigService[] } } };
}

const projectRoot = A03_ROOT;
const args = process.argv.slice(2);
const json = args.includes("--json");
const requireMirror = args.includes("--require-mirror");

function findOneRoot(start: string): string | null {
  let current = resolve(start);
  for (let depth = 0; depth < 12; depth += 1) {
    if (existsSync(join(current, "config", "ports.mjs"))) return current;
    const parent = dirname(current);
    if (parent === current) break;
    current = parent;
  }
  return null;
}

function parseEnvPorts(filePath: string): Record<string, string> {
  if (!existsSync(filePath)) return {};
  const keys = ["XIHE_UI_PORT", "XIHE_CP_PORT", "XIHE_AGENT_PORT", "XIHE_RUNTIME_PORT", "XIHE_PG_PORT"];
  const parsed: Record<string, string> = {};
  for (const line of readFileSync(filePath, "utf8").split(/\r?\n/)) {
    const match = /^\s*([A-Z][A-Z0-9_]*)\s*=\s*(.*)\s*$/.exec(line);
    if (!match || !keys.includes(match[1])) continue;
    parsed[match[1]] = match[2].trim().replace(/^["']|["']$/g, "");
  }
  return parsed;
}

const stackPortsModule: typeof import("../lib/stack-ports.mts") = await import(
  pathToFileURL(join(projectRoot, "scripts/lib/stack-ports.mts")).href
);
const { deriveStack } = stackPortsModule;

const stack1 = deriveStack("stack-1");
const envDevPorts = parseEnvPorts(join(projectRoot, ".env.dev"));
const diffs = [];
for (const [key, expected] of Object.entries(stack1.env)) {
  if (!key.endsWith("_PORT")) continue;
  if (!(key in envDevPorts)) {
    diffs.push(`.env.dev missing ${key} (expected ${expected})`);
  } else if (envDevPorts[key] !== expected) {
    diffs.push(`.env.dev ${key}=${envDevPorts[key]} != built-in ${expected}`);
  }
}

const oneRoot = findOneRoot(projectRoot);
if (!oneRoot) {
  if (requireMirror) diffs.push(`--require-mirror set, but no config/ports.mjs found above ${projectRoot}`);
} else {
  const oneConfig: OneConfig = await import(pathToFileURL(join(oneRoot, "config", "ports.mjs")).href);
  const services: OneConfigService[] = oneConfig.ports?.projects?.xihe?.services ?? [];
  const byEnv = new Map(services.map((service): [string, string] => [service.env, String(service.port)]));
  for (const [key, expected] of Object.entries(stack1.env)) {
    if (!key.endsWith("_PORT")) continue;
    const registered = byEnv.get(key);
    if (registered !== expected) {
      diffs.push(`one/config/ports.mjs ${key}=${registered ?? "missing"} != built-in ${expected}`);
    }
  }
}

const ok = diffs.length === 0;
if (json) {
  process.stdout.write(`${JSON.stringify({ ok, oneRoot, ports: stack1.ports, diffs }, null, 2)}\n`);
} else {
  const p = stack1.ports;
  console.log(`[ports-parity] stack-1: ui=${p.ui} cp=${p.cp} agent=${p.agent} runtime=${p.runtime} pg=${p.postgres}`);
  for (const d of diffs) console.log(`[ports-parity] DIFF: ${d}`);
  console.log(`[ports-parity] ${ok ? "OK (no drift)" : `FAIL (${diffs.length} diff(s))`}`);
}
process.exitCode = ok ? 0 : 1;
