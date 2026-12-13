/**
 * CLI core for the xihe client: the exit-code table (the error type lives in cli-error.mts),
 * option parsing, base-URL resolution, CP error mapping, the bounded-retry fetch, and the
 * JSON/text request helpers.
 * Split out of provider.mts to keep both files under the 500-line product budget;
 * provider.mts re-exports this surface unchanged.
 */
import { createInterface } from 'node:readline/promises';
import { CliError } from './cli-error.mts';

const DEFAULT_CP_PORT = '12631';
const CP_REQUEST_TIMEOUT_MS = 10_000;
export const CP_VERIFY_TIMEOUT_MS = 15_000;

// CP's provider-connection status vocabulary is UPPERCASE and lives in one place
// (ProviderConnection.STATUS_*), mirrored by OpenAPI ProviderConnectionView.status
// (openapi.yaml enum: UNVERIFIED|VERIFYING|READY|INVALID_CREDENTIALS|UNREACHABLE|DISABLED)
// and by the UI's ProviderConnectionStatus. Compare against these values exactly: a
// lowercase comparison would report a READY connection as a failure while `provider list`
// shows the same record as READY.
export const PROVIDER_CONNECTION_STATUS_READY = 'READY';

// `Retry-After` is honoured but bounded. A hostile/oversized value must not
// turn one CLI command into a several-minute wait; the login retry loop caps what
// it sleeps anyway, this cap keeps the surfaced `retryAfterMs` honest.
export const MAX_RETRY_AFTER_MS = 5_000;

/** `Retry-After` is either delta-seconds (CP's shape) or an HTTP date; anything else is unknown. */
export function parseRetryAfterMs(value, nowMs = Date.now()) {
  const text = String(value ?? '').trim();
  if (text === '') return undefined;
  if (/^\d+$/.test(text)) {
    const seconds = Number(text);
    if (!Number.isFinite(seconds)) return undefined;
    return Math.min(seconds * 1000, MAX_RETRY_AFTER_MS);
  }
  const at = Date.parse(text);
  if (!Number.isFinite(at)) return undefined;
  const delta = at - nowMs;
  return Math.min(delta > 0 ? delta : 0, MAX_RETRY_AFTER_MS);
}

export { CliError } from './cli-error.mts';

// One exit-code source. 0 = success, 1 = business/runtime failure, 2 = usage error.
// Without this mapping the same class of failure answered 1 or 2 depending on the call site.
const USAGE_ERROR_CODES = new Set([
  'INVALID_ARGUMENT',
  'INVALID_CP_PORT',
  'INVALID_CP_URL',
  'INVALID_BASE_URL',
  'API_TARGET_INVALID',
  'API_METHOD_REQUIRES_YES',
  'API_DANGEROUS_REQUIRES_ALLOW',
  'API_BODY_INVALID',
  'API_RESPONSE_NOT_JSON',
  'API_RESPONSE_UNSUPPORTED',
  'API_ESCAPE_DISABLED',
  'EXIT_USAGE',
]);

/** Map a CLI error code to the frozen exit-code table (design D7). */
export function exitCodeFor(code: string) {
  return typeof code === 'string' && USAGE_ERROR_CODES.has(code) ? 2 : 1;
}

export function parseOptions(args, valueOptions, booleanOptions = [], { rejectDuplicates = true }: any = {}) {
  const values = {};
  const positionals = [];
  const knownValues = new Set(valueOptions);
  const knownBooleans = new Set(booleanOptions);

  for (let index = 0; index < args.length; index += 1) {
    const token = args[index];
    if (!token.startsWith('--')) {
      positionals.push(token);
      continue;
    }
    const separator = token.indexOf('=');
    const flag = separator === -1 ? token : token.slice(0, separator);
    const inlineValue = separator === -1 ? undefined : token.slice(separator + 1);
    if (!knownValues.has(flag) && !knownBooleans.has(flag)) {
      throw new CliError('INVALID_ARGUMENT', `Unknown option ${flag}`);
    }
    if (rejectDuplicates && Object.hasOwn(values, flag)) {
      throw new CliError('INVALID_ARGUMENT', `Option ${flag} was provided more than once`);
    }
    if (knownBooleans.has(flag)) {
      if (inlineValue !== undefined) throw new CliError('INVALID_ARGUMENT', `Option ${flag} does not take a value`);
      values[flag] = true;
      continue;
    }
    const value = inlineValue ?? args[index + 1];
    if (value === undefined || (inlineValue === undefined && value.startsWith('--'))) {
      throw new CliError('INVALID_ARGUMENT', `Option ${flag} requires a value`);
    }
    values[flag] = value;
    if (inlineValue === undefined) index += 1;
  }
  return { values, positionals };
}

