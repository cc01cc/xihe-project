/**
 * Account and provider-connection surface: login/token acquisition (in-flight coalescing,
 * cross-process login lock, bounded rate-limit retry) plus the provider connection surface
 * (catalog, API-key prompt, connection list/verify/create, key/URL/model validation).
 * Split out of provider.mts to keep the files under the 500-line product budget;
 * provider.mts re-exports this surface unchanged.
 */
import { withLoginLock } from './login-lock.mts';
import { cacheDisabled, persistToken, tokenEntryFor } from './token-store.mts';
import {
  CP_VERIFY_TIMEOUT_MS,
  CliError,
  MAX_RETRY_AFTER_MS,
  PROVIDER_CONNECTION_STATUS_READY,
  requestJson,
} from './provider-http.mts';

// Concurrent commands against the same CP identity share one in-flight login instead of
// racing N POSTs into the rate limiter. Keyed by apiBase + identifier so different accounts
// never converge; the entry clears on settle so a failed attempt is retryable.
// The in-process map only covers callers inside one CLI process. `withLoginLock`
// (login-lock.mts) adds the cross-process half: it serialises the POST, and waiters
// re-read the token store and reuse the winner's token.
const inflightLogins = new Map();

// A login that actually lands on CP's rate limiter is retried a bounded
// number of times (server `Retry-After` when present, else a short backoff) before
// AUTH_RATE_LIMITED is reported as-is. Two retries keeps the worst case short
// (3 x 300 ms) while covering the normal "two winners arrived together" race.
const LOGIN_RATE_LIMIT_RETRIES = 2;
const LOGIN_RATE_LIMIT_BACKOFF_MS = 300;

function tokenCacheFailure(cached) {
  if (cached.kind === 'unsafe') {
    return new CliError(
      'TOKEN_FILE_UNSAFE',
      `${cached.path} is unsafe (${cached.reason}); fix the path or run \`xihe auth logout --force\`, then log in again.`,
    );
  }
  if (cached.kind === 'corrupt') {
    return new CliError(
      'TOKEN_FILE_CORRUPT',
      `${cached.path} is corrupt (${cached.reason}); run \`xihe auth logout --force\` to rebuild it, or set XIHE_TOKEN.`,
    );
  }
  return undefined;
}

/**
 * Credential precedence is
 * `XIHE_TOKEN` → cached access token for this base URL → TTY/env password login.
 * `forcePassword: true` skips both the cache read and the cache write, so
 * `xihe auth login` can own persistence and report ACL/write failures explicitly.
 * A corrupt or unsafe cache file is an explicit error — never a silent degrade.
 *
 * The actual POST runs under a cross-process lock and is retried on 429;
 * `dependencies` injects fs/clock/sleep/liveness for tests (see login-lock.mts).
 */
export async function login({ apiBase, fetchImpl, env, options = {}, promptSecret, forcePassword = false, dependencies = {} }: any) {
  const envToken = typeof env?.XIHE_TOKEN === 'string' ? env.XIHE_TOKEN.trim() : '';
  if (envToken !== '') return envToken;
  if (!forcePassword) {
    const cached: any = tokenEntryFor(env, apiBase);
    if (cached.kind === 'hit') return cached.token;
    const failure = tokenCacheFailure(cached);
    if (failure) throw failure;
  }
  const email = options['--email'] ?? 'admin@xihe.local';
  const key = `${apiBase}\u0000${email}`;
  const inflight = inflightLogins.get(key);
  if (inflight) return inflight;

  const sleep = typeof dependencies.sleep === 'function'
    ? dependencies.sleep
    : (ms) => new Promise((resolve) => setTimeout(resolve, ms));
  const resolvePassword = async () => env.XIHE_DEV_ADMIN_PASSWORD || promptSecret('XH local admin password');

  const performLogin = async (password) => {
    const response = await requestLoginWithRetry({
      apiBase,
      fetchImpl,
      body: { identifier: email, password },
      sleep,
    });
    if (typeof response?.accessToken !== 'string' || response.accessToken.length === 0) {
      throw new CliError('AUTH_RESPONSE_INVALID', 'CP login response did not contain an access token.');
    }
    if (!forcePassword) {
      // Best effort: a cache that cannot be written must not break the command itself
      // (fail-closed = the token is simply not persisted). `xihe auth login` is strict.
      persistToken(env, { baseUrl: apiBase, token: response.accessToken, email: options['--email'] });
    }
    return response.accessToken;
  };

  // A fresh cache read taken while waiting for the lock: another process may have
  // finished its login and persisted the token, which is exactly the case where
  // this process must NOT log in a second time.
  const readFreshToken = () => {
    if (forcePassword || cacheDisabled(env)) return undefined;
    const fresh: any = tokenEntryFor(env, apiBase);
    if (fresh.kind === 'hit') return fresh.token;
    const failure = tokenCacheFailure(fresh);
    if (failure) throw failure;
    return undefined;
  };

  const attempt = (async () => {
    const password = await resolvePassword();
    // With the cache disabled there is no shared artifact to converge on, so the
    // lock would only serialise logins without saving any; skip it.
    if (cacheDisabled(env)) return performLogin(password);
    const outcome: any = await withLoginLock({ env, ...dependencies, onWait: () => readFreshToken() }, async () => {
      const fresh = readFreshToken();
      if (fresh !== undefined) return fresh;
      return performLogin(password);
    });
    if (outcome.kind === 'reuse') return outcome.token;
    if (outcome.kind === 'run') return outcome.value;
    if (outcome.kind === 'unusable') {
      // The lock file cannot be created (missing/unwritable cache directory): fall
      // back to the single-process behaviour instead of failing the command.
      return performLogin(password);
    }
    throw new CliError(
      'AUTH_LOGIN_CONTENTION',
      `Waited ${outcome.waitedMs} ms for the cross-process login lock (${outcome.path}) without a usable token appearing; retry the command.`,
      { waitedMs: outcome.waitedMs, path: outcome.path },
      1,
    );
  })().finally(() => inflightLogins.delete(key));
  inflightLogins.set(key, attempt);
  return attempt;
}

