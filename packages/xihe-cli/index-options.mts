/**
 * Global and per-command option parsing for the CLI entry, plus the workspace-header
 * fetch wrapper. Split out of index.mts to keep the dispatcher under the 500-line budget.
 */
import { CliError, parseOptions } from './provider.mts';

/**
 * The single global-option layer, run before group dispatch so `--json` / `--help`
 * work anywhere and `--base-url` / `--workspace` work in the leading position
 * (`xihe --base-url URL provider list`).
 *
 * `--base-url` is **leading-only** on purpose: `provider add|update` already owns a
 * command-level `--base-url` (the provider connection base URL) and its
 * `CUSTOM_BASE_URL_UNSUPPORTED` contract must not be shadowed by the global flag.
 * `--workspace` is exported into env and **re-appended** to the group arguments so a
 * group that declares it keeps its current semantics.
 */
export function splitGlobalOptions(args) {
  const rest = [];
  const globals = { json: false, baseUrl: undefined, workspace: undefined, help: false };
  let groupSeen = false;
  for (let index = 0; index < args.length; index += 1) {
    const arg = args[index];
    if (arg === '--json') {
      globals.json = true;
      continue;
    }
    if (arg === '--help' || arg === '-h') {
      globals.help = true;
      continue;
    }
    const matches = (name) => arg === name || arg.startsWith(`${name}=`);
    if (!groupSeen && matches('--base-url')) {
      const value = arg.includes('=') ? arg.slice('--base-url='.length) : args[index + 1];
      if (value === undefined || value === '') throw new CliError('INVALID_ARGUMENT', '--base-url requires a value.');
      if (!arg.includes('=')) index += 1;
      globals.baseUrl = value;
      continue;
    }
    if (!groupSeen && matches('--workspace')) {
      const value = arg.includes('=') ? arg.slice('--workspace='.length) : args[index + 1];
      if (value === undefined || value === '') throw new CliError('INVALID_ARGUMENT', '--workspace requires a value.');
      if (!arg.includes('=')) index += 1;
      globals.workspace = value;
      continue;
    }
    if (!groupSeen && arg.startsWith('--')) {
      // Unknown leading option: leave it to the group parser so the existing
      // "unknown option" error text and exit code do not change.
      groupSeen = true;
      rest.push(arg);
      continue;
    }
    groupSeen = true;
    rest.push(arg);
  }
  // Re-append after the loop: putting it back in place would let a leading
  // `--workspace` become the group token (`xihe --workspace ws-1 skill list`).
  if (globals.workspace !== undefined) rest.push('--workspace', globals.workspace);
  return { args: rest, ...globals };
}

export function parseCommandOptions(args, valueOptions, booleanOptions = []) {
  return parseOptions(args, valueOptions, booleanOptions);
}

// The workspace-scoped endpoints — /api/v1/sessions*, /api/v1/chat*, /api/v1/audit*,
// and per-workspace job/checkpoint/scheduled-task reads — carry X-Workspace-Id from the
// resolved context (explicit flag or XIHE_WORKSPACE_ID, same source after conflict
// checking). Config workspace-layer reads/writes keep the workspaceId **query**; the two
// stay same-source.
// An explicit per-command header (participants callApi with --workspace) wins.
function isWorkspaceScopedPath(pathname) {
  if (pathname.startsWith('/api/v1/sessions') || pathname.startsWith('/api/v1/chat') || pathname.startsWith('/api/v1/audit')) {
    return true;
  }
  return /^\/api\/v1\/workspaces\/[^/]+\/(jobs|checkpoints|scheduled-tasks)\b/.test(pathname);
}

export function attachWorkspaceHeader(fetchImpl, workspaceId) {
  const headerValue = typeof workspaceId === 'string' ? workspaceId.trim() : '';
  if (headerValue === '') return fetchImpl;
  return (url, options: any = {}) => {
    if (typeof url === 'string') {
      const pathname = url.replace(/^[a-z][a-z0-9+.-]*:\/\/[^/?#]*/i, '').split(/[?#]/)[0];
      if (isWorkspaceScopedPath(pathname) && options.headers?.['X-Workspace-Id'] === undefined) {
        options = { ...options, headers: { ...options.headers, 'X-Workspace-Id': headerValue } };
      }
    }
    return fetchImpl(url, options);
  };
}
