import { mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';

export const LEASE_VERSION = 2;

export const DEFAULT_STALE_AFTER_MS = 10 * 60 * 1000;

export const LEASE_PHASES = Object.freeze(['starting', 'started', 'stopping']);

export const DEFAULT_LEASE_PHASE = 'started';

export const TRANSITION_PHASES = Object.freeze(['starting', 'stopping']);

const STACK_ID_RE = /^stack-(\d+)$/;

const NON_BLOCKING_CODES = new Set(['ok', 'skipped', 'unverifiable', 'lease-cold']);

export const INFORMATIONAL_CODES = new Set(['cp-version-mismatch']);

const COLD_CODE = 'lease-cold';

export function stackSlotOf(stackId) {
  const match = STACK_ID_RE.exec(String(stackId ?? ''));
  if (!match) throw new TypeError(`stack-lease: 非法 stackId: ${JSON.stringify(stackId)}（期望 stack-<n>）`);
  return Number(match[1]);
}

export function leasePath(projectRoot, stackId) {
  return resolve(projectRoot, '.xihe-stacks', String(stackSlotOf(stackId)), 'lease.json');
}

export function pathKey(value) {
  return String(value ?? '')
    .replaceAll('\\', '/')
    .replace(/\/+$/, '')
    .toLowerCase();
}

function isPlainObject(value) {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function isPidOrNull(value) {
  return value === null || (Number.isInteger(value) && value > 0);
}

function isTimestamp(value) {
  return typeof value === 'string' && !Number.isNaN(Date.parse(value));
}

export function isShapedLease(lease) {
  if (!isPlainObject(lease)) return false;
  if (lease.version !== LEASE_VERSION) return false;
  if (typeof lease.instanceId !== 'string' || lease.instanceId === '') return false;
  if (typeof lease.projectRoot !== 'string' || lease.projectRoot === '') return false;
  if (typeof lease.stackId !== 'string' || lease.stackId === '') return false;
  if (lease.phase !== undefined && !LEASE_PHASES.includes(lease.phase)) return false;
  if (!isTimestamp(lease.startedAt) || !isTimestamp(lease.heartbeatAt)) return false;
  if (lease.cpVersion !== null && typeof lease.cpVersion !== 'string') return false;
  if (!isPlainObject(lease.ports) || Object.keys(lease.ports).length === 0) return false;
  if (!Object.values(lease.ports).every((port) => Number.isInteger(port) && port > 0)) return false;
  if (!isPlainObject(lease.pids)) return false;
  for (const entry of Object.values(lease.pids)) {
    if (!isPlainObject(entry)) return false;
    if (!isPidOrNull(entry.launcher ?? null) || !isPidOrNull(entry.listener ?? null)) return false;
  }
  if (lease.releaseFailed !== undefined) {
    const failed = lease.releaseFailed;
    if (!isPlainObject(failed) || !isTimestamp(failed.at) || !Array.isArray(failed.services)) return false;
  }
  return true;
}

export function readLease(filePath) {
  let raw;
  try {
    raw = readFileSync(filePath, 'utf8');
  } catch (error) {
    if (error && error.code === 'ENOENT') return { lease: null, corrupt: false };
    if (error && error.code === 'EISDIR') return { lease: null, corrupt: true };
    return { lease: null, corrupt: true };
  }
  let parsed;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return { lease: null, corrupt: true };
  }
  if (!isShapedLease(parsed)) return { lease: null, corrupt: true };
  return { lease: parsed, corrupt: false };
}

function writeLeaseAtomic(filePath, lease) {
  mkdirSync(dirname(filePath), { recursive: true });
  const temp = `${filePath}.tmp-${process.pid}`;
  writeFileSync(temp, `${JSON.stringify(lease, null, 2)}\n`, 'utf8');
  renameSync(temp, filePath);
}

function normalizePids(pids) {
  if (!isPlainObject(pids)) return {};
  const out = {};
  for (const [service, entry] of Object.entries(pids)) {
    if (!isPlainObject(entry)) continue;
    out[service] = { launcher: entry.launcher ?? null, listener: entry.listener ?? null };
  }
  return out;
}

export function acquireLease({
  projectRoot,
  stackId,
  ports,
  pids = {},
  instanceId,
  cpVersion = null,
  phase = DEFAULT_LEASE_PHASE,
  now = Date.now(),
  staleAfterMs = DEFAULT_STALE_AFTER_MS,
} = {}) {
  if (!isPlainObject(ports) || Object.keys(ports).length === 0) {
    throw new TypeError('stack-lease: acquireLease 需要非空 ports');
  }
  if (!Object.values(ports).every((port) => Number.isInteger(port) && port > 0)) {
    throw new TypeError('stack-lease: acquireLease 的 ports 值必须是正整数端口');
  }
  if (typeof instanceId !== 'string' || instanceId === '') {
    throw new TypeError('stack-lease: acquireLease 需要非空 instanceId（租约必须能证明是谁写的）');
  }
  if (!LEASE_PHASES.includes(phase)) {
    throw new TypeError(`stack-lease: acquireLease 的 phase 非法: ${JSON.stringify(phase)}（期望 ${LEASE_PHASES.join('|')}）`);
  }
  const filePath = leasePath(projectRoot, stackId);
  const { lease: previous } = readLease(filePath);
  const previousFresh = previous !== null && now - Date.parse(previous.heartbeatAt) <= staleAfterMs;
  const lease = {
    version: LEASE_VERSION,
    instanceId,
    projectRoot: resolve(projectRoot),
    stackId,
    ports: { ...ports },
    pids: normalizePids(pids),
    cpVersion: typeof cpVersion === 'string' && cpVersion !== '' ? cpVersion : null,
    phase,
    startedAt: previousFresh ? previous.startedAt : new Date(now).toISOString(),
    heartbeatAt: new Date(now).toISOString(),
  };
  writeLeaseAtomic(filePath, lease);
  return lease;
}

export function leasePhase(lease) {
  const phase = lease?.phase;
  return LEASE_PHASES.includes(phase) ? phase : DEFAULT_LEASE_PHASE;
}

export function isTransitionLease(lease, { now = Date.now(), staleAfterMs = DEFAULT_STALE_AFTER_MS } = {}) {
  if (!isShapedLease(lease)) return false;
  if (!TRANSITION_PHASES.includes(leasePhase(lease))) return false;
  return now - Date.parse(lease.heartbeatAt) <= staleAfterMs;
}

export function leaseStaleness(lease, { now = Date.now(), staleAfterMs = DEFAULT_STALE_AFTER_MS, isPidAlive = () => false } = {}) {
  const shaped = isShapedLease(lease);
  const heartbeatAt = shaped ? lease.heartbeatAt : null;
  const heartbeatMs = shaped ? Date.parse(lease.heartbeatAt) : null;
  const heartbeatAgeMs = Number.isFinite(heartbeatMs) ? Math.max(0, now - heartbeatMs) : null;
  const heartbeatFresh = heartbeatAgeMs !== null && heartbeatAgeMs <= staleAfterMs;
  const recordedPids = shaped
    ? [...new Set(
        Object.values(lease.pids ?? {})
          .flatMap((entry) => [entry?.launcher, entry?.listener])
          .filter((pid) => Number.isInteger(pid) && pid > 0),
      )]
    : [];
  const alivePids = recordedPids.filter((pid) => {
    try {
      return isPidAlive(pid) === true;
    } catch {
      return false;
    }
  });
  const claim = shaped
    ? [lease.who, lease.owner, lease.claimedBy].find((value) => typeof value === 'string' && value.trim() !== '') ?? null
    : null;
  return {
    shaped,
    phase: shaped ? leasePhase(lease) : 'unknown',
    heartbeatAt,
    heartbeatAgeMs,
    heartbeatFresh,
    recordedPids,
    alivePids,
    pidAlive: alivePids.length > 0,
    claim: claim === null ? null : claim.trim(),
    transition: isTransitionLease(lease, { now, staleAfterMs }),
  };
}

export function setLeasePhase({ projectRoot, stackId, phase, now = Date.now() } = {}) {
  if (!LEASE_PHASES.includes(phase)) {
    throw new TypeError(`stack-lease: setLeasePhase 的 phase 非法: ${JSON.stringify(phase)}`);
  }
  const filePath = leasePath(projectRoot, stackId);
  const { lease } = readLease(filePath);
  if (lease === null) return { lease: null, updated: false };
  const next = { ...lease, phase, heartbeatAt: new Date(now).toISOString() };
  writeLeaseAtomic(filePath, next);
  return { lease: next, updated: true };
}

export function renewLease({ projectRoot, stackId, now = Date.now() } = {}) {
  const filePath = leasePath(projectRoot, stackId);
  const { lease } = readLease(filePath);
  if (lease === null) return { lease: null, renewed: false };
  const next = { ...lease, heartbeatAt: new Date(now).toISOString() };
  writeLeaseAtomic(filePath, next);
  return { lease: next, renewed: true };
}

export function markReleaseFailed({ projectRoot, stackId, services = [], reason = '', now = Date.now() } = {}) {
  const filePath = leasePath(projectRoot, stackId);
  const { lease } = readLease(filePath);
  if (lease === null) return { lease: null, marked: false };
  const next = {
    ...lease,
    releaseFailed: { at: new Date(now).toISOString(), services: [...services], reason: String(reason) },
  };
  writeLeaseAtomic(filePath, next);
  return { lease: next, marked: true };
}

export function releaseLease({ projectRoot, stackId } = {}) {
  const filePath = leasePath(projectRoot, stackId);
  const { lease, corrupt } = readLease(filePath);
  if (lease === null && !corrupt) return { removed: false };
  rmSync(filePath, { force: true });
  return { removed: true };
}

function normalizeListeners(listeners) {
  const source = isPlainObject(listeners) ? listeners : {};
  const own = Array.isArray(source.own) ? source.own : [];
  const external = Array.isArray(source.external) ? source.external : [];
  const portsOf = (entries) =>
    [...new Set(entries.map((entry) => (Number.isFinite(entry?.port) ? entry.port : null)).filter((port) => port !== null))];
  return { own, external, ownPorts: portsOf(own).sort((a, b) => a - b), externalPorts: portsOf(external).sort((a, b) => a - b) };
}

export function crossCheckLease({ lease = null, facts = {} } = {}) {
  const now = Number.isFinite(facts.now) ? facts.now : Date.now();
  const staleAfterMs = Number.isFinite(facts.staleAfterMs) ? facts.staleAfterMs : DEFAULT_STALE_AFTER_MS;
  const isAlive = typeof facts.isAlive === 'function' ? facts.isAlive : null;
  const listeners = normalizeListeners(facts.listeners);
  const listenerByPort = new Map();
  for (const entry of listeners.own) {
    if (Number.isFinite(entry?.port)) listenerByPort.set(entry.port, entry);
  }
  const checks = [];

  const record = (field, code, expected, actual) => {
    checks.push({ field, code, blocking: !NON_BLOCKING_CODES.has(code) && !INFORMATIONAL_CODES.has(code), expected, actual });
  };
  const expectEqual = (field, code, expected, actual) => record(field, expected === actual ? 'ok' : code, expected, actual);

  if (!isShapedLease(lease)) {
    record('shape', lease === null ? 'lease-missing' : 'lease-unusable', 'shaped-lease', lease === null ? null : 'unshaped');
    return finish();
  }

  expectEqual('version', 'version-mismatch', LEASE_VERSION, lease.version);
  expectEqual('stackId', 'stack-id-mismatch', facts.stackId ?? null, lease.stackId);
  expectEqual('projectRoot', 'project-root-mismatch', pathKey(facts.projectRoot ?? ''), pathKey(lease.projectRoot));
  expectEqual('instanceId', 'instance-mismatch', facts.instanceId ?? null, lease.instanceId);

  const heartbeatMs = Date.parse(lease.heartbeatAt);
  const ageMs = now - heartbeatMs;
  record('heartbeatAt', ageMs <= staleAfterMs ? 'ok' : COLD_CODE, `age<=${staleAfterMs}ms`, `${ageMs}ms`);
  record('startedAt', Date.parse(lease.startedAt) <= heartbeatMs ? 'ok' : 'started-at-order', `<=${lease.heartbeatAt}`, lease.startedAt);

  const expectedPorts = isPlainObject(facts.expectedPorts) ? facts.expectedPorts : null;
  for (const [service, port] of Object.entries(lease.ports)) {
    if (expectedPorts === null) record(`ports.${service}`, 'unverifiable', 'deriveStack()', port);
    else expectEqual(`ports.${service}`, 'port-declared-mismatch', expectedPorts[service] ?? null, port);

    const holder = listenerByPort.get(port);
    record(`ports.${service}.bind`, holder ? 'ok' : 'port-not-listening', `listen:${port}`, holder ? `pid:${holder.pid}` : 'silent');

    const declared = lease.pids?.[service];
    if (!declared) {
      record(`pids.${service}`, 'skipped', 'no-claim', null);
      continue;
    }
    const launcherPid = declared.launcher ?? null;
    const listenerPid = declared.listener ?? null;
    if (launcherPid === null && listenerPid === null) {
      record(`pids.${service}`, 'skipped', 'no-claim', null);
      continue;
    }
    if (isAlive === null) {
      record(`pids.${service}`, 'unverifiable', 'alive:launcher|listener', 'no-liveness-probe');
      continue;
    }
    const describe = (pid) => (pid === null ? '-' : isAlive(pid) ? String(pid) : 'dead');
    const deadKinds = ['launcher', 'listener'].filter((kind) => {
      const pid = kind === 'launcher' ? launcherPid : listenerPid;
      return pid !== null && !isAlive(pid);
    });
    const drifted = listenerPid !== null && holder !== undefined && holder !== null && listenerPid !== holder.pid;
    const expectedText = `launcher:${launcherPid ?? '-'}/listener:${listenerPid ?? '-'}`;
    if (deadKinds.length === 0 && !drifted) {
      record(`pids.${service}`, 'ok', expectedText, expectedText);
      continue;
    }
    const actualListener = holder !== undefined && holder !== null ? String(holder.pid) : describe(listenerPid);
    record(`pids.${service}`, 'lease-incarnation-stale', expectedText, `launcher:${describe(launcherPid)}/listener:${actualListener}`);
  }

  if (lease.cpVersion === null) record('cpVersion', 'skipped', 'no-claim', null);
  else if (typeof facts.cpVersion !== 'string' || facts.cpVersion === '') record('cpVersion', 'unverifiable', lease.cpVersion, null);
  else expectEqual('cpVersion', 'cp-version-mismatch', lease.cpVersion, facts.cpVersion);

  if (lease.releaseFailed === undefined) record('releaseFailed', 'skipped', 'no-claim', null);
  else record('releaseFailed', 'release-failed', 'absent', `${lease.releaseFailed.at} ${lease.releaseFailed.services.join(',')}`);

  return finish();

  function finish() {
    const mismatches = checks
      .filter((check) => check.blocking)
      .map(({ field, code, expected, actual }) => ({ field, code, expected, actual }));
    return {
      checks,
      mismatches,
      unverifiable: checks.filter((check) => check.code === 'unverifiable').map((check) => check.field),
      skipped: checks.filter((check) => check.code === 'skipped').map((check) => check.field),
      allOk: checks.every(
        (check) => check.code === 'ok' || check.code === 'skipped' || check.code === COLD_CODE || INFORMATIONAL_CODES.has(check.code),
      ),
    };
  }
}

export function computeVerdict({
  lease = null,
  listeners = {},
  pidAlive = false,
  now = Date.now(),
  staleAfterMs = DEFAULT_STALE_AFTER_MS,
  corrupt = false,
  checks = null,
} = {}) {
  const { ownPorts, externalPorts } = normalizeListeners(listeners);
  const reasons = [];
  const leaseValid = isShapedLease(lease);
  const heartbeatMs = leaseValid ? Date.parse(lease.heartbeatAt) : null;
  const leaseAgeMs = heartbeatMs === null ? null : Math.max(0, now - heartbeatMs);
  const leaseFresh = leaseValid && leaseAgeMs <= staleAfterMs;
  const leaseState = leaseValid ? (leaseFresh ? 'live' : 'cold') : null;
  const fieldMismatches = Array.isArray(checks)
    ? checks
        .filter(
          (check) =>
            check && check.code !== 'ok' && check.code !== 'skipped' && check.code !== COLD_CODE && !INFORMATIONAL_CODES.has(check.code),
        )
        .map((check) => check.code ?? 'mismatch')
    : [];
  const fieldsOk = fieldMismatches.length === 0;

  if (!leaseValid) reasons.push(corrupt ? 'lease-corrupt' : lease === null ? 'lease-missing' : 'lease-unusable');

  const expectedPorts = leaseValid ? [...new Set(Object.values(lease.ports))].sort((a, b) => a - b) : [];
  const missingPorts = expectedPorts.filter((port) => !ownPorts.includes(port));

  if (!leaseValid) {
    if (ownPorts.length > 0) {
      reasons.push(`own-listener-without-valid-lease:${ownPorts.join(',')}`);
      return finish('ghost');
    }
    reasons.push('no-own-listener');
    return finish(null);
  }

  if (!pidAlive) {
    reasons.push('lease-pid-dead');
    if (ownPorts.length > 0) {
      reasons.push(`own-listener-alive:${ownPorts.join(',')}`);
      return finish('orphan');
    }
    reasons.push('no-own-listener');
    return finish('stale');
  }

  if (ownPorts.length === 0) {
    reasons.push('no-own-listener');
    return finish('stale');
  }
  if (missingPorts.length > 0) {
    reasons.push(`ports-missing:${missingPorts.join(',')}`);
    return finish('stale');
  }
  if (!fieldsOk) {
    reasons.push(`fields-mismatch:${[...new Set(fieldMismatches)].join(',')}`);
    return finish('stale');
  }
  reasons.push(`ports-own:${ownPorts.join(',')}`);
  if (Array.isArray(checks)) reasons.push('fields-verified');
  return finish('healthy');

  function finish(verdict) {
    if (externalPorts.length > 0) reasons.push(`external-ports:${externalPorts.join(',')}`);
    return {
      verdict,
      reasons,
      ownPorts,
      missingPorts,
      externalPorts,
      leaseFresh,
      leaseAgeMs,
      leaseState,
      fieldMismatches,
    };
  }
}

export function readStackLease(projectRoot, stackId) {
  return readLease(leasePath(projectRoot, stackId));
}

export function leaseDir(projectRoot) {
  return resolve(projectRoot, '.xihe-stacks');
}
