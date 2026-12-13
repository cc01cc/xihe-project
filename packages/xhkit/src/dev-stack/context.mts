// [dev-stack] singleton runtime context: the only place that holds mutable state.
// Every other module imports `ctx` and reads `ctx.x` at call time (never at module load),
// so the split stays behaviour-identical to the single-file CLI.

import { spawnSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import { hostname } from 'node:os';
import { join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { shortSha } from '../lib/cp-build-info.mts';
import { buildCommitEnv, buildCommitForBoot, cpBuildForStack } from '../lib/build-commit-env.mts';
import { resolveCpNoRebuild } from '../lib/stack-cp-args.mts';
import { readUiBuild } from '../lib/ui-build-info.mts';
import { applyDatabaseOverride, deriveStack, normalizeStackArg } from '../lib/stack-ports.mts';
import { makeChildEnv, STACK_SECRET_KEYS, withoutStackTokenEnv } from '../lib/env.mts';
import { describeStackSecrets, loadOrCreateStackSecrets, stackSecretEnvAll } from '../lib/stack-secrets.mts';
import { validateResetDbTarget } from '../lib/dev-stack-stale-db.mts';
import { parseArgs } from './args.mts';

export interface DevStackContext {
  args: any;
  cpNoRebuild: { active: boolean; source: string | null };
  derived: any;
  projectRoot: string;
  logDir: string;
  pidFile: string;
  stackRun: string;
  ports: any;
  stackCpBuildAtStart: any;
  stackBuildCommit: any;
  stackSecretBundle: any;
  stackInstanceId: string | null;
  childEnv: any;
  instanceId: string;
}

export const ctx: DevStackContext = {
  args: undefined,
  cpNoRebuild: { active: false, source: null },
  derived: undefined,
  projectRoot: '',
  logDir: '',
  pidFile: '',
  stackRun: '',
  ports: undefined,
  stackCpBuildAtStart: undefined,
  stackBuildCommit: undefined,
  stackSecretBundle: null,
  stackInstanceId: null,
  childEnv: undefined,
  instanceId: '',
};

export const scriptPath = fileURLToPath(new URL('../dev-stack.mts', import.meta.url));

const scriptProjectRoot = resolve(process.cwd());

export const isWindows = process.platform === 'win32';

export const SERVICES = ['cp', 'runtime', 'agent', 'ui'];

export const ENDPOINTS = {
  cp: '/api/v1/auth/bootstrap-status',
  runtime: '/health',
  agent: '/internal/v1/agent/health',
  ui: '/',
};

function checkProjectRoot(projectRoot) {
  const missing = ['packages/control-plane', 'packages/runtime', 'packages/agent', 'packages/ui', 'packages/xhkit/src/stack-run.mts'].filter(
    (rel) => !existsSync(join(projectRoot, rel)),
  );
  if (missing.length > 0) {
    throw new Error(`not an A03-xihe checkout (missing ${missing.join(', ')}): ${projectRoot}`);
  }
}

export function cpBuildFor(root = ctx.projectRoot, stackId = ctx.derived.stackId) {
  return cpBuildForStack({ projectRoot: root, stackId, env: process.env });
}

export function formatCpBuild(cpBuild) {
  return (
    `commit=${shortSha(cpBuild.runningCommit) || '(none)'}`
    + ` head=${shortSha(cpBuild.headCommit) || '(unknown)'}`
    + ` behind=${cpBuild.behind ?? '?'} stale=${cpBuild.stale} verdict=${cpBuild.verdict}`
    + ` built=${cpBuild.builtAt || '(none)'}`
    + ` dirty=${cpBuild.dirty === null ? '?' : cpBuild.dirty}`
    + ` source=${cpBuild.targetDirSource}`
    + ` target=${cpBuild.targetDir}`
  );
}

export function uiBuildFor(root = ctx.projectRoot, stackId = ctx.derived.stackId) {
  const d = stackId === ctx.derived.stackId ? ctx.derived : deriveStack(stackId);
  const head = spawnSync('git', ['rev-parse', 'HEAD'], {
    cwd: root,
    encoding: 'utf8',
    windowsHide: true,
  });
  const headCommit = head.status === 0 ? String(head.stdout ?? '').trim() || null : null;
  return readUiBuild({ projectRoot: root, logDir: d.logDir, headCommit });
}

export function currentCpVersion() {
  try {
    return cpBuildFor(ctx.projectRoot).runningCommit ?? null;
  } catch {
    return null;
  }
}

export function ensureStackSecrets() {
  if (ctx.stackSecretBundle === null) {
    ctx.stackSecretBundle = loadOrCreateStackSecrets({
      projectRoot: ctx.projectRoot,
      stackId: ctx.derived.stackId,
      env: process.env,
    });
  }
  return ctx.stackSecretBundle;
}

function describeStackSecretBundle(bundle) {
  const described = describeStackSecrets(bundle);
  const parts = STACK_SECRET_KEYS.map(
    (key) => `${key}=${described[key].source}/${described[key].length}`,
  );
  return `file=${relative(ctx.projectRoot, bundle.file).replace(/\\/g, '/')} ${parts.join(' ')}`;
}

export function composeEnvForThisStack() {
  return {
    ...withoutStackTokenEnv(process.env),
    ...stackSecretEnvAll(ensureStackSecrets()),
  };
}

export function initContext(argv = process.argv.slice(2)) {
  try {
    ctx.args = parseArgs(argv);
    ctx.cpNoRebuild = resolveCpNoRebuild({ flag: ctx.args.cpNoRebuild === true, env: process.env });
  } catch (error) {
    console.error(`[dev-stack] ERROR: ${error.message}`);
    process.exit(2);
  }
  ctx.derived = (() => {
    try {
      return applyDatabaseOverride(
        deriveStack(normalizeStackArg(ctx.args.stack ?? process.env.XIHE_STACK_ID ?? undefined)),
        process.env,
      );
    } catch (error) {
      console.error(`[dev-stack] ERROR: ${error.message}`);
      process.exit(2);
    }
  })();
  if (ctx.args.resetDb) {
    const target = validateResetDbTarget({ database: ctx.derived.database, stackIndex: ctx.derived.index });
    if (!target.ok) {
      console.error(`[dev-stack] ERROR: --reset-db refused: ${target.reason}`);
      process.exit(2);
    }
  }
  ctx.projectRoot = resolve(ctx.args.cwd ?? scriptProjectRoot);
  try {
    checkProjectRoot(ctx.projectRoot);
  } catch (error) {
    console.error(`[dev-stack] ERROR: ${error.message}`);
    process.exit(2);
  }
  ctx.logDir = resolve(ctx.projectRoot, ctx.derived.logDir);
  ctx.pidFile = join(ctx.logDir, 'dev-stack-pids.json');
  ctx.stackRun = join(ctx.projectRoot, 'packages/xhkit/src/stack-run.mts');
  ctx.ports = ctx.derived.ports;
  ctx.stackCpBuildAtStart = cpBuildFor(ctx.projectRoot);
  ctx.stackBuildCommit = buildCommitForBoot({ cpBuild: ctx.stackCpBuildAtStart });
  ctx.stackSecretBundle = null;
  ctx.stackInstanceId = null;
  if (ctx.args.action === 'start') {
    console.log(`[dev-stack] stack secrets: ${describeStackSecretBundle(ensureStackSecrets())}`);
  }
  ctx.childEnv = Object.freeze(withoutStackTokenEnv(makeChildEnv({
    stackId: ctx.derived.stackId,
    env: process.env,
    extra: buildCommitEnv(ctx.stackBuildCommit),
  })));
  ctx.instanceId =
    process.env.XIHE_INSTANCE_ID ?? `${hostname().toLowerCase()}@${ctx.projectRoot.replaceAll('\\', '/').toLowerCase()}`;
}
