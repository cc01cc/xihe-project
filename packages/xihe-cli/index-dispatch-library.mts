/**
 * Dispatch for the library-shaped groups: skill / workspace / job / checkpoint /
 * scheduled-task / audit / catalog reads. Split out of index.mts to keep the entry under
 * the 500-line product budget; index.mts calls this after the global flags and help.
 */
import { readFileSync } from 'node:fs';
import {
  CliError,
  confirmAction,
  getApiBase,
  login,
  requireOption,
} from './provider.mts';
import { parseCommandOptions } from './index-options.mts';
import {
  runApiInputTypes,
  runMePermissions,
  runModels,
} from './catalog.mts';
import {
  bindSkill,
  deleteSkill,
  importSkills,
  listSkillBindings,
  listSkills,
  showSkill,
  unbindSkill,
} from './skill.mts';
import {
  runAuditList,
  runCheckpointList,
  runCheckpointPreviewRevert,
  runJobCancel,
  runJobList,
  runJobOutput,
  runScheduledTaskList,
  runWorkspaceGet,
  runWorkspaceList,
} from './readonly.mts';
import {
  runScheduledTaskCreate,
  runScheduledTaskDelete,
  runScheduledTaskPostpone,
  runScheduledTaskRemove,
  runScheduledTaskRerun,
} from './scheduled-task-admin.mts';
import {
  runWorkspaceCreate,
  runWorkspaceDelete,
  runWorkspaceMembers,
  runWorkspaceRoots,
} from './workspace-admin.mts';

