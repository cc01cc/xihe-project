#!/usr/bin/env node
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import {
  isLockStale,
  readLockHolder,
  releaseLock,
  sweepStaleLock,
  tryCreateLock,
} from './lib/file-lock.mts';
import { processTable } from './lib/stack-identity.mts';
import { pidIsAlive } from '../../xihe-cli/token-store.mts';
import { parse } from './lib/kernel/index.mts';
import { mavenTargetDirArg } from './lib/cp-build-info.mts';

export const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
export const PACKAGE_DIR = path.join(ROOT, 'packages', 'control-plane');
export const LOCK_FILENAME = '.cp-test.lock';
export const DEFAULT_LOCK_STALE_MS = 12 * 60 * 60 * 1000;
const ENFORCE_RESIDUE = '--enforce-residue';
const NO_CLEAN_RESIDUE = '--no-clean-residue';
const NO_LOCK = '--no-lock';
const DRY_RUN = '--dry-run';
const SELFTEST = '--selftest';

const defaultLog = (...args) => console.log(...args);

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

export function main({ argv = process.argv.slice(2), deps = {} } = {}) {
  const {
    fsImpl = fs,
    spawn = spawnSync,
    now = Date.now,
    alive = pidIsAlive,
    table = processTable,
    log = defaultLog,
    platform = process.platform,
    packageDir = PACKAGE_DIR,
    env = process.env,
    execPath = process.execPath,
    root = ROOT,
  } = deps;

  const runnerFlags = argv.filter((arg) =>
    arg === ENFORCE_RESIDUE ||
    arg === NO_CLEAN_RESIDUE ||
    arg === NO_LOCK ||
    arg === DRY_RUN ||
    arg === SELFTEST);
  const runner = parse(runnerFlags, {
    booleans: ['enforce-residue', 'clean-residue', 'lock', 'dry-run', 'selftest'],
  }).values;
  if (runner.selftest === true) return runSelftest({ deps: { ...deps, log } });

  const startedAt = now();
  const enforceResidue = runner['enforce-residue'] === true;
  const cleanResidue = runner['clean-residue'] !== false;
  const noLock = runner.lock === false;
  const dryRun = runner['dry-run'] === true;
  const args = argv.filter((arg) => !runnerFlags.includes(arg));
  const mvn = platform === 'win32' ? 'mvn.cmd' : 'mvn';
  let mavenArgs;
  try {
    mavenArgs = args.map((arg) => {
      const text = String(arg);
      const prefix = '-Dxihe.target.dir=';
      if (!text.startsWith(prefix)) return arg;
      return prefix + mavenTargetDirArg(text.slice(prefix.length));
    });
  } catch (error) {
    log(`[cp-test-run] 非法 -Dxihe.target.dir：${error?.message ?? error}`);
    return 2;
  }

  const runId =
    env.XIHE_E2E_RUN_ID ??
    `cp-${new Date().toISOString().replace(/[-:]/g, '').replace('T', '-').slice(0, 15)}`;
  log(`[cp-test-run] XIHE_E2E_RUN_ID=${runId}（容器标签来源；用于残留归属）`);
  log(
    `[cp-test-run] 残留模式：${cleanResidue ? '清理本轮标签容器' : '只报告（--no-clean-residue）'}` +
      `，${enforceResidue ? 'enforce' : 'report-only'}`,
  );

  const { targetDir, source } = resolveTargetDir(mavenArgs, packageDir);
  log(`[cp-test-run] target 目录：${targetDir}（来源：${source}）`);

  let lock = null;
  const finish = (baseExit) => {
    const residue = reportResidue(runId, enforceResidue, {
      clean: cleanResidue,
      spawn,
      env,
      platform,
      log,
    });
    const residueFails =
      enforceResidue &&
      (residue.count > 0 || residue.unverifiable !== null || residue.cleanupFailure !== null);
    return residueFails ? 2 : baseExit;
  };
  try {
    if (noLock) {
      log('[cp-test-run] --no-lock：跳过单树锁与外来 mvn 探测（仅当你确认只有自己在跑）');
    } else {
      const acquired = acquireTestLock({
        targetDir,
        argv0: process.argv[1] ?? 'cp-test-run',
        runId,
        now,
        fsImpl,
        alive,
        log,
      });
      if (acquired.kind === 'held') {
        const holder = acquired.holder?.payload ?? {};
        log(
          `[cp-test-run] 拒绝并发：target 目录正被另一轮 test:cp 占住（pid ${acquired.holder?.pid ?? '?'}，`,
        );
        log(
          `  startedAt ${holder.startedAt ?? acquired.holder?.acquiredAt ?? '?'}，targetDir ${holder.targetDir ?? '?'}，argv0 ${holder.argv0 ?? '?'}）`,
        );
        log(`  锁文件：${acquired.path}；确认对方已结束后可删该文件，或加 --no-lock 自担并发风险`);
        return 3;
      }
      if (acquired.kind === 'unusable') {
        log(
          `[cp-test-run] WARN 无法创建单树锁（${acquired.reason}），降级为仅探测外来 mvn：${acquired.path}`,
        );
      } else {
        lock = acquired;
        log(`[cp-test-run] 单树锁：已取得 ${acquired.path}（pid ${process.pid}）`);
        const hits = probeForeignMaven({ targetDir, packageDir, table, log, fsImpl });
        const blocking = hits.filter((hit) => !hit.advisory);
        if (blocking.length > 0) {
          for (const hit of blocking) {
            log(`[cp-test-run] 拒绝并发：pid ${hit.pid} 正在写同一棵 target（${hit.reason}）`);
            log(`  ${hit.commandLine.slice(0, 240)}`);
          }
          log('[cp-test-run] 等它结束再跑；或改隔离目录（-Dxihe.target.dir=…）后重跑');
          return 3;
        }
        for (const hit of hits) {
          log(
            `[cp-test-run] WARN 有 mvn 在跑但其 target 无法判定（pid ${hit.pid}），本树是隔离目录 ⇒ 放行：${hit.commandLine.slice(0, 160)}`,
          );
        }
      }
    }

    if (dryRun) {
      log('[cp-test-run] --dry-run：只做目录解析 / 锁 / 探测，不启动 maven');
      return 0;
    }

    const maven = spawn(mvn, ['test', ...mavenArgs], {
      cwd: packageDir,
      stdio: 'inherit',
      shell: platform === 'win32',
      env: { ...env, XIHE_E2E_RUN_ID: runId },
    });
    if (maven.error) {
      console.error(`[cp-test-run] failed to launch Maven: ${maven.error.message}`);
      return 2;
    }
    if (maven.status !== 0) {
      const verdict = classifyForkConflict({
        targetDir,
        since: startedAt,
        fsImpl,
        packageDir,
      });
      if (verdict.conflict) {
        log('[cp-test-run] 判定：环境冲突（fork 期 target 被并发构建替换），不是测试失败');
        for (const item of verdict.evidence)
          log(`  证据 ${item.file}\n         ${item.reason}：${item.detail}`);
        log('[cp-test-run] ⇒ exit 4（按裁定不自动重跑；确认无并发后原样重跑即可）');
        log('[cp-baseline] 注：本轮已被判 exit 4（fork 期 target 漂移）——该判定与下面这行的用例账**分开记**');
        classifyBaseline({ root, targetDir, execPath, spawn, log });
        return finish(4);
      }
      if (verdict.note) log(`[cp-test-run] 分类：${verdict.note}`);
      classifyBaseline({ root, targetDir, execPath, spawn, log });
      return finish(maven.status ?? 1);
    }

    const guard = spawn(
      execPath,
      [
        path.join(root, 'packages/xhkit/src/gates/check-test-executed.mts'),
        '--since',
        String(startedAt),
        '--reports',
        path.join(targetDir, 'surefire-reports'),
      ],
      {
        cwd: packageDir,
        stdio: 'inherit',
      },
    );
    const guardStatus = guard.status ?? 1;

    classifyBaseline({ root, targetDir, execPath, spawn, log });
    return finish(guardStatus !== 0 ? guardStatus : 0);
  } finally {
    if (lock) lock.release();
  }
}

