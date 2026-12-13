// [dev-stack] argv parsing + usage text. Pure: no mutable state is read or written here.

import { parseArgs as parseNodeArgs } from 'node:util';
import { PG_DATABASE_ENV } from '../lib/stack-ports.mts';

export const JANITOR_PROTECTED_STACKS = new Set(
  (process.env.XIHE_JANITOR_PROTECTED_STACKS ?? 'stack-1,stack-2,stack-5')
    .split(',')
    .map((entry) => entry.trim())
    .filter(Boolean),
);

export function effectiveProtectedStacks(a = {}) {
  if (a.protectNone) return new Set();
  return new Set([...JANITOR_PROTECTED_STACKS, ...(a.protectNames ?? [])]);
}

export function isProtectedStack(stackId, protectSet) {
  if (typeof stackId !== 'string' || stackId.trim() === '') return true;
  return protectSet.has(stackId);
}

function usage(exitCode = 2) {
  console.log('usage: node packages/xhkit/src/dev-stack.mts <start|status|stop|acquire|release|gc|janitor> [options]');
  console.log('  --stack N        stack id (stack-1..stack-8); default XIHE_STACK_ID or stack-1');
  console.log('  --cwd <repo>     checkout to run (default: this script\'s project root)');
  console.log('  --with-pg        start (start) / stop (stop) this stack\'s PostgreSQL container');
  console.log('  --reset-db       start: DROP schema public in THIS stack\'s xihe_<n> dev database, then re-run migrate');
  console.log('                   (destructive, default OFF; refuses any database that is not this stack\'s xihe_<n>)');
  console.log('  --fresh-review   start: fresh human-review stack — implies --with-pg and --reset-db,');
  console.log('                   quarantines this stack\'s host dataRoot/state (recoverable), then verifies');
  console.log('                   default agents/skills/connections/workspace from the DB (not the seed journal)');
  console.log(`  ${PG_DATABASE_ENV}  start/status/stop: use this database name instead of the derived xihe_<n>`);
  console.log('  --timeout <s>    readiness timeout for start (default 300)');
  console.log('  --json           machine-readable output');
  console.log('  --all            status: overview of EVERY stack that has a pid file or a listening port');
  console.log('  --apply          janitor: actually stop stale stacks + remove their PG containers (default dry-run)');
  console.log('  --protect <name> gc/janitor: append a stack id to the static protection list (default stack-1,stack-2,stack-5)');
  console.log('  --protect-none   gc/janitor: clear the static protection list (reverse-proof only; prints WARN)');
  console.log('  --help           this message');
  console.log('');
  console.log('lease verbs (lease lives at <root>/.xihe-stacks/<n>/lease.json):');
  console.log('  acquire   adopt a stack that is already running: write the lease AND the pid record from');
  console.log('            CURRENT facts (status reads alive from the pid record, so lease-only');
  console.log('            adoption left every adopted stack permanently "not fully up")');
  console.log('            (refuses when no profile-matched listener exists — nothing to adopt)');
  console.log('  release   delete the lease file only; never stops anything');
  console.log('  gc        read-only sweep: report orphan/ghost stacks + the exact cleanup command;');
  console.log('            never kills, never deletes. exit 0 = nothing to collect, 1 = candidates');
  console.log('  janitor   gc + execution: stale (heartbeat older than TTL and every recorded pid dead)');
  console.log('            stacks are stopped and their PG container removed — only with --apply;');
  console.log('            volumes are kept; claimed stacks (lease who/owner) are skipped by name');
  console.log('');
  console.log('status adds `lease` + `verdict` next to the existing contract fields:');
  console.log('  verdict         healthy | stale | orphan | ghost | null(未运行) — from lease+bind+pid');
  console.log('  lease.checks    每个租约字段一条「声明 vs 独立事实」的核对结果');
  console.log('  lease.mismatch  核不上的字段（非空 ⇒ 不可能 healthy）；unverifiable = 声明了却核不了');
  console.log('  ok              false unless facts are up AND every lease field verifies');
  console.log('');
  console.log('status adds `cpBuild` (**field names are a contract** for lane scripts):');
  console.log('                  **注意：文档里常见的 `cpBuild.commit` 并不存在** —— 字段名是 runningCommit。');
  console.log('                  （多人按旧文档/人类可读输出 :formatCpBuild 的 commit 猜 JSON 字段，');
  console.log('                   结果是恒 undefined ⇒ 构建祖先门恒判「读不到」/ 与 HEAD 比对恒失败。）');
  console.log('  runningCommit   stamped commit of the classes this stack\'s CP runs (null = no stamp)');
  console.log('  headCommit      git rev-parse HEAD of this checkout (null = git unavailable)');
  console.log('  behind          git rev-list --count runningCommit..headCommit (null = unknown)');
  console.log('  stale           true when the classes are provably not from HEAD (verdict stale|missing)');
  console.log('  verdict         fresh | stale | dirty | missing | unverified (same vocabulary as the start gate)');
  console.log('                  dirty = commit matches HEAD but the stamp says the tree was dirty at build time;'
    + ' treat it as NOT fresh (never as stale)');
  console.log('  targetDirSource pointer | newest | env | derived — where targetDir came from');
  console.log('                  (pointer =该栈 .current 记录的最后一次启动目录；newest = 磁盘最新构建槽；');
  console.log('                   env = 显式 XIHE_CP_TARGET_DIR；derived = 尚未构建时按 HEAD 推出的路径)');
  console.log('  builtAt, dirty, targetDir, file   stamp metadata / where it was read from');
  process.exit(exitCode);
}

