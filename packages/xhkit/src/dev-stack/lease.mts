// [dev-stack] lease file primitives and listener identity: write/claim/renew/read/print.

import { DEFAULT_STALE_AFTER_MS, acquireLease, computeVerdict, crossCheckLease, leasePath, readLease, renewLease } from '../lib/stack-lease.mts';
import { classifyListener, stackListeners } from '../lib/stack-orphan.mts';
import { IDENTITY_SOURCE, findLauncherAncestorPid, launcherPidOf, listenerPidOf, resolveServiceIdentity } from '../lib/stack-identity.mts';
import { ctx } from './context.mts';
import { SERVICES, currentCpVersion } from './context.mts';
import { looksLikeOurWrapper, processAlive } from './probe.mts';

export function resolveOwnLauncher(service, entry, facts = listenFacts()) {
  const ownListenerPid = facts.own.find((item) => item.port === ctx.ports[service])?.pid ?? null;
  const identity = resolveServiceIdentity({
    entry,
    listenerPid: ownListenerPid,
    isAlive: processAlive,
    isWrapper: looksLikeOurWrapper,
    findLauncherAncestor: findLauncherAncestorPid,
  });
  if (identity.identitySource === IDENTITY_SOURCE.unverified) return null;
  return { launcher: identity.launcherPid, listener: identity.listenerPid, via: identity.identitySource };
}

function leasePorts(p = ctx.ports) {
  return Object.fromEntries(SERVICES.map((service) => [service, p[service]]));
}

export function listenFacts(p = ctx.ports) {
  const own = [];
  const external = [];
  for (const listener of stackListeners(Object.values(p))) {
    const decision = classifyListener(listener, { ports: p });
    if (decision.kind === 'unsupported') break;
    const base = {
      port: listener.port,
      pid: listener.pid,
      name: listener.name ?? '',
      service: decision.service ?? null,
      startedAt: listener.startedAt ?? null,
    };
    if (decision.kind === 'kill') own.push(base);
    else external.push({ ...base, cmdline: listener.cmdline ?? '' });
  }
  return { own, external };
}

function observedPids(record, listeners, p = ctx.ports) {
  const pids = {};
  for (const service of SERVICES) {
    const entry = record?.services?.[service];
    const launcher = launcherPidOf(entry);
    const listener = listenerPidOf(entry) ?? listeners.own.find((item) => item.port === p[service])?.pid ?? null;
    if (launcher === null && listener === null) continue;
    pids[service] = { launcher, listener };
  }
  return pids;
}

export function writeLease({ d = ctx.derived, p = ctx.ports, record, phase = 'started' }) {
  const listeners = listenFacts(p);
  const lease = acquireLease({
    projectRoot: ctx.projectRoot,
    stackId: d.stackId,
    ports: leasePorts(p),
    pids: observedPids(record, listeners, p),
    instanceId: ctx.instanceId,
    cpVersion: currentCpVersion(),
    now: Date.now(),
    phase,
  });
  return { lease, listeners, path: leasePath(ctx.projectRoot, d.stackId) };
}

export function claimStarting({ d = ctx.derived, p = ctx.ports, record = null } = {}) {
  const lease = acquireLease({
    projectRoot: ctx.projectRoot,
    stackId: d.stackId,
    ports: leasePorts(p),
    pids: observedPids(record, { own: [] }, p),
    instanceId: ctx.instanceId,
    cpVersion: null,
    now: Date.now(),
    phase: 'starting',
  });
  return { lease, path: leasePath(ctx.projectRoot, d.stackId) };
}

export function leaseState({ d = ctx.derived, p = ctx.ports, listeners = null, cpVersion = undefined } = {}) {
  const now = Date.now();
  const path = leasePath(ctx.projectRoot, d.stackId);
  const facts = listeners ?? listenFacts(p);
  const { lease, corrupt } = readLease(path);
  const checks = crossCheckLease({
    lease,
    facts: {
      stackId: d.stackId,
      instanceId: ctx.instanceId,
      projectRoot: ctx.projectRoot,
      expectedPorts: leasePorts(p),
      listeners: facts,
      isAlive: processAlive,
      cpVersion: cpVersion === undefined ? currentCpVersion() : cpVersion,
      now,
    },
  });
  const alivePids = Object.values(lease?.pids ?? {})
    .flatMap((entry) => [entry?.launcher, entry?.listener])
    .filter((pid) => Number.isInteger(pid) && pid > 0);
  const verdict = computeVerdict({
    lease,
    listeners: facts,
    corrupt,
    pidAlive: alivePids.some((pid) => processAlive(pid)),
    checks: checks.checks,
    now,
  });
  return { path, lease, corrupt, checks, verdict, listeners: facts };
}

