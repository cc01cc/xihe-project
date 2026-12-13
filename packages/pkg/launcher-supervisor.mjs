/**
 * Install-relative service manifest, per-service env, phase planning, readiness
 * probes, listener/pid inspection, supervisor deps and the launcher pid record.
 * Split out of launcher.mjs to keep the CLI entry under the 500-line product
 * budget; launcher.mjs re-exports the public helpers unchanged.
 */
import { spawn, spawnSync } from 'node:child_process';
import { closeSync, existsSync, mkdirSync, openSync, readFileSync, writeFileSync } from 'node:fs';
import { get as httpGet } from 'node:http';
import { connect } from 'node:net';
import { dirname, isAbsolute, join, resolve } from 'node:path';
import { DEFAULT_TIMEOUTS, sanitizeNoProxyEnv } from '../../packages/xhkit/src/lib/service-supervisor.mts';
import { stackEnvDefaults } from '../../packages/xhkit/src/lib/stack-ports.mts';
import { buildCommitEnv } from '../../packages/xhkit/src/lib/build-commit-env.mts';

const isWindows = process.platform === 'win32';

/**
 * Install-relative manifest. `{port}`/`{pgData}`/`{dataDir}` are substituted at build time.
 * `health` picks the gate: 'tcp' or 'http' (+ `path`, `okStatus`).
 */
export const MANIFEST = Object.freeze({
  pg: {
    exe: join('pgsql', 'bin', 'postgres.exe'),
    args: ['-D', '{pgData}', '-p', '{pgPort}'],
    health: 'tcp',
    portKey: 'postgres',
  },
  cp: {
    exe: join('cp', 'xihe-control-plane.exe'),
    args: [],
    health: 'http',
    path: '/actuator/health',
    okStatus: 200,
    portKey: 'cp',
  },
  agent: {
    exe: join('agent', 'xihe-agent-onedir.exe'),
    args: [],
    health: 'http',
    path: '/internal/v1/agent/health',
    okStatus: 200,
    portKey: 'agent',
  },
  runtime: {
    exe: join('runtime', 'xihe-runtime.exe'),
    args: [],
    health: 'http',
    path: '/health',
    okStatus: 200,
    portKey: 'runtime',
  },
  // The SPA is served by the CP (same origin), so there is no UI process; the phase only gates
  // that the CP actually answers `/` (a CP with a broken static mapping breaks the
  // "double click -> browser" promise).
  ui: {
    sameOrigin: 'cp',
    health: 'http',
    path: '/',
    okStatus: 200,
    portKey: 'cp',
  },
});

const PHASE_HINTS = {
  pg: 'PostgreSQL 未监听：确认 --data 指向已初始化的数据目录（首启 initdb 属 M1/M2-1 之后），并查看 pg.err.log；注意不要用 `postgres --single` 判断（SQL 错误也 exit 0）',
  cp: 'CP 未通过 /actuator/health：最常见原因是 PG 未就绪或 Flyway 失败（看 cp.err.log 的迁移报错）；确认 --install 下的 cp/ 与 agent/ 布局，或先手工跑一次 CP 看真实报错',
  agent: 'Agent 未通过 /internal/v1/agent/health：确认 CP 已在 200（本 launcher 已先等 CP），再看 agent.err.log；若日志出现 `Invalid port \':1]\'` 则 NO_PROXY 含 [::1]（本 launcher 已清洗，说明有别的层注入）',
  runtime: 'Runtime 未通过 /health：查看 runtime.err.log；确认 XIHE_RUNTIME_STATE_DIR 可写',
  ui: 'CP 未返回 `/`：静态伺服可能未启用/未打包 dist，检查 CP 的 cp.ui.dist-dir 配置',
};

/* -------------------------------------------------------------- services */

function exePathFor(name, { installDir, exes }) {
  if (exes[name]) return isAbsolute(exes[name]) ? exes[name] : resolve(installDir, exes[name]);
  const entry = MANIFEST[name];
  if (!entry?.exe) return null;
  return resolve(installDir, entry.exe);
}

/**
 * Build the service table the supervisor drives. Exported so the smoke test and future
 * installer tooling share one definition instead of re-deriving paths.
 */
export function buildServices({ installDir, exes = {}, skip = [], derived, dataDir, logDir }) {
  const services = {};
  for (const [name, entry] of Object.entries(MANIFEST)) {
    if (skip.includes(name)) continue;
    const port = derived.ports[entry.portKey];
    if (entry.sameOrigin) {
      services[name] = {
        name,
        sameOrigin: entry.sameOrigin,
        // Gated but never spawned: the SPA is served by the CP, so there is no UI process to
        // start — the phase exists to prove the CP really answers `/`.
        spawn: false,
        port,
        url: `http://127.0.0.1:${port}${entry.path}`,
        health: entry.health,
        okStatus: entry.okStatus,
      };
      continue;
    }
    const exe = exePathFor(name, { installDir, exes });
    const pgData = join(dataDir, 'pg');
    const args = (entry.args ?? []).map((arg) =>
      String(arg)
        .replaceAll('{pgData}', pgData)
        .replaceAll('{dataDir}', dataDir)
        .replaceAll('{pgPort}', String(derived.ports.postgres)),
    );
    services[name] = {
      name,
      exe,
      args,
      cwd: dirname(exe),
      port,
      url: `http://127.0.0.1:${port}${entry.path ?? ''}`,
      health: entry.health,
      okStatus: entry.okStatus,
      pgData: name === 'pg' ? pgData : undefined,
      logPaths: { out: join(logDir, `${name}.out.log`), err: join(logDir, `${name}.err.log`) },
    };
  }
  return services;
}