function probeForeignMaven({ targetDir, packageDir, table, log, fsImpl }) {
  void fsImpl;
  let entries = [];
  try {
    const raw = table();
    entries =
      raw instanceof Map
        ? [...raw.entries()].map(([pid, info]) => ({
            pid,
            commandLine: info?.commandLine ?? '',
            parentPid: info?.parentPid,
          }))
        : [...(raw ?? [])];
  } catch (error) {
    log(`[cp-test-run] WARN 无法读取进程表（${error?.message ?? error}），只靠单树锁互斥`);
    return [];
  }
  if (!entries.some((entry) => String(entry?.commandLine ?? '').trim())) {
    log('[cp-test-run] WARN 进程表为空（非 Windows 或探测不可用），只靠单树锁互斥');
  }
  return findForeignMaven(entries, { targetDir, packageDir, selfPids: selfProcessIds(entries) });
}

export function reportResidue(
  runId,
  enforce,
  {
    clean = false,
    spawn = spawnSync,
    env = process.env,
    platform = process.platform,
    log = defaultLog,
  } = {},
) {
  const families = [
    { label: 'xihe.cp.test.run-id', what: 'CP 测试容器(Testcontainers)' },
    { label: 'xihe.e2e.run-id', what: 'workspace 沙箱容器' },
  ];
  log(
    `[cp-test-run] 残留检查（${clean ? '清理' : '只报'}，run-id=${runId}，模式=${enforce ? 'enforce' : 'report-only'}）`,
  );
  let total = 0;
  let unverifiable = null;
  let cleanupFailure = null;
  let cleaned = 0;
  const docker = platform === 'win32' ? 'docker.exe' : 'docker';
  if (!runId || !/^[A-Za-z0-9][A-Za-z0-9_.-]*$/.test(runId)) {
    log('[cp-test-run] 残留检查：run id 缺失或非法 ⇒ 不查询、不删除（未知≠干净）');
    return {
      count: 0,
      unverifiable: 'run id 缺失或非法',
      cleanupFailure: null,
      cleaned: 0,
    };
  }
  for (const family of families) {
    const listed = listByLabel(`${family.label}=${runId}`, { spawn, env, docker });
    if (!listed.ok) {
      unverifiable = listed.error;
      log(`  WARN  ${family.label}（${family.what}）：无法查询 —— ${listed.error}`);
      continue;
    }
    total += listed.rows.length;
    log(
      `  ${listed.rows.length === 0 ? 'OK   ' : 'FOUND'} ${family.label}（${family.what}）：${listed.rows.length} 个`,
    );
    for (const row of listed.rows) log(`          ${row.raw}`);
    if (!clean || listed.rows.length === 0) continue;

    for (const row of listed.rows) {
      const conflict = labelConflict(row, family.label, runId);
      if (conflict) {
        cleanupFailure = conflict;
        log(`  WARN  ${conflict}`);
        continue;
      }
      if (!isSafeContainerName(row.name)) {
        cleanupFailure = `拒绝清理非法容器名：${JSON.stringify(row.name)}`;
        log(`  WARN  ${cleanupFailure}`);
        continue;
      }
      const removed = spawn(docker, ['rm', '-f', row.name], { encoding: 'utf8', env });
      if (removed.error) {
        cleanupFailure = removed.error.message;
        log(`  WARN  docker rm -f ${row.name} 启动失败：${cleanupFailure}`);
        continue;
      }
      if (removed.status !== 0) {
        cleanupFailure =
          (removed.stderr ?? '').trim().split('\n')[0] || `docker rm -f ${row.name} exit ${removed.status}`;
        log(`  WARN  清理 ${row.name} 失败：${cleanupFailure}`);
        continue;
      }
      cleaned += 1;
      log(`  CLEAN ${family.label} ${row.name}`);
    }

    const after = listByLabel(`${family.label}=${runId}`, { spawn, env, docker });
    if (!after.ok) {
      cleanupFailure = after.error;
      log(`  WARN  清理后无法复核 ${family.label}：${after.error}`);
      continue;
    }
    total += after.rows.length - listed.rows.length;
    if (after.rows.length > 0) {
      const remaining = `清理后仍有 ${after.rows.length} 个 ${family.label} 容器`;
      cleanupFailure = cleanupFailure ? `${cleanupFailure}；${remaining}` : remaining;
      log(`  WARN  ${cleanupFailure}`);
      for (const row of after.rows) log(`          ${row.raw}`);
    }
  }
  if (total > 0) {
    log(`[cp-test-run] 本轮标签容器：清理后仍剩 ${total} 个（已清 ${cleaned} 个）`);
  }
  if (unverifiable || cleanupFailure) {
    if (enforce) {
      log('[cp-test-run] --enforce-residue：残留**无法验证或清理失败** ⇒ exit 2（未知≠干净）');
    }
    return { count: total, unverifiable, cleanupFailure, cleaned };
  }
  if (enforce && total > 0) {
    log('[cp-test-run] --enforce-residue：本轮残留 ⇒ exit 2（默认 report-only 时不阻断）');
  }
  return { count: total, unverifiable: null, cleanupFailure: null, cleaned };
}

