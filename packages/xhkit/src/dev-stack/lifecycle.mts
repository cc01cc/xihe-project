// [dev-stack] status / status --all / stop / acquire / release.

import { spawnSync } from 'node:child_process';
import { existsSync, rmSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { cargoTargetForStack } from '../lib/stack-cargo-target.mts';
import { describeBuildCommit, resolveBuildCommit } from '../lib/build-commit-env.mts';
import { formatUiBuild } from '../lib/ui-build-info.mts';
import { leasePath, markReleaseFailed, readLease, releaseLease, setLeasePhase } from '../lib/stack-lease.mts';
import { sweepOrphanProcesses } from '../lib/stack-orphan.mts';
import { findLauncherAncestorPid, launcherPidOf, listenerPidOf, recordAlive } from '../lib/stack-identity.mts';
import { buildAdoptedRecord, deadRecordedServices } from '../lib/stack-adopt.mts';
import { STACK_IDS, applyDatabaseOverride, deriveStack } from '../lib/stack-ports.mts';
import { ctx } from './context.mts';
import { isReservedName, newestMtimeMs, stackActivityFacts } from './activity.mts';
import { JANITOR_PROTECTED_STACKS } from './args.mts';
import { SERVICES, cpBuildFor, formatCpBuild, isWindows, uiBuildFor } from './context.mts';
import { coldLeaseHint, leaseState, leaseSummary, listenFacts, printLease, refreshHeartbeat, resolveOwnLauncher, writeLease } from './lease.mts';
import { containerActivity, listPgContainers } from './ops.mts';
import { stopPg } from './pg.mts';
import { describeStartFailure, isPortListening, looksLikeOurWrapper, probeService, processAlive, readJson, sleep, writeJson } from './probe.mts';
import { devAdminStatus, formatDevAdminStatus } from './start.mts';

export async function status() {
  const record = readJson(ctx.pidFile);
  const rows = [];
  for (const service of SERVICES) {
    const saved = record?.services?.[service];
    const probe = await probeService(service);
    rows.push({
      service,
      port: ctx.ports[service],
      pid: launcherPidOf(saved),
      launcherPid: launcherPidOf(saved),
      listenerPid: listenerPidOf(saved),
      alive: recordAlive(saved, processAlive),
      listening: probe.listening,
      httpStatus: probe.status,
      ready: probe.ready,
    });
  }
  const pgListening = await isPortListening(ctx.ports.postgres);
  const factsOk = rows.every((row) => row.alive && row.listening) && pgListening;
  const deadServices = deadRecordedServices({ record, services: SERVICES, isAlive: processAlive });
  let lease = leaseState();
  const liveFactsOk = rows.every((row) => row.listening && row.ready) && pgListening;
  const leaseRenewed = refreshHeartbeat(lease, { factsOk: liveFactsOk });
  if (leaseRenewed) lease = leaseState();
  const ok = factsOk && lease.checks.allOk;
  const cpBuild = cpBuildFor(ctx.projectRoot);
  const uiBuild = uiBuildFor(ctx.projectRoot);
  const buildCommit = resolveBuildCommit({ targetDir: cpBuild.targetDir });
  const devAdmin = devAdminStatus();
  if (ctx.args.json) {
    console.log(
      JSON.stringify(
        {
          action: 'status',
          stackId: ctx.derived.stackId,
          projectRoot: ctx.projectRoot,
          pidFile: ctx.pidFile,
          pidFileExists: existsSync(ctx.pidFile),
          pg: { port: ctx.ports.postgres, listening: pgListening },
          cpBuild,
          uiBuild,
          buildCommit,
          devAdmin,
          services: rows,
          factsOk,
          deadServices,
          startFailure: record?.startFailure ?? null,
          verdict: lease.verdict.verdict,
          reasons: lease.verdict.reasons,
          leaseRenewed,
          lease: leaseSummary(lease),
          ok,
        },
        null,
        2,
      ),
    );
  } else {
    console.log(`[dev-stack] status ${ctx.derived.stackId} cwd=${ctx.projectRoot}`);
    for (const row of rows) {
      console.log(
        `  ${row.service.padEnd(8)} pid=${String(row.pid ?? '-').padEnd(7)} alive=${row.alive} ` +
          `port=${String(row.port).padEnd(6)} listen=${row.listening} http=${row.httpStatus ?? '-'} ready=${row.ready}`
          + (row.listenerPid && row.listenerPid !== row.pid ? ` listener=${row.listenerPid}` : ''),
      );
    }
    console.log(`  cpBuild  ${formatCpBuild(cpBuild)}`);
    console.log(`  uiBuild  ${formatUiBuild(uiBuild)}`);
    console.log(`  buildCommit ${describeBuildCommit(buildCommit)}  (注入口径：下一次 start 注入 XIHE_BUILD_COMMIT)`);
    console.log(`  PostgreSQL port ${ctx.ports.postgres} listen=${pgListening}`);
    console.log(formatDevAdminStatus(devAdmin));
    printLease(lease);
    if (leaseRenewed) console.log('  (心跳已刷新：本次核对全绿)');
    if (!factsOk && deadServices.length > 0) {
      console.log(
        `[dev-stack] lease exists but process(es) are dead: ${deadServices.map((entry) => `${entry.service}(pid ${entry.pid})`).join(', ')}`
          + ' — 租约与 pid 记录都还在，但监听进程已退出；确认后单服务重启（mise run dev:<svc>）或 stop 收尾',
      );
    } else if (!factsOk && !existsSync(ctx.pidFile) && lease.lease !== null) {
      console.log(
        `[dev-stack] lease exists but there is no pid record (${ctx.pidFile}): 早先的认领只写了租约；`
          + '重跑一次 `dev-stack acquire --stack N` 即补齐',
      );
    }
    if (!ok && record?.startFailure) {
      console.log(
        `[dev-stack] last start FAILED (${record.startFailure.reason}): ${describeStartFailure(record.startFailure)}`,
      );
    }
    console.log(
      `[dev-stack] ${ok ? 'stack is up and every lease field verifies' : factsOk ? 'stack is up but the lease does not verify' : 'stack is not fully up'}`,
    );
  }
  if (!ok) process.exitCode = 1;
}

export async function statusAll() {
  const stacks = [];
  const allDocker = listPgContainers();
  const allActivity = allDocker.ok
    ? containerActivity(allDocker.containers.map((entry) => entry.name))
    : { ok: false, error: allDocker.error, byName: {} };
  const idleNow = Date.now();
  const cpBuild = cpBuildFor(ctx.projectRoot);
  for (const stackId of STACK_IDS) {
    let d;
    try {
      d = applyDatabaseOverride(
        deriveStack(stackId),
        stackId === ctx.derived.stackId ? process.env : {},
      );
    } catch {
      continue;
    }
    const p = d.ports;
    const stackPidFile = join(resolve(ctx.projectRoot, d.logDir), 'dev-stack-pids.json');
    const record = readJson(stackPidFile);
    const services = [];
    for (const service of SERVICES) {
      const probe = await probeService(service, d, p);
      const saved = record?.services?.[service];
      services.push({
        service,
        port: p[service],
        pid: launcherPidOf(saved),
        listenerPid: listenerPidOf(saved),
        alive: recordAlive(saved, processAlive),
        listening: probe.listening,
        httpStatus: probe.status,
        ready: probe.ready,
      });
    }
    const pgListening = await isPortListening(p.postgres);
    const leaseFilePath = leasePath(ctx.projectRoot, d.stackId);
    if (
      !existsSync(stackPidFile)
      && !existsSync(leaseFilePath)
      && !pgListening
      && services.every((row) => !row.listening)
    ) {
      continue;
    }
    const cargoTarget = cargoTargetForStack({ stackId: d.stackId, projectRoot: ctx.projectRoot, env: process.env });
    const stackCpBuild = cpBuildFor(ctx.projectRoot, d.stackId);
    const stackUiBuild = uiBuildFor(ctx.projectRoot, d.stackId);
    const stackCommit = resolveBuildCommit({ targetDir: stackCpBuild.targetDir });
    const lease = leaseState({ d, p, cpVersion: stackCpBuild.runningCommit ?? null });
    const factsOk = services.every((row) => row.listening) && pgListening;
    const activityStamps = [];
    const { lease: leaseObj } = readLease(leaseFilePath);
    if (Number.isFinite(Date.parse(leaseObj?.heartbeatAt ?? ''))) {
      activityStamps.push({ source: 'lease-heartbeat', ms: Date.parse(leaseObj.heartbeatAt) });
    }
    const pidFileMs = newestMtimeMs(stackPidFile);
    if (Number.isFinite(pidFileMs)) activityStamps.push({ source: 'pid-file-mtime', ms: pidFileMs });
    const stackDirMs = newestMtimeMs(resolve(ctx.projectRoot, `.xihe-stacks/${d.index}`));
    if (Number.isFinite(stackDirMs)) activityStamps.push({ source: 'stack-dir-mtime', ms: stackDirMs });
    const stackContainers = allDocker.ok
      ? allDocker.containers.filter((entry) => entry.name.startsWith(`${d.composeProject}-`))
      : [];
    for (const container of stackContainers) {
      const ms = allActivity.byName[container.name]?.lastMs ?? null;
      if (Number.isFinite(ms)) activityStamps.push({ source: `container:${container.name}`, ms });
    }
    for (const row of services) {
      if (!row.listening) continue;
      const startedMs = Date.parse(row.startedAt ?? '');
      if (Number.isFinite(startedMs)) activityStamps.push({ source: `listener:${row.port}`, ms: startedMs });
    }
    const activity = stackActivityFacts({
      now: idleNow,
      stamps: activityStamps,
      listeners: services.filter((row) => row.listening),
      containers: stackContainers,
      claim: (leaseObj && [leaseObj.who, leaseObj.owner, leaseObj.claimedBy]
        .find((value) => typeof value === 'string' && value.trim() !== '')) ?? null,
      reservation: [d.composeProject, ...stackContainers.map((entry) => entry.name)].find((name) => isReservedName(name)) ?? null,
      hasTrace: existsSync(stackPidFile) || existsSync(leaseFilePath),
      protectedSlot: JANITOR_PROTECTED_STACKS.has(d.stackId),
    });
    stacks.push({
      stackId: d.stackId,
      pidFile: stackPidFile,
      pidFileExists: existsSync(stackPidFile),
      lastActivityAt: activity.lastActivityAt,
      idleMinutes: activity.idleMinutes,
      hasRunningProcess: activity.hasRunningProcess,
      reclaimable: activity.reclaimable,
      activityTier: activity.tier,
      activitySkipReason: activity.skipReason,
      cargoTargetDir: cargoTarget ?? null,
      cpBuild: stackCpBuild,
      uiBuild: stackUiBuild,
      buildCommit: stackCommit,
      pg: { port: p.postgres, listening: pgListening, database: d.database, composeProject: d.composeProject },
      services,
      verdict: lease.verdict.verdict,
      reasons: lease.verdict.reasons,
      factsOk,
      lease: leaseSummary(lease),
      ok: factsOk && lease.checks.allOk,
    });
  }
  if (ctx.args.json) {
    console.log(JSON.stringify({ action: 'status-all', projectRoot: ctx.projectRoot, cpBuild, stacks }, null, 2));
    if (stacks.some((stack) => !stack.ok)) process.exitCode = 1;
    return;
  }
  console.log(`[dev-stack] status --all cwd=${ctx.projectRoot}`);
  console.log(`  cpBuild  ${formatCpBuild(cpBuild)}`);
  if (stacks.length === 0) console.log('  (no stack has a pid file or a listening port)');
  for (const stack of stacks) {
    console.log(
      `  ${stack.stackId} ok=${stack.ok} verdict=${stack.verdict ?? '-'} db=${stack.pg.database} compose=${stack.pg.composeProject}` +
        ` cargoTarget=${stack.cargoTargetDir ?? '(default .cargo/config.toml)'}`,
    );
    for (const row of stack.services) {
      console.log(
        `    ${row.service.padEnd(8)} port=${String(row.port).padEnd(6)} listen=${row.listening} ` +
          `http=${row.httpStatus ?? '-'} ready=${row.ready} pid=${row.pid ?? '-'}${row.alive ? '' : row.pid ? ' (record dead)' : ''}`,
      );
    }
    console.log(`    cpBuild  ${formatCpBuild(stack.cpBuild)}`);
    console.log(`    uiBuild  ${formatUiBuild(stack.uiBuild)}`);
    console.log(`    buildCommit ${describeBuildCommit(stack.buildCommit)}  (注入口径)`);
    console.log(`    PostgreSQL port ${stack.pg.port} listen=${stack.pg.listening}`);
    console.log(`    verdict  ${stack.verdict ?? '-'} (${stack.reasons.join(' ')})` +
      ` leaseExists=${stack.lease.exists} state=${stack.lease.state ?? '-'} mismatch=${stack.lease.mismatch.length}` +
      ` unverifiable=${stack.lease.unverifiable.length}`);
    const cold = coldLeaseHint({ leaseState: stack.lease.state, ageMs: stack.lease.ageMs });
    if (cold) console.log(`      ${cold}`);
    for (const entry of stack.lease.mismatch) {
      console.log(`      ${entry.code} ${entry.field} expected=${JSON.stringify(entry.expected)} actual=${JSON.stringify(entry.actual)}`);
    }
  }
  if (stacks.some((stack) => !stack.ok)) process.exitCode = 1;
}

export async function stop() {
  if (setLeasePhase({ projectRoot: ctx.projectRoot, stackId: ctx.derived.stackId, phase: 'stopping' }).updated) {
    console.log('[dev-stack] lease: phase=stopping (declared before kill)');
  }
  const record = readJson(ctx.pidFile);
  if (!record) {
    console.log(`[dev-stack] no pid file at ${ctx.pidFile}; nothing recorded for this stack`);
  } else {
    for (const service of SERVICES) {
      const saved = record.services?.[service];
      const recorded = launcherPidOf(saved);
      const recordedListener = listenerPidOf(saved);
      if (recorded === null && recordedListener === null) continue;
      if (!recordAlive(saved, processAlive)) {
        console.log(`[dev-stack] ${service} pid ${recorded ?? recordedListener} not running`);
        continue;
      }
      const own = resolveOwnLauncher(service, saved);
      const targetPid = own?.launcher ?? recorded ?? recordedListener;
      if (!own && !looksLikeOurWrapper(targetPid)) {
        console.error(`[dev-stack] WARN: pid ${targetPid} (${service}) does not look like our wrapper; skipping kill`);
        continue;
      }
      if (isWindows) {
        spawnSync('taskkill', ['/PID', String(targetPid), '/T', '/F'], { stdio: 'inherit', windowsHide: true });
      } else {
        try {
          process.kill(-targetPid, 'SIGTERM');
        } catch {
          try {
            process.kill(targetPid, 'SIGTERM');
          } catch {
          }
        }
      }
      console.log(`[dev-stack] stopped ${service} (pid ${targetPid}, tree${own?.via === 'ancestor-of-listener' ? ', launcher resolved from listener' : ''})`);
    }
  }

  sweepOrphanProcesses({ derived: ctx.derived, reason: 'stop' });

  const deadline = Date.now() + 15000;
  let remaining = SERVICES.filter((service) => ctx.ports[service]);
  while (Date.now() < deadline) {
    remaining = [];
    for (const service of SERVICES) if (await isPortListening(ctx.ports[service])) remaining.push(service);
    if (remaining.length === 0) break;
    await sleep(500);
  }
  if (existsSync(ctx.pidFile)) rmSync(ctx.pidFile, { force: true });

  let leaseOutcome = { released: false, releaseFailed: false };
  if (remaining.length > 0) {
    const marked = markReleaseFailed({
      projectRoot: ctx.projectRoot,
      stackId: ctx.derived.stackId,
      services: remaining,
      reason: 'residual listener after stop',
    });
    leaseOutcome = { released: false, releaseFailed: marked.marked };
  } else {
    leaseOutcome = { released: releaseLease({ projectRoot: ctx.projectRoot, stackId: ctx.derived.stackId }).removed, releaseFailed: false };
  }

  let pg = { port: ctx.ports.postgres, listening: await isPortListening(ctx.ports.postgres), stopped: false };
  if (ctx.args.withPg) {
    await stopPg();
    pg = { port: ctx.ports.postgres, listening: await isPortListening(ctx.ports.postgres), stopped: true };
  }

  const residual = {
    listeningServices: remaining,
    pgListening: pg.listening,
    pgStopped: ctx.args.withPg,
    pidFileExists: existsSync(ctx.pidFile),
    lease: leaseOutcome,
  };
  if (ctx.args.json) {
    console.log(JSON.stringify({ action: 'stop', stackId: ctx.derived.stackId, projectRoot: ctx.projectRoot, ...residual }, null, 2));
  } else {
    console.log(`[dev-stack] residual: services=${remaining.length ? remaining.join(',') : 'none'} pgListening=${pg.listening} pidFile=${residual.pidFileExists}`);
    console.log(
      `[dev-stack] lease: released=${leaseOutcome.released} releaseFailed=${leaseOutcome.releaseFailed}`
        + (leaseOutcome.releaseFailed ? ' (租约保留并打标：先修掉残留端口，再 release)' : ''),
    );
    if (!ctx.args.withPg) console.log('[dev-stack] PostgreSQL left running (pass --with-pg to stop the container; volume always kept)');
  }
  if (remaining.length > 0 || residual.pidFileExists) process.exitCode = 1;
}

export async function acquire() {
  const listeners = listenFacts();
  if (listeners.own.length === 0) {
    console.error(
      `[dev-stack] nothing to adopt on ${ctx.derived.stackId}: no profile-matched listener on ports `
        + `${SERVICES.map((service) => ctx.ports[service]).join(',')} (check --stack/--cwd, or start the stack first)`,
    );
    process.exitCode = 2;
    return;
  }
  const previous = readJson(ctx.pidFile);
  const record = buildAdoptedRecord({
    stackId: ctx.derived.stackId,
    projectRoot: ctx.projectRoot,
    listeners: listeners.own,
    ports: ctx.ports,
    services: SERVICES,
    previous,
    isAlive: processAlive,
  });
  for (const service of SERVICES) {
    const entry = record.services?.[service];
    if (!entry) continue;
    const listener = Number.isInteger(entry.listenerPid) ? entry.listenerPid : Number.isInteger(entry.pid) ? entry.pid : null;
    const previousLauncher = launcherPidOf(previous?.services?.[service]);
    const launcher =
      findLauncherAncestorPid(listener) ??
      (previousLauncher !== null && processAlive(previousLauncher) && looksLikeOurWrapper(previousLauncher)
        ? previousLauncher
        : null);
    record.services[service] = {
      ...entry,
      pid: launcher ?? entry.pid,
      launcherPid: launcher,
      listenerPid: listener,
    };
  }
  writeJson(ctx.pidFile, record);
  const written = writeLease({ record });
  const state = leaseState({ listeners: written.listeners });
  if (ctx.args.json) {
    console.log(
      JSON.stringify(
        {
          action: 'acquire',
          stackId: ctx.derived.stackId,
          projectRoot: ctx.projectRoot,
          leasePath: written.path,
          pidFile: ctx.pidFile,
          adoptedListeners: listeners.own,
          lease: leaseSummary(state),
          verdict: state.verdict.verdict,
          reasons: state.verdict.reasons,
          ok: state.checks.allOk,
        },
        null,
        2,
      ),
    );
  } else {
    console.log(`[dev-stack] acquired ${ctx.derived.stackId}: lease written to ${written.path}`);
    console.log(`[dev-stack] pid record written to ${ctx.pidFile} (${Object.keys(record.services).length} services)`);
    console.log(`  adopted  ${listeners.own.map((entry) => `${entry.service}:${entry.pid}@${entry.port}`).join(' ')}`);
    printLease(state);
    console.log(`[dev-stack] ${state.checks.allOk ? 'lease verifies' : 'lease written but does NOT verify (see mismatch above)'}`);
  }
  if (!state.checks.allOk) process.exitCode = 1;
}

export async function release() {
  const path = leasePath(ctx.projectRoot, ctx.derived.stackId);
  if (!existsSync(path)) {
    console.log(`[dev-stack] no lease at ${path}; nothing to release`);
    if (ctx.args.json) console.log(JSON.stringify({ action: 'release', stackId: ctx.derived.stackId, projectRoot: ctx.projectRoot, leasePath: path, existed: false, removed: false }, null, 2));
    return;
  }
  const { removed } = releaseLease({ projectRoot: ctx.projectRoot, stackId: ctx.derived.stackId });
  if (ctx.args.json) {
    console.log(JSON.stringify({ action: 'release', stackId: ctx.derived.stackId, projectRoot: ctx.projectRoot, leasePath: path, existed: true, removed }, null, 2));
  } else {
    console.log(`[dev-stack] released lease ${path} (removed=${removed}); processes untouched`);
    console.log('[dev-stack] note: 租约删掉后仍在跑的栈会被 status 判成 ghost —— 这是设计（没人认领的端口）；用 stop 收尾。');
  }
}
