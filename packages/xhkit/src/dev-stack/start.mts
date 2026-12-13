// [dev-stack] `start` orchestration, dev-admin password application and the stale-stack
// preflight warning.

import { spawnSync } from 'node:child_process';
import { mkdirSync } from 'node:fs';
import { join, relative, resolve } from 'node:path';
import { cargoTargetForStack, cargoTargetForStackLaunch } from '../lib/stack-cargo-target.mts';
import { buildCommitEnv, describeBuildCommit } from '../lib/build-commit-env.mts';
import { describeCpNoRebuild } from '../lib/stack-cp-args.mts';
import { sweepOrphanProcesses } from '../lib/stack-orphan.mts';
import { launcherPidOf, listenerPidOf, makeRecordEntry } from '../lib/stack-identity.mts';
import { PG_DATABASE_ENV } from '../lib/stack-ports.mts';
import { assertPasswordString, buildResetAdminCommand, describeDevAdminSource, devAdminPasswordFrom, formatDevAdminPassword, formatDevAdminUpsertLine, resetAdminEnv, resetAdminWrapperPath, resolveDevAdminPasswordSafe } from '../lib/dev-admin-password.mts';
import { assertEnvValues, makeChildEnv, withoutStackTokenEnv } from '../lib/env.mts';
import { resolveStackInstanceId } from '../lib/stack-instance-id.mts';
import { findChecksumMismatches, staleDbReport } from '../lib/dev-stack-stale-db.mts';
import { ctx } from './context.mts';
import { SERVICES, ensureStackSecrets, isWindows } from './context.mts';
import { collectJanitorFacts } from './janitor.mts';
import { claimStarting, listenFacts, resolveOwnLauncher, writeLease } from './lease.mts';
import { formatDuration } from './ops.mts';
import { assertFreshReviewStackIdle, ensurePg, quarantineFreshReviewDataRoot, resetStackDatabase, resolvePostgresContainer, verifyFreshReviewSeed } from './pg.mts';
import { STALE_DB_SCAN_BYTES, describeStartFailure, isPortListening, nextStackSuggestion, readJson, readLogTail, spawnDetached, waitForPortFree, waitReady, writeJson } from './probe.mts';

