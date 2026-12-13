/**
 * Shared guards for the CP test runner: the build-target lock (one writer per target
 * directory), foreign-Maven / fork-conflict classification, and the baseline classifier.
 * Split out of cp-test-run.mts to keep both files under the 500-line product budget;
 * cp-test-run.mts imports the same helpers it used to declare locally.
 */
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  isLockStale,
  readLockHolder,
  releaseLock,
  sweepStaleLock,
  tryCreateLock,
} from './lib/file-lock.mts';
import { pidIsAlive } from '../../xihe-cli/token-store.mts';
import { mavenTargetDirArg } from './lib/cp-build-info.mts';

export const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
export const PACKAGE_DIR = path.join(ROOT, 'packages', 'control-plane');
export const LOCK_FILENAME = '.cp-test.lock';
export const DEFAULT_LOCK_STALE_MS = 12 * 60 * 60 * 1000;
export const ENFORCE_RESIDUE = '--enforce-residue';
export const NO_CLEAN_RESIDUE = '--no-clean-residue';
export const NO_LOCK = '--no-lock';
export const DRY_RUN = '--dry-run';
export const SELFTEST = '--selftest';

export const defaultLog = (...args) => console.log(...args);

export function resolveTargetDir(args, packageDir = PACKAGE_DIR) {
  const explicit = flagValue(args, '-Dxihe.target.dir=');
  if (explicit) {
    return { targetDir: path.resolve(packageDir, mavenTargetDirArg(explicit)), source: 'target-dir' };
  }
  const suffix = flagValue(args, '-Dxihe.build.suffix=');
  if (suffix) {
    return { targetDir: path.resolve(packageDir, `target${suffix}`), source: 'suffix' };
  }
  return { targetDir: path.join(packageDir, 'target'), source: 'default' };
}

function flagValue(args, prefix) {
  for (const arg of args) {
    const text = String(arg);
    if (!text.startsWith(prefix)) continue;
    const value = text
      .slice(prefix.length)
      .trim()
      .replace(/^"(.*)"$/, '$1');
    if (value) return value;
  }
  return null;
}

export function lockPathFor(targetDir) {
  return path.join(targetDir, LOCK_FILENAME);
}

export function acquireTestLock({
  targetDir,
  argv0 = process.argv[1] ?? 'cp-test-run',
  runId = null,
  now = Date.now,
  fsImpl = fs,
  alive = pidIsAlive,
  staleMs = DEFAULT_LOCK_STALE_MS,
  log = defaultLog,
} = {}) {
  const lockAbs = lockPathFor(targetDir);
  const payload = () => ({
    pid: process.pid,
    startedAt: new Date(now()).toISOString(),
    targetDir: path.resolve(targetDir),
    argv0,
    runId,
  });
  let created = tryCreateLock(lockAbs, { fsImpl, payload: payload() });
  if (created.kind === 'acquired') {
    return { kind: 'acquired', path: lockAbs, release: () => releaseLock(lockAbs, { fsImpl }) };
  }
  if (created.kind === 'unusable') return created;
  const holder = readLockHolder(lockAbs, { fsImpl, now });
  if (!isLockStale(holder, { staleMs, alive })) {
    return { kind: 'held', path: lockAbs, holder };
  }
  const sweep = sweepStaleLock(lockAbs, { fsImpl, staleMs, alive, now });
  log(
    `[cp-test-run] 清理过期锁${sweep.swept ? `（已改名保留现场 → ${sweep.parkedTo ?? '删除'}）` : `（清理失败：${sweep.error ?? 'unknown'}）`}`,
  );
  created = tryCreateLock(lockAbs, { fsImpl, payload: payload() });
  if (created.kind === 'acquired') {
    return { kind: 'acquired', path: lockAbs, release: () => releaseLock(lockAbs, { fsImpl }) };
  }
  if (created.kind === 'unusable') return created;
  return { kind: 'held', path: lockAbs, holder: readLockHolder(lockAbs, { fsImpl, now }) };
}