/**
 * The one positive-integer parser. `provider limit set` (none/null clears a limit),
 * `session participants policy` (undefined means "flag absent") and `credential rotate`
 * (1..MAX batch bounds) each carried a private copy with its own wording. The differences
 * that are real command semantics stay explicit options; the error type, code, exit code
 * and message derivation are shared so CLI exits and copy cannot drift apart again.
 */
export function parsePositiveInt(raw, flag, {
  allowNone = false,
  allowUndefined = false,
  fallback,
  max,
  coerce = 'digits',
}: any = {}) {
  if (allowUndefined && raw === undefined) return undefined;
  if (raw === undefined && fallback !== undefined) return fallback;
  const text = String(raw ?? '').trim();
  if (allowNone && /^(none|null)$/i.test(text)) return null;
  // `credential rotate` historically used Number() coercion (so " 2 ", "+2", "1e2" passed);
  // the digit-only surfaces keep their stricter regex.
  const parsed = coerce === 'number' ? Number(text) : /^\d+$/.test(text) ? Number(text) : Number.NaN;
  const inRange = Number.isInteger(parsed) && parsed >= 1 && (max === undefined || parsed <= max);
  if (!inRange) {
    const message = max !== undefined
      ? `${flag} must be an integer between 1 and ${max}.`
      : allowNone
        ? `${flag} must be a positive integer or "none".`
        : `${flag} must be a positive integer.`;
    throw new CliError('INVALID_ARGUMENT', message, {}, 2);
  }
  return parsed;
}

export function requireOption(values, flag) {
  const value = values[flag];
  if (typeof value !== 'string' || value.trim() === '') {
    throw new CliError('INVALID_ARGUMENT', `Missing required option ${flag}`);
  }
  return value.trim();
}

export function normalizeScope(value) {
  const scope = value?.toUpperCase();
  if (scope !== 'USER' && scope !== 'WORKSPACE') {
    throw new CliError('INVALID_ARGUMENT', 'Scope must be USER or WORKSPACE');
  }
  return scope;
}

// Interactive confirmation for destructive operations.
// Non-interactive callers must pass an explicit --yes/--force instead; the CLI
// never assumes consent.
export async function confirmAction({ message, stdin = process.stdin, output = process.stderr }: any) {
  if (!stdin?.isTTY) {
    throw new CliError(
      'CONFIRMATION_REQUIRED',
      'This operation needs confirmation; re-run with --yes (or --force where supported) in a non-interactive session.',
      {},
      1,
    );
  }
  const readline = createInterface({ input: stdin, output });
  try {
    const answer = await readline.question(`${message} [y/N] `);
    if (!/^y(es)?$/i.test(answer.trim())) {
      throw new CliError('CONFIRMATION_DECLINED', 'The operation was not confirmed; nothing was changed.', {}, 1);
    }
  } finally {
    readline.close();
  }
}

function loopbackFromPort(env) {
  const rawPort = env.XIHE_CP_PORT ?? DEFAULT_CP_PORT;
  if (!/^\d{1,5}$/.test(rawPort)) throw new CliError('INVALID_CP_PORT', 'XIHE_CP_PORT must be a valid local TCP port');
  const port = Number(rawPort);
  if (port < 1 || port > 65535) throw new CliError('INVALID_CP_PORT', 'XIHE_CP_PORT must be a valid local TCP port');
  return `http://127.0.0.1:${port}`;
}

