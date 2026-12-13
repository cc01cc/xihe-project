/**
 * Dispatch for the platform-shaped groups: verify / drive / status / events / dev /
 * config / config-locks / session / chat / auth / api / test. Split out of index.mts to
 * keep the entry under the 500-line product budget.
 */
import { spawnSync } from 'node:child_process';
import {
  CliError,
  confirmAction,
  initProvider,
  getApiBase,
  login,
  normalizeScope,
  requireOption,
} from './provider.mts';
import { parseCommandOptions } from './index-options.mts';
import { runApiEscape } from './api.mts';
import { runAuthCommand } from './auth.mts';
import { runChatCommand, runSessionCommand } from './chat-session.mts';
import { runConfigCommand, runConfigLocksCommand } from './config.mts';
import { runConfigExport } from './config-export.mts';
import { runEventsTail } from './events-tail.mts';
import { collectStatus } from './readonly.mts';
import { checkDevelopmentEnvironment, runConfigImport, runRealTest } from './host.mts';
import {
  addParticipant,
  listParticipants,
  parseParticipantOptions,
  removeParticipant,
  sendChat,
  updateParticipantPolicy,
} from './participants.mts';
import { runDriveCommand } from './drive.mts';
import { runVerify } from './verify.mts';

export async function handlePlatformGroups(ctx) {
  const {
    args,
    command,
    dependencies,
    env,
    fetchImpl,
    fsImpl,
    group,
    json,
    prompt,
    rest,
    spawnImpl,
    spawnSyncImpl,
    wireInterruptSignal,
  } = ctx;
    if (group === 'verify') {
      const parsed = parseCommandOptions(
        args.slice(1),
        ['--stack', '--email', '--workspace', '--wait-seconds', '--principal'],
        ['--yes'],
      );
      if (parsed.positionals.length !== 0) {
        throw new CliError('INVALID_ARGUMENT', 'verify takes no positional arguments; use --stack, --email, and --workspace.');
      }
      const verifyResult = await runVerify({
        env,
        fetchImpl,
        options: parsed.values,
        json,
        stdout: dependencies.stdout ?? process.stdout,
        stderr: dependencies.stderr ?? process.stderr,
        promptSecret: prompt,
        confirm: dependencies.confirmAction ?? confirmAction,
        spawnSyncImpl: spawnSyncImpl ?? spawnSync,
        stdin: dependencies.stdin ?? process.stdin,
        nowImpl: dependencies.nowImpl,
        sleepImpl: dependencies.sleepImpl,
        root: dependencies.projectRoot,
      });
      return { exitCode: verifyResult.exitCode, json, data: verifyResult.data };
    }

    if (group === 'drive') {
      // One command drives a chat to a terminal state and answers with a receipt.
      // Single-command group like `verify`: the flags live in args.slice(1), not in `rest`
      // (`rest` holds the token after the group, which is a flag here).
      // NOT a gate: drive pushes the system to a state, it does not judge production code —
      // so it is absent from GATES by design.
      const driveResult = await runDriveCommand({
        rest: args.slice(1),
        env,
        fetchImpl,
        apiBase: getApiBase(env),
        promptSecret: prompt,
        root: dependencies.projectRoot,
        dependencies,
      });
      return { exitCode: driveResult.exitCode, json, data: driveResult.data };
    }

    if (group === 'status') {
      // A status-style group takes no sub-command: the extra token must not be parsed as
      // `command` and dropped (`xihe status extra` would answer success and query the CP).
      // `models` has the same one-command shape and rejects it too.
      if (command !== undefined) {
        throw new CliError('INVALID_ARGUMENT', 'status is a single command; do not pass a subcommand.');
      }
      const parsed = parseCommandOptions(rest, [], []);
      if (parsed.positionals.length !== 0) throw new CliError('INVALID_ARGUMENT', 'status takes no positional arguments.');
      const apiBase = getApiBase(env);
      const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
      const data = await collectStatus({ apiBase, fetchImpl, token });
      return { exitCode: 0, json, data };
    }

    if (group === 'events') {
      // The default (no --follow) reads the current stream and exits; --follow streams
      // until Ctrl-C, which must exit 0.
      if (command !== 'tail') {
        throw new CliError('INVALID_ARGUMENT', 'Unknown events command; use tail.');
      }
      const parsed = parseCommandOptions(rest, ['--timeout', '--since', '--email'], ['--follow']);
      if (parsed.positionals.length !== 1) {
        throw new CliError('INVALID_ARGUMENT', 'events tail requires one session ID.');
      }
      const apiBase = getApiBase(env);
      const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
      const wired = dependencies.tailSignal === undefined ? wireInterruptSignal() : null;
      try {
        const data = await runEventsTail({
          apiBase, fetchImpl, token,
          sessionId: parsed.positionals[0],
          options: parsed.values,
          output: dependencies.stdout ?? process.stdout,
          signal: dependencies.tailSignal ?? wired?.signal,
        });
        return { exitCode: 0, json, data };
      } finally {
        wired?.dispose();
      }
    }

    if (group === 'dev' && command === 'check') {
      const parsed = parseCommandOptions(rest, []);
      if (parsed.positionals.length !== 0) throw new CliError('INVALID_ARGUMENT', 'dev check takes no positional arguments.');
      const data = await checkDevelopmentEnvironment({
        env,
        fetchImpl,
        spawnSyncImpl,
        portProbeFn: dependencies.portProbeFn,
        httpProbeFn: dependencies.httpProbeFn,
        tcpProbeFn: dependencies.tcpProbeFn,
      });
      return { exitCode: data.ok ? 0 : 1, json, data };
    }

    if (group === 'dev' && command === 'init') {
      const parsed = parseCommandOptions(rest, ['--provider', '--scope', '--label', '--api-key-env', '--base-url', '--models', '--connection-key', '--email']);
      if (parsed.positionals.length !== 0) throw new CliError('INVALID_ARGUMENT', 'Use --provider and --scope with dev init.');
      requireOption(parsed.values, '--provider');
      normalizeScope(parsed.values['--scope']);
      if (parsed.values['--label'] !== undefined) requireOption(parsed.values, '--label');
      const apiBase = getApiBase(env);
      const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
      const data = await initProvider({ apiBase, fetchImpl, env, options: parsed.values, positionals: parsed.positionals, token, promptSecret: prompt });
      return { exitCode: 0, json, data };
    }

    if (group === 'config' && command === 'import') {
      const data = await runConfigImport({
        args: rest,
        env,
        spawnSyncImpl,
        promptSecret: prompt,
        json,
        stdout: dependencies.stdout,
        stderr: dependencies.stderr,
      });
      return { exitCode: 0, json, data };
    }

    if (group === 'config' && command === 'export') {
      const parsed = parseCommandOptions(rest, ['--layer', '--out', '--email'], ['--include-secrets', '--force']);
      if (parsed.positionals.length !== 0) throw new CliError('INVALID_ARGUMENT', 'config export takes no positional arguments.');
      if (parsed.values['--layer'] !== undefined && parsed.values['--layer'] !== 'instance') {
        throw new CliError('INVALID_ARGUMENT', 'Only the instance layer can be exported (--layer instance).');
      }
      if (parsed.values['--out'] !== undefined && parsed.values['--out'].trim() === '') {
        throw new CliError('INVALID_ARGUMENT', '--out requires a file path.');
      }
      const apiBase = getApiBase(env);
      const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
      const data = await runConfigExport({
        apiBase,
        fetchImpl,
        options: parsed.values,
        positionals: parsed.positionals,
        token,
        json,
        stdout: dependencies.stdout ?? process.stdout,
        stderr: dependencies.stderr ?? process.stderr,
        confirm: dependencies.confirmAction ?? confirmAction,
        stdin: dependencies.stdin ?? process.stdin,
        fsImpl,
      });
      return { exitCode: 0, json, data };
    }

    if (group === 'config' && command !== 'import' && command !== 'export') {
      // config get/set/unset/meta/put. Parsing, login and CP calls live in config.mts
      // (the auth group's pattern); CP error codes pass through (preserveServerCodes) so
      // INVALID_DOMAIN and 409 CONFIG_*_LOCKED surface verbatim.
      const configResult = await runConfigCommand({
        command,
        rest,
        env,
        fetchImpl,
        apiBase: getApiBase(env),
        promptSecret: prompt,
        stderr: dependencies.stderr ?? process.stderr,
        fsImpl,
      });
      return { exitCode: configResult.exitCode, json, data: configResult.data };
    }

    if (group === 'config-locks') {
      // The admin lock catalog (list/set/delete, cap:instance:admin).
      const locksResult = await runConfigLocksCommand({
        command,
        rest,
        env,
        fetchImpl,
        apiBase: getApiBase(env),
        promptSecret: prompt,
      });
      return { exitCode: locksResult.exitCode, json, data: locksResult.data };
    }

    if (group === 'session' && command === 'participants') {
      const sub = rest[0];
      const tail = rest.slice(1);
      const apiBase = getApiBase(env);
      let parsed;
      if (sub === 'list') {
        parsed = parseParticipantOptions(tail, ['--session', '--workspace', '--email']);
      } else if (sub === 'add') {
        parsed = parseParticipantOptions(tail, ['--session', '--principal', '--kind', '--role', '--wake', '--respond', '--workspace', '--email']);
      } else if (sub === 'remove') {
        parsed = parseParticipantOptions(tail, ['--session', '--participant', '--workspace', '--email']);
      } else if (sub === 'policy') {
        parsed = parseParticipantOptions(tail, ['--session', '--participant', '--wake', '--respond', '--interval', '--jitter', '--max-concurrent', '--workspace', '--email']);
      } else {
        throw new CliError('INVALID_ARGUMENT', 'Unknown session participants command; use list/add/remove/policy.', {}, 2);
      }
      if (parsed.positionals.length !== 0) {
        throw new CliError('INVALID_ARGUMENT', `session participants ${sub} takes no positional arguments.`, {}, 2);
      }
      const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
      if (sub === 'list') {
        return { exitCode: 0, json, data: await listParticipants({ apiBase, fetchImpl, token, options: parsed.values }) };
      }
      if (sub === 'add') {
        return { exitCode: 0, json, data: await addParticipant({ apiBase, fetchImpl, token, options: parsed.values }) };
      }
      if (sub === 'remove') {
        return { exitCode: 0, json, data: await removeParticipant({ apiBase, fetchImpl, token, options: parsed.values }) };
      }
      return { exitCode: 0, json, data: await updateParticipantPolicy({ apiBase, fetchImpl, token, options: parsed.values }) };
    }

    if (group === 'chat' && command === 'send') {
      const parsed = parseParticipantOptions(rest, ['--session', '--branch', '--content', '--as', '--idempotency-key', '--workspace', '--email']);
      if (parsed.positionals.length !== 0) {
        throw new CliError('INVALID_ARGUMENT', 'chat send takes no positional arguments.', {}, 2);
      }
      const apiBase = getApiBase(env);
      const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
      return { exitCode: 0, json, data: await sendChat({ apiBase, fetchImpl, token, options: parsed.values }) };
    }

    // The rest of the chat family (run/cancel/approvals/approve/reject).
    if (group === 'chat') {
      const chatResult = await runChatCommand({
        command, rest, env, fetchImpl,
        apiBase: getApiBase(env),
        promptSecret: prompt,
      });
      return { exitCode: chatResult.exitCode, json, data: chatResult.data };
    }

    // Session read surface (list/get/export); participants keeps its block above.
    if (group === 'session') {
      const sessionResult = await runSessionCommand({
        command, rest, env, fetchImpl,
        apiBase: getApiBase(env),
        promptSecret: prompt,
      });
      return { exitCode: sessionResult.exitCode, json, data: sessionResult.data };
    }

    if (group === 'auth') {
      // Token cache surface (login/status/logout).
      const authResult = await runAuthCommand({
        command,
        rest,
        env,
        fetchImpl,
        apiBase: getApiBase(env),
        promptSecret: prompt,
        stdin: dependencies.stdin ?? process.stdin,
        stderr: dependencies.stderr ?? process.stderr,
        fsImpl,
        aclRunner: dependencies.aclRunner,
        platform: dependencies.platform,
        now: dependencies.now,
      });
      return { exitCode: 0, json, data: authResult };
    }

    if (group === 'api') {
      // The escape hatch. Gates live in api.mts so the dispatch layer stays thin; the
      // envelope is printed verbatim in --json mode.
      const apiResult = await runApiEscape({
        args: [command, ...rest].filter((value) => value !== undefined),
        env,
        fetchImpl,
        apiBase: getApiBase(env),
        promptSecret: prompt,
        stdin: dependencies.stdin ?? process.stdin,
        stderr: dependencies.stderr ?? process.stderr,
        fsImpl,
        confirm: dependencies.confirmAction ?? confirmAction,
      });
      return {
        exitCode: apiResult.exitCode,
        json,
        envelope: apiResult.envelope,
        data: { kind: 'api-response', bodyText: apiResult.bodyText },
      };
    }

    if (group === 'test' && command === 'real') {
      const data = await runRealTest({
        args: rest,
        env,
        spawnImpl,
        json,
        stdout: dependencies.stdout,
        stderr: dependencies.stderr,
      });
      return { exitCode: 0, json, data };
    }

  return undefined;
}