export function leaseSummary(state) {
  return {
    path: state.path,
    exists: state.lease !== null || state.corrupt,
    corrupt: state.corrupt,
    instanceId: state.lease?.instanceId ?? null,
    startedAt: state.lease?.startedAt ?? null,
    heartbeatAt: state.lease?.heartbeatAt ?? null,
    ageMs: state.verdict.leaseAgeMs,
    fresh: state.verdict.leaseFresh,
    state: state.verdict.leaseState,
    cpVersion: state.lease?.cpVersion ?? null,
    pids: state.lease?.pids ?? null,
    releaseFailed: state.lease?.releaseFailed ?? null,
    checks: state.checks.checks,
    mismatch: state.checks.mismatches,
    unverifiable: state.checks.unverifiable,
    skipped: state.checks.skipped,
    allOk: state.checks.allOk,
    selfHeal: state.checks.checks.some((check) => check.code === 'lease-incarnation-stale')
      ? `node packages/xhkit/src/dev-stack.mts acquire --stack ${ctx.derived.stackId.replace(/^stack-/, '')}`
      : null,
  };
}

export function refreshHeartbeat(state, { factsOk = false, d = ctx.derived } = {}) {
  if (!state.lease) return false;
  if (!factsOk) return false;
  if (state.checks.unverifiable.length > 0) return false;
  return renewLease({ projectRoot: ctx.projectRoot, stackId: d.stackId }).renewed;
}

export function coldLeaseHint({ leaseState, ageMs }) {
  if (leaseState !== 'cold' || !Number.isFinite(ageMs)) return null;
  const ageMin = Math.round(ageMs / 60000);
  const ttlMin = Math.round(DEFAULT_STALE_AFTER_MS / 60000);
  return (
    `P3 lease-cold  ${ageMin}min > ${ttlMin}min：这段时间没有一次「事实核过」的核对（不是故障，不影响 verdict/退出码）。` +
    `自动续租的准入是**独立事实全绿**（端口在听 + HTTP 就绪 + PG 在，不看记录里的 pid）；事实不绿时不会续 —— 那时先修事实，` +
    `租约字段过期另算（那是 P2 lease-incarnation-stale，跑 acquire 自愈）`
  );
}

export function printLease(state, { indent = '  ' } = {}) {
  const { verdict, reasons } = state.verdict;
  console.log(`${indent}verdict  ${verdict ?? '-'} (${reasons.join(' ') || 'no signals'})`);
  console.log(
    `${indent}lease    ${state.path} exists=${state.lease !== null || state.corrupt}` +
      ` corrupt=${state.corrupt} instance=${state.lease?.instanceId ?? '-'}` +
      ` heartbeat=${state.lease?.heartbeatAt ?? '-'} age=${state.verdict.leaseAgeMs ?? '-'}ms` +
      ` cpVersion=${state.lease?.cpVersion ?? '-'} startedAt=${state.lease?.startedAt ?? '-'}` +
      ` state=${state.verdict.leaseState ?? '-'}`,
  );
  const cold = coldLeaseHint({ leaseState: state.verdict.leaseState, ageMs: state.verdict.leaseAgeMs });
  if (cold) console.log(`${indent}  ${cold}`);
  for (const check of state.checks.checks) {
    if (check.code === 'ok' || check.code === 'skipped' || check.code === 'lease-cold') continue;
    console.log(`${indent}  ${check.code.padEnd(22)} ${check.field} expected=${JSON.stringify(check.expected)} actual=${JSON.stringify(check.actual)}`);
  }
  if (state.checks.checks.some((check) => check.code === 'lease-incarnation-stale')) {
    const stackNo = ctx.derived.stackId.replace(/^stack-/, '');
    console.log(
      `${indent}  P2 lease-incarnation-stale  租约记的是**上一代进程**（不是服务故障）` +
        ` ⇒ 自愈：node packages/xhkit/src/dev-stack.mts acquire --stack ${stackNo}`,
    );
  }
  if (state.checks.checks.length > 0 && state.checks.mismatches.length === 0 && state.checks.unverifiable.length === 0) {
    console.log(`${indent}  all ${state.checks.checks.length} lease fields verified`);
  }
}
