// [dev-stack] transport probes: ports, HTTP, child spawning, readiness and start-failure
// diagnostics. Reads `ctx` at call time only.

import { spawn } from 'node:child_process';
import { mkdirSync, openSync, closeSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import { dirname } from 'node:path';
import { serviceArgs } from '../lib/stack-cp-args.mts';
import { isOurWrapper } from '../lib/stack-identity.mts';
import { STACK_IDS } from '../lib/stack-ports.mts';
import { assertEnvValues } from '../lib/env.mts';
import { findChecksumMismatches } from '../lib/dev-stack-stale-db.mts';
import { ctx } from './context.mts';
import { ENDPOINTS, isWindows } from './context.mts';

export function sleep(ms) {
  return new Promise((done) => setTimeout(done, ms));
}

export function isPortListening(port, timeoutMs = 500) {
  return new Promise((done) => {
    const socket = net.connect({ host: '127.0.0.1', port });
    const finish = (value) => {
      socket.removeAllListeners();
      socket.destroy();
      done(value);
    };
    socket.setTimeout(timeoutMs);
    socket.once('connect', () => finish(true));
    socket.once('timeout', () => finish(false));
    socket.once('error', () => finish(false));
  });
}

export function httpStatus(url, timeoutMs = 1500) {
  return new Promise((done) => {
    const request = http.get(url, { timeout: timeoutMs }, (response) => {
      response.resume();
      done(response.statusCode ?? 0);
    });
    request.once('timeout', () => {
      request.destroy();
      done(null);
    });
    request.once('error', () => done(null));
  });
}

export function httpJson(url, timeoutMs = 3000) {
  return new Promise((done) => {
    const request = http.get(url, { timeout: timeoutMs }, (response) => {
      let body = '';
      response.setEncoding('utf8');
      response.on('data', (chunk) => {
        body += chunk;
        if (body.length > 2_000_000) request.destroy();
      });
      response.on('end', () => {
        if ((response.statusCode ?? 0) < 200 || (response.statusCode ?? 0) >= 300) {
          done(null);
          return;
        }
        try {
          done(JSON.parse(body));
        } catch {
          done(null);
        }
      });
    });
    request.once('timeout', () => {
      request.destroy();
      done(null);
    });
    request.once('error', () => done(null));
  });
}

export function processAlive(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return false;
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
}

export function looksLikeOurWrapper(pid) {
  return isOurWrapper(pid);
}

export async function waitForPortFree(port, timeoutMs = 5000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (!(await isPortListening(port))) return true;
    await sleep(250);
  }
  return !(await isPortListening(port));
}

export function writeJson(file, value) {
  mkdirSync(dirname(file), { recursive: true });
  const tmp = `${file}.${process.pid}.tmp`;
  writeFileSync(tmp, `${JSON.stringify(value, null, 2)}\n`, 'utf8');
  renameSync(tmp, file);
}

export function readJson(file) {
  try {
    return JSON.parse(readFileSync(file, 'utf8'));
  } catch {
    return null;
  }
}