export async function handleLibraryGroups(ctx) {
  const { command, dependencies, env, fetchImpl, group, json, prompt, rest } = ctx;
    if (group === 'skill') {
      if (command === 'list') {
        const parsed = parseCommandOptions(rest, ['--scope', '--workspace', '--email'], []);
        if (parsed.positionals.length !== 0) throw new CliError('INVALID_ARGUMENT', 'skill list takes no positional arguments.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        return { exitCode: 0, json, data: await listSkills({ apiBase, fetchImpl, token, options: parsed.values }) };
      }
      if (command === 'show') {
        // `--include-body` is a flag, not a valued option: declared as a value option it
        // either demanded an argument or recorded the string "true", which `=== true` then
        // never matched.
        const parsed = parseCommandOptions(rest, ['--email'], ['--include-body']);
        if (parsed.positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'skill show requires one skill ID.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        return {
          exitCode: 0,
          json,
          data: await showSkill({
            apiBase, fetchImpl, token,
            skillId: parsed.positionals[0],
            includeBody: parsed.values['--include-body'] === true,
          }),
        };
      }
      if (command === 'bindings') {
        const parsed = parseCommandOptions(rest, ['--email'], []);
        if (parsed.positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'skill bindings requires one skill ID.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        return { exitCode: 0, json, data: await listSkillBindings({ apiBase, fetchImpl, token, skillId: parsed.positionals[0] }) };
      }
      if (command === 'import') {
        const parsed = parseCommandOptions(rest, ['--file', '--email'], []);
        if (parsed.positionals.length !== 0) throw new CliError('INVALID_ARGUMENT', 'skill import takes no positional arguments; use --file.');
        const file = requireOption(parsed.values, '--file');
        const request = JSON.parse(readFileSync(file, 'utf8'));
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        return { exitCode: 0, json, data: await importSkills({ apiBase, fetchImpl, token, request }) };
      }
      if (command === 'bind') {
        const parsed = parseCommandOptions(rest, ['--skill', '--subject', '--subject-id', '--scope', '--workspace', '--email'], []);
        if (parsed.positionals.length !== 0) throw new CliError('INVALID_ARGUMENT', 'skill bind takes no positional arguments.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        return { exitCode: 0, json, data: await bindSkill({ apiBase, fetchImpl, token, options: parsed.values }) };
      }
      if (command === 'unbind') {
        const parsed = parseCommandOptions(rest, ['--email'], ['--yes']);
        if (parsed.positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'skill unbind requires one binding ID.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        return {
          exitCode: 0,
          json,
          data: await unbindSkill({
            apiBase, fetchImpl, token,
            bindingId: parsed.positionals[0],
            assumeYes: parsed.values['--yes'] === true,
            stdin: dependencies.stdin,
          }),
        };
      }
      if (command === 'delete') {
        const parsed = parseCommandOptions(rest, ['--email'], ['--yes']);
        if (parsed.positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'skill delete requires one skill ID.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        return {
          exitCode: 0,
          json,
          data: await deleteSkill({
            apiBase, fetchImpl, token,
            skillId: parsed.positionals[0],
            assumeYes: parsed.values['--yes'] === true,
            stdin: dependencies.stdin,
          }),
        };
      }
      throw new CliError('INVALID_ARGUMENT', 'Unknown skill command; use list|show|bindings|import|bind|unbind|delete.');
    }

    if (group === 'workspace') {
      // The write face rides the same group; read faces stay below.
      if (command === 'create') {
        const parsed = parseCommandOptions(rest, [
          '--name', '--storage-mode', '--host-path', '--roots',
          '--description', '--execution-mode', '--idempotency-key', '--email',
        ], []);
        if (parsed.positionals.length !== 0) {
          throw new CliError('INVALID_ARGUMENT', 'workspace create takes no positional arguments; use --name.');
        }
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        const data = await runWorkspaceCreate({
          apiBase, fetchImpl, token, options: parsed.values,
          stderr: dependencies.stderr ?? process.stderr,
        });
        return { exitCode: 0, json, data };
      }
      if (command === 'delete') {
        const parsed = parseCommandOptions(rest, ['--email'], ['--yes']);
        if (parsed.positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'workspace delete requires one workspace ID.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        const data = await runWorkspaceDelete({
          apiBase, fetchImpl, token, workspaceId: parsed.positionals[0],
          yes: parsed.values['--yes'] === true,
          confirm: dependencies.confirmAction ?? confirmAction,
          stdin: dependencies.stdin ?? process.stdin,
        });
        return { exitCode: 0, json, data };
      }
      if (command === 'members') {
        const parsed = parseCommandOptions(rest, ['--add', '--set-role', '--remove', '--role', '--email'], ['--yes']);
        if (parsed.positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'workspace members requires one workspace ID.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        const data = await runWorkspaceMembers({
          apiBase, fetchImpl, token, workspaceId: parsed.positionals[0], options: parsed.values,
          yes: parsed.values['--yes'] === true,
          confirm: dependencies.confirmAction ?? confirmAction,
          stdin: dependencies.stdin ?? process.stdin,
        });
        return { exitCode: 0, json, data };
      }
      if (command === 'roots') {
        const parsed = parseCommandOptions(rest, ['--add', '--rename', '--reposition', '--position', '--alias', '--remove', '--email'], ['--yes']);
        if (parsed.positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'workspace roots requires one workspace ID.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        const data = await runWorkspaceRoots({
          apiBase, fetchImpl, token, workspaceId: parsed.positionals[0], options: parsed.values,
          yes: parsed.values['--yes'] === true,
          confirm: dependencies.confirmAction ?? confirmAction,
          stdin: dependencies.stdin ?? process.stdin,
        });
        return { exitCode: 0, json, data };
      }
      let parsed;
      if (command === 'list') {
        parsed = parseCommandOptions(rest, ['--email'], []);
      } else if (command === 'get') {
        parsed = parseCommandOptions(rest, ['--email'], []);
      } else {
        throw new CliError('INVALID_ARGUMENT', 'Unknown workspace command; use list/get/create/delete/members/roots.');
      }
      const apiBase = getApiBase(env);
      const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
      if (command === 'list') {
        if (parsed.positionals.length !== 0) throw new CliError('INVALID_ARGUMENT', 'workspace list takes no positional arguments.');
        return { exitCode: 0, json, data: await runWorkspaceList({ apiBase, fetchImpl, token }) };
      }
      if (parsed.positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'workspace get requires one workspace ID.');
      const data = await runWorkspaceGet({ apiBase, fetchImpl, token, workspaceId: parsed.positionals[0] });
      return { exitCode: data.partial ? 1 : 0, json, data };
    }

    if (group === 'job') {
      let parsed;
      if (command === 'list') {
        parsed = parseCommandOptions(rest, ['--email'], []);
      } else if (command === 'output') {
        parsed = parseCommandOptions(rest, ['--stream', '--offset', '--limit', '--email'], []);
      } else if (command === 'cancel') {
        parsed = parseCommandOptions(rest, ['--email'], []);
      } else {
        throw new CliError('INVALID_ARGUMENT', 'Unknown job command; use list/output/cancel.');
      }
      if (command === 'list' && parsed.positionals.length !== 1) {
        throw new CliError('INVALID_ARGUMENT', 'job list requires one workspace ID.');
      }
      if (command === 'output' && parsed.positionals.length !== 2) {
        throw new CliError('INVALID_ARGUMENT', 'job output requires a workspace ID and a job ID.');
      }
      if (command === 'cancel' && parsed.positionals.length !== 2) {
        throw new CliError('INVALID_ARGUMENT', 'job cancel requires a workspace ID and a job ID.');
      }
      const apiBase = getApiBase(env);
      const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
      if (command === 'list') {
        return { exitCode: 0, json, data: await runJobList({ apiBase, fetchImpl, token, workspaceId: parsed.positionals[0] }) };
      }
      if (command === 'cancel') {
        const data = await runJobCancel({
          apiBase,
          fetchImpl,
          token,
          workspaceId: parsed.positionals[0],
          jobId: parsed.positionals[1],
        });
        return { exitCode: 0, json, data };
      }
      const data = await runJobOutput({
        apiBase,
        fetchImpl,
        token,
        workspaceId: parsed.positionals[0],
        jobId: parsed.positionals[1],
        options: parsed.values,
      });
      return { exitCode: 0, json, data };
    }

    if (group === 'checkpoint') {
      let parsed;
      if (command === 'list') {
        parsed = parseCommandOptions(rest, ['--email'], []);
      } else if (command === 'preview-revert') {
        parsed = parseCommandOptions(rest, ['--email'], []);
      } else {
        throw new CliError('INVALID_ARGUMENT', 'Unknown checkpoint command; use list/preview-revert.');
      }
      if (command === 'list' && parsed.positionals.length !== 1) {
        throw new CliError('INVALID_ARGUMENT', 'checkpoint list requires one workspace ID.');
      }
      if (command === 'preview-revert' && parsed.positionals.length !== 2) {
        throw new CliError('INVALID_ARGUMENT', 'checkpoint preview-revert requires a workspace ID and a sliceRef.');
      }
      const apiBase = getApiBase(env);
      const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
      if (command === 'list') {
        const data = await runCheckpointList({ apiBase, fetchImpl, token, workspaceId: parsed.positionals[0] });
        return { exitCode: data.partial ? 1 : 0, json, data };
      }
      const data = await runCheckpointPreviewRevert({
        apiBase,
        fetchImpl,
        token,
        workspaceId: parsed.positionals[0],
        sliceRef: parsed.positionals[1],
      });
      return { exitCode: 0, json, data };
    }

    if (group === 'scheduled-task') {
      // The group deliberately has no `cancel` command — DELETE is the
      // scheduled->cancelled route and POST /remove disposes missed/expired.
      if (command === 'list') {
        const parsed = parseCommandOptions(rest, ['--page', '--size', '--email'], []);
        if (parsed.positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'scheduled-task list requires one workspace ID.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        const data = await runScheduledTaskList({ apiBase, fetchImpl, token, workspaceId: parsed.positionals[0], options: parsed.values });
        return { exitCode: 0, json, data };
      }
      if (command === 'create') {
        const parsed = parseCommandOptions(rest, [
          '--kind', '--target', '--cron-expr', '--timezone', '--at',
          '--session', '--prompt', '--payload-file', '--agent-principal', '--email',
        ], []);
        if (parsed.positionals.length !== 1) throw new CliError('INVALID_ARGUMENT', 'scheduled-task create requires one workspace ID.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        const data = await runScheduledTaskCreate({
          apiBase, fetchImpl, token, workspaceId: parsed.positionals[0], options: parsed.values,
        });
        return { exitCode: 0, json, data };
      }
      if (command === 'delete') {
        const parsed = parseCommandOptions(rest, ['--agent-principal', '--email'], ['--yes']);
        if (parsed.positionals.length !== 2) throw new CliError('INVALID_ARGUMENT', 'scheduled-task delete requires a workspace ID and a task ID.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        const data = await runScheduledTaskDelete({
          apiBase, fetchImpl, token,
          workspaceId: parsed.positionals[0], taskId: parsed.positionals[1], options: parsed.values,
          yes: parsed.values['--yes'] === true,
          confirm: dependencies.confirmAction ?? confirmAction,
          stdin: dependencies.stdin ?? process.stdin,
        });
        return { exitCode: 0, json, data };
      }
      if (command === 'rerun') {
        const parsed = parseCommandOptions(rest, ['--agent-principal', '--email'], []);
        if (parsed.positionals.length !== 2) throw new CliError('INVALID_ARGUMENT', 'scheduled-task rerun requires a workspace ID and a task ID.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        const data = await runScheduledTaskRerun({
          apiBase, fetchImpl, token,
          workspaceId: parsed.positionals[0], taskId: parsed.positionals[1], options: parsed.values,
        });
        return { exitCode: 0, json, data };
      }
      if (command === 'remove') {
        const parsed = parseCommandOptions(rest, ['--agent-principal', '--email'], ['--yes']);
        if (parsed.positionals.length !== 2) throw new CliError('INVALID_ARGUMENT', 'scheduled-task remove requires a workspace ID and a task ID.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        const data = await runScheduledTaskRemove({
          apiBase, fetchImpl, token,
          workspaceId: parsed.positionals[0], taskId: parsed.positionals[1], options: parsed.values,
          yes: parsed.values['--yes'] === true,
          confirm: dependencies.confirmAction ?? confirmAction,
          stdin: dependencies.stdin ?? process.stdin,
        });
        return { exitCode: 0, json, data };
      }
      if (command === 'postpone') {
        const parsed = parseCommandOptions(rest, ['--at', '--agent-principal', '--email'], []);
        if (parsed.positionals.length !== 2) throw new CliError('INVALID_ARGUMENT', 'scheduled-task postpone requires a workspace ID and a task ID.');
        const apiBase = getApiBase(env);
        const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
        const data = await runScheduledTaskPostpone({
          apiBase, fetchImpl, token,
          workspaceId: parsed.positionals[0], taskId: parsed.positionals[1], options: parsed.values,
        });
        return { exitCode: 0, json, data };
      }
      throw new CliError('INVALID_ARGUMENT', 'Unknown scheduled-task command; use list/create/delete/rerun/remove/postpone.');
    }

    if (group === 'audit' && command === 'list') {
      const parsed = parseCommandOptions(rest, ['--type', '--page', '--size', '--email'], []);
      if (parsed.positionals.length !== 0) throw new CliError('INVALID_ARGUMENT', 'audit list takes no positional arguments.');
      const apiBase = getApiBase(env);
      const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
      const data = await runAuditList({ apiBase, fetchImpl, token, options: parsed.values });
      return { exitCode: 0, json, data };
    }

    // Catalog read faces. `models` is a status-style group (no subcommand);
    // `api-input-types list` is the two-level form.
    if (group === 'me' || group === 'models' || group === 'api-input-types') {
      if (group === 'me' && command !== 'permissions') {
        throw new CliError('INVALID_ARGUMENT', 'Unknown me command; use permissions.');
      }
      if (group === 'api-input-types' && command !== 'list') {
        throw new CliError('INVALID_ARGUMENT', 'Unknown api-input-types command; use list.');
      }
      if (group === 'models' && command !== undefined) {
        throw new CliError('INVALID_ARGUMENT', 'models is a single command; do not pass a subcommand.');
      }
      const parsed = parseCommandOptions(rest, ['--email'], []);
      if (parsed.positionals.length !== 0) {
        throw new CliError('INVALID_ARGUMENT', `${group === 'me' ? 'me permissions' : group} takes no positional arguments.`);
      }
      const apiBase = getApiBase(env);
      const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret: prompt });
      const runner = group === 'me'
        ? runMePermissions
        : group === 'models' ? runModels : runApiInputTypes;
      return { exitCode: 0, json, data: await runner({ apiBase, fetchImpl, token }) };
    }

  return undefined;
}