/**
 * Environment for one service. Mirrors `packages/xhkit/src/stack-run.mts`:
 * stack defaults only fill what the caller did not set, and NO_PROXY is scrubbed for the
 * Agent (bracketed `[::1]` breaks httpx URLPatterns — see sanitizeNoProxyEnv).
 */
export function buildServiceEnv(name, { derived, baseEnv = process.env, buildCommit = null }) {
  const env = { ...baseEnv, ...stackEnvDefaults(derived, baseEnv), XIHE_STACK_ID: derived.stackId };
  env.XIHE_ENV ??= 'prod';
  // 与 dev-stack 同一口径 —— 只注入 env，项目侧仍只读 env（env-first）。
  // 传 `buildCommit` 时**总是**写一个键（缺失即空串），这样三个服务的读取行为一致；
  // 不传则保持原样（既有调用方/单测不受影响）。
  if (buildCommit) Object.assign(env, buildCommitEnv(buildCommit));
  return name === 'agent' ? sanitizeNoProxyEnv(env) : env;
}

export function planPhases({ services, timeouts = {}, pollMs, skip = [] }) {
  const budget = {
    pg: timeouts.pg ?? DEFAULT_TIMEOUTS.pgMs,
    cp: timeouts.cp ?? DEFAULT_TIMEOUTS.cpMs,
    agent: timeouts.agent ?? DEFAULT_TIMEOUTS.agentMs,
    runtime: timeouts.runtime ?? DEFAULT_TIMEOUTS.runtimeMs,
    ui: timeouts.ui ?? DEFAULT_TIMEOUTS.uiMs,
  };
  const phases = [];
  for (const name of ['pg', 'cp', 'agent', 'runtime', 'ui']) {
    if (skip.includes(name) || !services[name]) continue;
    phases.push({
      name,
      services: [name],
      timeoutMs: budget[name],
      pollMs,
      failureHint: () => PHASE_HINTS[name],
    });
  }
  return phases;
}

/* ---------------------------------------------------------------- probes */

function tcpProbe(port, timeoutMs = 1500) {
  return new Promise((done) => {
    const socket = connect({ host: '127.0.0.1', port });
    const finish = (result) => {
      socket.removeAllListeners();
      socket.destroy();
      done(result);
    };
    socket.setTimeout(timeoutMs);
    socket.once('connect', () => finish({ listening: true, state: 'tcp accept' }));
    socket.once('timeout', () => finish({ listening: false, state: `tcp timeout ${timeoutMs}ms` }));
    socket.once('error', (error) => finish({ listening: false, state: `tcp ${error.code ?? error.message}` }));
  });
}

function httpProbe(url, okStatus, timeoutMs = 2000) {
  return new Promise((done) => {
    const request = httpGet(url, { timeout: timeoutMs }, (response) => {
      response.resume();
      const status = response.statusCode ?? 0;
      done({
        listening: true,
        httpStatus: status,
        ready: okStatus === undefined ? status < 500 : status === okStatus,
        state: `HTTP ${status}`,
      });
    });
    request.once('timeout', () => {
      request.destroy();
      done({ listening: false, state: `http timeout ${timeoutMs}ms` });
    });
    request.once('error', (error) => done({ listening: false, state: `http ${error.code ?? error.message}` }));
  });
}

export function makeProbe({ timeoutMs = 2000 } = {}) {
  return async (name, spec) => {
    if (!spec) return { ready: false, state: 'no manifest entry' };
    if (spec.health === 'tcp') {
      const result = await tcpProbe(spec.port, timeoutMs);
      return { ...result, ready: Boolean(result.listening), url: `tcp://127.0.0.1:${spec.port}` };
    }
    const result = await httpProbe(spec.url, spec.okStatus, timeoutMs);
    return { ...result, url: spec.url };
  };
}

/* ------------------------------------------------------- listeners/pids */

/** `netstat -ano` → [{pid, local}] for TCP LISTENING rows (no PowerShell dependency). */
export function parseNetstatListeners(output) {
  const rows = [];
  for (const line of String(output).split(/\r?\n/)) {
    const parts = line.trim().split(/\s+/);
    if (parts.length < 5 || parts[0].toUpperCase() !== 'TCP') continue;
    if (!/LISTENING/i.test(parts[parts.length - 2])) continue;
    const pid = Number(parts[parts.length - 1]);
    if (Number.isInteger(pid) && pid > 0) rows.push({ local: parts[1], pid });
  }
  return rows;
}

