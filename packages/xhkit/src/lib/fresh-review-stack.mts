/**
 * Fresh WebUI review stack: pure planning rules for `dev-stack start --fresh-review`.
 *
 * The review stack must be reproducible: one exclusive stack slot, this stack's own
 * database, this stack's own data root, and a journal-free seed. The rules live here
 * (no IO, no docker) so they can be unit tested; `dev-stack.mts` only executes them.
 *
 * Two hard boundaries:
 * - Protected stacks (default stack-1/2/5) are never reset. stack-2 is the acceptance
 *   anchor, so a review command must not be able to clear it by accident.
 * - An environment override that points the workspace root / runtime state outside the
 *   derived stack directory makes "quarantine this stack's data" a lie. Refuse instead of
 *   moving or, worse, deleting another checkout's data.
 */
import { isAbsolute, relative, resolve } from 'node:path';

export const FRESH_REVIEW_PROTECTED_STACKS = Object.freeze(['stack-1', 'stack-2', 'stack-5']);

export class FreshReviewError extends Error {
  constructor(code, message) {
    super(`${code}: ${message}`);
    this.name = 'FreshReviewError';
    this.code = code;
  }
}

/**
 * A service fact is alive when either its recorded process or its port is present.
 * `dev-stack start` already owns the process/port facts; this function only judges.
 *
 * @param {{stackId: string, serviceFacts?: Array<{service: string, alive?: boolean, listening?: boolean}>,
 *          protectedStacks?: readonly string[]}} input
 * @returns {{ok: true} | {ok: false, code: string, reason: string}}
 */
export function validateFreshReviewTarget({
  stackId,
  serviceFacts = [],
  protectedStacks = FRESH_REVIEW_PROTECTED_STACKS,
} = {}) {
  if (typeof stackId !== 'string' || !/^stack-\d+$/.test(stackId)) {
    return { ok: false, code: 'E_STACK_ID', reason: `invalid stack id ${JSON.stringify(stackId)}` };
  }
  if (protectedStacks.includes(stackId)) {
    return {
      ok: false,
      code: 'E_PROTECTED_STACK',
      reason: `${stackId} is protected (${protectedStacks.join(', ')}); fresh-review refuses to reset an acceptance anchor`,
    };
  }
  const alive = serviceFacts.filter((fact) => fact.alive === true || fact.listening === true);
  if (alive.length > 0) {
    return {
      ok: false,
      code: 'E_STACK_BUSY',
      reason: `${stackId} is still running (${alive.map((fact) => fact.service).join(', ')}); stop it before a fresh review`,
    };
  }
  return { ok: true };
}

function insideRoot(projectRoot, candidate) {
  const rel = relative(resolve(projectRoot), resolve(candidate));
  return rel !== '' && !rel.startsWith('..') && !isAbsolute(rel);
}

/**
 * Plan the recoverable move of this stack's data root and runtime state.
 *
 * The destination is `<projectRoot>/.xihe-stacks/<n>/quarantine/<stamp>/...`; the caller
 * performs `renameSync` only. A failed move must abort the start before any service spawns,
 * because a half-moved data root is exactly the stale-state trap this command exists to remove.
 *
 * @param {{projectRoot: string, stackIndex: number, hostRoot: string, runtimeStateDir: string,
 *          env?: Record<string, string | undefined>, stamp?: string}} input
 */
export function planFreshReviewQuarantine({
  projectRoot,
  stackIndex,
  hostRoot,
  runtimeStateDir,
  env = process.env,
  stamp = new Date().toISOString().replace(/[:.]/g, '-'),
} = {}) {
  if (!Number.isInteger(stackIndex) || stackIndex <= 0) {
    throw new FreshReviewError('E_STACK_ID', `invalid stack index ${JSON.stringify(stackIndex)}`);
  }
  const expectedHost = resolve(projectRoot, hostRoot);
  const expectedState = resolve(projectRoot, runtimeStateDir);
  const overrides = [
    ['XIHE_WORKSPACE_HOST_ROOT', env.XIHE_WORKSPACE_HOST_ROOT, expectedHost],
    ['XIHE_RUNTIME_STATE_DIR', env.XIHE_RUNTIME_STATE_DIR, expectedState],
  ];
  for (const [name, raw, expected] of overrides) {
    if (raw === undefined || raw === null || String(raw).trim() === '') continue;
    const resolved = resolve(projectRoot, String(raw));
    if (resolved !== expected) {
      throw new FreshReviewError(
        'E_PATH_OVERRIDE',
        `${name}=${resolved} does not equal this stack's ${expected}; unset the override before a fresh review`,
      );
    }
  }
  for (const [label, path] of [['workspaces', expectedHost], ['state', expectedState]]) {
    if (!insideRoot(projectRoot, path)) {
      throw new FreshReviewError(
        'E_PATH_ESCAPE',
        `${label} root ${path} is outside ${projectRoot}; refusing to quarantine it`,
      );
    }
  }
  const quarantineRoot = resolve(projectRoot, '.xihe-stacks', String(stackIndex), 'quarantine', stamp);
  return {
    quarantineRoot,
    targets: [
      { kind: 'workspaces', source: expectedHost, destination: resolve(quarantineRoot, 'workspaces') },
      { kind: 'state', source: expectedState, destination: resolve(quarantineRoot, 'state') },
    ],
    restore: `move ${quarantineRoot}\\workspaces back to ${expectedHost} and ${quarantineRoot}\\state back to ${expectedState}`,
  };
}