export async function start() {
  ctx.stackInstanceId = resolveStackInstanceId({ projectRoot: ctx.projectRoot, stackId: ctx.derived.stackId });
  ensureStackSecrets();
  ctx.childEnv = Object.freeze(withoutStackTokenEnv(makeChildEnv({
    stackId: ctx.derived.stackId,
    env: process.env,
    extra: {
      ...buildCommitEnv(ctx.stackBuildCommit),
      XIHE_INSTANCE_ID: ctx.stackInstanceId,
    },
  })));
  if (ctx.args.freshReview) {
    const perStackCargo = cargoTargetForStack({
      stackId: ctx.derived.stackId,
      projectRoot: ctx.projectRoot,
      env: { ...process.env, CARGO_TARGET_DIR: '' },
    });
    const ambientCargo = typeof process.env.CARGO_TARGET_DIR === 'string'
      ? process.env.CARGO_TARGET_DIR.trim()
      : '';
    if (perStackCargo && ambientCargo !== '' && resolve(ambientCargo) !== resolve(perStackCargo)) {
      ctx.childEnv = Object.freeze({ ...ctx.childEnv, CARGO_TARGET_DIR: perStackCargo });
      assertEnvValues(ctx.childEnv, 'childEnv+freshReviewCargoTarget');
      console.warn(
        `[dev-stack] --fresh-review: ambient CARGO_TARGET_DIR=${ambientCargo} is shared;`
          + ` using per-stack ${perStackCargo} so this stack cannot overwrite another stack's runtime exe`,
      );
    }
  } else if (ctx.derived.index !== 1) {
    const launch = cargoTargetForStackLaunch({
      stackId: ctx.derived.stackId,
      projectRoot: ctx.projectRoot,
      env: process.env,
    });
    if (launch.override) {
      ctx.childEnv = Object.freeze({ ...ctx.childEnv, CARGO_TARGET_DIR: launch.override.target });
      assertEnvValues(ctx.childEnv, 'childEnv+perStackCargoTarget');
      console.warn(
        `[dev-stack] ambient CARGO_TARGET_DIR=${launch.override.ambient} is the shared cargo root;`
          + ` using per-stack ${launch.override.target} so this stack cannot overwrite another stack's runtime exe`,
      );
    }
  }
  mkdirSync(ctx.logDir, { recursive: true });
  console.log(
    `[dev-stack] ${ctx.args.action} ${ctx.derived.stackId} cwd=${ctx.projectRoot} ports ui=${ctx.ports.ui} cp=${ctx.ports.cp} agent=${ctx.ports.agent} runtime=${ctx.ports.runtime} pg=${ctx.ports.postgres}`,
  );
  if (ctx.derived.databaseSource === 'env') {
    console.log(`[dev-stack] database override ${PG_DATABASE_ENV}=${ctx.derived.database} (stack ${ctx.derived.stackId} default would be xihe_${ctx.derived.index})`);
  }
  console.log(`[dev-stack] logs: ${ctx.logDir}`);
  console.log(`[dev-stack] XIHE_INSTANCE_ID=${ctx.stackInstanceId}`);
  warnStaleBeforeStart();
console.log(`[dev-stack] ${'XIHE_BUILD_COMMIT'}=${ctx.stackBuildCommit.value === '' ? '(空串)' : ctx.stackBuildCommit.value} — ${describeBuildCommit(ctx.stackBuildCommit)}（注入 cp/agent/runtime 三个子进程；env-first，项目侧只读 env；verdict=${ctx.stackCpBuildAtStart.verdict} ⇒ ${ctx.stackBuildCommit.status === 'ok' ? '不重建，注入的 sha 即将要运行的构建' : '本次可能重建，故不注入旧 sha（宁缺勿假）'}）`);
if (ctx.cpNoRebuild.active) console.log(`[dev-stack] WARN ${describeCpNoRebuild(ctx.cpNoRebuild)}`);
  const devAdmin = resolveDevAdminPasswordSafe({ projectRoot: ctx.projectRoot });
  const devAdminPassword = devAdminPasswordFrom(devAdmin);
  if (devAdmin.ok) {
    ctx.childEnv = Object.freeze({
      ...ctx.childEnv,
      XIHE_DEV_ADMIN_PASSWORD: devAdmin.password,
      ...(ctx.childEnv.XIHE_SEED_ADMIN === undefined ? { XIHE_SEED_ADMIN: 'true' } : {}),
    });
    assertEnvValues(ctx.childEnv, 'childEnv+devAdminPassword');
    console.log(formatDevAdminPassword(devAdmin));
  } else {
    console.warn(
      `[dev-stack] dev admin password: unavailable (${devAdmin.reason}) — continuing WITHOUT injection; `
        + 'run `mise run reset-admin` if you need to log in to this stack.',
    );
  }
  console.log(
    `[dev-stack] ${'XIHE_SEED_ADMIN'}=${ctx.childEnv.XIHE_SEED_ADMIN === undefined ? '(未设置 ⇒ CP 不建号)' : ctx.childEnv.XIHE_SEED_ADMIN}`
      + ' — 空库启动时 DataSeeder 按此建 admin@xihe.local（产品默认 false，车道默认 true）',
  );
  const cargoTarget = cargoTargetForStack({ stackId: ctx.derived.stackId, projectRoot: ctx.projectRoot, env: ctx.childEnv });
  console.log(
    `[dev-stack] cargo target: ${cargoTarget ? `${cargoTarget} (per-stack)` : 'default .cargo/config.toml target (shared warm cache)'}`,
  );

  if (ctx.args.freshReview) await assertFreshReviewStackIdle();
  const pg = await ensurePg();
  const resetDb = ctx.args.resetDb ? await resetStackDatabase() : null;
  const freshQuarantine = ctx.args.freshReview ? quarantineFreshReviewDataRoot() : null;
  const previous = readJson(ctx.pidFile) ?? {};
  const record = {
    stackId: ctx.derived.stackId,
    projectRoot: ctx.projectRoot,
    startedAt: previous.startedAt ?? new Date().toISOString(),
    pgStarted: pg.started || Boolean(previous.pgStarted),
    services: {},
  };

  const claimed = claimStarting({ record });
  console.log(`[dev-stack] lease: phase=starting claimed before spawn (${claimed.path})`);

  const launchers = {};
  const reuseFacts = listenFacts();
  for (const service of SERVICES) {
    const prior = previous.services?.[service];
    const own = prior ? resolveOwnLauncher(service, prior, reuseFacts) : null;
    if (own) {
      record.services[service] = makeRecordEntry({
        launcherPid: own.launcher,
        listenerPid: own.listener,
        port: ctx.ports[service],
        startedAt: prior.startedAt,
      });
      const recovered = own.via === 'ancestor-of-listener' ? ', identity recovered from the port listener' : '';
      console.log(
        `[dev-stack] ${service} already running (launcher ${own.launcher}`
          + `${own.listener ? `, listener ${own.listener}` : ''}${recovered})`,
      );
      continue;
    }
    if (await isPortListening(ctx.ports[service])) {
      sweepOrphanProcesses({ derived: ctx.derived, reason: 'start', services: [service] });
      if (!(await waitForPortFree(ctx.ports[service]))) {
        throw new Error(
          `${service}: port ${ctx.ports[service]} is already in use by another process; stop it or use a different --stack`,
        );
      }
      console.log(`[dev-stack] ${service} port ${ctx.ports[service]} freed by the orphan sweep; continuing`);
    }
    const outPath = join(ctx.logDir, `${service}.out.log`);
    const errPath = join(ctx.logDir, `${service}.err.log`);
    const exitPath = join(ctx.logDir, `${service}.launcher-exit.txt`);
    const pid = await spawnDetached(service, outPath, errPath, exitPath);
    if (!pid) throw new Error(`${service}: launcher failed; see ${outPath} / ${errPath}`);
    launchers[service] = { pid, exitPath, outPath, errPath };
    record.services[service] = makeRecordEntry({ launcherPid: pid, port: ctx.ports[service] });
    writeJson(ctx.pidFile, record);
    console.log(`[dev-stack] started ${service} (pid ${pid}) port=${ctx.ports[service]} log=${outPath}`);
  }
  writeJson(ctx.pidFile, record);
  console.log(`[dev-stack] pid file: ${ctx.pidFile}`);
  console.log(`[dev-stack] note: CP compiles on boot (~60-120s); Runtime uses the cargo cache; waiting for readiness ...`);

  const readyWaitBegan = Date.now();
  const { ready, state, failure } = await waitReady(ctx.args.timeout, SERVICES, launchers);
  const readyWaitSeconds = Math.round((Date.now() - readyWaitBegan) / 1000);
  let resetDbVerify = null;
  if (resetDb && ready) {
    const cpTail = readLogTail(join(ctx.logDir, 'cp.out.log'), STALE_DB_SCAN_BYTES);
    const mismatch = findChecksumMismatches(cpTail);
    if (mismatch.versions.length) {
      console.error(
        `[dev-stack] --reset-db: Flyway still reports checksum mismatch for ${mismatch.versions.join(', ')};`
          + ` see ${join(ctx.logDir, 'cp.out.log')}`,
      );
      process.exitCode = 2;
      resetDbVerify = { ok: false, mismatches: mismatch.versions };
    } else {
      const applied = cpTail.match(/Successfully applied (\d+) migration/u);
      resetDbVerify = { ok: true, applied: applied ? Number(applied[1]) : 0 };
      console.log(
        `[dev-stack] --reset-db: Flyway migrate OK (${applied ? `applied ${applied[1]} migration(s)` : 'schema already up to date'})`,
      );
    }
  }
  const written = writeLease({ record, phase: 'started' });
  console.log(`[dev-stack] lease: ${written.path}`);
  const devAdminSource = devAdmin.ok ? devAdmin.source : 'unavailable';
  const devAdminPersisted = devAdmin.ok ? devAdmin.persisted : 'none';
  const devAdminMeta = { source: devAdminSource, persisted: devAdminPersisted };
  let devAdminUpsert;
  if (!devAdminPassword) {
    console.log(formatDevAdminUpsertLine({ outcome: 'skipped', reason: 'no-password', ...devAdminMeta }));
    devAdminUpsert = { upsert: 'skipped', reason: 'no-password' };
  } else if (!ready) {
    console.log(formatDevAdminUpsertLine({ outcome: 'skipped', reason: 'stack-not-ready', ...devAdminMeta }));
    devAdminUpsert = { upsert: 'skipped', reason: 'stack-not-ready' };
  } else {
    const applied = applyDevAdminPassword(devAdminPassword, devAdminMeta);
    devAdminUpsert = applied.ok
      ? { upsert: 'ok' }
      : { upsert: 'failed', reason: applied.skipped ?? 'upsert-failed' };
  }
  writeDevAdminState({ source: devAdminSource, ...devAdminUpsert });
  const freshReview = ctx.args.freshReview && ready
    ? await verifyFreshReviewSeed({ timeoutMs: Math.min(Math.max(ctx.args.timeout, 120), 240) * 1000 })
    : null;
  if (ctx.args.freshReview && !ready) {
    console.error('[dev-stack] --fresh-review: services are not ready; default-data verification skipped');
    process.exitCode = 2;
  } else if (freshReview && !freshReview.ok) {
    console.error(`[dev-stack] --fresh-review: default data verification FAILED: ${freshReview.reasons.join(' | ')}`);
    process.exitCode = 2;
  } else if (freshReview?.ok) {
    console.log(
      `[dev-stack] --fresh-review: default data verified (agents=${freshReview.counts?.seededAgents}`
        + ` skills=${freshReview.counts?.seededSkills} connections=${freshReview.counts?.providerConnections}`
        + ` workspaces=${freshReview.counts?.workspaces} workspaceAgents=${freshReview.counts?.workspaceAgents})`,
    );
  }
  const rows = SERVICES.map((service) => ({
    service,
    port: ctx.ports[service],
    pid: launcherPidOf(record.services[service]),
    listenerPid: listenerPidOf(record.services[service]),
    listening: state[service]?.listening ?? false,
    httpStatus: state[service]?.status ?? null,
    ready: state[service]?.ready ?? false,
  }));

  if (ctx.args.json) {
    console.log(
      JSON.stringify(
        {
          action: 'start',
          stackId: ctx.derived.stackId,
          projectRoot: ctx.projectRoot,
          pg,
          ready,
          failure,
          resetDb: resetDb ? { ...resetDb, verify: resetDbVerify } : null,
          freshReview: ctx.args.freshReview
            ? {
                quarantine: freshQuarantine,
                verification: freshReview,
                devAdmin: { user: 'admin@xihe.local', source: devAdminSource, persistedPath: devAdminPersisted },
              }
            : null,
          staleDbRemedies: failure?.reason === 'stale-db'
            ? staleDbReport({
                stackId: ctx.derived.stackId,
                database: ctx.derived.database,
                versions: failure.staleDb?.versions ?? [],
                composeProject: ctx.derived.composeProject,
                nextStack: nextStackSuggestion(),
              })
            : null,
          services: rows,
          logDir: ctx.logDir,
          leasePath: written.path,
          lease: {
            path: written.path,
            instanceId: ctx.instanceId,
            cpVersion: written.lease.cpVersion,
            pids: written.lease.pids,
            startedAt: written.lease.startedAt,
          },
        },
        null,
        2,
      ),
    );
  } else {
    for (const row of rows) {
      console.log(
        `  ${row.service.padEnd(8)} pid=${String(row.pid ?? '-').padEnd(7)} port=${String(row.port).padEnd(6)} ` +
          `listen=${row.listening} http=${row.httpStatus ?? '-'} ready=${row.ready}`,
      );
    }
    const earlyExit = !ready && failure && failure.reason !== 'readiness-timeout';
    console.log(
      `[dev-stack] ${
        ready
          ? 'all four services are ready'
          : earlyExit
            ? `failed after ${readyWaitSeconds}s (${failure.reason}), not a timeout`
            : `not ready within ${ctx.args.timeout}s`
      }`,
    );
  }
  if (!ready) {
    const described = describeStartFailure(failure);
    console.error(`[dev-stack] start FAILED (${failure?.reason ?? 'unknown'}): ${described}`);
    if (failure?.reason === 'stale-db') {
      let container = '<postgres-container>';
      try {
        container = resolvePostgresContainer();
      } catch {
      }
      for (const line of staleDbReport({
        stackId: ctx.derived.stackId,
        database: ctx.derived.database,
        versions: failure.staleDb?.versions ?? [],
        container,
        nextStack: nextStackSuggestion(),
        composeProject: ctx.derived.composeProject,
      })) {
        console.error(`[dev-stack] ${line}`);
      }
    }
    if (failure?.logs) {
      console.error(`[dev-stack]   log: ${failure.logs.out}`);
      console.error(`[dev-stack]   log: ${failure.logs.err}`);
    } else {
      console.error(`[dev-stack]   logs: ${ctx.logDir}/*.err.log`);
    }
    record.startFailure = { ...failure, at: new Date().toISOString() };
    writeJson(ctx.pidFile, record);
    process.exitCode = 2;
  } else if (record.startFailure) {
    delete record.startFailure;
    writeJson(ctx.pidFile, record);
  }
}

