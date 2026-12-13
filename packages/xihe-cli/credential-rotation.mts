// Operator key-rotation surface: key-ring completeness check, batched re-encryption
// rounds, then the retirement check. Split out of credential.mts to stay under the
// 500-line product budget; credential.mts re-exports the same symbol set.
import { CliError, getApiBase, parsePositiveInt, requestJson } from './provider.mts';
import { TOKEN_ENV, tokenEntryFor } from './token-store.mts';

const OPERATOR_TOKEN_ENV = 'XIHE_OPERATOR_TOKEN';
const DEFAULT_BATCH_SIZE = 50;
const DEFAULT_MAX_BATCHES = 200;
const MAX_BATCH_SIZE = 500;

export const ROTATION_STATUS_PATH = '/internal/v1/credentials/rotation/status';
export const ROTATION_RUNS_PATH = '/internal/v1/credentials/rotation/runs';

/**
 * Credential rotation accepts exactly two identities: the stack-scoped
 * operator token, or an administrator JWT (`XIHE_TOKEN` or the CLI auth
 * cache). The shared `XIHE_CP_API_TOKEN` is never read here: CP's
 * rotation surface rejects service tokens by design.
 */
export function readRotationToken(env, { apiBase = getApiBase(env) }: any = {}) {
  const operatorToken = (env[OPERATOR_TOKEN_ENV] ?? '').trim();
  if (operatorToken) return operatorToken;

  const adminToken = (env[TOKEN_ENV] ?? '').trim();
  if (adminToken) return adminToken;

  const cached: any = tokenEntryFor(env, apiBase);
  if (cached.kind === 'hit') return cached.token;

  throw new CliError(
    'MISSING_ROTATION_CREDENTIAL',
    `Set ${OPERATOR_TOKEN_ENV} to this stack's operator token, or authenticate as an instance `
      + `administrator (${TOKEN_ENV} or \`xihe auth login\`) before rotating credentials.`,
  );
}

/**
 * `credential rotate` — ring completeness check, batched re-encryption until no row is
 * pending, then the retirement check (per-version counts must reach zero before an old key
 * is removed).
 */
export async function rotateCredentials({ env, fetchImpl = fetch, options = {}, stdout = process.stdout }: any) {
  const apiBase = getApiBase(env);
  const token = readRotationToken(env, { apiBase });
  const batchSize = parsePositiveInt(options['--batch-size'], '--batch-size', {
    fallback: DEFAULT_BATCH_SIZE,
    max: MAX_BATCH_SIZE,
    coerce: 'number',
  });
  const maxBatches = parsePositiveInt(options['--max-batches'], '--max-batches', {
    fallback: DEFAULT_MAX_BATCHES,
    max: MAX_BATCH_SIZE,
    coerce: 'number',
  });
  const dryRun = options['--dry-run'] === true;

  const status = await requestJson(ROTATION_STATUS_PATH, { apiBase, fetchImpl, token });
  const missingVersions = Object.keys(status?.pendingByVersion ?? {})
    .filter((version) => !(status?.ringVersions ?? []).includes(version));
  if (missingVersions.length > 0) {
    throw new CliError(
      'KEY_RING_INCOMPLETE',
      `Pending key version(s) ${missingVersions.join(', ')} are missing from the key ring; `
        + 'extend cp.credentials.key-ring (old + new, current=new) and restart CP first.',
      { missingVersions },
    );
  }
  if (dryRun || status.pendingTotal === 0) {
    return {
      dryRun,
      rounds: 0,
      totals: { migrated: 0, conflicts: 0, failures: 0 },
      status,
    };
  }

  const totals = { migrated: 0, conflicts: 0, failures: 0 };
  let current = status;
  let rounds = 0;
  while (current.pendingTotal > 0) {
    if (rounds >= maxBatches) {
      throw new CliError(
        'ROTATION_INCOMPLETE',
        `Rotation stopped after ${maxBatches} batch(es) with ${current.pendingTotal} row(s) pending; ` +
          'triage failures (if any) and re-run to continue.',
        { pendingTotal: current.pendingTotal },
      );
    }
    const batch = await requestJson(ROTATION_RUNS_PATH, {
      apiBase,
      fetchImpl,
      token,
      method: 'POST',
      body: { batchSize },
    });
    rounds += 1;
    totals.migrated += batch?.migrated ?? 0;
    totals.conflicts += batch?.conflicts ?? 0;
    totals.failures += batch?.failures ?? 0;
    stdout.write(
      `Batch ${rounds}: migrated=${batch?.migrated ?? 0} conflicts=${batch?.conflicts ?? 0} `
        + `failures=${batch?.failures ?? 0} remaining=${batch?.remaining ?? 'unknown'}\n`,
    );
    if ((batch?.migrated ?? 0) === 0 && (batch?.conflicts ?? 0) === 0
        && (batch?.failures ?? 0) > 0 && (batch?.remaining ?? 0) > 0) {
      throw new CliError(
        'ROTATION_STALLED',
        `Rotation stalled with ${batch.remaining} row(s) pending and no progress in the current batch `
          + '(every scanned row failed to decrypt); triage those rows before retrying.',
        { remaining: batch.remaining },
      );
    }
    current = await requestJson(ROTATION_STATUS_PATH, { apiBase, fetchImpl, token });
  }
  return {
    dryRun: false,
    rounds,
    totals,
    status: current,
    retireReady: current.pendingTotal === 0,
  };
}