function listenerPort(row) {
  const match = /:(\d+)$/.exec(row.local);
  return match ? Number(match[1]) : null;
}

export function listListeners(ports) {
  if (!isWindows) return [];
  const result = spawnSync('netstat', ['-ano', '-p', 'tcp'], { encoding: 'utf8', windowsHide: true });
  const rows = parseNetstatListeners(result.stdout ?? '');
  const wanted = new Set(ports);
  return rows.filter((row) => wanted.has(listenerPort(row))).map((row) => ({ ...row, port: listenerPort(row) }));
}

export function imageName(pid) {
  const result = spawnSync('tasklist', ['/FI', `PID eq ${pid}`, '/FO', 'CSV', '/NH'], {
    encoding: 'utf8',
    windowsHide: true,
  });
  const match = /^"([^"]+)"/.exec((result.stdout ?? '').trim());
  return match ? match[1] : null;
}

export function processAlive(pid) {
  if (!isWindows || !pid) return false;
  const result = spawnSync('tasklist', ['/FI', `PID eq ${pid}`, '/FO', 'CSV', '/NH'], {
    encoding: 'utf8',
    windowsHide: true,
  });
  return (result.stdout ?? '').includes(String(pid));
}

function killTree(pid) {
  if (!isWindows) {
    try {
      process.kill(-pid, 'SIGTERM');
      return { ok: true, exitCode: 0 };
    } catch {
      try {
        process.kill(pid, 'SIGTERM');
        return { ok: true, exitCode: 0 };
      } catch (error) {
        return { ok: false, exitCode: null, error: error.message };
      }
    }
  }
  const result = spawnSync('taskkill', ['/PID', String(pid), '/T', '/F'], { encoding: 'utf8', windowsHide: true });
  return { ok: result.status === 0, exitCode: result.status };
}

/* ----------------------------------------------------------------- deps */

export function makeDeps({ logDir, console_ = console }) {
  const launcherLog = join(logDir, 'launcher.log');
  const appendLog = (line) => {
    try {
      writeFileSync(launcherLog, `${line}\n`, { encoding: 'utf8', flag: 'a' });
    } catch {
      /* logging must never break the launcher */
    }
  };
  const log = (line) => {
    appendLog(line);
    console_.log(line);
  };
  const logProbe = (entry) => {
    // Every probe lands in launcher.log (the "one minute of nothing" post-mortem depends on
    // this); the console only sees state changes so a 240 s wait does not flood the terminal.
    appendLog(
      `probe at=${entry.at} step=${entry.phase} service=${entry.service} attempt=${entry.attempt}` +
        ` url=${entry.url ?? '-'} http=${entry.httpStatus ?? '-'} listen=${entry.listening ?? '-'}` +
        ` state=${JSON.stringify(entry.state)} elapsed=${(entry.elapsedMs / 1000).toFixed(2)}s`,
    );
  };
  logProbe.console = (line) => {
    appendLog(line);
    console_.log(line);
  };
  return {
    log,
    logProbe,
    now: () => Date.now(),
    sleep: (ms) => new Promise((done) => setTimeout(done, ms)),
    probe: makeProbe(),
    isServiceRunning: (_name, spec) => Boolean(spec?.pid) && processAlive(spec.pid),
    killTree: async (record) => killTree(record.pid),
    async spawnService(name, spec) {
      mkdirSync(logDir, { recursive: true });
      if (!existsSync(spec.exe)) throw new Error(`executable not found: ${spec.exe} (install dir / --exe ${name}=...)`);
      if (spec.pgData && !existsSync(join(spec.pgData, 'PG_VERSION'))) {
        throw new Error(`PostgreSQL data directory is not initialized: ${spec.pgData} (initdb belongs to first-run, not this slice)`);
      }
      const outFd = openSync(spec.logPaths.out, 'a');
      const errFd = openSync(spec.logPaths.err, 'a');
      const env = buildServiceEnv(name, { derived: spec.derived, baseEnv: process.env, buildCommit: spec.buildCommit ?? null });
      const child = spawn(spec.exe, spec.args, {
        cwd: spec.cwd,
        env,
        stdio: ['ignore', outFd, errFd],
        detached: true,
        windowsHide: true,
      });
      closeSync(outFd);
      closeSync(errFd);
      child.unref();
      return { pid: child.pid ?? null };
    },
  };
}

/* ------------------------------------------------------------- pid file */

export function pidFilePath(logDir) {
  return join(logDir, 'launcher-pids.json');
}

export function readRecord(logDir) {
  const path = pidFilePath(logDir);
  if (!existsSync(path)) return null;
  try {
    return JSON.parse(readFileSync(path, 'utf8'));
  } catch {
    return null;
  }
}

export function writeRecord(logDir, record) {
  mkdirSync(logDir, { recursive: true });
  writeFileSync(pidFilePath(logDir), `${JSON.stringify(record, null, 2)}\n`, 'utf8');
}
