import { CliError } from './cli-error.mts';

const DEFAULT_REQUEST_TIMEOUT_MS = 10_000;

/**
 * One thin "data-shaped" CP client for the four former copies (drive / verify / agent-e2e /
 * prepare-connection). HTTP failures become **data** so probes can put them in a receipt;
 * only `prepare-agent-e2e-connection` throws (`transportError: 'throw'`). The per-copy
 * differences that were real stay explicit options — never re-derive them at a call site:
 *
 * - `workspaceMode`: 'if-set' (header only when workspaceId is set; drive/run),
 *   'toggle' (header unless the call passes `workspace: false`; verify),
 *   'always' (prepare, which sent the header even for an empty workspace id).
 * - `authorization`: 'always' (the three copies that interpolated the token unconditionally),
 *   'if-token' (verify, whose token is filled in after login and empty until then).
 * - `jsonContentType`: 'when-body' (default) vs 'always' (prepare sent it on GETs too).
 * - `codePattern`: the bounded server-code pattern; `null` accepts any string (prepare).
 * - `transportError`: 'data' (default) vs 'throw' (prepare).
 *
 * The returned record is a superset (status/body/code/detail/requestId/retryAfter); every
 * consumer already reads named fields only, so the four former shapes stay compatible.
 */
export function createDataClient({
  apiBase,
  fetchImpl,
  token,
  auth,
  workspaceId,
  timeoutMs = DEFAULT_REQUEST_TIMEOUT_MS,
  workspaceMode = 'if-set',
  authorization = 'if-token',
  jsonContentType = 'when-body',
  transportError = 'data',
  codePattern = /^[A-Z0-9_]{1,80}$/,
}: any) {
  return {
    async call(method, pathname, { body, workspace = true, timeoutMs: callTimeoutMs = timeoutMs }: any = {}) {
      const bearer = auth ? auth.token : token;
      const headers: any = {};
      if (authorization === 'always' || bearer) headers.Authorization = `Bearer ${bearer}`;
      const workspaceHeader = workspaceMode === 'always'
        ? true
        : workspaceMode === 'toggle' ? workspace !== false : Boolean(workspaceId);
      if (workspaceHeader) headers['X-Workspace-Id'] = workspaceId;
      if (jsonContentType === 'always' || body !== undefined) headers['Content-Type'] = 'application/json';
      let response;
      try {
        response = await fetchImpl(`${apiBase}${pathname}`, {
          method,
          headers,
          body: body === undefined ? undefined : JSON.stringify(body),
          signal: AbortSignal.timeout(callTimeoutMs),
        });
      } catch (error) {
        const aborted = error?.name === 'AbortError' || error?.name === 'TimeoutError';
        const code = aborted ? 'REQUEST_TIMEOUT' : 'CONNECTION_FAILED';
        if (transportError === 'throw') {
          throw new CliError(code, `Could not reach CP for ${method} ${pathname}.`, {}, 1);
        }
        return { status: 0, body: null, code, detail: null, requestId: null, retryAfter: null };
      }
      let text = '';
      try { text = await response.text(); } catch { /* the status carries the conclusion */ }
      let parsed = null;
      if (text.trim() !== '') {
        try { parsed = JSON.parse(text); } catch { parsed = null; }
      }
      const serverCode = typeof parsed?.code === 'string' ? parsed.code : null;
      return {
        status: response.status,
        body: parsed,
        code: serverCode !== null && (!codePattern || codePattern.test(serverCode)) ? serverCode : null,
        detail: typeof parsed?.detail === 'string' ? parsed.detail.slice(0, 200) : null,
        requestId: typeof parsed?.requestId === 'string' ? parsed.requestId : null,
        retryAfter: response.headers?.get?.('retry-after') ?? null,
      };
    },
  };
}