function listByLabel(filter, { spawn, env, docker }) {
  const result = spawn(
    docker,
    [
      'ps',
      '-a',
      '--filter',
      `label=${filter}`,
      '--format',
      '{{.Names}}\t{{.Image}}\t{{.Status}}\t{{.Labels}}',
    ],
    { encoding: 'utf8', env },
  );
  if (result.error) return { ok: false, error: result.error.message };
  if (result.status !== 0) {
    return {
      ok: false,
      error: (result.stderr ?? '').trim().split('\n')[0] || `exit ${result.status}`,
    };
  }
  const rows = (result.stdout ?? '')
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean)
    .map((raw) => {
      const [name = '', image = '', status = '', labelsText = ''] = raw.split('\t');
      const labels = {};
      for (const pair of labelsText.split(',')) {
        const split = pair.indexOf('=');
        if (split > 0) labels[pair.slice(0, split)] = pair.slice(split + 1);
      }
      return { raw, name, image, status, labels };
    });
  return { ok: true, rows };
}

function labelConflict(row, familyLabel, runId) {
  const otherLabel = familyLabel === 'xihe.cp.test.run-id' ? 'xihe.e2e.run-id' : 'xihe.cp.test.run-id';
  const otherValue = row.labels?.[otherLabel];
  if (otherValue && otherValue !== runId) {
    return `标签冲突：${row.name} 的 ${otherLabel}=${otherValue} 与本轮 run-id=${runId} 不同`;
  }
  return null;
}

