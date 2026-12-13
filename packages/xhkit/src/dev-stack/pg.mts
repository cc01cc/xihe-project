// [dev-stack] PostgreSQL container lifecycle plus fresh-review seeding checks.

import { spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, renameSync } from 'node:fs';
import { dirname } from 'node:path';
import { recordAlive } from '../lib/stack-identity.mts';
import { assertEnvValues } from '../lib/env.mts';
import { FRESH_REVIEW_COUNTS_SQL, FRESH_REVIEW_PROTECTED_STACKS, judgeFreshReviewSeed, parseFreshReviewCounts, planFreshReviewQuarantine, validateFreshReviewTarget } from '../lib/fresh-review-stack.mts';
import { redactDsn, validateResetDbTarget } from '../lib/dev-stack-stale-db.mts';
import { ctx } from './context.mts';
import { JANITOR_PROTECTED_STACKS } from './args.mts';
import { SERVICES, composeEnvForThisStack } from './context.mts';
import { httpJson, isPortListening, processAlive, readJson, sleep } from './probe.mts';

export async function ensurePg() {
  if (!ctx.args.withPg) {
    if (!(await isPortListening(ctx.ports.postgres))) {
      throw new Error(
        `PostgreSQL is not listening on ${ctx.ports.postgres}; re-run with --with-pg (or start this stack's PG first)`,
      );
    }
    return { started: false, listening: true };
  }
  console.log(`[dev-stack] starting PostgreSQL for ${ctx.derived.stackId} (compose project ${ctx.derived.composeProject}) ...`);
  assertEnvValues(ctx.childEnv, 'spawn:postgres');
  const result = spawnSync(process.execPath, [ctx.stackRun, 'pg', '--stack', ctx.derived.stackId], {
    cwd: ctx.projectRoot,
    env: ctx.childEnv,
    stdio: 'inherit',
    windowsHide: true,
  });
  if (result.status !== 0) throw new Error(`PostgreSQL start failed (exit ${result.status}); see docker compose output above`);
  const deadline = Date.now() + 60000;
  while (Date.now() < deadline) {
    if (await isPortListening(ctx.ports.postgres)) return { started: true, listening: true };
    await sleep(1000);
  }
  throw new Error(`PostgreSQL did not listen on ${ctx.ports.postgres} within 60s`);
}

export function resolvePostgresContainer() {
  const ps = spawnSync('docker', ['compose', '-p', ctx.derived.composeProject, 'ps', '-q', 'postgres'], {
    cwd: ctx.projectRoot,
    env: composeEnvForThisStack(),
    encoding: 'utf8',
    windowsHide: true,
  });
  const id = String(ps.stdout ?? '').trim().split(/\r?\n/)[0];
  if (!id) {
    throw new Error(`no postgres container for ${ctx.derived.stackId}; start it first with --with-pg`);
  }
  const owner = String(
    spawnSync('docker', ['inspect', '--format', '{{index .Config.Labels "com.docker.compose.project"}}', id], {
      encoding: 'utf8',
      windowsHide: true,
    }).stdout ?? '',
  ).trim();
  const published = String(
    spawnSync('docker', ['port', id, '5432/tcp'], { encoding: 'utf8', windowsHide: true }).stdout ?? '',
  );
  const portMatches = published
    .split(/\r?\n/)
    .map((line) => line.trim())
    .some((line) => line.endsWith(`:${ctx.ports.postgres}`));
  if (owner !== ctx.derived.composeProject || !portMatches) {
    throw new Error(
      `postgres ownership mismatch for ${ctx.derived.stackId}: container=${id} project=${owner || '(none)'}`
        + ` expected=${ctx.derived.composeProject} port=${ctx.ports.postgres}`,
    );
  }
  return id;
}

export async function resetStackDatabase() {
  const target = validateResetDbTarget({ database: ctx.derived.database, stackIndex: ctx.derived.index });
  if (!target.ok) throw new Error(`--reset-db refused: ${target.reason}`);
  const id = resolvePostgresContainer();
  console.log(
    `[dev-stack] --reset-db: target database=${ctx.derived.database} host=127.0.0.1 port=${ctx.ports.postgres} user=xihe`
      + ` dsn=${redactDsn(ctx.derived.env.XIHE_CP_DATASOURCE_URL)}`,
  );
  console.log(
    `[dev-stack] --reset-db: DESTRUCTIVE — dropping schema public in ${ctx.derived.database} (container ${id}); Ctrl-C now to abort`,
  );
  const dropped = spawnSync(
    'docker',
    [
      'exec', id, 'psql', '-U', 'xihe', '-d', ctx.derived.database, '-v', 'ON_ERROR_STOP=1',
      '-c', 'drop schema public cascade;',
      '-c', 'create schema public;',
    ],
    { encoding: 'utf8', windowsHide: true },
  );
  if (dropped.status !== 0) {
    throw new Error(
      `--reset-db failed (docker exec psql exit ${dropped.status}): `
        + `${String(dropped.stderr ?? '').trim().slice(0, 400) || '(no stderr)'}`,
    );
  }
  const counted = spawnSync(
    'docker',
    [
      'exec', id, 'psql', '-U', 'xihe', '-d', ctx.derived.database, '-tAc',
      "select count(*) from information_schema.tables where table_schema='public'",
    ],
    { encoding: 'utf8', windowsHide: true },
  );
  const tables = Number(String(counted.stdout ?? '').trim());
  if (counted.status !== 0 || tables !== 0) {
    throw new Error(
      `--reset-db post-check failed: exit=${counted.status} public_tables=${Number.isFinite(tables) ? tables : '?'}`,
    );
  }
  console.log(`[dev-stack] --reset-db: schema public recreated on ${ctx.derived.database} (public tables=0); CP will migrate on boot`);
  return { requested: true, database: ctx.derived.database, container: id, publicTablesAfter: tables };
}

