/**
 * Verify transport: derive the stack env bag via `stack-run env-json`, the thin CP
 * client, the session SSE reader and the run poller, plus the timing constants they
 * impose. Split out of verify.mts to stay under the 500-line product budget;
 * verify.mts imports the same symbols it used to declare locally.
 */
import path from 'node:path';
import { CliError } from './provider.mts';

const POLL_INTERVAL_MS = 1_000;
const REQUEST_TIMEOUT_MS = 20_000;
export const SSE_TIMEOUT_MS = 10_000;
const SSE_BUFFER_LIMIT = 64 * 1024;

// ChatRunRepository.ACTIVE_LEASE_STATUSES / terminal statuses:
// active = accepted, queued, running, streaming, awaiting_approval, dispatching
// terminal = succeeded, failed, partial, ambiguous, cancelled
const TERMINAL_STATUSES = new Set(['succeeded', 'failed', 'partial', 'ambiguous', 'cancelled']);
export const TERMINAL_SUCCESS = 'succeeded';

export function deriveStackEnv({ stack, root, spawnSyncImpl }: any) {
  let result;
  try {
    result = spawnSyncImpl(process.execPath, [path.join(root, 'packages/xhkit/src/stack-run.mts'), 'env-json', '--stack', stack], {
      cwd: root,
      encoding: 'utf8',
      windowsHide: true,
      timeout: REQUEST_TIMEOUT_MS,
    });
  } catch {
    result = null;
  }
  if (!result || result.error || result.status !== 0) {
    throw new CliError('VERIFY_STACK_DERIVATION_FAILED', `Could not derive the environment for stack ${stack}; check the stack ID.`, {}, 2);
  }
  let parsed;
  try {
    parsed = JSON.parse(result.stdout);
  } catch {
    throw new CliError('VERIFY_STACK_DERIVATION_FAILED', `stack-run returned invalid environment JSON for stack ${stack}.`, {}, 2);
  }
  const bag = parsed?.env ?? {};
  // `stack-run env-json` fills the env bag with gaps only, so an inherited XIHE_*_PORT
  // (OS env or the CLI .env chain) removes the key from the bag. Reading the bag alone would
  // silently fall back to the stack-1 defaults and point verify at another stack. The derived
  // `ports` object is the stack truth and must win; the bag stays as a fallback for
  // older/doubles fixtures.
  const derivedPorts = parsed?.ports && typeof parsed.ports === 'object' ? parsed.ports : {};
  const port = (derivedName, key, fallback) => {
    const raw = String(derivedPorts[derivedName] ?? bag[key] ?? fallback);
    if (!/^\d{1,5}$/.test(raw)) {
      throw new CliError('VERIFY_STACK_DERIVATION_FAILED', `stack ${stack} derived an invalid ${key}.`, {}, 2);
    }
    const value = Number(raw);
    if (value < 1 || value > 65535) {
      throw new CliError('VERIFY_STACK_DERIVATION_FAILED', `stack ${stack} derived an out-of-range ${key}.`, {}, 2);
    }
    return value;
  };
  return { cpPort: port('cp', 'XIHE_CP_PORT', '12631'), agentPort: port('agent', 'XIHE_AGENT_PORT', '12632') };
}

export async function openSse({ apiBase, fetchImpl, token, workspaceId, sessionId, timeoutMs = SSE_TIMEOUT_MS }: any) {
  const controller = new AbortController();
  let timer = setTimeout(() => controller.abort(), timeoutMs);
  const close = () => { try { controller.abort(); } catch { /* already closed */ } };
  try {
    const response = await fetchImpl(`${apiBase}/api/v1/events?sessionId=${encodeURIComponent(sessionId)}`, {
      headers: {
        Authorization: `Bearer ${token}`,
        Accept: 'text/event-stream',
        'X-Workspace-Id': workspaceId,
      },
      signal: controller.signal,
    });
    if (!response.ok || !response.body) {
      clearTimeout(timer);
      close();
      return { connected: false, close: () => {} };
    }
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      if (buffer.includes('connected')) {
        clearTimeout(timer);
        timer = null;
        // The connection stays open until close() is called: CP rejects chat
        // without an active SSE subscription, and the design requires closing
        // SSE before polling the run.
        return { connected: true, close };
      }
      if (buffer.length > SSE_BUFFER_LIMIT) break;
    }
    clearTimeout(timer);
    close();
    return { connected: false, close: () => {} };
  } catch {
    if (timer !== null) clearTimeout(timer);
    close();
    return { connected: false, close: () => {} };
  }
}

export async function pollRun({ client, runId, waitMs, nowImpl, sleepImpl, pollIntervalMs = POLL_INTERVAL_MS }: any) {
  const started = nowImpl();
  for (;;) {
    const response = await client.call('GET', `/api/v1/chat/runs/${encodeURIComponent(runId)}`);
    if (response.status === 200 && response.body && typeof response.body.status === 'string') {
      const status = response.body.status;
      const snapshot = {
        status,
        terminalOutcome: typeof response.body.terminalOutcome === 'string' ? response.body.terminalOutcome : null,
        errorCode: typeof response.body.errorCode === 'string' ? response.body.errorCode : null,
        waitedMs: nowImpl() - started,
      };
      if (TERMINAL_STATUSES.has(status)) return { outcome: 'TERMINAL', ...snapshot };
      if (status === 'awaiting_approval') return { outcome: 'AWAITING_APPROVAL', ...snapshot };
    } else if (response.status === 404) {
      return { outcome: 'NOT_FOUND', status: null, errorCode: response.code, waitedMs: nowImpl() - started };
    } else {
      return {
        outcome: 'ERROR',
        status: null,
        httpStatus: response.status,
        errorCode: response.code,
        requestId: response.requestId,
        waitedMs: nowImpl() - started,
      };
    }
    if (nowImpl() - started >= waitMs) {
      return { outcome: 'TIMEOUT', status: response.body?.status ?? null, errorCode: null, waitedMs: nowImpl() - started };
    }
    await sleepImpl(pollIntervalMs);
  }
}
