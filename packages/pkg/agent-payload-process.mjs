/**
 * Process plumbing for the Agent payload build: elapsed-time logs, tree kill, the
 * file-redirected command runner (never a pipe), log tails and the failure report.
 * Split out of build-agent-payload.mjs to stay under the 500-line product budget.
 */
import { spawn, spawnSync } from 'node:child_process';
import { closeSync, mkdirSync, openSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname } from 'node:path';
import { IS_WINDOWS } from './agent-payload-spec.mjs';

/* --------------------------------------------------------------- plumbing */

const startedAt = Date.now();

export function log(message) {
  const elapsed = ((Date.now() - startedAt) / 1000).toFixed(1).padStart(6);
  process.stderr.write(`[+${elapsed}s] ${message}\n`);
}

export function byteSizeToMiB(bytes) {
  return Math.round((bytes / (1024 * 1024)) * 100) / 100;
}

function killTree(pid) {
  if (IS_WINDOWS) {
    // Windows has no process-group signal here; taskkill /T is the tree kill the repo uses.
    const res = spawnSync('taskkill', ['/PID', String(pid), '/T', '/F'], { stdio: 'ignore' });
    if (res.error) log(`warning: taskkill failed for pid ${pid}: ${res.error.message}`);
    return;
  }
  try {
    process.kill(-pid, 'SIGKILL');
  } catch (error) {
    log(`warning: SIGKILL group ${pid} failed: ${error.message}`);
    try {
      process.kill(pid, 'SIGKILL');
    } catch (inner) {
      log(`warning: SIGKILL ${pid} failed too: ${inner.message}`);
    }
  }
}

/**
 * Run one external command with **file-redirected** stdio (never a pipe — a packaged Python build
 * writes megabytes and a full pipe blocks it), a hard timeout, and a tree kill on timeout.
 * Returns { code, elapsedMs, logPath }.
 */
export function runLogged({ label, cmd, args, cwd, env, logPath, timeoutMs }) {
  mkdirSync(dirname(logPath), { recursive: true });
  const fd = openSync(logPath, 'w');
  const header = [
    `# label:  ${label}`,
    `# cmd:    ${cmd} ${args.join(' ')}`,
    `# cwd:    ${cwd}`,
    `# start:  ${new Date().toISOString()}`,
    '# ---- output ----',
    '',
  ].join('\n');
  writeFileSync(fd, header);

  const t0 = Date.now();
  log(`${label}: ${cmd} ${args.join(' ')}`);
  log(`${label}: log -> ${logPath}`);

  return new Promise((resolvePromise, rejectPromise) => {
    let child;
    try {
      child = spawn(cmd, args, {
        cwd,
        env,
        stdio: ['ignore', fd, fd],
        windowsHide: true,
      });
    } catch (error) {
      closeSync(fd);
      rejectPromise(new Error(`${label}: spawn failed: ${error.message}\n  log: ${logPath}`));
      return;
    }

    let timedOut = false;
    const timer = setTimeout(() => {
      timedOut = true;
      log(`${label}: TIMEOUT after ${timeoutMs} ms — killing pid ${child.pid} (tree)`);
      if (child.pid) killTree(child.pid);
    }, timeoutMs);

    child.on('error', (error) => {
      clearTimeout(timer);
      closeSync(fd);
      rejectPromise(new Error(`${label}: spawn error: ${error.message}\n  log: ${logPath}`));
    });

    child.on('close', (code, signal) => {
      clearTimeout(timer);
      const elapsedMs = Date.now() - t0;
      const footer = [
        '',
        '# ---- end ----',
        `# exit:   ${code}${signal ? ` (signal ${signal})` : ''}${timedOut ? ' TIMEOUT' : ''}`,
        `# elapsed_ms: ${elapsedMs}`,
      ].join('\n');
      try {
        writeFileSync(fd, `${footer}\n`);
        closeSync(fd);
      } catch {
        // fd may already be closed when 'error' fired; the log content is what matters.
      }
      resolvePromise({ code: code ?? -1, signal, timedOut, elapsedMs, logPath });
    });
  });
}

export function tailLines(file, count) {
  try {
    const text = readFileSync(file, 'utf8');
    const lines = text.split('\n').filter((line) => line.length > 0);
    return lines.slice(-count);
  } catch (error) {
    return [`<unreadable log ${file}: ${error.message}>`];
  }
}

export function fail(detail, logPath) {
  const payload = {
    ok: false,
    error: detail,
    log: logPath ?? null,
    hint: logPath ? `tail: ${tailLines(logPath, 25).join('\n')}` : undefined,
    elapsedMs: Date.now() - startedAt,
  };
  process.stderr.write(`\nFAILED: ${detail}\n`);
  if (logPath) {
    process.stderr.write(`--- last 25 lines of ${logPath} ---\n`);
    process.stderr.write(`${tailLines(logPath, 25).join('\n')}\n`);
  }
  process.stdout.write(`${JSON.stringify(payload, null, 2)}\n`);
  process.exit(1);
}
