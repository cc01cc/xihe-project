/**
 * Dispatch for the agent / provider / credential groups. Split out of index.mts to keep
 * the entry under the 500-line product budget; index.mts calls this after the global flags.
 */
import {
  CliError,
  addProvider,
  confirmAction,
  deleteProvider,
  getApiBase,
  listProviderConnections,
  login,
  normalizeScope,
  requireOption,
  updateProvider,
  verifyConnection,
} from './provider.mts';
import { parseCommandOptions } from './index-options.mts';
import { runProviderCatalog } from './catalog.mts';
import {
  bindAgent,
  createAgent,
  disableAgent,
  listAgents,
  parseAgentOptions,
  parseLimitArgs,
  setProviderLimits,
  showProviderLimits,
  unbindAgent,
} from './agent.mts';
import {
  rotateCredentials,
  runCredentialBindings,
  runCredentialCreate,
  runCredentialDelete,
  runCredentialEvents,
  runCredentialList,
  runCredentialPrecheck,
  runCredentialReferences,
  runCredentialReplace,
  runCredentialReveal,
} from './credential.mts';

export async function handleAgentGroups(ctx) {
  const { command, dependencies, env, fetchImpl, fsImpl, group, json, prompt, rest } = ctx;
    if (group === 'agent') {
      const apiBase = getApiBase(env);
      let parsed;
      if (command === 'create') {
        // --scope is an optional CLI-local filter (never sent); --workspace picks the
        // workspace-tier create door via X-Workspace-Id.
        parsed = parseAgentOptions(rest, ['--scope', '--workspace', '--name', '--template', '--default-model', '--allow-model', '--email']);
      } else if (command === 'list') {
        parsed = parseAgentOptions(rest, ['--workspace', '--scope', '--email']);
      } else if (command === 'bind' || command === 'unbind') {
        parsed = parseAgentOptions(rest, ['--principal', '--workspace', '--email']);
      } else if (command === 'disable') {
        parsed = parseAgentOptions(rest, ['--principal', '--email']);
      } else {
        throw new CliError('INVALID_ARGUMENT', 'Unknown agent command; use create/list/bind/unbind/disable.', {}, 2);
      }
      if (parsed.positionals.length !== 0) {
        throw new CliError('INVALID_ARGUMENT', `agent ${command} takes no positional arguments.`, {}, 2);
      }
      // --scope validation happens inside createAgent/listAgents only when present (local filter).
      const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
      if (command === 'create') {
        return {
          exitCode: 0,
          json,
          data: await createAgent({ apiBase, fetchImpl, token, options: parsed.values }),
        };
      }
      if (command === 'list') {
        return {
          exitCode: 0,
          json,
          data: await listAgents({ apiBase, fetchImpl, token, options: parsed.values }),
        };
      }
      if (command === 'bind') {
        return { exitCode: 0, json, data: await bindAgent({ apiBase, fetchImpl, token, options: parsed.values }) };
      }
      if (command === 'unbind') {
        return { exitCode: 0, json, data: await unbindAgent({ apiBase, fetchImpl, token, options: parsed.values }) };
      }
      return { exitCode: 0, json, data: await disableAgent({ apiBase, fetchImpl, token, options: parsed.values }) };
    }

    if (group === 'provider' && command === 'limit') {
      const apiBase = getApiBase(env);
      const sub = rest[0];
      if (sub !== 'set' && sub !== 'show') {
        throw new CliError('INVALID_ARGUMENT', 'Unknown provider limit command; use set/show.', {}, 2);
      }
      const parsed: any = parseLimitArgs(rest.slice(1));
      const token = await login({
        apiBase,
        fetchImpl,
        env,
        options: parsed.email ? { '--email': parsed.email } : {},
        promptSecret: prompt,
      });
      if (sub === 'set') {
        return { exitCode: 0, json, data: await setProviderLimits({ apiBase, fetchImpl, token, options: parsed }) };
      }
      return { exitCode: 0, json, data: await showProviderLimits({ apiBase, fetchImpl, token, options: parsed }) };
    }

    if (group === 'provider') {
      const apiBase = getApiBase(env);
      let parsed;
      if (command === 'add') {
        parsed = parseCommandOptions(rest, ['--scope', '--label', '--api-key-env', '--base-url', '--models', '--connection-key', '--email']);
      } else if (command === 'update') {
        parsed = parseCommandOptions(rest, ['--label', '--api-key-env', '--base-url', '--models', '--connection-key', '--email']);
      } else if (command === 'list') {
        parsed = parseCommandOptions(rest, ['--scope', '--email']);
      } else if (command === 'catalog') {
        // GET /api/v1/provider-catalog passthrough.
        parsed = parseCommandOptions(rest, ['--email'], []);
        if (parsed.positionals.length !== 0) {
          throw new CliError('INVALID_ARGUMENT', 'provider catalog takes no positional arguments.');
        }
      } else if (command === 'verify') {
        parsed = parseCommandOptions(rest, ['--email']);
      } else if (command === 'delete') {
        parsed = parseCommandOptions(rest, ['--email'], ['--yes']);
      } else {
        throw new CliError('INVALID_ARGUMENT', 'Unknown provider command; use add/update/list/catalog/verify/delete.');
      }

      if (command === 'add') {
        if (parsed.positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'provider add requires one provider ID.');
        normalizeScope(parsed.values['--scope']);
        requireOption(parsed.values, '--label');
      } else if (command === 'update') {
        if (parsed.positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'provider update requires one connection ID.');
        // The key is connection identity, not a mutable field: CP rejects any change with
        // KeyImmutableException (ProviderConnectionService.update). Accept the flag here only to
        // answer it with the real reason, instead of an opaque "unknown option".
        if (parsed.values['--connection-key'] !== undefined) {
          throw new CliError(
            'INVALID_ARGUMENT',
            'provider update cannot change --connection-key: the connection key is immutable identity. '
            + 'Create a new connection with provider add --connection-key <slug> instead.',
          );
        }
        if (!['--label', '--base-url', '--models', '--api-key-env'].some((key) => parsed.values[key] !== undefined)) {
          throw new CliError('INVALID_ARGUMENT', 'Provide at least one explicit field to update the connection.');
        }
        if (parsed.values['--label'] !== undefined) requireOption(parsed.values, '--label');
      } else if (command === 'list') {
        if (parsed.positionals.length !== 0) throw new CliError('INVALID_ARGUMENT', 'provider list takes no positional arguments.');
        if (parsed.values['--scope']) normalizeScope(parsed.values['--scope']);
      } else if (command === 'delete') {
        if (parsed.positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'provider delete requires one connection ID.');
      } else if (command === 'verify' && parsed.positionals.length !== 1) {
        throw new CliError('INVALID_ARGUMENT', 'provider verify requires one connection ID.');
      }

      const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
      if (command === 'catalog') {
        return { exitCode: 0, json, data: await runProviderCatalog({ apiBase, fetchImpl, token }) };
      }
      if (command === 'add') {
        const data = await addProvider({ apiBase, fetchImpl, env, options: parsed.values, positionals: parsed.positionals, token, promptSecret: prompt });
        return { exitCode: 0, json, data };
      }
      if (command === 'update') {
        const data = await updateProvider({ apiBase, fetchImpl, env, options: parsed.values, positionals: parsed.positionals, token, promptSecret: prompt });
        return { exitCode: 0, json, data };
      }
      if (command === 'list') {
        const data = await listProviderConnections({ apiBase, fetchImpl, options: parsed.values, token });
        return { exitCode: 0, json, data };
      }
      const id = parsed.positionals[0];
      if (command === 'delete') {
        const data = await deleteProvider({
          apiBase,
          fetchImpl,
          token,
          id,
          yes: parsed.values['--yes'] === true,
          confirm: dependencies.confirmAction ?? confirmAction,
          stdin: dependencies.stdin ?? process.stdin,
          stdout: dependencies.stdout ?? process.stdout,
          stderr: dependencies.stderr ?? process.stderr,
          json,
        });
        return { exitCode: 0, json, data };
      }
      const connection = await verifyConnection({ apiBase, fetchImpl, token, id });
      return { exitCode: 0, json, data: { connection } };
    }

    if (group === 'credential') {
      if (command === 'rotate') {
        const parsed = parseCommandOptions(rest, ['--batch-size', '--max-batches'], ['--dry-run']);
        if (parsed.positionals.length !== 0) {
          throw new CliError('INVALID_ARGUMENT', 'credential rotate takes no positional arguments.');
        }
        const data = await rotateCredentials({
          env,
          fetchImpl,
          options: parsed.values,
          stdout: dependencies.stdout ?? process.stdout,
        });
        return { exitCode: 0, json, data };
      }

      const credentialApi = async (values) => {
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: values, promptSecret: prompt });
        return { apiBase, token };
      };

      if (command === 'list') {
        const parsed = parseCommandOptions(rest, ['--owner-type', '--owner-id']);
        if (parsed.positionals.length !== 0) throw new CliError('INVALID_ARGUMENT', 'credential list takes no positional arguments.');
        const { apiBase, token } = await credentialApi(parsed.values);
        return { exitCode: 0, json, data: await runCredentialList({ apiBase, fetchImpl, token, options: parsed.values }) };
      }
      if (command === 'references' || command === 'events') {
        const parsed = parseCommandOptions(rest, ['--workspace']);
        const { apiBase, token } = await credentialApi(parsed.values);
        const runner = command === 'references' ? runCredentialReferences : runCredentialEvents;
        return {
          exitCode: 0,
          json,
          data: await runner({ apiBase, fetchImpl, token, options: parsed.values, positionals: parsed.positionals }),
        };
      }
      if (command === 'precheck') {
        const parsed = parseCommandOptions(rest, ['--permissions']);
        if (parsed.positionals.length !== 0) throw new CliError('INVALID_ARGUMENT', 'credential precheck takes no positional arguments.');
        const { apiBase, token } = await credentialApi(parsed.values);
        return { exitCode: 0, json, data: await runCredentialPrecheck({ apiBase, fetchImpl, token, options: parsed.values }) };
      }
      if (command === 'create') {
        const parsed = parseCommandOptions(rest, [
          '--kind', '--owner-type', '--owner-id', '--label', '--delivery-tier',
          '--secret-env', '--access-key-env', '--secret-key-env', '--workspace',
        ]);
        const { apiBase, token } = await credentialApi(parsed.values);
        return {
          exitCode: 0,
          json,
          data: await runCredentialCreate({
            apiBase,
            fetchImpl,
            env,
            token,
            options: parsed.values,
            positionals: parsed.positionals,
            promptSecret: prompt,
            stdin: dependencies.stdin ?? process.stdin,
          }),
        };
      }
      if (command === 'replace') {
        const parsed = parseCommandOptions(rest, [
          '--kind', '--workspace', '--secret-env', '--access-key-env', '--secret-key-env',
        ]);
        const { apiBase, token } = await credentialApi(parsed.values);
        return {
          exitCode: 0,
          json,
          data: await runCredentialReplace({
            apiBase,
            fetchImpl,
            env,
            token,
            options: parsed.values,
            positionals: parsed.positionals,
            promptSecret: prompt,
            stdin: dependencies.stdin ?? process.stdin,
          }),
        };
      }
      if (command === 'delete') {
        const parsed = parseCommandOptions(rest, ['--workspace'], ['--yes']);
        const { apiBase, token } = await credentialApi(parsed.values);
        return {
          exitCode: 0,
          json,
          data: await runCredentialDelete({
            apiBase,
            fetchImpl,
            token,
            options: parsed.values,
            positionals: parsed.positionals,
            yes: parsed.values['--yes'] === true,
            confirm: dependencies.confirmAction ?? confirmAction,
            stdin: dependencies.stdin ?? process.stdin,
            stderr: dependencies.stderr ?? process.stderr,
            json,
          }),
        };
      }
      if (command === 'bind' || command === 'unbind') {
        const parsed = parseCommandOptions(rest, ['--workspace', '--agent']);
        const { apiBase, token } = await credentialApi(parsed.values);
        return {
          exitCode: 0,
          json,
          data: await runCredentialBindings({
            apiBase,
            fetchImpl,
            token,
            options: parsed.values,
            positionals: parsed.positionals,
            bind: command === 'bind',
          }),
        };
      }
      if (command === 'reveal') {
        const parsed = parseCommandOptions(rest, ['--workspace', '--password-env', '--out'], ['--force']);
        const { apiBase, token } = await credentialApi(parsed.values);
        return {
          exitCode: 0,
          json,
          data: await runCredentialReveal({
            apiBase,
            fetchImpl,
            env,
            token,
            options: parsed.values,
            positionals: parsed.positionals,
            promptSecret: prompt,
            stdin: dependencies.stdin ?? process.stdin,
            json,
            stdout: dependencies.stdout ?? process.stdout,
            stderr: dependencies.stderr ?? process.stderr,
            confirm: dependencies.confirmAction ?? confirmAction,
            fsImpl,
            force: parsed.values['--force'] === true,
            outPath: parsed.values['--out'],
          }),
        };
      }
      throw new CliError(
        'INVALID_ARGUMENT',
        'Unknown credential command; use list/references/events/precheck/create/replace/delete/bind/unbind/reveal/rotate.',
      );
    }

  return undefined;
}