function applyDevAdminPassword(adminPassword, { source = 'unknown', persisted = 'none' } = {}) {
  const password = assertPasswordString(adminPassword, "applyDevAdminPassword(adminPassword)");
  const meta = { source, persisted };
  if (!isWindows) {
    console.log(formatDevAdminUpsertLine({ outcome: 'skipped', reason: 'non-windows', ...meta }));
    return { ok: false, skipped: 'non-windows' };
  }
  const wrapper = resetAdminWrapperPath(ctx.projectRoot);
  const { args: psArgs } = buildResetAdminCommand({ wrapperPath: wrapper, stackId: ctx.derived.stackId });
  const upsertEnv = assertEnvValues(
    resetAdminEnv({ env: withoutStackTokenEnv(ctx.childEnv), password }),
    'spawn:reset-admin',
  );
  const startedAt = Date.now();
  let result = spawnSync('pwsh', psArgs, {
    cwd: ctx.projectRoot,
    env: upsertEnv,
    stdio: ['ignore', 'pipe', 'pipe'],
    encoding: 'utf8',
    windowsHide: true,
  });
  if (result.error?.code === 'ENOENT') {
    result = spawnSync('powershell.exe', psArgs, {
      cwd: ctx.projectRoot,
      env: upsertEnv,
      stdio: ['ignore', 'pipe', 'pipe'],
      encoding: 'utf8',
      windowsHide: true,
    });
  }
  const elapsed = Date.now() - startedAt;
  if (result.status === 0 && !result.error) {
    const javaLine = [result.stdout, result.stderr]
      .map((chunk) => String(chunk ?? ""))
      .join("\n")
      .split(/\r?\n/)
      .map((line) => line.trim())
      .find((line) => line.startsWith("[reset-admin]") && /source=/.test(line) && !line.includes("XIHE_RESET_ADMIN_PASSWORD"));
    if (javaLine) console.log(`[dev-stack] ${javaLine}`);
    console.log(formatDevAdminUpsertLine({ outcome: 'ok', stackId: ctx.derived.stackId, elapsedMs: elapsed, ...meta }));
    return { ok: true };
  }
  console.warn(formatDevAdminUpsertLine({
    outcome: 'failed',
    exitStatus: result.status,
    errorCode: result.error?.code,
    elapsedMs: elapsed,
    ...meta,
  }));
  for (const chunk of [result.stdout, result.stderr]) {
    const text = String(chunk ?? '').trim();
    if (text === '') continue;
    console.warn(text.split(/\r?\n/).slice(-3).join('\n'));
  }
  return { ok: false };
}