export function spawnDetached(service, outPath, errPath, exitPath) {
  const childArgs = serviceArgs({ stackRun: ctx.stackRun, service, noRebuild: ctx.cpNoRebuild.active });
  const inner = `node "${ctx.stackRun}" ${childArgs.slice(1).join(' ')}`;
  if (isWindows) {
    const safeCwd = ctx.projectRoot.replace(/'/g, "''");
    if (exitPath) rmSync(exitPath, { force: true });
    const exitSuffix = exitPath ? ` & echo !ERRORLEVEL!> "${exitPath.replace(/'/g, "''")}"` : '';
    const cmdFlags = exitPath ? "'/v:on','/d','/s','/c'" : "'/d','/s','/c'";
    const script =
      `$p = Start-Process -FilePath 'cmd.exe' -ArgumentList ${cmdFlags},'${inner.replace(/'/g, "''")} 1> "${outPath.replace(/'/g, "''")}" 2> "${errPath.replace(/'/g, "''")}"${exitSuffix}' ` +
      `-WorkingDirectory '${safeCwd}' -WindowStyle Hidden -PassThru; $p.Id`;
    return new Promise((done) => {
      assertEnvValues(ctx.childEnv, 'spawn:powershell-launcher');
      const child = spawn('powershell.exe', ['-NoProfile', '-Command', script], {
        env: ctx.childEnv,
        stdio: ['ignore', 'pipe', 'pipe'],
        windowsHide: true,
      });
      let stdout = '';
      let stderr = '';
      child.stdout.on('data', (chunk) => {
        stdout += chunk;
      });
      child.stderr.on('data', (chunk) => {
        stderr += chunk;
      });
      child.once('error', () => done(null));
      child.once('exit', () => {
        const pid = Number(stdout.trim().split(/\r?\n/).pop());
        if (Number.isInteger(pid) && pid > 0) return done(pid);
        if (stderr.trim()) console.error(`[dev-stack] launcher stderr (${service}): ${stderr.trim()}`);
        done(null);
      });
    });
  }
  const outFd = openSync(outPath, 'a');
  const errFd = openSync(errPath, 'a');
  assertEnvValues(ctx.childEnv, 'spawn:' + service);
  const child = spawn(process.execPath, childArgs, {
    cwd: ctx.projectRoot,
    env: ctx.childEnv,
    detached: true,
    stdio: ['ignore', outFd, errFd],
    windowsHide: true,
  });
  child.unref();
  closeSync(outFd);
  closeSync(errFd);
  return Promise.resolve(child.pid ?? null);
}

export async function probeService(service, d = ctx.derived, p = ctx.ports) {
  const listening = await isPortListening(p[service]);
  if (!listening) return { service, port: p[service], listening, status: null, ready: false };
  const status = await httpStatus(`http://127.0.0.1:${p[service]}${ENDPOINTS[service]}`);
  const ready = status !== null && status < 500;
  return { service, port: p[service], listening, status, ready };
}

export async function waitReady(timeoutSeconds, servicesToWait, launchers = {}) {
  const deadline = Date.now() + timeoutSeconds * 1000;
  const state = {};
  while (Date.now() < deadline) {
    let allReady = true;
    for (const service of servicesToWait) {
      const result = await probeService(service);
      state[service] = result;
      if (result.ready) continue;
      allReady = false;
      const launcher = launchers[service];
      if (launcher?.pid && !processAlive(launcher.pid)) {
        return { ready: false, state, failure: await classifyStartFailure(service, launcher, result) };
      }
    }
    if (allReady) return { ready: true, state };
    if (!ctx.args.json) {
      const parts = servicesToWait.map((s) => `${s}=${state[s].ready ? 'ready' : state[s].listening ? 'http?' : 'port?'}`);
      console.log(`[dev-stack] waiting ${Math.round((deadline - Date.now()) / 1000)}s: ${parts.join(' ')}`);
    }
    await sleep(3000);
  }
  for (const service of servicesToWait) state[service] ??= await probeService(service);
  const ready = servicesToWait.every((s) => state[s].ready);
  const stuck = servicesToWait.filter((s) => !state[s].ready && launchers[s]?.pid && processAlive(launchers[s].pid));
  return {
    ready,
    state,
    failure: ready
      ? null
      : {
          reason: 'readiness-timeout',
          service: stuck[0] ?? null,
          stuckServices: stuck,
          exitCode: null,
          failFast: false,
          logLine: null,
        },
  };
}

const FAIL_FAST_LOG_PATTERN = /\[IDENTITY\][^\n]*result=fail-fast/u;

const LAUNCHER_LOG_TAIL_BYTES = 65536;

export const STALE_DB_SCAN_BYTES = 512 * 1024;

async function readLauncherExitCode(exitPath) {
  if (!exitPath) return null;
  for (let attempt = 0; attempt < 20; attempt += 1) {
    try {
      const raw = readFileSync(exitPath, 'utf8').trim();
      if (/^-?\d+$/u.test(raw)) return Number(raw);
    } catch {
    }
    await sleep(100);
  }
  return null;
}

export function readLogTail(file, maxBytes = LAUNCHER_LOG_TAIL_BYTES) {
  try {
    const buf = readFileSync(file);
    return (buf.length > maxBytes ? buf.subarray(buf.length - maxBytes) : buf).toString('utf8');
  } catch {
    return '';
  }
}

async function classifyStartFailure(service, launcher, probe) {
  const exitCode = await readLauncherExitCode(launcher.exitPath);
  const logText = readLogTail(launcher.outPath) + readLogTail(launcher.errPath);
  const match = logText.match(FAIL_FAST_LOG_PATTERN);
  const failFast = Boolean(match);
  const stale = findChecksumMismatches(readLogTail(launcher.outPath, STALE_DB_SCAN_BYTES));
  const reason = stale.versions.length
    ? 'stale-db'
    : exitCode !== null && exitCode !== 0
      ? 'launcher-exit-nonzero'
      : failFast
        ? 'launcher-fail-fast'
        : exitCode === 0
          ? 'launcher-exit-zero'
          : 'launcher-exit-unknown';
  return {
    reason,
    service,
    port: probe?.port ?? ctx.ports[service],
    exitCode,
    failFast,
    logLine: match ? (match[0] ?? '').slice(0, 200) : null,
    staleDb: stale.versions.length ? { versions: stale.versions } : null,
    logs: { out: launcher.outPath, err: launcher.errPath },
  };
}

export function describeStartFailure(failure) {
  if (!failure) return null;
  const { reason, service, port } = failure;
  const where = service ? `${service} (port ${port})` : 'the stack';
  if (reason === 'readiness-timeout') {
    const stuck = (failure.stuckServices ?? []).join(', ') || service || 'unknown';
    return `readiness timeout: ${stuck} never became ready, but ${stuck} launcher process is still alive — `
      + 'this is a slow start (compile/busy box), not a crash; raise --timeout if needed';
  }
  if (reason === 'stale-db') {
    const versions = (failure.staleDb?.versions ?? []).join(', ');
    return `${where} launcher exited with code ${failure.exitCode ?? '?'} before the port became ready; `
      + `Flyway reports Migration checksum mismatch for migration version ${versions} (dev DB predates the edit)`;
  }
  if (reason === 'launcher-exit-nonzero') {
    return `${where} launcher exited with code ${failure.exitCode} before the port became ready`
      + (failure.failFast ? `; log shows the fail-fast contract: ${failure.logLine}` : '');
  }
  if (reason === 'launcher-fail-fast') {
    return `${where} launcher exited 0 but the log shows the fail-fast contract: ${failure.logLine}`
      + ' (the process swallowed its own exit code)';
  }
  if (reason === 'launcher-exit-zero') {
    return `${where} launcher exited 0 before the port became ready (service stopped itself; check the log)`;
  }
  return `${where} launcher exited before the port became ready (exit code not captured on this platform)`;
}

export function nextStackSuggestion() {
  const candidates = STACK_IDS.filter((id) => id !== ctx.derived.stackId);
  return candidates.includes('stack-7') ? 'stack-7' : candidates[candidates.length - 1] ?? 'stack-7';
}
