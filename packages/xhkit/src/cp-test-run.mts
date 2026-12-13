#!/usr/bin/env node
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { parse } from './lib/kernel/index.mts';
import { mavenTargetDirArg } from './lib/cp-build-info.mts';
import { processTable } from './lib/stack-identity.mts';
import { pidIsAlive } from '../../xihe-cli/token-store.mts';
import {
  DRY_RUN,
  ENFORCE_RESIDUE,
  NO_CLEAN_RESIDUE,
  NO_LOCK,
  PACKAGE_DIR,
  ROOT,
  SELFTEST,
  acquireTestLock,
  classifyBaseline,
  classifyForkConflict,
  defaultLog,
  findForeignMaven,
  resolveTargetDir,
  selfProcessIds,
} from './cp-test-run-guards.mts';
import { runSelftestImpl } from './cp-test-run-selftest.mts';

/**
 * `--selftest` entry. `main` is injected so the selftest can drive the branch table without
 * importing this module back (no ESM cycle).
 */
export function runSelftest({ deps = {} } = {}) {
  return runSelftestImpl({ deps, mainImpl: main });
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

const invokedDirectly =
  process.argv[1] !== undefined &&
  pathToFileURL(path.resolve(process.argv[1])).href === import.meta.url;
if (invokedDirectly) {
  process.exit(main());
}

// Lock/foreign-Maven/baseline guards live in cp-test-run-guards.mts; re-exported here so
// `./cp-test-run.mts` stays the single import surface for callers and the selftest lane.
export {
  BASELINE_SCRIPT,
  DEFAULT_LOCK_STALE_MS,
  LOCK_FILENAME,
  PACKAGE_DIR,
  ROOT,
  acquireTestLock,
  classifyBaseline,
  classifyForkConflict,
  declaredTargetDir,
  findForeignMaven,
  lockPathFor,
  looksLikeMaven,
  normalizePath,
  resolveTargetDir,
  selfProcessIds,
} from './cp-test-run-guards.mts';