function devAdminStateFile() {
  return join(ctx.logDir, 'dev-admin-state.json');
}

function writeDevAdminState({ source, upsert, reason }) {
  const state = {
    stackId: ctx.derived.stackId,
    database: ctx.derived.database,
    source,
    upsert,
    ...(reason ? { reason } : {}),
    at: new Date().toISOString(),
  };
  try {
    writeJson(devAdminStateFile(), state);
  } catch (error) {
    console.warn(
      `[dev-stack] dev admin state: could not record (${error?.code ?? 'ERROR'}) — status will show upsert=unknown`,
    );
  }
  return state;
}

export function devAdminStatus() {
  const described = describeDevAdminSource({
    checkoutRoot: ctx.projectRoot,
    env: process.env,
    relative: (absolute) => relative(ctx.projectRoot, absolute).replace(/\\/g, '/'),
  });
  const recorded = readJson(devAdminStateFile());
  return {
    user: described.user,
    source: described.source,
    envFile: described.envFile,
    stack: ctx.derived.stackId,
    database: ctx.derived.database,
    persistedPath: described.persistedPath,
    hasFile: described.hasFile,
    wouldGenerate: described.wouldGenerate,
    upsert: recorded?.upsert ?? 'not-run',
    upsertAt: recorded?.at ?? null,
    upsertReason: recorded?.reason ?? null,
    bootSource: recorded?.source ?? null,
    bootAt: recorded?.at ?? null,
  };
}