function absoluteHttpUrl(value, code) {
  let parsed;
  try {
    parsed = new URL(value);
  } catch {
    throw new CliError(code, 'The CP base URL must be an absolute http(s) URL.');
  }
  if (!/^https?:$/.test(parsed.protocol) || !parsed.host) {
    throw new CliError(code, 'The CP base URL must be an absolute http(s) URL.');
  }
  return value.replace(/\/+$/, '');
}

/**
 * One precedence chain for the CP endpoint —
 * `--base-url` > `XIHE_CP_URL` > `XIHE_CP_PORT` (loopback) > default 12631.
 * Without it a parallel stack (stack-2..8) or a remote CP would be unreachable even though
 * `packages/xhkit/src/lib/stack-ports.mts` already exports `XIHE_CP_URL`.
 */
export function resolveBaseUrl(env: any = {}, override?: string) {
  const explicit = typeof override === 'string' ? override.trim() : '';
  if (explicit !== '') return absoluteHttpUrl(explicit, 'INVALID_BASE_URL');
  const fromEnv = typeof env.XIHE_CP_URL === 'string' ? env.XIHE_CP_URL.trim() : '';
  if (fromEnv !== '') return absoluteHttpUrl(fromEnv, 'INVALID_CP_URL');
  return loopbackFromPort(env);
}

export function getApiBase(env: any) {
  return resolveBaseUrl(env);
}

function isSafeConnectFailure(error) {
  const code = error?.cause?.code ?? error?.code;
  return [
    'ECONNREFUSED', 'ENOTFOUND', 'EAI_AGAIN', 'ENETUNREACH',
    'EHOSTUNREACH', 'UND_ERR_CONNECT_TIMEOUT',
  ].includes(code);
}

function apiErrorCode(status, body, preserveServerCodes = false) {
  // Credential commands must keep the CP-provided code
  // (CREDENTIAL_REVEAL_STEP_UP_FAILED, CREDENTIAL_DISABLED, CREDENTIAL_TIER_MISMATCH,
  // CREDENTIAL_REVEAL_RATE_LIMITED, CREDENTIAL_IN_USE, CREDENTIAL_NOT_FOUND, ...)
  // distinguishable even on 401/403. Provider commands keep their frozen mapping.
  if (preserveServerCodes && typeof body?.code === 'string' && /^[A-Z0-9_]{1,80}$/.test(body.code)) {
    return body.code;
  }
  if (status === 401) return 'AUTHENTICATION_FAILED';
  if (status === 403) return 'ACCESS_DENIED';
  // The server's own error code is passed through (e.g.
  // JOB_ARCHIVE_NOT_FOUND, WORKSPACE_NOT_FOUND) so idempotency and retry
  // semantics survive the CLI boundary. 401/403 keep their stable CLI codes.
  if (typeof body?.code === 'string' && /^[A-Z0-9_]{1,80}$/.test(body.code)) return body.code;
  if (status === 404) return 'NOT_FOUND';
  return `HTTP_${status}`;
}

// Only structural, non-free-text fields are ever copied out of a Problem Details
// body: `detail` and any unknown keys are dropped.
export function safeProblemFields(body, fields = []) {
  const details = {};
  for (const field of fields) {
    const value = body?.[field];
    if (typeof value === 'number' && Number.isSafeInteger(value)) details[field] = value;
    else if (typeof value === 'string' && /^[A-Za-z0-9_.:-]{1,128}$/.test(value)) details[field] = value;
  }
  return details;
}

