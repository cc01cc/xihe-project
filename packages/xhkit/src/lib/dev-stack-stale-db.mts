#!/usr/bin/env node

export const CHECKSUM_MISMATCH_RE = /Migration checksum mismatch for migration version (\d+)/g;

export function findChecksumMismatches(text) {
  const versions = [];
  const lines = [];
  CHECKSUM_MISMATCH_RE.lastIndex = 0;
  for (const match of String(text ?? '').matchAll(CHECKSUM_MISMATCH_RE)) {
    const version = Number(match[1]);
    if (!versions.includes(version)) versions.push(version);
    lines.push(match[0]);
  }
  versions.sort((a, b) => a - b);
  return { versions, lines };
}

export function validateResetDbTarget({ database, stackIndex }) {
  const raw = String(database ?? '');
  const match = /^xihe_(\d+)$/.exec(raw);
  if (!match) {
    return {
      ok: false,
      reason: `database ${JSON.stringify(raw)} does not match xihe_<n>; refusing to drop an unknown database`,
    };
  }
  if (Number(match[1]) !== Number(stackIndex)) {
    return {
      ok: false,
      reason: `database ${raw} belongs to stack-${match[1]}, not stack-${stackIndex}; --reset-db only drops the database of the stack it starts`,
    };
  }
  return { ok: true, database: raw };
}

export function redactDsn(dsn) {
  return String(dsn ?? '').replace(/(\/\/[^:/@\s]+):([^@\s]+)@/g, (_all, user) => `${user}:***@`);
}

export function staleDbReport({
  stackId,
  database,
  versions,
  container = '<postgres-container>',
  nextStack = 'stack-7',
  composeProject = null,
}) {
  const index = String(stackId ?? '').replace(/^stack-/, '');
  const nextIndex = String(nextStack ?? 'stack-7').replace(/^stack-/, '');
  const versionText = (versions ?? []).join('/');
  return [
    `E_STALE_DB: dev database ${database} predates the edit of migration ${versionText || '?'}; Flyway checksums no longer match.`
      + ' The code is fine — this dev DB is stale.',
    `  exit 1) reset THIS dev database (drops schema public in ${database}, then re-runs migrate):`
      + ` node packages/xhkit/src/dev-stack.mts start --stack ${index} --reset-db`,
    `  exit 2) reset by hand:`
      + ` docker exec ${container} psql -U xihe -d ${database} -v ON_ERROR_STOP=1`
      + " -c 'drop schema public cascade;' -c 'create schema public;'",
    `  exit 3) keep the old DB and use a new stack:`
      + ` node packages/xhkit/src/dev-stack.mts start --stack ${nextIndex} --with-pg`,
    ...(container === '<postgres-container>' && composeProject
      ? [`  (find the container with: docker compose -p ${composeProject} ps -q postgres)`]
      : []),
  ];
}
