import * as nodeFs from 'node:fs';
import {
  CliError,
  exitCodeFor,
  promptSecret,
  resolveBaseUrl,
} from './provider.mts';
import { attachAuthRefresh } from './auth-refresh.mts';
import { formatCredentialResult } from './credential.mts';
import { groupHelpText, helpText } from './help.mts';
import { runVersion } from './version.mts';
import {
  attachWorkspaceHeader,
  parseCommandOptions,
  splitGlobalOptions,
} from './index-options.mts';
import { handleAgentGroups } from './index-dispatch-agent.mts';
import { handleLibraryGroups } from './index-dispatch-library.mts';
import { handlePlatformGroups } from './index-dispatch-platform.mts';
import { printResultResources } from './index-print-resources.mts';
import { loadEnvFileChain } from '../../packages/xhkit/src/lib/env-file.mts';

export async function runCommand(argv: string[], dependencies: any = {}) {
  const baseEnv = dependencies.env ?? process.env;
  // Fill missing keys from the .env chain (.env → .env.$XIHE_ENV → .env.local)
  // before any consumer reads XIHE_DEV_ADMIN_PASSWORD. OS env and test-injected bags win;
  // called here (entry) not at module top so unit tests with injected env bags are unaffected.
  if (!dependencies.env) loadEnvFileChain({ env: baseEnv });
  const rawFetch = dependencies.fetchImpl ?? fetch;
  // `--body-file` plus the token cache and login lock all need a filesystem
  // implementation. The dependency bag exists for test injection, so a missing bag must
  // fall back to the real module instead of disabling the feature: otherwise
  // `xihe api --body-file` fails with "No filesystem reader is available" because the
  // default bag is `{}`. An explicit `fsImpl: null` still disables it for callers that
  // want to assert that branch.
  const fsImpl = dependencies.fsImpl ?? nodeFs;
  const spawnSyncImpl = dependencies.spawnSyncImpl;
  const spawnImpl = dependencies.spawnImpl;
  const prompt = dependencies.promptSecret ?? ((label) => promptSecret(label));
  const globals = splitGlobalOptions([...argv]);
  const { args, json } = globals;
  // A shallow copy so `--base-url` / `--workspace` never mutate the caller's env bag;
  // every existing `getApiBase(env)` call site picks the override up through the
  // `XIHE_CP_URL` precedence link with no per-command edit.
  const env = { ...baseEnv };
  if (globals.baseUrl !== undefined) env.XIHE_CP_URL = globals.baseUrl;
  if (globals.workspace !== undefined) env.XIHE_WORKSPACE_ID = globals.workspace;
  // Test-injected env bags must never read or write the developer's real
  // %LOCALAPPDATA%\Xihe token cache. The cache stays inert unless the caller
  // points XIHE_CLI_TOKEN_FILE at an isolated path.
  if (dependencies.env !== undefined && env.XIHE_CLI_TOKEN_FILE === undefined) env.XIHE_CLI_TOKEN_CACHE = 'off';
  // A 401 on a cached token refreshes once (single-flight across processes) and replays
  // the request; 403 / non-CP origins are untouched.
  const fetchImpl = attachWorkspaceHeader(attachAuthRefresh({
    fetchImpl: rawFetch,
    env,
    promptSecret: prompt,
    fsImpl,
    platform: dependencies.platform,
    waitMs: dependencies.authRefreshWaitMs,
    pollMs: dependencies.authRefreshPollMs,
  }), env.XIHE_WORKSPACE_ID);
  const [group, command, ...rest] = args;

  try {
    // Validate the flag value before dispatch so a malformed `--base-url`
    // reports INVALID_BASE_URL (the env link alone would report INVALID_CP_URL).
    if (globals.baseUrl !== undefined) resolveBaseUrl({}, globals.baseUrl);
    // An explicit `--workspace` and XIHE_WORKSPACE_ID must not disagree — the flag is the
    // only injection source once both are set, so a conflicting env value is a usage error
    // rather than a silent override.
    if (globals.workspace !== undefined) {
      const fromEnv = typeof baseEnv.XIHE_WORKSPACE_ID === 'string' ? baseEnv.XIHE_WORKSPACE_ID.trim() : '';
      const flagValue = globals.workspace.trim();
      if (fromEnv !== '' && flagValue !== '' && fromEnv !== flagValue) {
        throw new CliError('INVALID_ARGUMENT',
          '--workspace and XIHE_WORKSPACE_ID are both set with different values; provide only one of them.');
      }
    }
    // Help answers come from the group registry (`help.mts`).
    // Bare `--help` / `xihe help` print every group; `<group> --help` and `xihe help <group>`
    // print only that group; an unknown group is a usage error (exit 2) instead of a silent
    // full listing.
    // A leading option token (`xihe --version --help`, `xihe --help extra`) never names a
    // group, so it answers with the full help rather than falling through to the
    // unknown-group usage error.
    if (globals.help && typeof argv[0] === 'string' && argv[0].startsWith('-')) {
      return { exitCode: 0, json, data: { help: helpText() } };
    }
    if (group === 'help') {
      const wanted = args[1];
      if (wanted === undefined) return { exitCode: 0, json, data: { help: helpText() } };
      const text = groupHelpText(wanted);
      if (text === null) {
        throw new CliError('INVALID_ARGUMENT', `Unknown help group "${wanted}"; run --help for available groups.`);
      }
      return { exitCode: 0, json, data: { help: text } };
    }
    if (globals.help) {
      const text = group === undefined ? helpText() : groupHelpText(group);
      if (text === null) {
        throw new CliError('INVALID_ARGUMENT', `Unknown help group "${group}"; run --help for available groups.`);
      }
      return { exitCode: 0, json, data: { help: text } };
    }
    if (!group) {
      return { exitCode: 0, json, data: { help: helpText() } };
    }
    if (group === '--version' || group === 'version') {
      const parsed = parseCommandOptions(args.slice(1), [], ['--check']);
      if (parsed.positionals.length !== 0) throw new CliError('INVALID_ARGUMENT', 'version takes no positional arguments.');
      const versionResult = runVersion({
        check: parsed.values['--check'] === true,
        root: dependencies.projectRoot,
      });
      return { exitCode: versionResult.exitCode, json, data: versionResult.data };
    }
    const handlerContext = {
      group,
      command,
      rest,
      args,
      globals,
      baseEnv,
      env,
      json,
      fetchImpl,
      prompt,
      dependencies,
      spawnSyncImpl,
      spawnImpl,
      fsImpl,
      wireInterruptSignal,
    };
    for (const handler of [handlePlatformGroups, handleLibraryGroups, handleAgentGroups]) {
      const handled = await handler(handlerContext);
      if (handled !== undefined) return handled;
    }



    throw new CliError('INVALID_ARGUMENT', 'Unknown XH command; run --help for available commands.');
  } catch (error) {
    const cliError = error instanceof CliError
      ? error
      : new CliError('UNEXPECTED_ERROR', 'The command failed unexpectedly; sensitive details were not printed.');
    return {
      exitCode: cliError.exitCode ?? exitCodeFor(cliError.code),
      json,
      error: {
        code: cliError.code,
        message: cliError.message,
        ...(cliError.details && Object.keys(cliError.details).length > 0 ? { details: cliError.details } : {}),
      },
    };
  }
}