async function fetchWithConnectRetry(url, { fetchImpl, method, headers, body, timeoutMs, path: pathLabel = url }: any) {
  let retriedBeforeSend = false;
  for (;;) {
    try {
      return await fetchImpl(url, {
        method,
        headers,
        body,
        signal: AbortSignal.timeout(timeoutMs),
      });
    } catch (error) {
      if (!retriedBeforeSend && isSafeConnectFailure(error)) {
        retriedBeforeSend = true;
        continue;
      }
      const writing = method !== 'GET' && method !== 'HEAD';
      throw new CliError(
        writing ? 'OPERATION_OUTCOME_UNKNOWN' : 'CP_UNAVAILABLE',
        writing
          ? 'The request may have reached CP; the operation outcome is unknown and was not replayed.'
          : 'Cannot connect to the local Control Plane.',
        { method, path: pathLabel },
      );
    }
  }
}

/**
 * Read a response body with a **byte** cap and stop the stream as soon
 * as the cap is crossed. An oversized or hostile response therefore never lands in
 * memory in full, and the truncation is reported instead of being silently sliced.
 * Returns `{ text, truncated }`; `truncated` means the CP body continued past the cap.
 */
export async function readResponseText(response, limitBytes) {
  const cap = Number.isFinite(limitBytes) && limitBytes > 0 ? Math.floor(limitBytes) : Number.MAX_SAFE_INTEGER;
  const body = response?.body;
  if (!body || typeof body.getReader !== 'function') {
    // Non-streaming implementation (or a Response stub in tests): bounded fallback.
    const text = await response.text();
    if (Buffer.byteLength(text, 'utf8') <= cap) return { text, truncated: false };
    const sliced = Buffer.from(text, 'utf8').subarray(0, cap).toString('utf8').replace(/\uFFFD+$/u, '');
    return { text: sliced, truncated: true };
  }
  const reader = body.getReader();
  const chunks = [];
  let total = 0;
  let truncated = false;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      const buffer = Buffer.from(value);
      const remaining = cap - total;
      if (buffer.length > remaining) {
        if (remaining > 0) chunks.push(buffer.subarray(0, remaining));
        truncated = true;
        await reader.cancel().catch(() => {});
        break;
      }
      chunks.push(buffer);
      total += buffer.length;
      if (total === cap) {
        const next = await reader.read();
        truncated = !next.done;
        if (!next.done) await reader.cancel().catch(() => {});
        break;
      }
    }
  } finally {
    try {
      reader.releaseLock?.();
    } catch {
      // the stream is already closed on the truncation path
    }
  }
  const raw = Buffer.concat(chunks).toString('utf8');
  // A byte cap can split a multi-byte code point; drop the replacement character it
  // produces so the returned text never exceeds the cap in UTF-8 bytes.
  return { text: truncated ? raw.replace(/\uFFFD+$/u, '') : raw, truncated };
}