function isSafeContainerName(name) {
  return typeof name === 'string' && /^[A-Za-z0-9][A-Za-z0-9_.-]*$/.test(name);
}

export function runSelftest({ deps = {} } = {}) {
  const log = deps.log ?? ((...args) => console.log(...args));
  const fsImpl = deps.fsImpl ?? fs;
  const now = 1_700_000_000_000;
  const tmpRoot = fsImpl.mkdtempSync(path.join(os.tmpdir(), 'cp-test-run-selftest-'));
  const pkg = path.join(tmpRoot, 'packages', 'control-plane');
  fsImpl.mkdirSync(pkg, { recursive: true });
  const cases = [];
  const check = (name, fn) => {
    try {
      fn();
      cases.push({ name, ok: true });
    } catch (error) {
      cases.push({ name, ok: false, error: error?.message ?? String(error) });
    }
  };
  const assert = (condition, message) => {
    if (!condition) throw new Error(message);
  };
  const silent = () => {};

  check('resolveTargetDir: 默认 -> <pkg>/target', () => {
    const got = resolveTargetDir([], pkg);
    assert(
      got.targetDir === path.join(pkg, 'target') && got.source === 'default',
      JSON.stringify(got),
    );
  });
  check('resolveTargetDir: -Dxihe.build.suffix 生效', () => {
    const got = resolveTargetDir(['-Dxihe.build.suffix=-race'], pkg);
    assert(
      got.targetDir === path.join(pkg, 'target-race') && got.source === 'suffix',
      JSON.stringify(got),
    );
  });
  check('resolveTargetDir: 显式绝对 -Dxihe.target.dir 优先', () => {
    const abs = path.join(tmpRoot, 'elsewhere', 'target');
    const got = resolveTargetDir([`-Dxihe.target.dir=${abs}`, '-Dxihe.build.suffix=-race'], pkg);
    assert(got.targetDir === abs && got.source === 'target-dir', JSON.stringify(got));
  });
  check('resolveTargetDir: 相对 -Dxihe.target.dir 按 pkg 解析', () => {
    const got = resolveTargetDir(['-Dxihe.target.dir=target-lane'], pkg);
    assert(got.targetDir === path.join(pkg, 'target-lane'), JSON.stringify(got));
  });

  const dirA = path.join(tmpRoot, 'tree-a');
  const dirB = path.join(tmpRoot, 'tree-b');
  fsImpl.mkdirSync(dirA, { recursive: true });
  fsImpl.mkdirSync(dirB, { recursive: true });
  check('锁：元数据含 targetDir/pid/startedAt/argv0，且落在该树的 target 目录内', () => {
    const lock = acquireTestLock({
      targetDir: dirA,
      argv0: 'node cp-test-run.mts',
      runId: 'r1',
      now: () => now,
      fsImpl,
      alive: () => true,
      log: silent,
    });
    assert(lock.kind === 'acquired', `expected acquired, got ${lock.kind}`);
    const body = JSON.parse(fsImpl.readFileSync(lock.path, 'utf8'));
    assert(path.basename(lock.path) === LOCK_FILENAME, 'lock filename');
    assert(path.dirname(lock.path) === dirA, 'lock must live inside the tree it locks');
    assert(body.pid === process.pid, 'pid');
    assert(typeof body.startedAt === 'string' && body.startedAt.endsWith('Z'), 'startedAt');
    assert(body.targetDir === path.resolve(dirA), 'targetDir');
    assert(body.argv0 === 'node cp-test-run.mts', 'argv0');
    assert(lock.release() === true, 'release returns true');
    assert(!fsImpl.existsSync(lock.path), 'release removes the lock');
  });
  check('锁：活持有者 ⇒ 拒绝（exit 3 路径），不覆盖对方锁', () => {
    const lock = acquireTestLock({
      targetDir: dirA,
      now: () => now,
      fsImpl,
      alive: () => true,
      log: silent,
    });
    assert(lock.kind === 'acquired', 'first acquire');
    const second = acquireTestLock({
      targetDir: dirA,
      now: () => now + 1000,
      fsImpl,
      alive: () => true,
      log: silent,
    });
    assert(second.kind === 'held', `expected held, got ${second.kind}`);
    assert(second.holder?.pid === process.pid, 'holder pid visible');
    lock.release();
  });
  check('锁：持有者 pid 已死 ⇒ 判过期并接管（改名留现场）', () => {
    const deadDir = path.join(tmpRoot, 'tree-dead');
    fsImpl.mkdirSync(deadDir, { recursive: true });
    const stalePath = lockPathFor(deadDir);
    fsImpl.writeFileSync(
      stalePath,
      `${JSON.stringify({ pid: 999999, startedAt: new Date(now).toISOString(), targetDir: deadDir })}\n`,
    );
    const acquired = acquireTestLock({
      targetDir: deadDir,
      now: () => now + 5000,
      fsImpl,
      alive: () => false,
      log: silent,
    });
    assert(acquired.kind === 'acquired', `expected acquired after sweep, got ${acquired.kind}`);
    const parked = fsImpl.readdirSync(deadDir).filter((name) => name.includes('.stale-'));
    assert(parked.length === 1, `expected one parked stale lock, got ${parked.length}`);
    acquired.release();
  });
  check('锁：不同 targetDir ⇒ 各自取锁、互不干扰（必须放行）', () => {
    const a = acquireTestLock({
      targetDir: dirA,
      now: () => now,
      fsImpl,
      alive: () => true,
      log: silent,
    });
    const b = acquireTestLock({
      targetDir: dirB,
      now: () => now,
      fsImpl,
      alive: () => true,
      log: silent,
    });
    assert(a.kind === 'acquired', `tree-a: ${a.kind}`);
    assert(b.kind === 'acquired', `tree-b: ${b.kind}`);
    a.release();
    b.release();
  });
  check('锁：非本进程写入的锁不会被 release 删掉（pid 守卫）', () => {
    const guardDir = path.join(tmpRoot, 'tree-guard');
    fsImpl.mkdirSync(guardDir, { recursive: true });
    const p = lockPathFor(guardDir);
    fsImpl.writeFileSync(p, `${JSON.stringify({ pid: 424242 })}\n`);
    assert(releaseLock(p, { fsImpl }) === false, 'must not delete a foreign lock');
    assert(fsImpl.existsSync(p), 'foreign lock still there');
  });

  const baseCmd = 'mvn.cmd test -Dxihe.target.dir=';
  check('探测：同显式 targetDir ⇒ 拦', () => {
    const entries = [
      { pid: 111, parentPid: 1, commandLine: `${baseCmd}${path.join(pkg, 'target')}` },
    ];
    const hits = findForeignMaven(entries, {
      targetDir: path.join(pkg, 'target'),
      packageDir: pkg,
    });
    assert(hits.length === 1 && !hits[0].advisory, JSON.stringify(hits));
  });
  check('探测：stack 的 per-sha targetDir ⇒ 放行（不得拦住起栈）', () => {
    const entries = [
      {
        pid: 222,
        parentPid: 1,
        commandLine: `${baseCmd}C:\\xihe-build\\cp\\stack-2\\1fc5d4b57eb1`,
      },
    ];
    const hits = findForeignMaven(entries, {
      targetDir: path.join(pkg, 'target'),
      packageDir: pkg,
    });
    assert(hits.length === 0, JSON.stringify(hits));
  });
  check('探测：裸 mvn（无 -D，事故那一路）且本树是默认 target ⇒ 拦', () => {
    const entries = [{ pid: 333, parentPid: 1, commandLine: 'mvn.cmd -B -o clean test-compile' }];
    const hits = findForeignMaven(entries, {
      targetDir: path.join(pkg, 'target'),
      packageDir: pkg,
    });
    assert(hits.length === 1 && hits[0].reason === 'unknown-bare', JSON.stringify(hits));
  });
  check('探测：提到别的模块（packages/runtime）的 mvn ⇒ 放行', () => {
    const entries = [
      { pid: 334, parentPid: 1, commandLine: 'mvn.cmd -f packages/runtime/pom.xml test' },
    ];
    const hits = findForeignMaven(entries, {
      targetDir: path.join(pkg, 'target'),
      packageDir: pkg,
    });
    assert(hits.length === 0, JSON.stringify(hits));
  });
  check('探测：无 -D 但本树是隔离目录 ⇒ 只告警不拦', () => {
    const entries = [{ pid: 444, parentPid: 1, commandLine: 'mvn.cmd -B -o clean test-compile' }];
    const hits = findForeignMaven(entries, {
      targetDir: path.join(pkg, 'target-lane'),
      packageDir: pkg,
    });
    assert(hits.length === 1 && hits[0].advisory === true, JSON.stringify(hits));
  });
  check('探测：surefire fork 的 classpath 也能还原 target 目录', () => {
    const cls = path.join(pkg, 'target', 'test-classes');
    const entries = [
      { pid: 555, parentPid: 1, commandLine: `java.exe -cp ${cls};x surefirebooter.jar` },
    ];
    const hits = findForeignMaven(entries, {
      targetDir: path.join(pkg, 'target'),
      packageDir: pkg,
    });
    assert(hits.length === 1, JSON.stringify(hits));
  });
  check('探测：自己的 pid 与祖先链豁免', () => {
    const entries = [
      {
        pid: process.pid,
        parentPid: 1,
        commandLine: `mvn.cmd test -Dxihe.target.dir=${path.join(pkg, 'target')}`,
      },
      { pid: 777, parentPid: process.pid, commandLine: 'node cp-test-run.mjs' },
    ];
    const hits = findForeignMaven(entries, {
      targetDir: path.join(pkg, 'target'),
      packageDir: pkg,
      selfPids: selfProcessIds(entries),
    });
    assert(hits.length === 0, JSON.stringify(hits));
  });

  const raceDir = path.join(tmpRoot, 'tree-race');
  const reports = path.join(raceDir, 'surefire-reports');
  fsImpl.mkdirSync(path.join(raceDir, 'test-classes', 'com', 'x'), { recursive: true });
  fsImpl.mkdirSync(reports, { recursive: true });
  fsImpl.writeFileSync(
    path.join(reports, '2026-11-21T13-04-37_523.dumpstream'),
    "Boot Manifest-JAR contains absolute paths in classpath 'C:\\p\\target\\test-classes'\n'other' has different root\n",
  );
  check('分类：本轮 dumpstream 命中 ⇒ conflict（exit 4 路径）', () => {
    const verdict = classifyForkConflict({
      targetDir: raceDir,
      since: now - 60_000,
      fsImpl,
      packageDir: pkg,
    });
    assert(verdict.conflict === true, JSON.stringify(verdict));
    assert(verdict.evidence[0].reason.includes('dumpstream'), verdict.evidence[0].reason);
  });
  check('分类：上一轮 dumpstream（mtime 早于 since）不算本轮证据', () => {
    const verdict = classifyForkConflict({
      targetDir: raceDir,
      since: Date.now() + 3_600_000,
      fsImpl,
      packageDir: pkg,
    });
    assert(verdict.conflict === false, JSON.stringify(verdict));
  });
  check('分类：缺类但 .class 在盘 ⇒ conflict；.class 不在盘 ⇒ 不误判', () => {
    fsImpl.writeFileSync(
      path.join(reports, 'com.x.RealT.txt'),
      'java.lang.NoClassDefFoundError: com/x/RealT\n',
    );
    fsImpl.writeFileSync(path.join(raceDir, 'test-classes', 'com', 'x', 'RealT.class'), 'x');
    fsImpl.writeFileSync(
      path.join(reports, 'com.x.MissingT.txt'),
      'java.lang.NoClassDefFoundError: com/x/MissingT\n',
    );
    const verdict = classifyForkConflict({
      targetDir: raceDir,
      since: now - 60_000,
      fsImpl,
      packageDir: pkg,
    });
    const reasons = verdict.evidence.map((item) => item.detail).join('|');
    assert(reasons.includes('RealT'), reasons);
    assert(!reasons.includes('MissingT'), reasons);
  });

  const spawnCalls = [];
  const fakeSpawn = (command, args) => {
    spawnCalls.push([command, ...(args ?? [])]);
    return { status: 0, stdout: '', stderr: '' };
  };
  const mainDeps = {
    fsImpl,
    spawn: fakeSpawn,
    table: () => [],
    log: silent,
    now: () => now,
    packageDir: pkg,
    env: {},
    platform: 'linux',
    root: tmpRoot,
    execPath: process.execPath,
  };
  check('主流程：--dry-run 不启动 mvn 且 exit 0', () => {
    spawnCalls.length = 0;
    const code = main({ argv: ['--dry-run'], deps: mainDeps });
    assert(code === 0, `exit ${code}`);
    assert(spawnCalls.length === 0, `spawned: ${JSON.stringify(spawnCalls)}`);
  });
  check('主流程：隔离树的 check-test-executed 收到该树的 --reports（否则真跑被误判零执行）', () => {
    const tree = path.join(tmpRoot, 'tree-reports');
    fsImpl.mkdirSync(tree, { recursive: true });
    const spawnCalls = [];
    const deps = {
      ...mainDeps,
      spawn: (cmd, args) => {
        spawnCalls.push([cmd, ...args].join(' '));
        return { status: 0, stdout: '', stderr: '' };
      },
    };
    const code = main({ argv: ['--no-lock', `-Dxihe.target.dir=${tree}`], deps });
    assert(code === 0, `exit ${code}`);
    const guardCall = spawnCalls.find((call) => call.includes('check-test-executed.mts'));
    assert(guardCall, JSON.stringify(spawnCalls));
    assert(
      guardCall.includes(path.join(tree, 'surefire-reports')),
      `guard 没拿到隔离树的 reports：${guardCall}`,
    );
  });

  check('主流程：--no-lock 不写锁文件且照常启动（替身）', () => {
    spawnCalls.length = 0;
    const tree = path.join(tmpRoot, 'tree-nolock');
    fsImpl.mkdirSync(tree, { recursive: true });
    const code = main({ argv: ['--no-lock', `-Dxihe.target.dir=${tree}`], deps: mainDeps });
    assert(code === 0, `exit ${code}`);
    assert(
      spawnCalls.some((call) => call.includes('test')),
      JSON.stringify(spawnCalls),
    );
    assert(!fsImpl.existsSync(lockPathFor(tree)), 'no-lock must not leave a lock');
  });
  const blTree = path.join(tmpRoot, 'tree-exitcode');
  fsImpl.mkdirSync(path.join(blTree, 'surefire-reports'), { recursive: true });
  const blTreeArg = `-Dxihe.target.dir=${blTree}`;
  check('主流程：mvn 因用例红而失败 ⇒ 退出码仍是 mvn 的，且分类器已被调用', () => {
    spawnCalls.length = 0;
    const deps = {
      ...mainDeps,
      spawn: (cmd, args) => {
        spawnCalls.push([cmd, ...(args ?? [])].join(' '));
        return cmd === 'mvn' || /mvn(\.cmd)?$/i.test(cmd)
          ? { status: 1, stdout: '', stderr: '' }
          : { status: 0, stdout: '', stderr: '' };
      },
    };
    const code = main({ argv: ['--no-lock', blTreeArg], deps });
    assert(code === 1, `期望 mvn 的退出码 1（分类器 exit 不得覆盖），实得 ${code}`);
    assert(
      spawnCalls.some((call) => call.includes('check-cp-baseline.mts')),
      `失败路径必须分类：${JSON.stringify(spawnCalls)}`,
    );
  });
  check('主流程：fork 期冲突 ⇒ 仍 exit 4，但分类照跑（分开记账，不静默跳过）', () => {
    const raceTree = path.join(tmpRoot, 'tree-exit4');
    const raceReports = path.join(raceTree, 'surefire-reports');
    fsImpl.mkdirSync(raceReports, { recursive: true });
    fsImpl.writeFileSync(
      path.join(raceReports, '2026-11-22T00-46-51_042.dumpstream'),
      "Boot Manifest-JAR contains absolute paths in classpath 'H:\\p\\target\\test-classes'\n'other' has different root\n",
    );
    spawnCalls.length = 0;
    const deps = {
      ...mainDeps,
      spawn: (cmd, args) => {
        spawnCalls.push([cmd, ...(args ?? [])].join(' '));
        return { status: 1, stdout: '', stderr: '' };
      },
    };
    const code = main({ argv: ['--no-lock', `-Dxihe.target.dir=${raceTree}`], deps });
    assert(code === 4, `期望 exit 4（判定不变），实得 ${code}`);
    assert(
      spawnCalls.some((call) => call.includes('check-cp-baseline.mts')),
      `exit 4 也要出「基线 / 新红」读数：${JSON.stringify(spawnCalls)}`,
    );
  });

  const blPkg = path.join(tmpRoot, 'bl-tree');
  const blReports = path.join(blPkg, 'surefire-reports');
  fsImpl.mkdirSync(blReports, { recursive: true });
  const blBaseline = path.join(tmpRoot, 'bl-baseline.json');
  const blOpts = { root: ROOT, targetDir: blPkg, baselineFile: blBaseline, headTime: 1, fsImpl, log: silent };
  const writeBlReport = (lines) => {
    fsImpl.writeFileSync(
      path.join(blReports, 'com.acme.BlFixtureTest.txt'),
      ['Test set: com.acme.BlFixtureTest', ...lines, ''].join('\n'),
    );
  };
  const redLine = (name, kind) => `com.acme.BlFixtureTest.${name} -- Time elapsed: 0.01 s <<< ${kind}!`;
  check('基线分类：1 条已知基线红 ⇒「基线 1 / 新红 0」', () => {
    writeBlReport([
      'Tests run: 2, Failures: 1, Errors: 0, Skipped: 0',
      redLine('known', 'FAILURE'),
      'org.opentest4j.AssertionFailedError: boom',
    ]);
    fsImpl.writeFileSync(
      blBaseline,
      JSON.stringify({
        reviewedAt: '2026-11-22',
        entries: [
          { test: 'com.acme.BlFixtureTest.known', kind: 'fail', reason: 'fixture', reviewBy: '2999-01-01' },
        ],
      }),
    );
    const got = classifyBaseline(blOpts);
    assert(got.state === 'ok', JSON.stringify(got));
    assert(
      got.failures === 1 && got.baseline === 1 && got.fresh === 0,
      `期望 基线 1 / 新红 0，实得 ${JSON.stringify(got)}`,
    );
  });
  check('基线分类：1 条不在基线的红 ⇒「基线 0 / 新红 1」', () => {
    writeBlReport([
      'Tests run: 1, Failures: 1, Errors: 0, Skipped: 0',
      redLine('brandNew', 'FAILURE'),
      'org.opentest4j.AssertionFailedError: boom',
    ]);
    fsImpl.writeFileSync(blBaseline, JSON.stringify({ reviewedAt: '2026-11-22', entries: [] }));
    const got = classifyBaseline(blOpts);
    assert(got.state === 'ok', JSON.stringify(got));
    assert(
      got.failures === 1 && got.baseline === 0 && got.fresh === 1,
      `期望 基线 0 / 新红 1，实得 ${JSON.stringify(got)}`,
    );
  });
  check('基线分类：全绿 ⇒「基线 0 / 新红 0」', () => {
    writeBlReport(['Tests run: 3, Failures: 0, Errors: 0, Skipped: 0']);
    const got = classifyBaseline(blOpts);
    assert(got.state === 'ok', JSON.stringify(got));
    assert(
      got.failures === 0 && got.baseline === 0 && got.fresh === 0,
      `期望 基线 0 / 新红 0，实得 ${JSON.stringify(got)}`,
    );
  });
  check('基线分类：报告缺失 ⇒ 判「不可判定」且不改退出码（不冒充 0/0）', () => {
    const got = classifyBaseline({ ...blOpts, targetDir: path.join(tmpRoot, 'no-such-tree') });
    assert(got.state === 'indeterminate', JSON.stringify(got));
    assert(got.code === 2, `期望分类器 exit 2（缺证据），实得 ${got.code}`);
  });

  const failed = cases.filter((item) => !item.ok);
  for (const item of cases)
    log(`  ${item.ok ? 'PASS' : 'FAIL'} ${item.name}${item.ok ? '' : `：${item.error}`}`);
  log(`[selftest] ${cases.length - failed.length}/${cases.length} cases as expected`);
  try {
    fsImpl.rmSync(tmpRoot, { recursive: true, force: true });
  } catch {
  }
  if (failed.length > 0) {
    log('[selftest] FAIL：上面标 FAIL 的判据必须修；不许靠放宽断言变绿');
    return 1;
  }
  log('[selftest] OK：锁（含不同 targetDir 放行）/ 探测 / 分类 / 主流程分支都按设计判定');
  return 0;
}

const invokedDirectly =
  process.argv[1] !== undefined &&
  pathToFileURL(path.resolve(process.argv[1])).href === import.meta.url;
if (invokedDirectly) {
  process.exit(main());
}