// SIGINT during `events tail --follow` aborts the stream and the command exits 0. The
// listener is installed only while the tail is running, so other commands keep the default
// SIGINT termination.
function wireInterruptSignal() {
  if (typeof process?.on !== 'function') return null;
  const controller = new AbortController();
  const handler = () => controller.abort();
  process.on('SIGINT', handler);
  return { signal: controller.signal, dispose: () => process.off('SIGINT', handler) };
}

export function printResult(result) {
  if (result.json) {
    const value = result.envelope
      ?? (result.error
        ? { ok: false, error: result.error }
        : { ok: result.exitCode === 0, data: result.data });
    process.stdout.write(`${JSON.stringify(value, null, 2)}\n`);
    return;
  }
  if (result.error) {
    process.stderr.write(`[${result.error.code}] ${result.error.message}\n`);
    if (result.error.details?.connection?.id) {
      process.stderr.write(`Connection ID: ${result.error.details.connection.id}\n`);
    }
    return;
  }
  if (result.data?.kind === 'api-response' && typeof result.data.bodyText === 'string') {
    const text = result.data.bodyText;
    process.stdout.write(text.endsWith('\n') ? text : `${text}\n`);
    return;
  }
  if (result.data?.kind === 'auth-status') {
    const data = result.data;
    // Metadata only: never the token value, never a fragment of it.
    process.stdout.write(`base URL       : ${data.baseUrl ?? ''}\n`);
    process.stdout.write(`source         : ${data.source}\n`);
    process.stdout.write(`token          : ${data.hasToken ? `present (${data.charCount} chars)` : 'absent'}\n`);
    process.stdout.write(`expiresAt      : ${data.expiresAt ?? 'n/a'}${data.expired === true ? ' (expired)' : ''}\n`);
    process.stdout.write(`cache file     : ${data.path} [${data.fileState}${data.reason ? `: ${data.reason}` : ''}]\n`);
    process.stdout.write(`cache disabled : ${data.cacheDisabled ? 'yes' : 'no'}\n`);
    process.stdout.write(`acl tightened  : ${data.acl.tightened === null ? 'unknown' : data.acl.tightened ? 'yes' : 'NO'} (${data.acl.detail})\n`);
    if (data.verification) {
      process.stdout.write(`verification   : ${data.verification}${data.entryDropped ? ' (cached entry dropped)' : ''}\n`);
    }
    return;
  }
  if (result.data?.kind === 'auth-login') {
    process.stdout.write(`Logged in: ${result.data.baseUrl}\n`);
    process.stdout.write(`token cache: ${result.data.persisted ? `written to ${result.data.path}` : `not written (${result.data.reason})`}\n`);
    if (result.data.verified) process.stdout.write(`verification: ${result.data.verified}\n`);
    return;
  }
  if (result.data?.kind === 'auth-logout') {
    process.stdout.write(`Logged out: ${result.data.baseUrl} (${result.data.removed ? (result.data.fileDeleted ? 'token file deleted' : 'entry removed') : 'no cached entry'})\n`);
    return;
  }
  if (result.data?.help) {
    process.stdout.write(`${result.data.help}\n`);
    return;
  }
  if (result.data?.version === 'development checkout' && Array.isArray(result.data.modules)) {
    process.stdout.write(`CLI: ${result.data.version}\n`);
    for (const module of result.data.modules) {
      process.stdout.write(module.version
        ? `${module.name}: ${module.version} (${module.manifest})\n`
        : `${module.name}: ERROR ${module.error.code} (${module.manifest}) ${module.error.message}\n`);
    }
    if (result.data.check) {
      process.stdout.write(`Consistency: ${result.data.check.ok ? 'PASS' : 'FAIL'} `
        + `(${result.data.check.failureCount} failure(s))\n`);
      for (const failure of result.data.check.failures) process.stdout.write(`  ${failure}\n`);
    }
    return;
  }
  if (typeof result.data?.kind === 'string' && result.data.kind.startsWith('credential-')) {
    if (result.data.kind === 'credential-reveal' && result.data.mode === 'stdout') {
      const value = String(result.data.value);
      process.stdout.write(value.endsWith('\n') ? value : `${value}\n`);
      return;
    }
    const formatted = formatCredentialResult(result.data);
    if (formatted !== null) {
      process.stdout.write(`${formatted}\n`);
      return;
    }
  }
  if (result.data?.mode === 'stdout' && typeof result.data.content === 'string') {
    const content = result.data.content;
    process.stdout.write(content.endsWith('\n') ? content : `${content}\n`);
    return;
  }
  if (result.data?.mode === 'file') return;
  if (result.data?.cleanup && result.data?.a) {
    const verify = result.data;
    process.stdout.write(`RESULT: A=${verify.a.status} B=${verify.b.status} RUN=${verify.run.status} (${verify.result})\n`);
    if (verify.b.detail) process.stdout.write(`B detail: ${verify.b.detail}\n`);
    process.stdout.write(`cleanup: sse=${verify.cleanup.sse} session=${verify.cleanup.session.status}\n`);
    if (verify.cleanup.runCancel) {
      process.stdout.write(`run cancel: ${verify.cleanup.runCancel.status}`
        + `${verify.cleanup.runCancel.code ? ` (${verify.cleanup.runCancel.code})` : ''}\n`);
    }
    if (verify.cleanup.session.status === 'unknown') {
      process.stdout.write('residual: session create outcome is unknown; check the target stack manually\n');
    }
    // verify 只复用显式/只读发现的 principal，不创建 ⇒ 无 principal 残留可报。
    return;
  }
  if (result.data?.action === 'deleted' && result.data?.connectionId) {
    process.stdout.write(`deleted: ${result.data.connectionId}\n`);
    return;
  }
  const out = process.stdout;
  if (printResultResources(result, out)) return;
  process.stdout.write('Command completed.\n');
}

/**
 * Executable entry. `packages/xihe-cli/bin.mjs` is a five-line bin that only calls this, so the
 * `node packages/xihe-cli/bin.mjs <cmd>` contract (argv handling + the partial-success exit code)
 * stays in one place that the tests can also import.
 */
export async function main(argv = process.argv.slice(2)) {
  const result = await runCommand(argv);
  printResult(result);
  // spec §3 row 0: a success that reports `partial: true` is not a full success.
  const partial = result.exitCode === 0 && (result as any).data?.partial === true;
  process.exitCode = partial ? 1 : result.exitCode;
  return result;
}