export function formatDevAdminStatus(info) {
  const via = info.source === 'env-file' && info.envFile ? `(${info.envFile})` : '';
  const boot =
    info.bootSource && info.bootSource !== info.source
      ? ` bootSource=${info.bootSource}(上次起栈${info.bootAt ? ` ${info.bootAt}` : ''})`
      : '';
  return (
    `  dev-admin user=${info.user} source=${info.source}${via} stack=${info.stack} db=${info.database} `
    + `hasFile=${info.hasFile} persisted=${info.persistedPath ?? 'none'} upsert=${info.upsert}`
    + (info.upsertReason ? `(${info.upsertReason})` : '')
    + boot
  );
}

function warnStaleBeforeStart() {
  try {
    const { findings } = collectJanitorFacts({ withContainers: false });
    const stale = findings.filter((entry) => entry.decision === 'stale');
    for (const entry of stale) {
      console.warn(
        `[dev-stack] WARN: ${entry.stackId} 是历史栈（心跳 ${formatDuration(entry.heartbeatAgeMs)} 前，记录进程全死，服务端口空闲）`
          + ' ——不阻塞本次启动；需要回收请执行 `node packages/xhkit/src/dev-stack.mts janitor --apply`',
      );
    }
  } catch (error) {
    console.warn(`[dev-stack] WARN: stale-stack preflight skipped (${error.message})`);
  }
}
