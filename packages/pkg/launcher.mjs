#!/usr/bin/env node
/**
 * Launcher skeleton for the packaged product.
 *
 * What it is: the product-facing supervisor that turns "double click" into "five services
 * up, in the only order that gives the user a sane first minute". It is deliberately NOT a
 * second orchestration system: ports come from `packages/xhkit/src/lib/stack-ports.mts` (the repo's
 * single source of truth), the ordering/gate/diagnostics live in
 * `packages/xhkit/src/lib/service-supervisor.mts`, and the PID/teardown conventions mirror
 * `packages/xhkit/src/dev-stack.mts` (PID JSON + `taskkill /PID /T /F` + residual port check).
 *
 * What it is not (this slice): the installer, the first-run data root/secret generation, or
 * the CP-served UI. The manifest below uses **install-relative paths** and does not guess the real
 * installer layout — override any entry with `--exe <service>=<path>`.
 *
 * Order and why (all measured):
 *   pg  -> TCP accept                      (bundled PG is the zonky server-only payload: no
 *                                           psql/pg_isready/pg_config exists, and
 *                                           `postgres --single` exits 0 even on SQL errors)
 *   cp  -> GET /actuator/health == 200     (CP runs Flyway on boot; it cannot start without PG,
 *                                           so CP is the real PostgreSQL gate)
 *   agent -> GET /internal/v1/agent/health (the Agent's startup config sync takes 0.025 s when
 *                                           the CP is reachable and 58.46 s of retry ladder when
 *                                           it is not — so it MUST come after the CP gate)
 *   runtime -> GET /health
 *   ui  -> GET / on the CP port            (same-origin: the CP serves the SPA)
 *
 * Usage:
 *   node packages/pkg/launcher.mjs start  [--install DIR] [--stack N] [--exe cp=PATH]... [--skip pg]...
 *   node packages/pkg/launcher.mjs status [--stack N] [--json]
 *   node packages/pkg/launcher.mjs stop   [--stack N] [--json]
 */