/**
 * POST /api/v1/auth/login with a bounded 429 retry. CP's throttle is a
 * concurrency cap (`login.account.max-concurrent:2`), so the honest failure mode
 * of a racing login is a 429 + `Retry-After`; retrying once the other login has
 * settled usually succeeds. A sustained 429 still surfaces as AUTH_RATE_LIMITED
 * (the original CliError, unchanged) — the CLI never swallows it.
 */
async function requestLoginWithRetry({ apiBase, fetchImpl, body, sleep }: any) {
  for (let attemptIndex = 0; ; attemptIndex += 1) {
    try {
      return await requestJson('/api/v1/auth/login', { apiBase, fetchImpl, method: 'POST', body });
    } catch (error) {
      const rateLimited = error instanceof CliError && error.code === 'AUTH_RATE_LIMITED';
      if (!rateLimited || attemptIndex >= LOGIN_RATE_LIMIT_RETRIES) throw error;
      const hint = Number(error.details?.retryAfterMs);
      // `Retry-After: 0` means "retry now"; a missing/unparseable hint uses the backoff.
      const delayMs = Number.isFinite(hint) ? Math.max(0, hint) : LOGIN_RATE_LIMIT_BACKOFF_MS;
      if (delayMs > 0) await sleep(Math.min(delayMs, MAX_RETRY_AFTER_MS));
    }
  }
}

export async function getProviderCatalog({ apiBase, fetchImpl, token }: any) {
  const response = await requestJson('/api/v1/provider-catalog', { apiBase, fetchImpl, token });
  if (!Array.isArray(response?.providers)) throw new CliError('PROVIDER_CATALOG_INVALID', 'CP provider catalog response is invalid.');
  return response.providers;
}

function defaultApiKeyEnv(providerId) {
  return `XIHE_${providerId.replace(/-/g, '_').toUpperCase()}_API_KEY`;
}

export async function readApiKey(providerId, options, env, promptSecret) {
  const envName = options['--api-key-env'] ?? defaultApiKeyEnv(providerId);
  if (!/^[A-Z_][A-Z0-9_]*$/.test(envName)) {
    throw new CliError('INVALID_ARGUMENT', '--api-key-env must be an environment variable name.');
  }
  const value = env[envName];
  if (typeof value === 'string' && value.trim() !== '') return value;
  if (options['--api-key-env'] && !process.stdin.isTTY) {
    throw new CliError('API_KEY_REQUIRED', `Set ${envName} in the process environment or run interactively.`);
  }
  return promptSecret(`${providerId} API key`);
}

