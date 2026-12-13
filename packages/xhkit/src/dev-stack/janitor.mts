// [dev-stack] janitor facts collection and the `gc --stacks` sweep.

import { spawnSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { DEFAULT_STALE_AFTER_MS, leasePath, leaseStaleness, readLease } from '../lib/stack-lease.mts';
import { classifyListener, stackListeners } from '../lib/stack-orphan.mts';
import { isOurWrapper, processTable } from '../lib/stack-identity.mts';
import { STACK_IDS, deriveStack } from '../lib/stack-ports.mts';
import { ctx } from './context.mts';
import { STACK_IDLE_DEFAULTS, isInUseByAncestor, isReservedName, newestMtimeMs, stackActivityFacts } from './activity.mts';
import { JANITOR_PROTECTED_STACKS, effectiveProtectedStacks, isProtectedStack } from './args.mts';
import { scriptPath } from './context.mts';
import { containerActivity, formatBytes, freeBytesOf, listPgContainers } from './ops.mts';
import { processAlive } from './probe.mts';

export function collectJanitorFacts({ withContainers = true } = {}) {
  const now = Date.now();
  const isStackPidAlive = (pid) => processAlive(pid) && isOurWrapper(pid);
  const isPidRecycled = (pid) => processAlive(pid) && !isOurWrapper(pid);
  const targets = [];
  const byPort = new Map();
  for (const stackId of STACK_IDS) {
    let d;
    try {
      d = deriveStack(stackId);
    } catch {
      continue;
    }
    if (ctx.args.explicitStack && d.stackId !== ctx.derived.stackId) continue;
    targets.push(d);
    for (const port of Object.values(d.ports)) byPort.set(port, d.stackId);
  }
  const listenersByStack = new Map(targets.map((d) => [d.stackId, { own: [], external: [] }]));
  for (const listener of stackListeners([...byPort.keys()])) {
    const stackId = byPort.get(listener.port);
    const d = targets.find((candidate) => candidate.stackId === stackId);
    if (!d) continue;
    const decision = classifyListener(listener, { ports: d.ports });
    if (decision.kind === 'unsupported') continue;
    const bucket = listenersByStack.get(stackId);
    const base = { port: listener.port, pid: listener.pid, name: listener.name ?? '', service: decision.service ?? null };
    if (decision.kind === 'kill') bucket.own.push(base);
    else bucket.external.push(base);
  }
  const docker = withContainers ? listPgContainers() : { ok: false, error: 'not queried (containers disabled)', containers: [] };
  const findings = targets.map((d) => {
    const p = d.ports;
    const path = leasePath(ctx.projectRoot, d.stackId);
    const { lease, corrupt } = readLease(path);
    const staleness = leaseStaleness(lease, { now, staleAfterMs: DEFAULT_STALE_AFTER_MS, isPidAlive: isStackPidAlive });
    const pidFileForStack = join(resolve(ctx.projectRoot, d.logDir), 'dev-stack-pids.json');
    const listeners = listenersByStack.get(d.stackId) ?? { own: [], external: [] };
    const expectedName = `${d.composeProject}-postgres-1`;
    const container = docker.containers.find((entry) => entry.name === expectedName) ?? null;
    const containerOwned = container !== null && container.project === d.composeProject && container.hostPort === p.postgres;
    const ownTrace = lease !== null || corrupt || existsSync(pidFileForStack);
    const reasons = [];
    let decision = 'keep';
    if (staleness.claim !== null) {
      decision = 'skip-claimed';
      reasons.push(`claimed-by:${staleness.claim}`);
    } else if (staleness.transition) {
      decision = 'skip-transition';
      reasons.push(`phase:${staleness.phase}-fresh`);
    } else if (!ownTrace && container === null) {
      decision = 'skip-no-trace';
      reasons.push('no-lease-no-pidfile-no-container');
    } else if (!staleness.shaped) {
      reasons.push(corrupt ? 'lease-corrupt' : 'lease-missing');
    } else if (staleness.heartbeatAgeMs === null) {
      reasons.push('heartbeat-unreadable');
    } else if (staleness.heartbeatFresh) {
      reasons.push(`heartbeat-fresh:${staleness.heartbeatAgeMs}ms`);
    } else if (staleness.pidAlive) {
      reasons.push(`pid-alive:${staleness.alivePids.join(',')}`);
    } else if (staleness.recordedPids.some((pid) => isPidRecycled(pid))) {
      reasons.push(`pid-recycled:${staleness.recordedPids.filter((pid) => isPidRecycled(pid)).join(',')}`);
      decision = listeners.own.length === 0 ? 'stale' : 'keep';
      if (decision === 'stale') reasons.push('service-ports-free');
    } else if (listeners.own.length > 0) {
      reasons.push(`own-ports-busy:${listeners.own.map((entry) => entry.port).join(',')}`);
    } else {
      decision = 'stale';
      reasons.push(`heartbeat-stale:${staleness.heartbeatAgeMs}ms`, 'all-recorded-pids-dead', 'service-ports-free');
    }
    if (decision === 'stale' && JANITOR_PROTECTED_STACKS.has(d.stackId)) {
      decision = 'skip-protected';
      reasons.push('protected-slot');
    }
    return {
      stackId: d.stackId,
      index: String(d.stackId).replace(/^stack-/, ''),
      ports: p,
      leasePath: path,
      leaseExists: lease !== null,
      leaseCorrupt: corrupt,
      phase: staleness.phase,
      heartbeatAt: staleness.heartbeatAt,
      heartbeatAgeMs: staleness.heartbeatAgeMs,
      heartbeatFresh: staleness.heartbeatFresh,
      recordedPids: staleness.recordedPids,
      alivePids: staleness.alivePids,
      pidAlive: staleness.pidAlive,
      recycledPids: staleness.recordedPids.filter((pid) => isPidRecycled(pid)),
      claim: staleness.claim,
      ownPorts: listeners.own.map((entry) => entry.port),
      externalPorts: listeners.external.map((entry) => entry.port),
      ownTrace,
      pidFileExists: existsSync(pidFileForStack),
      container,
      containerOwned,
      protected: JANITOR_PROTECTED_STACKS.has(d.stackId),
      decision,
      reasons,
    };
  });
  return { findings, docker };
}

export async function gcStacks() {
  const minIdleMin = ctx.args.minIdleMin ?? STACK_IDLE_DEFAULTS.minIdleMin;
  const staleMin = ctx.args.staleMin ?? STACK_IDLE_DEFAULTS.staleMin;
  const now = Date.now();
  const protectSet = effectiveProtectedStacks(ctx.args);
  if (ctx.args.protectNone) {
    console.error('[dev-stack] WARN --protect-none：静态保护名单已清空（stack-1/2/5 也可被回收；仅供反证，勿在收口窗使用）');
  }
  const targets = [];
  const byPort = new Map();
  for (const stackId of STACK_IDS) {
    let d;
    try {
      d = deriveStack(stackId);
    } catch {
      continue;
    }
    if (ctx.args.explicitStack && d.stackId !== ctx.derived.stackId) continue;
    targets.push(d);
    for (const port of Object.values(d.ports)) byPort.set(port, d.stackId);
  }

  const listenersByStack = new Map(targets.map((d) => [d.stackId, []]));
  const listenerPorts = ctx.args.listenerCheck === 'off' ? [] : stackListeners([...byPort.keys()]);
  for (const listener of listenerPorts) {
    const stackId = byPort.get(listener.port);
    if (!stackId) continue;
    const d = targets.find((candidate) => candidate.stackId === stackId);
    if (!d) continue;
    if (classifyListener(listener, { ports: d.ports }).kind !== 'kill') continue;
    listenersByStack.get(stackId).push(listener);
  }

  const docker = ctx.args.dockerCheck === 'off'
    ? { ok: false, error: 'not queried (--docker-check off)', containers: [] }
    : listPgContainers();
  const containerNames = docker.ok ? docker.containers.map((entry) => entry.name) : [];
  const activity = containerActivity(containerNames);
  const procTable = processTable();
  const inUseOf = (containerName) => {
    const probe = spawnSync('docker', ['inspect', '--format', '{{.State.Pid}}', containerName], { encoding: 'utf8', windowsHide: true });
    if (probe.status !== 0) return { inUse: true, reason: 'state-pid-unreadable' };
    const pid = Number.parseInt(String(probe.stdout ?? '').trim(), 10);
    return isInUseByAncestor({ pid, table: procTable });
  };

  const results = [];
  for (const d of targets) {
    const leaseFile = leasePath(ctx.projectRoot, d.stackId);
    const { lease, corrupt } = readLease(leaseFile);
    const stackPidFile = join(resolve(ctx.projectRoot, d.logDir), 'dev-stack-pids.json');
    const stackStateDir = resolve(ctx.projectRoot, `.xihe-stacks/${d.index}`);
    const containers = docker.ok
      ? docker.containers.filter((entry) => entry.name.startsWith(`${d.composeProject}-`))
      : [];
    const listeners = listenersByStack.get(d.stackId) ?? [];

    const stamps = [];
    const push = (source, ms) => {
      if (Number.isFinite(ms)) stamps.push({ source, ms });
    };
    push('lease-heartbeat', Date.parse(lease?.heartbeatAt ?? ''));
    push('pid-file-mtime', newestMtimeMs(stackPidFile));
    push('stack-dir-mtime', newestMtimeMs(stackStateDir));
    for (const container of containers) push(`container:${container.name}`, activity.byName[container.name]?.lastMs ?? null);
    for (const listener of listeners) push(`listener:${listener.port}`, Date.parse(listener.startedAt ?? ''));

    const claim = (lease && [lease.who, lease.owner, lease.claimedBy]
      .find((value) => typeof value === 'string' && value.trim() !== '')) ?? null;
    const reservation = [d.composeProject, ...containers.map((entry) => entry.name)]
      .find((name) => isReservedName(name)) ?? null;
    const protectedSlot = isProtectedStack(d.stackId, protectSet);
    const facts = stackActivityFacts({
      now, stamps, listeners, containers, claim, reservation, protectedSlot,
      hasTrace: lease !== null || corrupt,
      minIdleMin, staleMin,
    });
    let { skipReason } = facts;
    let reclaimable = facts.reclaimable;
    const { lastActivityAt, idleMinutes, hasRunningProcess, tier } = facts;
    const inUse = [];
    if (reclaimable) {
      for (const container of containers) {
        const probe = inUseOf(container.name);
        if (probe.inUse) inUse.push({ name: container.name, reason: probe.reason });
      }
      if (inUse.length > 0) {
        reclaimable = false;
        skipReason = `in-use:${inUse.map((entry) => entry.reason).join(',')}`;
      }
    }

    results.push({
      stackId: d.stackId,
      index: String(d.index),
      composeProject: d.composeProject,
      tier,
      lastActivityAt,
      idleMinutes,
      hasRunningProcess,
      claim,
      reservation,
      protectedSlot,
      protected: protectedSlot,
      reclaimable,
      skipReason,
      inUse,
      activitySources: stamps.map((entry) => ({ source: entry.source, at: new Date(entry.ms).toISOString() })),
      leaseExists: lease !== null,
      leaseCorrupt: corrupt,
      listeningPorts: listeners.map((entry) => entry.port),
      containers: containers.map((entry) => ({
        name: entry.name,
        state: entry.state,
        hostPort: entry.hostPort,
        startedAt: activity.byName[entry.name]?.startedAt ?? null,
        finishedAt: activity.byName[entry.name]?.finishedAt ?? null,
      })),
    });
  }

  const counts = {
    active: results.filter((entry) => entry.tier === 'active').length,
    idle: results.filter((entry) => entry.tier === 'idle').length,
    stale: results.filter((entry) => entry.tier === 'stale').length,
    unknown: results.filter((entry) => entry.tier === 'unknown').length,
  };
  const reclaimPlan = results.filter((entry) => entry.reclaimable);

  const dockerPsSnapshot = () => (spawnSync(
    'docker',
    ['ps', '-a', '--filter', 'name=xihe-stack', '--format', '{{.Names}}|{{.State}}'],
    { encoding: 'utf8', windowsHide: true },
  ).stdout ?? '');
  const beforeSnapshot = ctx.args.apply ? dockerPsSnapshot() : null;
  const freeBefore = ctx.args.apply ? freeBytesOf(ctx.projectRoot) : null;

  const applied = [];
  const failures = [];
  if (ctx.args.apply) {
    for (const entry of reclaimPlan) {
      const owned = entry.containers;
      const stopArgs = [scriptPath, 'stop', '--stack', entry.index, '--cwd', ctx.projectRoot, ...(owned.length > 0 ? ['--with-pg'] : [])];
      console.log(`[dev-stack] gc --apply stop ${entry.stackId} (idle ${entry.idleMinutes}m): node packages/xhkit/src/dev-stack.mts ${stopArgs.slice(1).join(' ')}`);
      const stopResult = spawnSync(process.execPath, stopArgs, { cwd: ctx.projectRoot, encoding: 'utf8', windowsHide: true });
      for (const line of `${stopResult.stdout ?? ''}${stopResult.stderr ?? ''}`.split(/\r?\n/).filter(Boolean)) {
        console.log(`    ${line}`);
      }
      if (stopResult.status !== 0) failures.push({ stackId: entry.stackId, stage: 'stop', exit: stopResult.status });
      applied.push({ stackId: entry.stackId, stage: 'stop', exit: stopResult.status });

      for (const container of owned) {
        const removed = spawnSync('docker', ['rm', '-f', container.name], { encoding: 'utf8', windowsHide: true });
        const detail = `${removed.stdout ?? ''}${removed.stderr ?? ''}`.trim();
        if (removed.status !== 0) failures.push({ stackId: container.name, stage: 'docker-rm', exit: removed.status, detail });
        applied.push({ stackId: container.name, stage: 'docker-rm', exit: removed.status });
        console.log(`[dev-stack] docker rm -f ${container.name} => exit ${removed.status}${detail ? ` ${detail}` : ''}`);
      }
    }
  }

  const afterSnapshot = ctx.args.apply ? dockerPsSnapshot() : null;
  const freeAfter = ctx.args.apply ? freeBytesOf(ctx.projectRoot) : null;

  const displayResults = ctx.args.apply
    ? results.map((entry) => {
        const stillThere = entry.containers.filter((container) => {
          const probe = spawnSync(
            'docker',
            ['inspect', '--format', '{{.State.Status}}', container.name],
            { encoding: 'utf8', windowsHide: true },
          );
          return probe.status === 0;
        });
        if (stillThere.length === entry.containers.length) return entry;
        return { ...entry, containers: stillThere, reclaimable: false, reclaimed: true };
      })
    : results;

  if (ctx.args.json) {
    console.log(JSON.stringify({
      action: 'gc',
      mode: 'stacks',
      projectRoot: ctx.projectRoot,
      dryRun: !ctx.args.apply,
      killed: 0,
      thresholds: { minIdleMin, staleMin },
      dockerAvailable: docker.ok,
      dockerError: docker.error,
      containerActivityError: activity.error,
      stacks: results.length,
      counts,
      reclaimable: reclaimPlan.map((entry) => entry.stackId),
      findings: results,
      applied,
      failures,
      diskFree: ctx.args.apply
        ? { before: formatBytes(freeBefore), after: formatBytes(freeAfter) }
        : null,
      dockerPs: ctx.args.apply ? { before: beforeSnapshot, after: afterSnapshot } : null,
    }, null, 2));
  } else {
    console.log(`[dev-stack] gc --stacks (${ctx.args.apply ? 'apply' : 'dry-run, read-only'}) cwd=${ctx.projectRoot}`
      + ` minIdle=${minIdleMin}m stale=${staleMin}m`);
    if (!docker.ok) console.log(`  WARN docker ps unavailable: ${docker.error}（容器侧判不了，不当作没有容器）`);
    if (!activity.ok) console.log(`  WARN docker inspect unavailable: ${activity.error}（容器活动时刻未知）`);
    for (const entry of displayResults) {
      const label = entry.reclaimed ? 'RECLAIMED' : entry.reclaimable ? 'RECLAIM' : 'keep';
      console.log(`  ${entry.stackId.padEnd(8)} ${label.padEnd(8)} tier=${entry.tier}` +
        ` idle=${entry.idleMinutes === null ? '?' : `${entry.idleMinutes}m`}` +
        ` running=${entry.hasRunningProcess}` +
        ` protected=${entry.protected}` +
        `${entry.skipReason ? ` why-skip=${entry.skipReason}` : ''}`);
      console.log(`    lastActivityAt ${entry.lastActivityAt ?? 'unknown'}` +
        `${entry.claim ? ` claim=${entry.claim}` : ''}` +
        ` ports=${entry.listeningPorts.join(',') || '-'}`);
      for (const container of entry.containers) {
        console.log(`    container ${container.name} state=${container.state}`
          + ` started=${container.startedAt ?? '-'} finished=${container.finishedAt ?? '-'}`);
      }
    }
    console.log(`[dev-stack] stacks=${results.length} active=${counts.active}/idle=${counts.idle}`
      + `/stale=${counts.stale}/unknown=${counts.unknown} reclaimable=${reclaimPlan.length}`
      + `${reclaimPlan.length > 0 ? ` (${reclaimPlan.map((entry) => entry.stackId).join(',')})` : ''}`);
    if (!ctx.args.apply && reclaimPlan.length > 0) {
      console.log('[dev-stack] 处置：node packages/xhkit/src/dev-stack.mts gc --stacks --apply（默认关闭；W3 收口前不要开）');
    }
    if (ctx.args.apply) {
      console.log(`[dev-stack] disk free ${formatBytes(freeBefore)} => ${formatBytes(freeAfter)}`);
      console.log(`[dev-stack] applied ${applied.length} step(s), failures=${failures.length}`);
      for (const failure of failures) {
        console.log(`  FAIL ${failure.stackId} ${failure.stage} exit=${failure.exit ?? '?'} ${failure.detail ?? ''}`);
      }
    }
  }
}