export function parseArgs(argv) {
  const args = { action: 'status', stack: undefined, cwd: undefined, withPg: false, json: false, all: false, timeout: 300 };
  const rest = [];
  const normalizedArgv = [];
  let cpNoRebuild = false;
  for (const token of argv) {
    if (token === '--no-rebuild') {
      cpNoRebuild = true;
    } else {
      normalizedArgv.push(token);
    }
  }
  const { values, positionals } = parseNodeArgs({
    args: normalizedArgv,
    allowPositionals: true,
    strict: true,
    options: {
      stack: { type: 'string' },
      cwd: { type: 'string' },
      timeout: { type: 'string' },
      'min-idle-min': { type: 'string' },
      'stale-min': { type: 'string' },
      'docker-check': { type: 'string' },
      'listener-check': { type: 'string' },
      protect: { type: 'string', multiple: true },
      help: { type: 'boolean', short: 'h' },
      json: { type: 'boolean' },
      all: { type: 'boolean' },
      'with-pg': { type: 'boolean' },
      'reset-db': { type: 'boolean' },
      'fresh-review': { type: 'boolean' },
      apply: { type: 'boolean' },
      'dry-run': { type: 'boolean' },
      stacks: { type: 'boolean' },
      orphans: { type: 'boolean' },
      'protect-none': { type: 'boolean' },
      rebuild: { type: 'boolean' },
    },
  });
  if (values.help === true) usage(0);
  if (values.json === true) args.json = true;
  if (values.all === true) args.all = true;
  if (values['with-pg'] === true) args.withPg = true;
  if (values['reset-db'] === true) args.resetDb = true;
  if (values['fresh-review'] === true) args.freshReview = true;
  if (values.apply === true) args.apply = true;
  if (values['dry-run'] === true) args.dryRun = true;
  if (values.stacks === true) args.stacks = true;
  if (values.orphans === true) args.orphans = true;
  if (values['min-idle-min'] !== undefined) args.minIdleMin = Number(values['min-idle-min']);
  if (values['stale-min'] !== undefined) args.staleMin = Number(values['stale-min']);
  if (values.protect !== undefined) {
    args.protectNames = (Array.isArray(values.protect) ? values.protect : [values.protect]).map(String);
  }
  if (values['protect-none'] === true) args.protectNone = true;
  if (values['docker-check'] !== undefined) args.dockerCheck = String(values['docker-check']);
  if (values['listener-check'] !== undefined) args.listenerCheck = String(values['listener-check']);
  if (values.stack !== undefined) args.stack = String(values.stack);
  if (values.cwd !== undefined) args.cwd = String(values.cwd);
  if (cpNoRebuild) args.cpNoRebuild = true;
  if (values.timeout !== undefined) args.timeout = Number(values.timeout);
  rest.push(...positionals);
  if (rest.length > 0) args.action = rest[0];
  if (!['start', 'status', 'stop', 'acquire', 'release', 'gc', 'janitor', 'selftest'].includes(args.action)) usage(2);
  args.explicitStack = args.stack !== undefined || process.env.XIHE_STACK_ID !== undefined;
  if (!Number.isFinite(args.timeout) || args.timeout <= 0) throw new Error('--timeout must be a positive number of seconds');
  if (args.minIdleMin !== undefined && (!Number.isFinite(args.minIdleMin) || args.minIdleMin < 0)) {
    throw new Error('--min-idle-min must be a non-negative number of minutes');
  }
  if (args.staleMin !== undefined && (!Number.isFinite(args.staleMin) || args.staleMin < 0)) {
    throw new Error('--stale-min must be a non-negative number of minutes');
  }
  if (args.stacks && args.orphans) throw new Error('--stacks 与 --orphans 是两条独立读数，不要混用');
  for (const [flag, value] of [['--docker-check', args.dockerCheck], ['--listener-check', args.listenerCheck]]) {
    if (value !== undefined && !['on', 'off'].includes(value)) throw new Error(`${flag} 只接受 on|off，得到 ${value}`);
  }
  for (const name of args.protectNames ?? []) {
    if (typeof name !== 'string' || name.trim() === '') throw new Error('--protect 需要一个非空栈名');
  }
  if (args.resetDb && args.action !== 'start') throw new Error('--reset-db 只用于 start');
  if (args.freshReview) {
    if (args.action !== 'start') throw new Error('--fresh-review 只用于 start');
    args.withPg = true;
    args.resetDb = true;
  }
  return args;
}