export async function promptSecret(label, streams = { stdin: process.stdin, stdout: process.stdout }) {
  const { stdin, stdout } = streams;
  if (!stdin.isTTY || typeof stdin.setRawMode !== 'function') {
    throw new CliError('SECRET_REQUIRED', 'A secret is required; provide it through an environment variable.');
  }
  stdout.write(`${label}: `);
  return new Promise((resolve, reject) => {
    let value = '';
    const wasRaw = Boolean(stdin.isRaw);
    const cleanup = () => {
      stdin.removeListener('data', onData);
      try { stdin.setRawMode(wasRaw); } catch { /* stdin may already be closed */ }
      stdin.pause();
      stdout.write('\n');
    };
    const onData = (buffer) => {
      for (const char of buffer.toString('utf8')) {
        if (char === '\u0003') {
          cleanup();
          reject(new CliError('PROMPT_CANCELLED', 'Secret prompt cancelled.'));
          return;
        }
        if (char === '\r' || char === '\n') {
          cleanup();
          resolve(value);
          return;
        }
        if (char === '\u007f' || char === '\b') value = value.slice(0, -1);
        else if (char >= ' ') value += char;
      }
    };
    try {
      stdin.setRawMode(true);
      stdin.resume();
      stdin.on('data', onData);
    } catch {
      cleanup();
      reject(new CliError('SECRET_PROMPT_UNAVAILABLE', 'Secure secret prompt is unavailable; provide an environment variable.'));
    }
  });
}

export function safeConnection(view) {
  if (!view || typeof view !== 'object' || typeof view.id !== 'string' || typeof view.providerId !== 'string') {
    throw new CliError('PROVIDER_CONNECTION_INVALID', 'CP returned an invalid provider connection view.');
  }
  return {
    id: view.id,
    providerId: view.providerId,
    // The key is connection identity, not a secret: bindings, profiles and model selection all
    // resolve against it, so list/verify must show it or the user cannot tell connections apart.
    connectionKey: typeof view.connectionKey === 'string' ? view.connectionKey : undefined,
    label: view.label,
    scope: view.scope,
    hasKey: Boolean(view.hasKey),
    enabled: Boolean(view.enabled),
    status: view.status,
    lastVerifiedAt: view.lastVerifiedAt ?? null,
    lastErrorCode: view.lastErrorCode ?? null,
    revision: view.revision,
  };
}

export async function listConnections({ apiBase, fetchImpl, token }: any) {
  const response = await requestJson('/api/v1/provider-connections', { apiBase, fetchImpl, token });
  if (!Array.isArray(response?.connections)) throw new CliError('PROVIDER_CONNECTIONS_INVALID', 'CP provider connection list is invalid.');
  return response.connections.map(safeConnection);
}

export async function verifyConnection({ apiBase, fetchImpl, token, id }: any) {
  let response;
  let connection;
  try {
    response = await requestJson(`/api/v1/provider-connections/${encodeURIComponent(id)}/verify`, {
      apiBase,
      fetchImpl,
      token,
      method: 'POST',
      timeoutMs: CP_VERIFY_TIMEOUT_MS,
    });
    connection = safeConnection(response?.connection);
  } catch (error) {
    if (error.code !== 'OPERATION_OUTCOME_UNKNOWN' && error.code !== 'PROVIDER_CONNECTION_INVALID') throw error;
    let current;
    try { current = (await listConnections({ apiBase, fetchImpl, token })).find((item) => item.id === id); } catch { /* preserve unknown outcome */ }
    throw new CliError('OPERATION_OUTCOME_UNKNOWN', 'Verification outcome is unknown; it was not replayed.', {
      connection: current ?? { id },
    });
  }
  // Compare against the contract's uppercase READY. The message names the observed
  // status (and the provider's own error code when CP recorded one) because 'did not reach
  // ready state' alone leaves the user unable to tell INVALID_CREDENTIALS from VERIFYING.
  if (connection.status !== PROVIDER_CONNECTION_STATUS_READY) {
    const observed = [
      `status=${connection.status ?? 'unknown'}`,
      connection.lastErrorCode ? `lastErrorCode=${connection.lastErrorCode}` : null,
    ].filter(Boolean).join(' ');
    throw new CliError(
      'PROVIDER_VERIFY_FAILED',
      `Provider verification did not reach ${PROVIDER_CONNECTION_STATUS_READY} state (${observed}).`,
      {
        connection,
        providerErrorCode: connection.lastErrorCode,
      },
    );
  }
  return connection;
}

/**
 * One place that turns a verification failure into the suffix every caller appends,
 * so create/update/dev-init report the same `status=` / `lastErrorCode=` facts that
 * verifyConnection already observed instead of a bare 'it did not verify'.
 */
export function verificationFailureSuffix(error, fallbackConnection) {
  const connection = error?.details?.connection ?? fallbackConnection;
  const providerErrorCode = error?.details?.providerErrorCode;
  const parts = [
    connection?.status ? `status=${connection.status}` : null,
    providerErrorCode ? `lastErrorCode=${providerErrorCode}` : null,
  ].filter(Boolean);
  return parts.length ? ` (${parts.join(' ')})` : '';
}