export async function stopPg() {
  console.log(`[dev-stack] stopping PostgreSQL for ${ctx.derived.stackId} (compose project ${ctx.derived.composeProject}; volume kept) ...`);
  const result = spawnSync('docker', ['compose', '-p', ctx.derived.composeProject, 'stop', 'postgres'], {
    cwd: ctx.projectRoot,
    env: composeEnvForThisStack(),
    stdio: 'inherit',
    windowsHide: true,
  });
  if (result.status !== 0) throw new Error(`failed to stop PostgreSQL (exit ${result.status})`);
}

export async function assertFreshReviewStackIdle() {
  const record = readJson(ctx.pidFile) ?? {};
  const serviceFacts = [];
  for (const service of SERVICES) {
    const saved = record.services?.[service];
    serviceFacts.push({
      service,
      alive: saved ? recordAlive(saved, processAlive) : false,
      listening: await isPortListening(ctx.ports[service]),
    });
  }
  const verdict = validateFreshReviewTarget({
    stackId: ctx.derived.stackId,
    serviceFacts,
    protectedStacks: [
      ...new Set([
        ...FRESH_REVIEW_PROTECTED_STACKS,
        ...JANITOR_PROTECTED_STACKS,
        ...(ctx.args.protectNames ?? []),
      ]),
    ],
  });
  if (!verdict.ok) throw new Error(`${verdict.code}: ${verdict.reason}`);
  if (await isPortListening(ctx.ports.postgres)) {
    try {
      const id = resolvePostgresContainer();
      console.log(`[dev-stack] --fresh-review: PostgreSQL ${ctx.ports.postgres} belongs to this stack (${id}); resetting only ${ctx.derived.database}`);
    } catch (error) {
      throw new Error(
        `E_PG_FOREIGN: PostgreSQL port ${ctx.ports.postgres} is occupied but is not this stack's compose container (${error.message})`,
      );
    }
  }
  return serviceFacts;
}

export function quarantineFreshReviewDataRoot() {
  const plan = planFreshReviewQuarantine({
    projectRoot: ctx.projectRoot,
    stackIndex: ctx.derived.index,
    hostRoot: ctx.derived.hostRoot,
    runtimeStateDir: ctx.derived.runtimeStateDir,
    env: process.env,
  });
  const moved = [];
  for (const target of plan.targets) {
    if (!existsSync(target.source)) continue;
    mkdirSync(dirname(target.destination), { recursive: true });
    try {
      renameSync(target.source, target.destination);
    } catch (error) {
      throw new Error(
        `E_QUARANTINE_FAILED: could not move ${target.source} -> ${target.destination} (${error.code ?? error.message});`
          + ' no service was spawned',
      );
    }
    moved.push({ kind: target.kind, from: target.source, to: target.destination });
    console.log(`[dev-stack] --fresh-review: quarantined ${target.kind} ${target.source} -> ${target.destination}`);
  }
  return { quarantineRoot: plan.quarantineRoot, moved, restore: plan.restore };
}

function readFreshReviewCounts(containerId) {
  const result = spawnSync(
    'docker',
    ['exec', containerId, 'psql', '-U', 'xihe', '-d', ctx.derived.database, '-tAc', FRESH_REVIEW_COUNTS_SQL],
    { encoding: 'utf8', windowsHide: true },
  );
  if (result.status !== 0) return null;
  return parseFreshReviewCounts(result.stdout);
}

export async function verifyFreshReviewSeed({ timeoutMs = 180000 } = {}) {
  let container = null;
  let lastError = null;
  try {
    container = resolvePostgresContainer();
  } catch (error) {
    lastError = error.message;
  }
  const deadline = Date.now() + timeoutMs;
  let seedStatus = null;
  let counts = null;
  let verdict = { ok: false, reasons: [lastError ?? 'not checked yet'] };
  while (Date.now() < deadline) {
    seedStatus = await httpJson(`http://127.0.0.1:${ctx.ports.cp}/api/v1/auth/seed-status`);
    counts = container ? readFreshReviewCounts(container) : null;
    verdict = judgeFreshReviewSeed({ seedStatus, counts });
    if (verdict.ok) break;
    await sleep(2000);
  }
  return {
    ok: verdict.ok,
    verdict: verdict.ok ? 'pass' : 'fail',
    reasons: verdict.reasons,
    database: ctx.derived.database,
    container,
    counts,
    seedStatus,
  };
}