export function normalizePath(value) {
  return String(value ?? '')
    .replace(/[\\/]+/g, '/')
    .replace(/\/+$/, '')
    .toLowerCase();
}

export function looksLikeMaven(commandLine) {
  const cmd = String(commandLine ?? '');
  if (!cmd) return false;
  return (
    /(^|[\s"'=])mvn(\.cmd|\.bat|\.ps1)?(\s|$)/i.test(cmd) ||
    /surefirebooter|maven-surefire|org\.codehaus\.plexus\.classworlds/i.test(cmd) ||
    /-Dmaven\.|org\.apache\.maven/i.test(cmd)
  );
}

export function declaredTargetDir(commandLine, packageDir = PACKAGE_DIR) {
  const cmd = String(commandLine ?? '');
  const explicit = cmd.match(/-Dxihe\.target\.dir=(?:"([^"]+)"|([^\s"';]+))/);
  if (explicit) {
    try {
      return path.resolve(packageDir, mavenTargetDirArg(explicit[1] ?? explicit[2]));
    } catch {
      return null;
    }
  }
  const fromClasspath = cmd.match(/packages[\\/]control-plane[\\/](target[^\\/;"'\s:]*)/i);
  if (fromClasspath) return path.resolve(packageDir, fromClasspath[1]);
  return null;
}

export function findForeignMaven(
  entries,
  { targetDir, packageDir = PACKAGE_DIR, selfPids = new Set() } = {},
) {
  const wanted = normalizePath(targetDir);
  const inPackage = normalizePath(packageDir);
  const defaultTarget = normalizePath(path.join(packageDir, 'target'));
  const hits = [];
  for (const entry of entries ?? []) {
    const pid = Number(entry?.pid);
    if (!Number.isInteger(pid) || pid <= 0 || selfPids.has(pid)) continue;
    const commandLine = String(entry?.commandLine ?? '');
    if (!looksLikeMaven(commandLine)) continue;
    const normalizedCmd = normalizePath(commandLine);
    const declared = declaredTargetDir(commandLine, packageDir);
    if (declared) {
      if (normalizePath(declared) === wanted) {
        hits.push({ pid, commandLine, targetDir: declared, reason: 'explicit' });
      }
      continue;
    }
    const mentionsThisPackage =
      normalizedCmd.includes(inPackage) || normalizedCmd.includes('packages/control-plane');
    const mentionsOtherModule = /packages\/(?!control-plane)/.test(normalizedCmd);
    if (!mentionsThisPackage && mentionsOtherModule) continue;
    const reason = mentionsThisPackage ? 'unknown-default' : 'unknown-bare';
    if (wanted === defaultTarget) {
      hits.push({ pid, commandLine, targetDir: path.join(packageDir, 'target'), reason });
    } else {
      hits.push({
        pid,
        commandLine,
        targetDir: null,
        reason: 'unknown-other-tree',
        advisory: true,
      });
    }
  }
  return hits;
}

export function selfProcessIds(table, pid = process.pid, maxDepth = 8) {
  const ids = new Set([Number(pid)]);
  let current = Number(pid);
  for (let depth = 0; depth < maxDepth; depth += 1) {
    const info = (table ?? []).find((row) => Number(row?.pid) === current);
    const parent = Number(info?.parentPid ?? 0);
    if (!Number.isInteger(parent) || parent <= 0 || ids.has(parent)) break;
    ids.add(parent);
    current = parent;
  }
  return ids;
}

export function classifyForkConflict({
  targetDir,
  since,
  fsImpl = fs,
  packageDir: _packageDir = PACKAGE_DIR,
} = {}) {
  const reports = path.join(targetDir, 'surefire-reports');
  const evidence = [];
  let names = [];
  try {
    names = fsImpl.readdirSync(reports);
  } catch {
    return {
      conflict: false,
      evidence,
      note: '本轮没有 surefire-reports（构建在 fork 前就失败了）',
    };
  }
  for (const name of names) {
    const file = path.join(reports, name);
    let stat;
    try {
      stat = fsImpl.statSync(file);
    } catch {
      continue;
    }
    if (!stat.isFile() || stat.mtimeMs + 2000 < since) continue;
    let content = '';
    try {
      content = fsImpl.readFileSync(file, 'utf8');
    } catch {
      continue;
    }
    if (/\.dumpstream$/i.test(name)) {
      const offending = content.match(/.*(has different root|absolute paths in classpath).*/i);
      if (offending) {
        evidence.push({
          file,
          reason: 'dumpstream：fork 期 classpath 指向被替换的 target',
          detail: offending[0].trim().slice(0, 200),
        });
      }
      continue;
    }
    if (!/\.txt$/i.test(name)) continue;
    const missing = content.match(/(?:NoClassDefFoundError|ClassNotFoundException):\s*([\w$./]+)/);
    if (!missing) continue;
    const className = missing[1].replace(/\//g, '.');
    const classFile = path.join(
      targetDir,
      'test-classes',
      `${className.replace(/\./g, '/')}.class`,
    );
    const present = [
      classFile,
      path.join(targetDir, 'classes', `${className.replace(/\./g, '/')}.class`),
    ].some((candidate) => {
      try {
        return fsImpl.existsSync(candidate);
      } catch {
        return false;
      }
    });
    if (present) {
      evidence.push({
        file,
        reason: '缺类但 .class 在盘：fork 期目录被换掉（不是真缺类）',
        detail: `${missing[0].trim()} | 在盘：${path.relative(targetDir, classFile)}`,
      });
    }
  }
  return { conflict: evidence.length > 0, evidence, note: null };
}

export const BASELINE_SCRIPT = 'check-cp-baseline.mts';

export function classifyBaseline({
  root = ROOT,
  targetDir,
  baselineFile = null,
  headTime = null,
  execPath = process.execPath,
  spawn = spawnSync,
  log = defaultLog,
} = {}) {
  const script = path.join(root, 'packages/xhkit/src/gates', BASELINE_SCRIPT);
  const reports = path.join(targetDir, 'surefire-reports');
  const argv = [script, '--reports', reports, '--json'];
  if (baselineFile) argv.push('--baseline', baselineFile);
  if (headTime) argv.push('--head-time', String(headTime));
  let result;
  try {
    result = spawn(execPath, argv, {
      cwd: root,
      stdio: ['ignore', 'pipe', 'inherit'],
      encoding: 'utf8',
    });
  } catch (error) {
    log(`[cp-baseline] 分类未运行（子进程启动失败：${error?.message ?? error}）⇒ 跳过读数，不影响退出码`);
    return { state: 'error' };
  }
  const code = result?.status;
  let payload = null;
  try {
    payload = JSON.parse(String(result?.stdout ?? '').trim());
  } catch {
    payload = null;
  }
  if (code !== 0 && code !== 1) {
    log(
      `[cp-baseline] 分类**不可判定**（exit ${code ?? 'n/a'}）：surefire 报告缺失或早于 HEAD ⇒` +
        ' 先确认 `mise run test:cp` 真跑了本轮，勿拿旧树判新树（不影响退出码）',
    );
    return { state: 'indeterminate', code: code ?? null };
  }
  if (!payload || !Array.isArray(payload.failures) || !Array.isArray(payload.newFailures)) {
    log('[cp-baseline] 分类**不可判定**：--json 输出解析失败 ⇒ 请手工跑 `mise run test:cp:baseline`');
    return { state: 'indeterminate', code: code ?? null };
  }
  const failures = payload.failures.length;
  const fresh = payload.newFailures.length;
  const baseline = failures - fresh;
  const expired = Array.isArray(payload.expired) ? payload.expired.length : 0;
  const green = Array.isArray(payload.greenEntries) ? payload.greenEntries.length : 0;
  log(
    `[cp-baseline] ${failures} 条失败中 基线 ${baseline} / 新红 ${fresh}` +
      `（exit ${code} 仅供人看，不改本任务退出码 · 过期条目 ${expired} · 已转绿待删 ${green} · ` +
      `判据日 ${payload.today ?? '?'}）`,
  );
  return { state: 'ok', failures, baseline, fresh };
}