export async function requestJson(pathname, {
  apiBase,
  fetchImpl = fetch,
  method = 'GET',
  token,
  body,
  timeoutMs = CP_REQUEST_TIMEOUT_MS,
  problemFields = [],
  maxBytes = 1_000_000,
  headers: extraHeaders,
  preserveServerCodes = false,
}: any) {
  const headers = { Accept: 'application/json', ...extraHeaders };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';

  const response = await fetchWithConnectRetry(`${apiBase}${pathname}`, {
    fetchImpl,
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
    timeoutMs,
    path: pathname,
  }).then(async (first) => {
    // The 401-only refresh lives one level above fetch, so a refresh
    // failure surfaces as its own CLI error instead of being re-labelled CP_UNAVAILABLE
    // by the connect-retry classifier. 403/other statuses never reach this hook.
    if (first.status !== 401 || typeof fetchImpl?.authRefreshHook !== 'function') return first;
    const retried = await fetchImpl.authRefreshHook({
      url: `${apiBase}${pathname}`,
      method,
      headers,
      body: body === undefined ? undefined : JSON.stringify(body),
      timeoutMs,
      fetchImpl,
    });
    return retried ?? first;
  });

  if (response.status === 204) return null;
  let text;
  let truncated = false;
  try {
    ({ text, truncated } = await readResponseText(response, maxBytes));
  } catch {
    if (method !== 'GET' && method !== 'HEAD') {
      throw new CliError('OPERATION_OUTCOME_UNKNOWN', 'CP accepted the request but its response could not be read.');
    }
    throw new CliError('CP_RESPONSE_INVALID', 'CP response could not be read.');
  }
  if (truncated) {
    throw new CliError(
      'CP_RESPONSE_TOO_LARGE',
      `CP response exceeded the CLI response limit (${maxBytes} bytes).`,
      { limitBytes: maxBytes, truncated: true, path: pathname },
    );
  }

  let parsed = null;
  if (text.trim() !== '') {
    try {
      parsed = JSON.parse(text);
    } catch {
      if (response.ok && method !== 'GET' && method !== 'HEAD') {
        throw new CliError('OPERATION_OUTCOME_UNKNOWN', 'CP accepted the write but returned invalid JSON; reconcile before retrying.', {
          method,
          path: pathname,
        });
      }
      if (response.ok) throw new CliError('CP_RESPONSE_INVALID', 'CP returned invalid JSON.');
    }
  } else if (response.ok && method !== 'GET' && method !== 'HEAD' && response.status !== 204) {
    throw new CliError('OPERATION_OUTCOME_UNKNOWN', 'CP accepted the write but returned an empty response; reconcile before retrying.', {
      method,
      path: pathname,
    });
  }
  if (!response.ok) {
    if (response.status >= 500 && method !== 'GET' && method !== 'HEAD') {
      throw new CliError('OPERATION_OUTCOME_UNKNOWN', 'CP returned a server error after the write; reconcile the operation before retrying.', {
        status: response.status,
        method,
        path: pathname,
      });
    }
    throw new CliError(apiErrorCode(response.status, parsed, preserveServerCodes), `CP request failed (HTTP ${response.status}).`, {
      status: response.status,
      requestId: typeof parsed?.requestId === 'string' ? parsed.requestId : undefined,
      // Only the rate-limit path needs the server's own pacing hint; every
      // other failure keeps the exact extra shape it had before.
      ...(response.status === 429
        ? { retryAfterMs: parseRetryAfterMs(response.headers?.get?.('retry-after')) }
        : {}),
      ...safeProblemFields(parsed, problemFields),
    });
  }
  return parsed;
}

// Text response variant for `GET /api/v1/config/export`, whose body is JSONC
// text (not guaranteed to be JSON.parse-able) and must never be parsed as JSON.
export async function requestText(pathname, {
  apiBase,
  fetchImpl = fetch,
  method = 'GET',
  token,
  timeoutMs = CP_REQUEST_TIMEOUT_MS,
  maxBytes = 8_000_000,
  problemFields = [],
}: any) {
  const headers: any = { Accept: 'application/json, text/plain' };
  if (token) headers.Authorization = `Bearer ${token}`;

  const response = await fetchWithConnectRetry(`${apiBase}${pathname}`, {
    fetchImpl,
    method,
    headers,
    timeoutMs,
    path: pathname,
  });

  let text;
  let truncated = false;
  try {
    ({ text, truncated } = await readResponseText(response, maxBytes));
  } catch {
    throw new CliError('CP_RESPONSE_INVALID', 'CP response could not be read.');
  }
  if (truncated) {
    throw new CliError(
      'CP_RESPONSE_TOO_LARGE',
      `CP response exceeded the CLI response limit (${maxBytes} bytes).`,
      { limitBytes: maxBytes, truncated: true, path: pathname },
    );
  }
  if (!response.ok) {
    let parsed = null;
    try { parsed = JSON.parse(text); } catch { /* problem body is best-effort */ }
    throw new CliError(apiErrorCode(response.status, parsed), `CP request failed (HTTP ${response.status}).`, {
      status: response.status,
      requestId: typeof parsed?.requestId === 'string' ? parsed.requestId : undefined,
      ...safeProblemFields(parsed, problemFields),
    });
  }
  return {
    text,
    contentType: response.headers?.get?.('content-type') ?? null,
    cacheControl: response.headers?.get?.('cache-control') ?? null,
  };
}

export { createDataClient } from './provider-client.mts';