import { existsSync, mkdirSync, rmSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { formatFailure, runPhases, stopServices } from '../../packages/xhkit/src/lib/service-supervisor.mts';
import { DEFAULT_STACK_ID, deriveStack, normalizeStackArg } from '../../packages/xhkit/src/lib/stack-ports.mts';
import { describeBuildCommit, resolveBuildCommit } from '../../packages/xhkit/src/lib/build-commit-env.mts';
import {
  buildServices, imageName, listListeners, makeDeps, makeProbe, pidFilePath,
  planPhases, processAlive, readRecord, writeRecord,
} from './launcher-supervisor.mjs';

const scriptPath = fileURLToPath(import.meta.url);
const projectRoot = resolve(dirname(scriptPath), '..', '..');

/* ------------------------------------------------------------------ args */

export function parseArgs(argv) {
  const args = {
    action: 'status',
    install: projectRoot,
    stack: undefined,
    data: undefined,
    exes: {},
    skip: [],
    timeouts: {},
    json: false,
    cleanupOnFailure: false,
    pollMs: undefined,
  };
  for (let i = 0; i < argv.length; i += 1) {
    const token = argv[i];
    const next = () => argv[++i];
    if (token === 'start' || token === 'stop' || token === 'status') args.action = token;
    else if (token === '--install') args.install = next();
    else if (token === '--stack') args.stack = next();
    else if (token === '--data') args.data = next();
    else if (token === '--exe') {
      const [name, ...rest] = String(next()).split('=');
      if (!name || rest.length === 0) throw new Error('--exe expects <service>=<path>');
      args.exes[name] = rest.join('=');
    } else if (token === '--skip') args.skip.push(next());
    else if (token === '--timeout') {
      const [name, ...rest] = String(next()).split('=');
      const value = Number(rest.join('='));
      if (!name || !Number.isFinite(value) || value <= 0) throw new Error('--timeout expects <service>=<seconds>');
      args.timeouts[name] = Math.round(value * 1000);
    } else if (token === '--poll-ms') args.pollMs = Number(next());
    else if (token === '--json') args.json = true;
    else if (token === '--cleanup-on-failure') args.cleanupOnFailure = true;
    else if (token === '--help' || token === '-h') args.help = true;
    else throw new Error(`unknown argument ${JSON.stringify(token)}`);
  }
  return args;
}

function usage() {
  console.log(
    [
      'usage: node packages/pkg/launcher.mjs <start|stop|status> [options]',
      '',
      '  --install <dir>         安装目录（manifest 的 exe 相对此目录）',
      '  --stack <id|N>          stack-1..stack-8（端口来自 packages/xhkit/src/lib/stack-ports.mts）',
      '  --exe <service>=<path>  覆盖某个服务的可执行文件（可重复）',
      '  --skip <service>        跳过某 phase（可重复；本刀用它免 PG 做冒烟）',
      '  --timeout <svc>=<sec>   覆盖该 step 的 readiness 上限（可重复）',
      '  --data <dir>            PG 父数据目录（默认 <install>/../data）',
      '  --poll-ms <ms>          readiness 轮询间隔（默认 500）',
      '  --cleanup-on-failure    启动失败时回收已启动的进程（默认保留供排查）',
      '  --json                 机读输出',
      '',
      `phases: pg(tcp) -> cp(http /actuator/health) -> agent -> runtime -> ui(same-origin)`,
    ].join('\n'),
  );
}

/* --------------------------------------------------------------- actions */

async function start({ args, derived, services, logDir }) {
  mkdirSync(logDir, { recursive: true });
  rmSync(join(logDir, 'launcher.log'), { force: true });
  const deps = makeDeps({ services, logDir });
  const previous = readRecord(logDir);
  // Reuse live pids from a previous start so `start` is idempotent.
  for (const [name, spec] of Object.entries(services)) {
    const prior = previous?.services?.[name];
    if (prior?.pid && processAlive(prior.pid)) spec.pid = prior.pid;
  }
  const phases = planPhases({ services, timeouts: args.timeouts, pollMs: args.pollMs, skip: args.skip });
  console.log(
    `[launcher] ${derived.stackId} install=${args.install} ports ui=${derived.ports.ui} cp=${derived.ports.cp} agent=${derived.ports.agent} runtime=${derived.ports.runtime} pg=${derived.ports.postgres}`,
  );
  console.log(`[launcher] order: ${phases.map((p) => p.name).join(' -> ')} (gated)`);

  const result = await runPhases({ phases, services, deps });
  const record = {
    stackId: derived.stackId,
    installDir: args.install,
    startedAt: previous?.startedAt ?? new Date().toISOString(),
    updatedAt: new Date().toISOString(),
    services: {},
  };
  for (const entry of result.started) {
    record.services[entry.service] = {
      pid: entry.pid,
      port: entry.port,
      exe: entry.exe,
      startedAt: entry.startedAt,
      logPaths: entry.logPaths,
    };
  }
  for (const [name, spec] of Object.entries(services)) {
    if (spec.pid && !record.services[name]) {
      record.services[name] = { ...previous?.services?.[name], pid: spec.pid, port: spec.port };
    }
  }
  writeRecord(logDir, record);

  if (!result.ok) {
    console.error(formatFailure({ failed: result.failed, started: result.started, logDir }));
    if (args.cleanupOnFailure) {
      const stopped = await stopServices({ started: result.started, deps, verifyPorts: () => verifyPorts(derived) });
      console.error(`[launcher] cleanup-on-failure: killed=${stopped.killed.length} residual=${stopped.residual.length}`);
    } else if (result.started.length > 0) {
      console.error(`[launcher] 进程已保留供排查；排查完执行: node packages/pkg/launcher.mjs stop --stack ${derived.stackId}`);
    }
    return 2;
  }

  const rows = phases.map((phase) => {
    const ready = result.events.find((e) => e.event === 'ready' && e.phase === phase.name);
    const spawned = result.events.find((e) => e.event === 'spawn' && e.phase === phase.name);
    return {
      step: phase.name,
      pid: spawned?.pid ?? record.services[phase.name]?.pid ?? null,
      port: services[phase.name]?.port ?? null,
      ms: ready?.elapsedMs ?? null,
    };
  });
  const totalMs = rows.reduce((sum, row) => sum + (row.ms ?? 0), 0);
  if (args.json) {
    console.log(JSON.stringify({ action: 'start', stackId: derived.stackId, ok: true, totalMs, steps: rows, logDir }, null, 2));
  } else {
    for (const row of rows) {
      console.log(`  ${row.step.padEnd(8)} pid=${String(row.pid ?? '-').padEnd(7)} port=${String(row.port ?? '-').padEnd(6)} ready in ${((row.ms ?? 0) / 1000).toFixed(2)}s`);
    }
    console.log(`[launcher] up in ${(totalMs / 1000).toFixed(2)}s -> http://127.0.0.1:${derived.ports.cp}/`);
    console.log(`[launcher] logs: ${logDir}`);
  }
  return 0;
}

async function verifyPorts(derived) {
  const record = readRecord(derived.logDir) ?? { services: {} };
  const ours = new Set(Object.values(record.services ?? {}).map((entry) => entry.pid).filter(Boolean));
  return listListeners([derived.ports.cp, derived.ports.agent, derived.ports.runtime, derived.ports.postgres])
    .filter((row) => !ours.has(row.pid))
    .map((row) => ({ ...row, image: imageName(row.pid) }));
}

async function stop({ args, derived, services, logDir }) {
  const record = readRecord(logDir);
  if (!record) {
    console.log(`[launcher] no pid file at ${pidFilePath(logDir)}; nothing recorded for ${derived.stackId}`);
  }
  const deps = makeDeps({ services, logDir });
  const started = Object.entries(record?.services ?? {}).map(([service, entry]) => ({ service, ...entry }));
  const result = await stopServices({ started, deps, verifyPorts: () => verifyPorts(derived) });
  rmSync(pidFilePath(logDir), { force: true });
  const payload = {
    action: 'stop',
    stackId: derived.stackId,
    killed: result.killed.map((k) => ({ service: k.service, pid: k.pid, alreadyGone: Boolean(k.alreadyGone), exitCode: k.exitCode ?? null })),
    residual: result.residual,
    pidFileExists: existsSync(pidFilePath(logDir)),
  };
  if (args.json) console.log(JSON.stringify(payload, null, 2));
  else {
    for (const row of payload.killed) {
      console.log(`  stop ${row.service.padEnd(8)} pid=${String(row.pid ?? '-').padEnd(7)} ${row.alreadyGone ? 'already gone' : `tree exit=${row.exitCode ?? '-'}`}`);
    }
    console.log(
      `[launcher] residual listeners on our ports: ${payload.residual.length ? payload.residual.map((r) => `${r.port}(pid=${r.pid},${r.image ?? 'unknown'})`).join(' ') : 'none'}`,
    );
    console.log(`[launcher] pid file removed=${!payload.pidFileExists}`);
  }
  return result.residual.length === 0 && !existsSync(pidFilePath(logDir)) ? 0 : 1;
}

async function status({ args, derived, services, logDir }) {
  const record = readRecord(logDir);
  const probe = makeProbe();
  const rows = [];
  for (const [name, spec] of Object.entries(services)) {
    const saved = record?.services?.[name];
    const probeResult = await probe(name, spec);
    rows.push({
      step: name,
      pid: saved?.pid ?? null,
      alive: saved?.pid ? processAlive(saved.pid) : false,
      port: spec.port,
      listening: Boolean(probeResult.listening),
      httpStatus: probeResult.httpStatus ?? null,
      url: probeResult.url ?? null,
      state: probeResult.state,
      ready: Boolean(probeResult.ready),
    });
  }
  const foreign = await verifyPorts(derived);
  const ok = rows.every((row) => row.ready) && foreign.length === 0;
  if (args.json) {
    console.log(
      JSON.stringify({ action: 'status', stackId: derived.stackId, pidFileExists: existsSync(pidFilePath(logDir)), steps: rows, foreignListeners: foreign, ok }, null, 2),
    );
  } else {
    console.log(`[launcher] status ${derived.stackId}`);
    for (const row of rows) {
      console.log(
        `  ${row.step.padEnd(8)} pid=${String(row.pid ?? '-').padEnd(7)} alive=${row.alive} port=${String(row.port).padEnd(6)} listen=${row.listening} http=${row.httpStatus ?? '-'} ready=${row.ready}`,
      );
    }
    console.log(
      `[launcher] ports held by processes this launcher does not own: ${foreign.length ? foreign.map((f) => `${f.port}(pid=${f.pid},${f.image ?? 'unknown'})`).join(' ') : 'none'}`,
    );
    console.log(`[launcher] ${ok ? 'stack is up' : 'stack is not fully up'}`);
  }
  return ok ? 0 : 1;
}

/* ------------------------------------------------------------------ main */

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.help) {
    usage();
    return 0;
  }
  let derived;
  try {
    derived = deriveStack(normalizeStackArg(args.stack ?? process.env.XIHE_STACK_ID ?? DEFAULT_STACK_ID));
  } catch (error) {
    console.error(`[launcher] ERROR: ${error.message}`);
    return 2;
  }
  const installDir = resolve(args.install);
  const dataDir = resolve(args.data ?? join(installDir, '..', 'data'));
  const logDir = resolve(projectRoot, derived.logDir);
  const services = buildServices({ installDir, exes: args.exes, skip: args.skip, derived, dataDir, logDir });
  // 打包安装用的是 CP exe（没有 `classes/META-INF/build-info.properties`），
  // 所以这里解析出来通常是 `unknown/missing-build-info` —— 仍然注入空串并显式记录，
  // 而不是跳过（跳过会让「没有字段」和「值为空」两种状态混在一起）。
  // 待办：installer 组装 payload 时把 build-info 一起写进去，launcher 就能拿到真值。
  const buildCommit = resolveBuildCommit({ targetDir: join(installDir, 'cp') });
  for (const spec of Object.values(services)) {
    spec.derived = derived;
    spec.buildCommit = buildCommit;
  }
  if (args.action === 'start') {
    console.log(`[launcher] XIHE_BUILD_COMMIT=${buildCommit.value === '' ? '(空串)' : buildCommit.value} — ${describeBuildCommit(buildCommit)}`);
  }

  try {
    if (args.action === 'start') return await start({ args, derived, services, logDir });
    if (args.action === 'stop') return await stop({ args, derived, services, logDir });
    return await status({ args, derived, services, logDir });
  } catch (error) {
    console.error(`[launcher] ERROR: ${error instanceof Error ? error.message : String(error)}`);
    return 2;
  }
}

if (process.argv[1] && resolve(process.argv[1]) === resolve(scriptPath)) {
  main().then((code) => {
    process.exitCode = code;
  });
}

// Manifest, service table and process/probe helpers live in launcher-supervisor.mjs;
// re-exported here so `./launcher.mjs` stays the single import surface for callers.
export {
  MANIFEST, buildServiceEnv, buildServices, makeProbe, parseNetstatListeners, planPhases,
} from './launcher-supervisor.mjs';