/**
 * Machine verdict for the seeded defaults. `seedStatus` may be null when CP has not
 * answered yet; the counts are the authoritative reading (the status journal is not).
 */
export const FRESH_REVIEW_MINIMUMS = Object.freeze({
  adminUsers: 1,
  seededSkills: 3,
  skillBindings: 3,
  providerConnections: 2,
  workspaces: 1,
});

/**
 * A fresh review stack is checked before any UI action, so the default roster is
 * exact, not "at least". `credentialedConnections` is the reverse assertion for
 * the empty-connection stage: any bound credential is red.
 */
export const FRESH_REVIEW_EXACT_COUNTS = Object.freeze({
  agentPrincipals: 7,
  seededAgents: 3,
  guardPrincipals: 4,
  guardOrgMembers: 4,
  workspaceAgents: 7,
  defaultWorkspaceAgents: 7,
  guardWorkspaceAgents: 4,
  credentialedConnections: 0,
});

export const FRESH_REVIEW_SEED_GROUPS = Object.freeze([
  'connections', 'subjects', 'grants', 'defaultAgentSet', 'workspace', 'skills',
]);

export function judgeFreshReviewSeed({ seedStatus = null, counts = null } = {}) {
  const reasons = [];
  if (!counts) {
    reasons.push('database counts unavailable');
  } else {
    for (const [key, minimum] of Object.entries(FRESH_REVIEW_MINIMUMS)) {
      const value = Number(counts[key]);
      if (!Number.isFinite(value) || value < minimum) {
        reasons.push(`${key}=${Number.isFinite(value) ? value : '?'} < ${minimum}`);
      }
    }
    for (const [key, expected] of Object.entries(FRESH_REVIEW_EXACT_COUNTS)) {
      const value = Number(counts[key]);
      if (!Number.isFinite(value) || value !== expected) {
        reasons.push(`${key}=${Number.isFinite(value) ? value : '?'} != ${expected}`);
      }
    }
  }
  if (!seedStatus || typeof seedStatus !== 'object') {
    reasons.push('seed-status unavailable');
  } else {
    if (seedStatus.initialized !== true) reasons.push('seed-status initialized is not true');
    if (seedStatus.pending !== false) reasons.push('seed-status pending is not false');
    const groups = seedStatus.groups && typeof seedStatus.groups === 'object' ? seedStatus.groups : {};
    const absent = FRESH_REVIEW_SEED_GROUPS.filter((name) => !groups[name]);
    if (absent.length > 0) reasons.push(`seed-status groups missing: ${absent.join(', ')}`);
    const incomplete = Object.entries(groups)
      .filter(([, row]) => row && typeof row === 'object' && row.status !== 'complete' && row.status !== 'skipped')
      .map(([name]) => name);
    if (incomplete.length > 0) reasons.push(`seed-status groups incomplete: ${incomplete.join(', ')}`);
  }
  return { ok: reasons.length === 0, reasons };
}

/** The SQL must stay one statement: `psql -tAc` prints exactly one JSON line. */
export const FRESH_REVIEW_COUNTS_SQL = [
  'select json_build_object(',
  "  'adminUsers', (select count(*) from users where email = 'admin@xihe.local'),",
  "  'agentPrincipals', (select count(*) from agent_principals),",
  "  'seededAgents', (select count(*) from agent_principals where name in ('Lead','WorkerA','WorkerB')),",
  "  'guardPrincipals', (select count(*) from agent_principals where origin = 'SYSTEM_PRESET'),",
  "  'guardOrgMembers', (select count(*) from org_unit_members m",
  "    join agent_principals p on p.id = m.member_id",
  "    where p.origin = 'SYSTEM_PRESET' and m.member_kind = 'agent_principal'),",
  "  'skills', (select count(*) from skills),",
  "  'seededSkills', (select count(*) from skills where name in ('create-skill','document-organizer','code-review')),",
  "  'skillBindings', (select count(*) from skill_bindings),",
  "  'providerConnections', (select count(*) from provider_connections),",
  "  'credentialedConnections', (select count(*) from provider_connections where credential_id is not null),",
  "  'workspaces', (select count(*) from workspaces where deleted_at is null),",
  "  'workspaceAgents', (select count(*) from workspace_agents),",
  "  'defaultWorkspaceAgents', (select count(*) from workspace_agents wa",
  "    join workspaces w on w.id = wa.workspace_id",
  "    where w.create_idempotency_key = 'first-run-seed-default-workspace'),",
  "  'guardWorkspaceAgents', (select count(*) from workspace_agents wa",
  "    join agent_principals p on p.id = wa.principal_id",
  "    where p.origin = 'SYSTEM_PRESET')",
  ');',
].join(' ');

export function parseFreshReviewCounts(stdout) {
  const text = String(stdout ?? '').trim();
  if (text === '') return null;
  try {
    const value = JSON.parse(text);
    return value && typeof value === 'object' ? value : null;
  } catch {
    return null;
  }
}