export function findMatchingConnections(connections, providerId, scope) {
  return connections.filter((connection) => connection.providerId === providerId && connection.scope === scope);
}

// CP requires a connection key on create (ProviderConnectionService.requireConnectionKey)
// and the UI always sends one ("default", ProviderHub.vue). Without it every
// `provider add`/dev init create is rejected with PROVIDER_CONNECTION_KEY_INVALID. Validate
// locally first so an illegal slug exits 2 as a usage error instead of a 400 round trip.
export const CONNECTION_KEY_PATTERN = /^[a-z0-9]+(?:-[a-z0-9]+)*$/;
export const DEFAULT_CONNECTION_KEY = 'default';

export function validateConnectionKey(value) {
  if (value === undefined) return;
  if (typeof value !== 'string' || value === '' || value.length > 64 || !CONNECTION_KEY_PATTERN.test(value)) {
    throw new CliError(
      'INVALID_ARGUMENT',
      '--connection-key must be a 1-64 character lowercase slug (a-z, 0-9, single hyphens between groups).',
    );
  }
}

export function validateBaseUrl(value) {
  if (value === undefined) return;
  let url;
  try { url = new URL(value); } catch { throw new CliError('INVALID_ARGUMENT', '--base-url must be an absolute HTTP(S) URL.'); }
  if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password || url.search || url.hash) {
    throw new CliError('INVALID_ARGUMENT', '--base-url must use HTTP(S) and contain no credentials, query, or fragment.');
  }
}

export function parseManualModels(value) {
  if (value === undefined) return undefined;
  const models = value.split(',').map((item) => item.trim()).filter(Boolean);
  if (models.length === 0 || new Set(models).size !== models.length) {
    throw new CliError('INVALID_ARGUMENT', '--models must contain unique, comma-separated model IDs.');
  }
  return models;
}

export function resolveModelSettings(catalog, options) {
  const manualModels = parseManualModels(options['--models']);
  const discovery = catalog.modelDiscovery ?? 'remote-models';
  if (discovery !== 'manual' && manualModels) {
    throw new CliError('INVALID_ARGUMENT', `Provider ${catalog.id} uses Catalog remote model discovery; --models is not accepted.`);
  }
  if (discovery === 'manual' && !manualModels?.length) {
    throw new CliError('MANUAL_MODELS_REQUIRED', `Provider ${catalog.id} uses Catalog manual model discovery; --models with at least one model ID is required.`);
  }
  return { manualModels: manualModels ?? [] };
}

export function validateProviderBaseUrl(catalog, value) {
  validateBaseUrl(value);
  if (value !== undefined && catalog.supports?.customBaseUrl !== true) {
    throw new CliError('CUSTOM_BASE_URL_UNSUPPORTED', 'This provider does not allow a custom base URL.');
  }
}

export async function createConnection({ apiBase, fetchImpl, token, providerId, scope, label, apiKey, baseUrl, catalog, manualModels, connectionKey = DEFAULT_CONNECTION_KEY }: any) {
  const required = catalog.credential?.required !== false;
  if (required && (typeof apiKey !== 'string' || apiKey.trim() === '')) {
    throw new CliError('API_KEY_REQUIRED', 'This provider requires an API key.');
  }
  const discovery = catalog.modelDiscovery ?? 'remote-models';
  const models = Array.isArray(manualModels) ? manualModels : [];
  if (discovery === 'manual' && models.length === 0) {
    throw new CliError('MANUAL_MODELS_REQUIRED', 'Manual discovery requires at least one model ID.');
  }
  if (discovery !== 'manual' && models.length > 0) {
    throw new CliError('INVALID_ARGUMENT', 'Manual model IDs require manual model discovery.');
  }
  validateProviderBaseUrl(catalog, baseUrl);
  validateConnectionKey(connectionKey);
  const body: any = {
    providerId,
    connectionKey,
    label,
    scope,
    manualModels: models,
    enabled: true,
  };
  if (required) body.apiKey = apiKey;
  if (baseUrl !== undefined) body.baseUrl = baseUrl;
  const response = await requestJson('/api/v1/provider-connections', {
    apiBase,
    fetchImpl,
    token,
    method: 'POST',
    body,
  });
  try {
    return safeConnection(response);
  } catch {
    throw new CliError('OPERATION_OUTCOME_UNKNOWN', 'CP accepted the create but returned an invalid connection view; reconcile provider list before retrying.');
  }
}

export function connectionResult(connection, action, warnings = []) {
  return { action, connection, warnings };
}
