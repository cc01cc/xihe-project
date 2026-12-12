import fs from 'node:fs';
import path from 'node:path';

export function readLockHolder(lockAbs, { fsImpl = fs, now = Date.now } = {}) {
  let raw;
  try {
    raw = fsImpl.readFileSync(lockAbs, 'utf8');
  } catch (error) {
    if (error?.code === 'ENOENT') return { kind: 'absent' };
    return {
      kind: 'holder',
      unreadable: true,
      pid: null,
      acquiredAt: null,
      ageMs: 0,
      payload: null,
    };
  }
  let stats = null;
  try {
    stats = fsImpl.statSync(lockAbs);
  } catch {
  }
  let parsed = null;
  try {
    parsed = JSON.parse(raw);
  } catch {
  }
  const ageMs = stats ? now() - stats.mtimeMs : 0;
  return {
    kind: 'holder',
    pid: Number.isInteger(parsed?.pid) ? parsed.pid : null,
    acquiredAt: typeof parsed?.acquiredAt === 'string' ? parsed.acquiredAt : null,
    ageMs,
    unreadable: false,
    payload: parsed && typeof parsed === 'object' ? parsed : null,
  };
}

export function tryCreateLock(lockAbs, { fsImpl = fs, payload = {} } = {}) {
  if (typeof fsImpl.mkdirSync === 'function') {
    try {
      fsImpl.mkdirSync(path.dirname(lockAbs), { recursive: true });
    } catch (error) {
      return { kind: 'unusable', path: lockAbs, reason: error?.code ?? 'unknown' };
    }
  }
  try {
    fsImpl.writeFileSync(lockAbs, `${JSON.stringify(payload)}\n`, { flag: 'wx', mode: 0o600 });
    return { kind: 'acquired', path: lockAbs };
  } catch (error) {
    if (error?.code === 'EEXIST') return { kind: 'held', path: lockAbs };
    return { kind: 'unusable', path: lockAbs, reason: error?.code ?? 'unknown' };
  }
}

export function isLockStale(holder, { staleMs, alive }) {
  if (!holder || holder.kind !== 'holder') return false;
  if (holder.unreadable) return holder.ageMs > staleMs;
  if (holder.pid === null) return holder.ageMs > staleMs;
  if (!alive(holder.pid)) return true;
  return holder.ageMs > staleMs;
}

export function releaseLock(lockAbs, { fsImpl = fs, pid = process.pid } = {}) {
  let holder;
  try {
    holder = JSON.parse(fsImpl.readFileSync(lockAbs, 'utf8'));
  } catch (error) {
    if (error?.code === 'ENOENT') return false;
    return false;
  }
  if (holder?.pid !== pid) return false;
  try {
    fsImpl.rmSync(lockAbs, { force: true });
    return true;
  } catch {
    return false;
  }
}

export function sweepStaleLock(lockAbs, { fsImpl = fs, staleMs, alive, now = Date.now } = {}) {
  const holder = readLockHolder(lockAbs, { fsImpl, now });
  if (holder.kind !== 'holder' || !isLockStale(holder, { staleMs, alive })) {
    return {
      swept: false,
      holder: holder.kind === 'holder' ? holder : null,
      parkedTo: null,
      error: null,
    };
  }
  const parkedTo = `${lockAbs}.stale-${now()}`;
  try {
    fsImpl.renameSync(lockAbs, parkedTo);
    return { swept: true, holder, parkedTo, error: null };
  } catch (error) {
    try {
      fsImpl.rmSync(lockAbs, { force: true });
      return { swept: true, holder, parkedTo: null, error: null };
    } catch (removeError) {
      return {
        swept: false,
        holder,
        parkedTo: null,
        error: removeError?.code ?? error?.code ?? 'unknown',
      };
    }
  }
}
