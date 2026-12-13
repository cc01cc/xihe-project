// [dev-stack] stack-activity classification (idle tier, reserved names, in-use ancestry)
// and the `--selftest` case table that pins their contract.

import { existsSync, readdirSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { ctx } from './context.mts';
import { effectiveProtectedStacks, isProtectedStack } from './args.mts';

export const STACK_IDLE_DEFAULTS = Object.freeze({ minIdleMin: 30, staleMin: 180 });

const RESERVED_PREFIXES = Object.freeze(['xihe-w3-', 'xihe-e2e-']);

export function classifyIdleTier(idleMinutes, {
  minIdleMin = STACK_IDLE_DEFAULTS.minIdleMin,
  staleMin = STACK_IDLE_DEFAULTS.staleMin,
} = {}) {
  if (idleMinutes === null || idleMinutes === undefined || !Number.isFinite(idleMinutes)) return 'unknown';
  if (idleMinutes < minIdleMin) return 'active';
  if (idleMinutes <= staleMin) return 'idle';
  return 'stale';
}

export function isReservedName(name) {
  return RESERVED_PREFIXES.some((prefix) => String(name ?? '').startsWith(prefix));
}

export const IN_USE_CMD_RE = /(^|[\\/\s"])(cargo|rustc|mvn|mvnw|vitest|pytest|playwright)(\.exe|\.cmd)?\b|node(\.exe)?\s+.*(test|spec)|xihe-runtime-[0-9a-f]+\.exe/i;

export function isInUseByAncestor({ pid, table, maxDepth = 8 } = {}) {
  if (!Number.isInteger(pid) || pid <= 0) return { inUse: true, reason: 'pid-unknown' };
  if (!table || table.size === 0) return { inUse: true, reason: 'process-table-unavailable' };
  let current = pid;
  const seen = [];
  for (let depth = 0; depth < maxDepth && current > 0; depth += 1) {
    const info = table.get(current);
    if (!info) {
      return depth === 0
        ? { inUse: true, reason: 'pid-not-in-table' }
        : { inUse: false, reason: 'chain-ended', chain: seen };
    }
    const cmd = String(info.commandLine ?? '');
    seen.push({ pid: current, matched: IN_USE_CMD_RE.test(cmd) });
    if (IN_USE_CMD_RE.test(cmd)) return { inUse: true, reason: `ancestor:${current}`, chain: seen };
    current = Number(info.parentPid) || 0;
  }
  return { inUse: false, reason: 'no-ancestor-match', chain: seen };
}

export function stackActivityFacts({
  now = Date.now(),
  stamps = [],
  listeners = [],
  containers = [],
  claim = null,
  reservation = null,
  hasTrace = false,
  protectedSlot = false,
  minIdleMin = STACK_IDLE_DEFAULTS.minIdleMin,
  staleMin = STACK_IDLE_DEFAULTS.staleMin,
} = {}) {
  const lastActivityAt = stamps.length === 0
    ? null
    : new Date(Math.max(...stamps.map((entry) => entry.ms))).toISOString();
  const idleMinutes = lastActivityAt === null ? null : Math.round((now - Date.parse(lastActivityAt)) / 60000);
  const hasRunningProcess = listeners.length > 0 || containers.some((entry) => entry.state === 'running');
  const tier = classifyIdleTier(idleMinutes, { minIdleMin, staleMin });
  const claimReserved = claim !== null && /^reservation:/i.test(claim);
  const skipReason = reservation !== null ? `reserved-prefix:${reservation}`
    : claimReserved ? `reservation:${claim}`
      : protectedSlot ? 'protected-slot'
        : tier === 'unknown' ? 'activity-unknown'
          : tier === 'idle' ? 'idle'
            : null;
  const reclaimable = tier === 'stale' && skipReason === null
    && (hasTrace || containers.length > 0);
  return { lastActivityAt, idleMinutes, hasRunningProcess, reclaimable, tier, skipReason };
}

export function newestMtimeMs(path) {
  let newest = null;
  try {
    if (!existsSync(path)) return null;
    const st = statSync(path);
    if (!st.isDirectory()) return st.mtimeMs;
    for (const entry of readdirSync(path, { withFileTypes: true })) {
      const child = join(path, entry.name);
      let childMs = null;
      try {
        const childSt = statSync(child);
        childMs = childSt.isDirectory() ? newestMtimeMs(child) : childSt.mtimeMs;
      } catch {
        childMs = null;
      }
      if (childMs !== null && (newest === null || childMs > newest)) newest = childMs;
    }
    return newest;
  } catch {
    return newest;
  }
}

export function selftest() {
  const cases = [];
  const check = (name, actual, expected) => cases.push({
    name,
    ok: JSON.stringify(actual) === JSON.stringify(expected),
    actual,
    expected,
  });
  check('tier-29', classifyIdleTier(29), 'active');
  check('tier-30', classifyIdleTier(30), 'idle');
  check('tier-180', classifyIdleTier(180), 'idle');
  check('tier-181', classifyIdleTier(181), 'stale');
  check('tier-null', classifyIdleTier(null), 'unknown');
  check('reserved-w3', isReservedName('xihe-w3-postgres-1'), true);
  check('reserved-e2e', isReservedName('xihe-e2e-postgres-1'), true);
  check('reserved-normal', isReservedName('xihe-stack-4-postgres-1'), false);
  const table = new Map([
    [100, { parentPid: 200, commandLine: 'docker-entrypoint.sh sleep infinity' }],
    [200, { parentPid: 300, commandLine: '"C:\\Program Files\\nodejs\\node.exe" x.mjs' }],
    [300, { parentPid: 0, commandLine: 'cargo test -p xihe-runtime' }],
    [400, { parentPid: 0, commandLine: 'C:\\Windows\\explorer.exe' }],
  ]);
  check('in-use-via-cargo', isInUseByAncestor({ pid: 100, table }).inUse, true);
  check('in-use-none', isInUseByAncestor({ pid: 400, table }).inUse, false);
  check('in-use-pid-unknown', isInUseByAncestor({ pid: null, table }).inUse, true);
  check('in-use-empty-table', isInUseByAncestor({ pid: 100, table: new Map() }).inUse, true);
  check('in-use-pid-not-in-table', isInUseByAncestor({ pid: 999, table }).inUse, true);
  check('protected-none-empty', effectiveProtectedStacks({ protectNone: true }).size, 0);
  check('protected-append', effectiveProtectedStacks({ protectNames: ['stack-9'] }).has('stack-9'), true);
  check('protected-failclosed-empty', isProtectedStack('', new Set()), true);
  check('protected-hit-stack2', isProtectedStack('stack-2', new Set(['stack-2'])), true);
  check('protected-miss', isProtectedStack('stack-9', new Set(['stack-2'])), false);
  const failed = cases.filter((entry) => !entry.ok);
  if (ctx.args.json) console.log(JSON.stringify({ cases, failed: failed.length }, null, 2));
  else {
    for (const entry of cases) {
      console.log(`  ${entry.ok ? 'PASS' : 'FAIL'} ${entry.name}` +
        (entry.ok ? '' : ` actual=${JSON.stringify(entry.actual)} expected=${JSON.stringify(entry.expected)}`));
    }
    console.log(`[dev-stack] selftest ${cases.length - failed.length}/${cases.length} pass`);
  }
  if (failed.length > 0) process.exitCode = 1;
}
