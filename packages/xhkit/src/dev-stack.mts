#!/usr/bin/env node
/**
 * XH dev-stack — detached, turn-surviving full-stack supervisor (PLAN-0603 B′).
 *
 * Why: `mise run dev` is a foreground mise task; when the launching terminal /
 * agent turn ends the child tree is reaped. The ONE workspace's `ports.mjs dev xihe`
 * wrapper is detached but only starts services that declare a `runner` (xihe: UI only)
 * and always uses the main checkout as cwd; it is also outside this repo (PLAN-0612).
 * This supervisor launches CP / Agent /
 * Runtime / UI through the package-owned `stack-run.mts` targets (which own the
 * per-service command, cwd and stack env derivation), keeps per-service logs and a
 * PID JSON, waits for HTTP readiness, and supports status / stop / residual checks.
 *
 * Contract:
 *   node packages/xhkit/src/dev-stack.mts start   [--stack N] [--cwd <repo>] [--with-pg] [--json] [--timeout S]
 *   node packages/xhkit/src/dev-stack.mts status  [--stack N] [--cwd <repo>] [--json] [--all]
 *   node packages/xhkit/src/dev-stack.mts stop    [--stack N] [--cwd <repo>] [--with-pg] [--json]
 *   node packages/xhkit/src/dev-stack.mts acquire [--stack N] [--cwd <repo>] [--json]
 *   node packages/xhkit/src/dev-stack.mts release [--stack N] [--cwd <repo>] [--json]
 *   node packages/xhkit/src/dev-stack.mts gc      [--stack N] [--cwd <repo>] [--json]
 *   node packages/xhkit/src/dev-stack.mts janitor [--stack N] [--cwd <repo>] [--apply] [--json]
 *
 * Lease layer (PLAN-0694 P0):
 * - `start` writes `<root>/.xihe-stacks/<n>/lease.json` once the services are launched, `stop`
 *   releases it (or keeps it and marks `releaseFailed` when residual ports survive — never a
 *   silent delete). `acquire` adopts a stack that is already running (writes the current facts),
 *   `release` deletes only the lease file, `gc` is a **read-only** sweep: it reports orphan/ghost
 *   stacks plus the exact command to clean each one and never kills anything itself.
 * - `janitor` is the **executor** for the stale-lease judgement `gc` only reports: default is a
 *   dry-run, `--apply` stops each stale stack (through the same `stop` path) and removes its
 *   PostgreSQL **container** after printing the list and the count. Volumes are never removed.
 *   `start` runs the same scan (read-only) first and prints the cleanup command without blocking.
 * - `status` is not allowed to echo the lease: every field it shows has been cross-checked against
 *   independent facts (pid ⇄ alive, port ⇄ bind+owner, heartbeat ⇄ freshness, instanceId ⇄ this
 *   instance, cpVersion ⇄ the CP build actually running). `healthy` requires zero mismatches;
 *   anything that cannot be verified is reported as `unverifiable` and blocks `healthy`.
 * - The exit-code contract of `status`/`status --all --json` is unchanged: 0 = every stack
 *   healthy, 1 = some stack is not healthy (JSON still complete), 2 = bad args/env. `ok` is now
 *   the stricter reading of "healthy" (facts + cross-check), which can only turn 0 into 1 for a
 *   stack that is lying about itself.
 *
 * - Stack ports come from this repo's `packages/xhkit/src/lib/stack-ports.mts` deriveStack() (PLAN-0612:
 *   the port fact source belongs to A03; no parent-directory lookup).
 * - Works from the main checkout and from `.worktrees/<name>`: project root defaults
 *   to the directory that contains this script; `--cwd` points it at another checkout.
 * - `stop` keeps PostgreSQL by default; pass `--with-pg` to stop the compose container
 *   (volumes are never removed).
 * - No `--next`: xihe uses explicit stack slots. Use `--stack <n>`.
 *
 * Zero dependencies, Node 24+.
 */
import { spawn, spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, openSync, closeSync, readFileSync, readdirSync, renameSync, rmSync, statfsSync, statSync, writeFileSync } from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import { hostname } from 'node:os';
import { dirname, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  CARGO_TARGET_ROOT_ENV,
  cargoTargetForStack,
  cargoTargetForStackLaunch,
} from './lib/stack-cargo-target.mts';
import { ensureEnvFromUser } from './lib/user-env.mts';
import { shortSha } from './lib/cp-build-info.mts';
import {
  buildCommitEnv,
  buildCommitForBoot,
  cpBuildForStack,
  describeBuildCommit,
  resolveBuildCommit,
} from './lib/build-commit-env.mts';
import { describeCpNoRebuild, resolveCpNoRebuild, serviceArgs } from './lib/stack-cp-args.mts';
// task-1119：frozen UI 的 dist↔HEAD 判定与 `stack-run.mjs ui-status` **共用同一个实现**
// （本文件只有在 D-1949 扩围后才有权写；判定逻辑仍在 lib 里，这里只取数）。
import { formatUiBuild, readUiBuild } from './lib/ui-build-info.mts';
import {
  DEFAULT_STALE_AFTER_MS,
  acquireLease,
  computeVerdict,
  crossCheckLease,
  leasePath,
  leaseStaleness,
  markReleaseFailed,
  readLease,
  releaseLease,
  renewLease,
  setLeasePhase,
} from './lib/stack-lease.mts';
import { classifyListener, stackListeners, sweepOrphanProcesses } from './lib/stack-orphan.mts';
import {
  IDENTITY_SOURCE,
  findLauncherAncestorPid,
  isOurWrapper,
  launcherPidOf,
  listenerPidOf,
  makeRecordEntry,
  processTable,
  recordAlive,
  resolveServiceIdentity,
} from './lib/stack-identity.mts';
import { buildAdoptedRecord, deadRecordedServices } from './lib/stack-adopt.mts';
import {
  PG_DATABASE_ENV,
  STACK_IDS,
  applyDatabaseOverride,
  deriveStack,
  normalizeStackArg,
} from './lib/stack-ports.mts';
import {
  assertPasswordString,
  buildResetAdminCommand,
  describeDevAdminSource,
  devAdminPasswordFrom,
  formatDevAdminPassword,
  formatDevAdminUpsertLine,
  resetAdminEnv,
  resetAdminWrapperPath,
  resolveDevAdminPasswordSafe,
} from './lib/dev-admin-password.mts';
import { assertEnvValues, makeChildEnv } from './lib/env-values.mts';
import { resolveStackInstanceId } from './lib/stack-instance-id.mts';
import { STACK_SECRET_KEYS, withoutStackTokenEnv } from './lib/service-env.mts';
import {
  describeStackSecrets,
  loadOrCreateStackSecrets,
  stackSecretEnvAll,
} from './lib/stack-secrets.mts';
import {
  FRESH_REVIEW_COUNTS_SQL,
  FRESH_REVIEW_PROTECTED_STACKS,
  judgeFreshReviewSeed,
  parseFreshReviewCounts,
  planFreshReviewQuarantine,
  validateFreshReviewTarget,
} from './lib/fresh-review-stack.mts';
import { parse } from '../../devkit-core/src/kernel/index.mts';
// Windows + Node 24：`.mts`（类型剥离加载器）的异步句柄未收尾时 `process.exit()` 会撞
// `Assertion failed: !(handle->flags & UV_HANDLE_CLOSING)`（task-1348 实测，重定向输出必现）。
// 先让一个 macrotask 收尾，后续同步早退（usage / 参数错误）就恢复正常退出码。
await new Promise((resolve) => setTimeout(resolve, 0));
import {
  findChecksumMismatches,
  redactDsn,
  staleDbReport,
  validateResetDbTarget,
} from './lib/dev-stack-stale-db.mts';

// task-234 B：DSH 子 shell 不继承 User 级 env ⇒ 直启时 process.env 里没有
// `XH_CARGO_TARGET_ROOT`，cargo 会回落 `<one>/.tmp/cargo-target` 使单根不变量失效。
// 这里在**任何派生/起进程之前**兜底读一次 HKCU\Environment（fail-open：读不到就保持原行为）。
ensureEnvFromUser(CARGO_TARGET_ROOT_ENV);

const scriptPath = fileURLToPath(import.meta.url);
const scriptProjectRoot = resolve(process.cwd());
const isWindows = process.platform === 'win32';
const SERVICES = ['cp', 'runtime', 'agent', 'ui'];
/* janitor 的默认保护槽位：`stack-1` 是默认槽；`stack-5` 是仓库文档登记的「陈旧租约夹具」
 * （`xh-codex-orchestration.md` §5.1：禁 stop/rm/prune/acquire）。要收它们必须显式改这个 env，
 * 让「动了保护槽位」在证据里一眼可见，而不是靠人记得。 */
const JANITOR_PROTECTED_STACKS = new Set(
  (process.env.XIHE_JANITOR_PROTECTED_STACKS ?? 'stack-1,stack-2,stack-5')
    .split(',')
    .map((entry) => entry.trim())
    .filter(Boolean),
);
/* task-1361：本次调用的有效保护名单。`--protect-none` 清空；否则 基名单 + `--protect` 追加。
 * 默认基名单含 `stack-2`（验收锚点：`xh-mvp-verify` 的 A3 依赖它的 postgres 常驻）。 */
function effectiveProtectedStacks(a = {}) {
  if (a.protectNone) return new Set();
  return new Set([...JANITOR_PROTECTED_STACKS, ...(a.protectNames ?? [])]);
}
/* fail-closed：栈名不可解析（空串 / 非字符串）一律按「受保护」处理，绝不当作可回收。 */
function isProtectedStack(stackId, protectSet) {
  if (typeof stackId !== 'string' || stackId.trim() === '') return true;
  return protectSet.has(stackId);
}
const ENDPOINTS = {
  cp: '/api/v1/auth/bootstrap-status',
  runtime: '/health',
  agent: '/internal/v1/agent/health',
  ui: '/',
};

/* ------------------------------------------------------------------ args */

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
  console.log('lease verbs (PLAN-0694 P0; lease lives at <root>/.xihe-stacks/<n>/lease.json):');
  console.log('  acquire   adopt a stack that is already running: write the lease AND the pid record from');
  console.log('            CURRENT facts (task-76: status reads alive from the pid record, so lease-only');
  console.log('            adoption left every adopted stack permanently "not fully up")');
  console.log('            (refuses when no profile-matched listener exists — nothing to adopt)');
  console.log('  release   delete the lease file only; never stops anything');
  console.log('  gc        read-only sweep: report orphan/ghost stacks + the exact cleanup command;');
  console.log('            never kills, never deletes. exit 0 = nothing to collect, 1 = candidates');
  console.log('  janitor   gc + execution: stale (heartbeat older than TTL and every recorded pid dead)');
  console.log('            stacks are stopped and their PG container removed — only with --apply;');
  console.log('            volumes are kept; claimed stacks (lease who/owner) are skipped by name');
  console.log('');
  console.log('status adds `lease` + `verdict` (PLAN-0694 P0) next to the existing contract fields:');
  console.log('  verdict         healthy | stale | orphan | ghost | null(未运行) — from lease+bind+pid');
  console.log('  lease.checks    每个租约字段一条「声明 vs 独立事实」的核对结果');
  console.log('  lease.mismatch  核不上的字段（非空 ⇒ 不可能 healthy）；unverifiable = 声明了却核不了');
  console.log('  ok              false unless facts are up AND every lease field verifies');
  console.log('');
  console.log('status adds `cpBuild` (PLAN-0662 L4; **field names are a contract** for lane scripts):');
  console.log('                  **注意：文档里常见的 `cpBuild.commit` 并不存在** —— 字段名是 runningCommit。');
  console.log('                  （task-477：多人按旧文档/人类可读输出 :formatCpBuild 的 commit 猜 JSON 字段，');
  console.log('                   结果是恒 undefined ⇒ 构建祖先门恒判「读不到」/ 与 HEAD 比对恒失败。）');
  console.log('  runningCommit   stamped commit of the classes this stack\'s CP runs (null = no stamp)');
  console.log('  headCommit      git rev-parse HEAD of this checkout (null = git unavailable)');
  console.log('  behind          git rev-list --count runningCommit..headCommit (null = unknown)');
  console.log('  stale           true when the classes are provably not from HEAD (verdict stale|missing)');
  console.log('  verdict         fresh | stale | dirty | missing | unverified (same vocabulary as the start gate)');
  console.log('                  dirty = commit matches HEAD but the stamp says the tree was dirty at build time;'
    + ' BL-325: treat it as NOT fresh (never as stale)');
  console.log('  targetDirSource pointer | newest | env | derived — where targetDir came from');
  console.log('                  (pointer =该栈 .current 记录的最后一次启动目录；newest = 磁盘最新构建槽；');
  console.log('                   env = 显式 XIHE_CP_TARGET_DIR；derived = 尚未构建时按 HEAD 推出的路径)');
  console.log('  builtAt, dirty, targetDir, file   stamp metadata / where it was read from');
  process.exit(exitCode);
}

function parseArgs(argv) {
  const args = { action: 'status', stack: undefined, cwd: undefined, withPg: false, json: false, all: false, timeout: 300 };
  const rest = [];
  /* 参数解析统一走 devkit kernel/argv.mts（`--k v` 与 `--k=v` 同源）。
   * `--no-rebuild`（CP_NO_REBUILD_FLAG）由 devkit 的 `no-` 前缀归一成 Boolean(false)。 */
  const { values, positionals } = parse(argv, {
    strings: ['stack', 'cwd', 'timeout', 'min-idle-min', 'stale-min', 'docker-check', 'listener-check'],
    booleans: ['help', 'json', 'all', 'with-pg', 'reset-db', 'fresh-review', 'apply', 'dry-run', 'stacks', 'orphans',
      'protect-none', 'rebuild'],
    repeat: ['protect'],
    aliases: { h: 'help' },
  });
  if (values.help === true) usage(0);
  if (values.json === true) args.json = true;
  if (values.all === true) args.all = true;
  if (values['with-pg'] === true) args.withPg = true;
  if (values['reset-db'] === true) args.resetDb = true;
  if (values['fresh-review'] === true) args.freshReview = true;
  if (values.apply === true) args.apply = true;
  // `gc` 永远 dry-run（P0 不给自动化口），`--dry-run` 只是让调用方把意图写明，不改变行为。
  if (values['dry-run'] === true) args.dryRun = true;
  // task-1343：`gc` 的三个分级读数（历史栈 / 孤儿进程 / 死锁巡检）。
  if (values.stacks === true) args.stacks = true;
  if (values.orphans === true) args.orphans = true;
  if (values['min-idle-min'] !== undefined) args.minIdleMin = Number(values['min-idle-min']);
  if (values['stale-min'] !== undefined) args.staleMin = Number(values['stale-min']);
  // task-1361：验收锚点栈静态保护名单（默认含 stack-2）。--protect 追加、--protect-none 清空（留 WARN）。
  if (values.protect !== undefined) {
    args.protectNames = (Array.isArray(values.protect) ? values.protect : [values.protect]).map(String);
  }
  if (values['protect-none'] === true) args.protectNone = true;
  // 测试缝（与 xh-heavy-lock 的 `--port-check` 同性质）：把容器/监听两层外部事实关掉，
  // 让分级判定只依赖租约与文件 mtime。**只用于夹具**，正常调用不要传。
  if (values['docker-check'] !== undefined) args.dockerCheck = String(values['docker-check']);
  if (values['listener-check'] !== undefined) args.listenerCheck = String(values['listener-check']);
  if (values.stack !== undefined) args.stack = String(values.stack);
  if (values.cwd !== undefined) args.cwd = String(values.cwd);
  // G12 反证逃生门（task-154）：把 `--no-rebuild` 透传给 cp 子进程；默认关闭。
  if (values.rebuild === false) args.cpNoRebuild = true;
  if (values.timeout !== undefined) args.timeout = Number(values.timeout);
  rest.push(...positionals);
  if (rest.length > 0) args.action = rest[0];
  if (!['start', 'status', 'stop', 'acquire', 'release', 'gc', 'janitor', 'selftest'].includes(args.action)) usage(2);
  // `gc` is a sweep tool: without an explicit --stack it inspects every registered stack.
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
    // One command: a review stack must own its DB and start it if needed.
    args.withPg = true;
    args.resetDb = true;
  }
  return args;
}

/* ---------------------------------------------------------- stack ports */

/* Ports/derived paths come from the in-repo module (PLAN-0612). */

/* ---------------------------------------------------------------- utils */

function sleep(ms) {
  return new Promise((done) => setTimeout(done, ms));
}

function isPortListening(port, timeoutMs = 500) {
  return new Promise((done) => {
    const socket = net.connect({ host: '127.0.0.1', port });
    const finish = (value) => {
      socket.removeAllListeners();
      socket.destroy();
      done(value);
    };
    socket.setTimeout(timeoutMs);
    socket.once('connect', () => finish(true));
    socket.once('timeout', () => finish(false));
    socket.once('error', () => finish(false));
  });
}

function httpStatus(url, timeoutMs = 1500) {
  return new Promise((done) => {
    const request = http.get(url, { timeout: timeoutMs }, (response) => {
      response.resume();
      done(response.statusCode ?? 0);
    });
    request.once('timeout', () => {
      request.destroy();
      done(null);
    });
    request.once('error', () => done(null));
  });
}

/** Read one JSON document from CP. Returns null on any transport/parse failure (readiness poll). */
function httpJson(url, timeoutMs = 3000) {
  return new Promise((done) => {
    const request = http.get(url, { timeout: timeoutMs }, (response) => {
      let body = '';
      response.setEncoding('utf8');
      response.on('data', (chunk) => {
        body += chunk;
        if (body.length > 2_000_000) request.destroy();
      });
      response.on('end', () => {
        if ((response.statusCode ?? 0) < 200 || (response.statusCode ?? 0) >= 300) {
          done(null);
          return;
        }
        try {
          done(JSON.parse(body));
        } catch {
          done(null);
        }
      });
    });
    request.once('timeout', () => {
      request.destroy();
      done(null);
    });
    request.once('error', () => done(null));
  });
}

function processAlive(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return false;
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
}

// task-36：**身份读法已收敛到 `lib/stack-identity.mjs`**（单一 SSOT）。
// 本文件不再自己定义「谁是这个服务的 launcher / 它还活着吗」—— task-30 已经付过一次学费：
// dev-stack / lease / stack-run 三处各读各的，任一处改语义就静默影响另两处。
// 这里只保留**判定为"是我们的人"之后**的动作（复用、树杀、展示）。

/** 记录里的 pid 是不是我们自己的 wrapper（命令行含 `stack-run.mjs`）。 */
function looksLikeOurWrapper(pid) {
  return isOurWrapper(pid);
}

/**
 * `start` / `stop` 共用的身份解析：把**端口监听者事实**喂给 lib 的判定函数，
 * 返回调用点用的形状 `{launcher, listener, via}`；证据不足（unverified）一律返回 null。
 *
 * `via` 就是 lib 的 `identitySource`，会出现在日志里 —— 「这条结论是怎么来的」必须可见。
 */
function resolveOwnLauncher(service, entry, facts = listenFacts()) {
  const ownListenerPid = facts.own.find((item) => item.port === ports[service])?.pid ?? null;
  const identity = resolveServiceIdentity({
    entry,
    listenerPid: ownListenerPid,
    isAlive: processAlive,
    isWrapper: looksLikeOurWrapper,
    findLauncherAncestor: findLauncherAncestorPid,
  });
  if (identity.identitySource === IDENTITY_SOURCE.unverified) return null;
  return { launcher: identity.launcherPid, listener: identity.listenerPid, via: identity.identitySource };
}

/* ------------------------------------------------- orphan sweep (PLAN-0656 R3) */

// PLAN-0656 R3: kill ORPHANED processes of this stack (a crashed/partial stop leaves the
// runtime holding our port, so the next `start` fails with "port already in use"). The
// sweep itself is shared with `stack-run.mts` (PLAN-0656 R5: the `mise run dev` path) and
// lives in `packages/xhkit/src/lib/stack-orphan.mts`; see that file for the ownership contract
// (stack port + service identity profile; foreign occupants are warned, never killed).

async function waitForPortFree(port, timeoutMs = 5000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (!(await isPortListening(port))) return true;
    await sleep(250);
  }
  return !(await isPortListening(port));
}


function writeJson(file, value) {
  mkdirSync(dirname(file), { recursive: true });
  const tmp = `${file}.${process.pid}.tmp`;
  writeFileSync(tmp, `${JSON.stringify(value, null, 2)}\n`, 'utf8');
  renameSync(tmp, file);
}

function readJson(file) {
  try {
    return JSON.parse(readFileSync(file, 'utf8'));
  } catch {
    return null;
  }
}

function checkProjectRoot(projectRoot) {
  const missing = ['packages/control-plane', 'packages/runtime', 'packages/agent', 'packages/ui', 'packages/xhkit/src/stack-run.mts'].filter(
    (rel) => !existsSync(join(projectRoot, rel)),
  );
  if (missing.length > 0) {
    throw new Error(`not an A03-xihe checkout (missing ${missing.join(', ')}): ${projectRoot}`);
  }
}

/**
 * PLAN-0662 L4 + BL-253 L3: build freshness of **this stack's** CP build.
 *
 * With per-stack build dirs a single env-derived path is no longer the answer, so this reads the
 * same facts the launcher wrote: the stack's `.current` pointer first, then the newest build slot
 * on disk, then the computed target (explicit `XIHE_CP_TARGET_DIR` or derived from HEAD).
 * `targetDirSource` says which of those answered, so an operator can tell "the stack's last start
 * used this dir" from "we guessed what a start *would* use".
 *
 * Read-only: it never rebuilds and never touches a stack — it only reports `verdict`.
 */
function cpBuildFor(root = projectRoot, stackId = derived.stackId) {
  // task-283：解析整段收进 `lib/build-commit-env.mts` 的 `cpBuildForStack`，与
  // `packages/xhkit/src/stack-run.mts`（单服务起栈路径）**共用同一个实现**。此前这段逻辑只在这里，
  // 单服务路径一行人没有 ⇒ 它的 `XIHE_BUILD_COMMIT` 恒缺省 ⇒ `/api/v1/version` 的
  // `commit` 恒 null ⇒ 「commit == HEAD」判据在单服务路径上**必假红**（task-260 实测）。
  return cpBuildForStack({ projectRoot: root, stackId, env: process.env });
}

function formatCpBuild(cpBuild) {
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

/**
 * task-1119：frozen UI 的 `uiBuild` 行（与 `cpBuild` 同形）。
 *
 * **只读**：不重建、不写戳、不探测端口。940 起栈前要看的就是这一行：
 * `verdict=fresh` 且 `commit == HEAD` 才证明页面跑的是当前提交的构建。
 * `absent` = 这套栈从未用 frozen 起过（不是 fresh，也不是 stale）。
 */
function uiBuildFor(root = projectRoot, stackId = derived.stackId) {
  const d = stackId === derived.stackId ? derived : deriveStack(stackId);
  const head = spawnSync('git', ['rev-parse', 'HEAD'], {
    cwd: root,
    encoding: 'utf8',
    windowsHide: true,
  });
  const headCommit = head.status === 0 ? String(head.stdout ?? '').trim() || null : null;
  return readUiBuild({ projectRoot: root, logDir: d.logDir, headCommit });
}

/* --------------------------------------------------------------- context */

// 参数错误恒 exit 2（design「退出码与输出契约」）：顶层 throw 会落到 Node 的未捕获异常（exit 1 +
// 栈帧），既不符合契约也难读 —— 所以在解析这一层就兜住，和下面的 context 错误同一口径。
let args;
// G12 反证开关：flag 与 env 只允许一个来源（同时给出直接抛错，见 lib/stack-cp-args.mjs）。
let cpNoRebuild = { active: false, source: null };
try {
  args = parseArgs(process.argv.slice(2));
  cpNoRebuild = resolveCpNoRebuild({ flag: args.cpNoRebuild === true, env: process.env });
} catch (error) {
  console.error(`[dev-stack] ERROR: ${error.message}`);
  process.exit(2);
}
const derived = (() => {
  try {
    return applyDatabaseOverride(
      deriveStack(normalizeStackArg(args.stack ?? process.env.XIHE_STACK_ID ?? undefined)),
      process.env,
    );
  } catch (error) {
    console.error(`[dev-stack] ERROR: ${error.message}`);
    process.exit(2);
  }
})();
// task-1385：`--reset-db` 是破坏性动作，库名闸放在**派生之后、任何 spawn 之前**。
// 覆盖来源（XIHE_PG_DATABASE）可能把本栈指向别的库 ⇒ 只判「xihe_ 前缀」不够，必须等于本 stack 的 xihe_<index>。
if (args.resetDb) {
  const target = validateResetDbTarget({ database: derived.database, stackIndex: derived.index });
  if (!target.ok) {
    console.error(`[dev-stack] ERROR: --reset-db refused: ${target.reason}`);
    process.exit(2);
  }
}
const projectRoot = resolve(args.cwd ?? scriptProjectRoot);
try {
  checkProjectRoot(projectRoot);
} catch (error) {
  console.error(`[dev-stack] ERROR: ${error.message}`);
  process.exit(2);
}
const logDir = resolve(projectRoot, derived.logDir);
const pidFile = join(logDir, 'dev-stack-pids.json');
const stackRun = join(projectRoot, 'packages/xhkit/src/stack-run.mts');
const ports = derived.ports;
// task-56（BL-527 同类风险）：子进程 env 走**单一出口**并冻结 —— 任何散点赋值
// （如 `childEnv.X = <对象>`）在这里立刻 TypeError，而不是被 Node `String()` 静默强转成
// "[object Object]" 传给子进程（那正是 BL-527 把一个 15 字符串写进库的通道）。
// G12（task-154）：把本栈 CP build-info 的戳翻成 `XIHE_BUILD_COMMIT`，注入 cp/agent/runtime 三个子进程。
// env-first（PLAN-0534）契约不变：项目侧仍只读 env，CP/agent/runtime 代码一行不动 —— 用户裁定 (a)
// 运维面注入，**禁止 (a)(b) 各修一半**（那会造出「两个来源两个值」的新假信号）。
// 三个服务共用这一个 childEnv ⇒「三处一致」由构造保证，而不是三处各写一遍。
// 缺失/非法 ⇒ 注入空串（`buildCommitEnv` 恒返回一个键）而不是跳过：跳过会让「没有字段」和「值为空」
// 两种状态混在一起，运维面就分不清了。
//
// task-61（止血）：`cpBuildFor()` 在有 `.current` 指针时给的是**上一次** start 用过的目录，而 CP 的
// 重建发生在**之后**（`stack-run.mjs` 的 stale 门，重建集 = `stale|missing|dirty`）⇒ 直接读那个
// 目录的戳，等于把「上一次的构建」当成「这次要跑的构建」注入。实测后果：进程跑 `850a011cb…`，
// 注入 `be2cd4e9…`，而 `GET /api/v1/version`（设置 → 监控 的数据源）把它当当前构建展示给用户。
// 取舍**宁缺勿假**：只有 `verdict === 'fresh'`（⇒ 不会重建 ⇒ 指针里的 sha 必等于将要运行的构建）
// 才注入；其余一律注入空串，消费方按既有 `null` 契约显示"未注入"，`reason` 说明是哪种非 fresh。
// 真正的「构建后注入」是 A 案（`stack-run cp` mvn 结束后注入 + agent/runtime 重解析 `.current`），另案排期。
const stackCpBuildAtStart = cpBuildFor(projectRoot);
const stackBuildCommit = buildCommitForBoot({ cpBuild: stackCpBuildAtStart });
let stackSecretBundle = null;

/**
 * Materialise this stack's directional tokens and operator token. `stop`/`status`/`gc`
 * remain read-only; only `start` creates the file (and `stack-run`, which the
 * start path invokes, reuses it).
 */
function ensureStackSecrets() {
  if (stackSecretBundle === null) {
    stackSecretBundle = loadOrCreateStackSecrets({
      projectRoot,
      stackId: derived.stackId,
      env: process.env,
    });
  }
  return stackSecretBundle;
}

function describeStackSecretBundle(bundle) {
  const described = describeStackSecrets(bundle);
  const parts = STACK_SECRET_KEYS.map(
    (key) => `${key}=${described[key].source}/${described[key].length}`,
  );
  return `file=${relative(projectRoot, bundle.file).replace(/\\/g, '/')} ${parts.join(' ')}`;
}

function composeEnvForThisStack() {
  return {
    ...withoutStackTokenEnv(process.env),
    ...stackSecretEnvAll(ensureStackSecrets()),
  };
}

let stackInstanceId = null;
if (args.action === 'start') {
  console.log(`[dev-stack] stack secrets: ${describeStackSecretBundle(ensureStackSecrets())}`);
}
let childEnv = Object.freeze(withoutStackTokenEnv(makeChildEnv({
  stackId: derived.stackId,
  env: process.env,
  extra: buildCommitEnv(stackBuildCommit),
})));

/* ------------------------------------------------------- lease (PLAN-0694) */

// 三层真相：租约（意图）/ 监听（事实）/ pid（佐证）。本段只做**采集与合成**；判定逻辑全在
// `packages/xhkit/src/lib/stack-lease.mts`（纯函数、可单测、不碰系统），这里不重复实现任何阈值。

/**
 * 本实例身份：同一台机器 + 同一棵 checkout（`XIHE_INSTANCE_ID` 可覆盖）。
 * 用途是回答「这份租约是不是**我**写的」——租约里任何字段都必须能被核对，实例身份也一样。
 */
const instanceId =
  process.env.XIHE_INSTANCE_ID ?? `${hostname().toLowerCase()}@${projectRoot.replaceAll('\\', '/').toLowerCase()}`;

/**
 * 租约声明哪些端口：只声明本 supervisor **自己起**的 4 个服务。
 *
 * PostgreSQL 由 compose 管理、默认常驻（`stop` 不带 `--with-pg` 就不动它），持有它的进程是 docker
 * 而非本栈画像进程——塞进租约只会造出「声明了却永远核不上」的字段（那就是注释），所以 PG 仍只在
 * `status.pg` 里独立呈现。
 */
function leasePorts(p = ports) {
  return Object.fromEntries(SERVICES.map((service) => [service, p[service]]));
}

/** 采集端口归属：画像匹配的归 own，其余归 external（external 只作附注，不参与四值判定）。 */
function listenFacts(p = ports) {
  const own = [];
  const external = [];
  for (const listener of stackListeners(Object.values(p))) {
    const decision = classifyListener(listener, { ports: p });
    if (decision.kind === 'unsupported') break;
    // task-76: startedAt 必须带出来——acquire 要把它写进 pid 记录（进程真实启动时刻），
    // 丢在这里就会退化成「认领时刻」，重复 acquire 也就没法幂等。
    const base = {
      port: listener.port,
      pid: listener.pid,
      name: listener.name ?? '',
      service: decision.service ?? null,
      startedAt: listener.startedAt ?? null,
    };
    if (decision.kind === 'kill') own.push(base);
    else external.push({ ...base, cmdline: listener.cmdline ?? '' });
  }
  return { own, external };
}

/** 当前 CP 构建戳 commit：CP 实际在跑的 classes 来自哪个 commit（读不到 = null，不猜）。 */
function currentCpVersion() {
  try {
    return cpBuildFor(projectRoot).runningCommit ?? null;
  } catch {
    return null;
  }
}

/** 从 pid 记录 + 当前监听拼「当时观测到的进程」：没观测到就不写（absent claims are fine）。 */
function observedPids(record, listeners, p = ports) {
  const pids = {};
  for (const service of SERVICES) {
    const entry = record?.services?.[service];
    // task-36：launcher/listener 都从 SSOT 读法取，不在租约这里另定一套「哪个字段是 launcher」。
    const launcher = launcherPidOf(entry);
    const listener = listenerPidOf(entry) ?? listeners.own.find((item) => item.port === p[service])?.pid ?? null;
    if (launcher === null && listener === null) continue;
    pids[service] = { launcher, listener };
  }
  return pids;
}

/** 写租约（`start` 起栈后 / `acquire` 认领在跑的栈）。写的是声明，`status` 会逐字段核对。 */
function writeLease({ d = derived, p = ports, record, phase = 'started' }) {
  const listeners = listenFacts(p);
  const lease = acquireLease({
    projectRoot,
    stackId: d.stackId,
    ports: leasePorts(p),
    pids: observedPids(record, listeners, p),
    instanceId,
    cpVersion: currentCpVersion(),
    now: Date.now(),
    phase,
  });
  return { lease, listeners, path: leasePath(projectRoot, d.stackId) };
}

/**
 * 起栈前先「认领」（task-75）：只声明 ports/instanceId + `phase:"starting"`，**不探监听**。
 *
 * 为什么必须在 spawn 之前写：实测启动头 40 秒里（`stack1=2/4` 观测于 03:52:05，而租约
 * `startedAt` 是 03:52:45）栈既没就绪、也没有租约 ⇒ 10 分钟层的「端口不全」必然误报成 P1。
 * 租约语义本来就是「有人认领了这个栈」，认领的时刻应当是 spawn 之前，而不是 `waitReady` 之后。
 */
function claimStarting({ d = derived, p = ports, record = null } = {}) {
  const lease = acquireLease({
    projectRoot,
    stackId: d.stackId,
    ports: leasePorts(p),
    pids: observedPids(record, { own: [] }, p),
    instanceId,
    cpVersion: null,
    now: Date.now(),
    phase: 'starting',
  });
  return { lease, path: leasePath(projectRoot, d.stackId) };
}

/**
 * 一次完整的「租约 vs 事实」快照：读租约 → 逐字段核对 → 合成 verdict。
 * `status` / `status --all` / `gc` / `acquire` 共用同一条判定链路，避免四处各判一套。
 */
function leaseState({ d = derived, p = ports, listeners = null, cpVersion = undefined } = {}) {
  const now = Date.now();
  const path = leasePath(projectRoot, d.stackId);
  const facts = listeners ?? listenFacts(p);
  const { lease, corrupt } = readLease(path);
  const checks = crossCheckLease({
    lease,
    facts: {
      stackId: d.stackId,
      instanceId,
      projectRoot,
      expectedPorts: leasePorts(p),
      listeners: facts,
      isAlive: processAlive,
      cpVersion: cpVersion === undefined ? currentCpVersion() : cpVersion,
      now,
    },
  });
  const alivePids = Object.values(lease?.pids ?? {})
    .flatMap((entry) => [entry?.launcher, entry?.listener])
    .filter((pid) => Number.isInteger(pid) && pid > 0);
  const verdict = computeVerdict({
    lease,
    listeners: facts,
    corrupt,
    pidAlive: alivePids.some((pid) => processAlive(pid)),
    checks: checks.checks,
    now,
  });
  return { path, lease, corrupt, checks, verdict, listeners: facts };
}

/** 租约的机器可读摘要（JSON 输出用；字段即契约，别改语义）。 */
function leaseSummary(state) {
  return {
    path: state.path,
    exists: state.lease !== null || state.corrupt,
    corrupt: state.corrupt,
    instanceId: state.lease?.instanceId ?? null,
    startedAt: state.lease?.startedAt ?? null,
    heartbeatAt: state.lease?.heartbeatAt ?? null,
    ageMs: state.verdict.leaseAgeMs,
    fresh: state.verdict.leaseFresh,
    // 冷暖：`live` = 最近 TTL 内做过交叉核对；`cold` = 超 TTL 没人核对（信息项，与 verdict 无关）。
    state: state.verdict.leaseState,
    cpVersion: state.lease?.cpVersion ?? null,
    pids: state.lease?.pids ?? null,
    releaseFailed: state.lease?.releaseFailed ?? null,
    checks: state.checks.checks,
    mismatch: state.checks.mismatches,
    unverifiable: state.checks.unverifiable,
    skipped: state.checks.skipped,
    allOk: state.checks.allOk,
    // task-586：记录过期（不是故障）时给可执行的下一步，机器与人都读同一行。
    selfHeal: state.checks.checks.some((check) => check.code === 'lease-incarnation-stale')
      ? `node packages/xhkit/src/dev-stack.mts acquire --stack ${derived.stackId.replace(/^stack-/, '')}`
      : null,
  };
}

/**
 * 核对全绿 ⇒ 刷新心跳，返回是否刷新。
 *
 * `heartbeatAt` 的语义是「最近一次**核对通过**的时间」，不是「进程还活着」的自述——后者正是本计划
 * 要消灭的那类字段。所以刷新只发生在 `status` 真的核过事实之后，且结果显式出现在输出
 * （`leaseRenewed`）里，不静默改状态。`gc` 是只读口子，绝不写。
 */
function refreshHeartbeat(state, { factsOk = false, d = derived } = {}) {
  if (!state.lease) return false;
  // task-586（Lead 2026-11-14 裁 A）：准入从「**字段相符**」改成「**事实核过**」。
  // 旧口径要求 mismatches 为空 ⇒ 任何一次合法的单服务重启（旧 pids/cpVersion 必然不符）都会让心跳
  // 永不刷新 ⇒ `lease-cold` 永久 + 每次 status 都 exit 1 = 自锁。租约字段是否过期是**另一个维度**，
  // 由 verdict/reasons 表达；心跳只回答「这栈最近一次真的活着、而且有人核过吗」。
  if (!factsOk) return false;
  // 核不了（没有探活手段）不算核过：那时连事实都没有，续租等于把 unknown 记成 known。
  if (state.checks.unverifiable.length > 0) return false;
  return renewLease({ projectRoot, stackId: d.stackId }).renewed;
}

/** 租约已冷时的 P3 提示文案（信息项：不改 verdict、不改退出码）。 */
function coldLeaseHint({ leaseState, ageMs }) {
  if (leaseState !== 'cold' || !Number.isFinite(ageMs)) return null;
  const ageMin = Math.round(ageMs / 60000);
  const ttlMin = Math.round(DEFAULT_STALE_AFTER_MS / 60000);
  return (
    `P3 lease-cold  ${ageMin}min > ${ttlMin}min：这段时间没有一次「事实核过」的核对（不是故障，不影响 verdict/退出码）。` +
    `自动续租的准入是**独立事实全绿**（端口在听 + HTTP 就绪 + PG 在，不看记录里的 pid）；事实不绿时不会续 —— 那时先修事实，` +
    `租约字段过期另算（那是 P2 lease-incarnation-stale，跑 acquire 自愈）`
  );
}

/** 把租约核对结果打成人类可读的几行（非 --json 输出）。 */
function printLease(state, { indent = '  ' } = {}) {
  const { verdict, reasons } = state.verdict;
  console.log(`${indent}verdict  ${verdict ?? '-'} (${reasons.join(' ') || 'no signals'})`);
  console.log(
    `${indent}lease    ${state.path} exists=${state.lease !== null || state.corrupt}` +
      ` corrupt=${state.corrupt} instance=${state.lease?.instanceId ?? '-'}` +
      ` heartbeat=${state.lease?.heartbeatAt ?? '-'} age=${state.verdict.leaseAgeMs ?? '-'}ms` +
      ` cpVersion=${state.lease?.cpVersion ?? '-'} startedAt=${state.lease?.startedAt ?? '-'}` +
      ` state=${state.verdict.leaseState ?? '-'}`,
  );
  const cold = coldLeaseHint({ leaseState: state.verdict.leaseState, ageMs: state.verdict.leaseAgeMs });
  if (cold) console.log(`${indent}  ${cold}`);
  for (const check of state.checks.checks) {
    if (check.code === 'ok' || check.code === 'skipped' || check.code === 'lease-cold') continue;
    console.log(`${indent}  ${check.code.padEnd(22)} ${check.field} expected=${JSON.stringify(check.expected)} actual=${JSON.stringify(check.actual)}`);
  }
  // task-586：`lease-incarnation-stale` 的同族三条已合并成一条（launcher 死 / listener 死 / 端口换人
  // 在同一次重启下必然同时命中）。读到它别当故障 —— 它是「记录早于现实」，给命令而不是给告警。
  if (state.checks.checks.some((check) => check.code === 'lease-incarnation-stale')) {
    const stackNo = derived.stackId.replace(/^stack-/, '');
    console.log(
      `${indent}  P2 lease-incarnation-stale  租约记的是**上一代进程**（不是服务故障）` +
        ` ⇒ 自愈：node packages/xhkit/src/dev-stack.mts acquire --stack ${stackNo}`,
    );
  }
  if (state.checks.checks.length > 0 && state.checks.mismatches.length === 0 && state.checks.unverifiable.length === 0) {
    console.log(`${indent}  all ${state.checks.checks.length} lease fields verified`);
  }
}

/* ---------------------------------------------------------------- spawn */

function spawnDetached(service, outPath, errPath, exitPath) {
  // 默认 args 与原先逐字节相同；只有反证开关生效时 cp 才多一个 `--no-rebuild`（见 lib/stack-cp-args.mjs）。
  const childArgs = serviceArgs({ stackRun, service, noRebuild: cpNoRebuild.active });
  const inner = `node "${stackRun}" ${childArgs.slice(1).join(' ')}`;
  if (isWindows) {
    const safeCwd = projectRoot.replace(/'/g, "''");
    // task-21: 让 launcher 自己把退出码落盘 —— `Start-Process -PassThru` 拿到的 pid 是
    // cmd.exe，它的退出码在**分离**进程里读不到（不是我们的 child）。三个细节都是实测踩出来的：
    //   ① `cmd /v:on` + `!ERRORLEVEL!`：延迟展开，在第二条命令执行时才取值；
    //      `%ERRORLEVEL%` 会在整行解析时就定型，永远读到 0。
    //   ② `&` 而不是 `&&`：失败时**更要**写退出码。
    //   ③ 落盘文件必须在 spawn 前删掉，否则会把上一轮的退出码当成这一轮的。
    if (exitPath) rmSync(exitPath, { force: true });
    const exitSuffix = exitPath ? ` & echo !ERRORLEVEL!> "${exitPath.replace(/'/g, "''")}"` : '';
    const cmdFlags = exitPath ? "'/v:on','/d','/s','/c'" : "'/d','/s','/c'";
    const script =
      `$p = Start-Process -FilePath 'cmd.exe' -ArgumentList ${cmdFlags},'${inner.replace(/'/g, "''")} 1> "${outPath.replace(/'/g, "''")}" 2> "${errPath.replace(/'/g, "''")}"${exitSuffix}' ` +
      `-WorkingDirectory '${safeCwd}' -WindowStyle Hidden -PassThru; $p.Id`;
    return new Promise((done) => {
      assertEnvValues(childEnv, 'spawn:powershell-launcher');
      const child = spawn('powershell.exe', ['-NoProfile', '-Command', script], {
        env: childEnv,
        stdio: ['ignore', 'pipe', 'pipe'],
        windowsHide: true,
      });
      let stdout = '';
      let stderr = '';
      child.stdout.on('data', (chunk) => {
        stdout += chunk;
      });
      // task-21: 包装层自己的 stderr 以前被丢掉；launcher 起不来时那是唯一线索，留着报错用。
      child.stderr.on('data', (chunk) => {
        stderr += chunk;
      });
      child.once('error', () => done(null));
      child.once('exit', () => {
        const pid = Number(stdout.trim().split(/\r?\n/).pop());
        if (Number.isInteger(pid) && pid > 0) return done(pid);
        if (stderr.trim()) console.error(`[dev-stack] launcher stderr (${service}): ${stderr.trim()}`);
        done(null);
      });
    });
  }
  const outFd = openSync(outPath, 'a');
  const errFd = openSync(errPath, 'a');
  assertEnvValues(childEnv, 'spawn:' + service);
  const child = spawn(process.execPath, childArgs, {
    cwd: projectRoot,
    env: childEnv,
    detached: true,
    stdio: ['ignore', outFd, errFd],
    windowsHide: true,
  });
  child.unref();
  closeSync(outFd);
  closeSync(errFd);
  return Promise.resolve(child.pid ?? null);
}

/* -------------------------------------------------------------- readiness */

async function probeService(service, d = derived, p = ports) {
  const listening = await isPortListening(p[service]);
  if (!listening) return { service, port: p[service], listening, status: null, ready: false };
  const status = await httpStatus(`http://127.0.0.1:${p[service]}${ENDPOINTS[service]}`);
  const ready = status !== null && status < 500;
  return { service, port: p[service], listening, status, ready };
}

async function waitReady(timeoutSeconds, servicesToWait, launchers = {}) {
  const deadline = Date.now() + timeoutSeconds * 1000;
  const state = {};
  while (Date.now() < deadline) {
    let allReady = true;
    for (const service of servicesToWait) {
      const result = await probeService(service);
      state[service] = result;
      if (result.ready) continue;
      allReady = false;
      // task-21: 端口没 ready 时先问「launcher 还活着吗」。还活着 = 真的还在启动（等下去合理）；
      // 已经退出 = 这次启动注定失败，继续轮询只是白等（实测身份冲突白等满 600s）。
      const launcher = launchers[service];
      if (launcher?.pid && !processAlive(launcher.pid)) {
        return { ready: false, state, failure: await classifyStartFailure(service, launcher, result) };
      }
    }
    if (allReady) return { ready: true, state };
    if (!args.json) {
      const parts = servicesToWait.map((s) => `${s}=${state[s].ready ? 'ready' : state[s].listening ? 'http?' : 'port?'}`);
      console.log(`[dev-stack] waiting ${Math.round((deadline - Date.now()) / 1000)}s: ${parts.join(' ')}`);
    }
    await sleep(3000);
  }
  for (const service of servicesToWait) state[service] ??= await probeService(service);
  const ready = servicesToWait.every((s) => state[s].ready);
  // 第三种情况：**真超时** —— 端口没起，但 launcher 进程还活着（在编译/在启动）。
  const stuck = servicesToWait.filter((s) => !state[s].ready && launchers[s]?.pid && processAlive(launchers[s].pid));
  return {
    ready,
    state,
    failure: ready
      ? null
      : {
          reason: 'readiness-timeout',
          service: stuck[0] ?? null,
          stuckServices: stuck,
          exitCode: null,
          failFast: false,
          logLine: null,
        },
  };
}

/* ------------------------------------------- launcher exit / failure class (task-21) */

// task-21：`start` 原来只靠「端口在 N 秒内没 ready」判失败 ⇒ 真原因被藏起来（launcher 早就退出了，
// 它还在原地轮询端口）。下面把三件事**分开**，因为它们的处置完全不同：
//   ① launcher 非 0 退出        → 应用/构建失败，看日志，重跑无意义
//   ② launcher 0 退出但日志 fail-fast → 契约性拒绝启动（如 instance_identity_mismatch）
//   ③ launcher 还活着但端口没起 → 真超时（编译慢/机器忙），加大 --timeout 有意义
const FAIL_FAST_LOG_PATTERN = /\[IDENTITY\][^\n]*result=fail-fast/u;
const LAUNCHER_LOG_TAIL_BYTES = 65536;
// task-1385：Flyway 的校验和失配行在「迁移失败」现场，可能被后续 100+ 行堆栈挤出 64 KB 尾窗，
// 所以识别用更大的尾窗（只读，不改变上面的 fail-fast 口径）。
const STALE_DB_SCAN_BYTES = 512 * 1024;

/** launcher 退出码；读不到（没落盘/被杀/非 Windows）返回 null。 */
async function readLauncherExitCode(exitPath) {
  if (!exitPath) return null;
  // 竞态：cmd 先执行 `& echo !ERRORLEVEL!>` 再退出，两者相隔毫秒级；判死那一刻文件可能还没落地。
  // 追最多 ~2s（20 × 100ms），追上就带上真退出码，追不上就如实报 null，不猜。
  for (let attempt = 0; attempt < 20; attempt += 1) {
    try {
      const raw = readFileSync(exitPath, 'utf8').trim();
      if (/^-?\d+$/u.test(raw)) return Number(raw);
    } catch {
      // 文件还没写出来 —— 继续等
    }
    await sleep(100);
  }
  return null;
}

/** 日志尾部（fail-fast 一定在结尾附近，读整份 CP 日志没必要）。 */
function readLogTail(file, maxBytes = LAUNCHER_LOG_TAIL_BYTES) {
  try {
    const buf = readFileSync(file);
    return (buf.length > maxBytes ? buf.subarray(buf.length - maxBytes) : buf).toString('utf8');
  } catch {
    return '';
  }
}

async function classifyStartFailure(service, launcher, probe) {
  const exitCode = await readLauncherExitCode(launcher.exitPath);
  // 顺序有讲究：应用日志走 stdout（cp.out.log），而 task-11 的探针把
  // `([IDENTITY] ... result=fail-fast)` 这句**抄进了自己的错误提示**并输出到 stderr。
  // 先读 err 会命中探针那句自指文本，拿到的 logLine 就不是应用真日志行 —— 实测踩到过。
  const logText = readLogTail(launcher.outPath) + readLogTail(launcher.errPath);
  const match = logText.match(FAIL_FAST_LOG_PATTERN);
  const failFast = Boolean(match);
  // task-1385：陈旧 dev 库的判据是**日志事实**，优先于「退出码非 0」这个笼统分类 ——
  // 否则 stack-5 只会被报成 launcher-exit-nonzero，处置出口全被藏起来。
  const stale = findChecksumMismatches(readLogTail(launcher.outPath, STALE_DB_SCAN_BYTES));
  const reason = stale.versions.length
    ? 'stale-db'
    : exitCode !== null && exitCode !== 0
      ? 'launcher-exit-nonzero'
      : failFast
        ? 'launcher-fail-fast'
        : exitCode === 0
          ? 'launcher-exit-zero'
          : 'launcher-exit-unknown';
  return {
    reason,
    service,
    port: probe?.port ?? ports[service],
    exitCode,
    failFast,
    // 只取命中的那一行（该行按设计不含身份值），不把整段日志塞进 verdict。
    logLine: match ? (match[0] ?? '').slice(0, 200) : null,
    staleDb: stale.versions.length ? { versions: stale.versions } : null,
    logs: { out: launcher.outPath, err: launcher.errPath },
  };
}

/** 一行人类可读的失败分类（`start` / `status` 共用口径）。 */
function describeStartFailure(failure) {
  if (!failure) return null;
  const { reason, service, port } = failure;
  const where = service ? `${service} (port ${port})` : 'the stack';
  if (reason === 'readiness-timeout') {
    const stuck = (failure.stuckServices ?? []).join(', ') || service || 'unknown';
    return `readiness timeout: ${stuck} never became ready, but ${stuck} launcher process is still alive — `
      + 'this is a slow start (compile/busy box), not a crash; raise --timeout if needed';
  }
  if (reason === 'stale-db') {
    const versions = (failure.staleDb?.versions ?? []).join(', ');
    return `${where} launcher exited with code ${failure.exitCode ?? '?'} before the port became ready; `
      + `Flyway reports Migration checksum mismatch for migration version ${versions} (dev DB predates the edit)`;
  }
  if (reason === 'launcher-exit-nonzero') {
    return `${where} launcher exited with code ${failure.exitCode} before the port became ready`
      + (failure.failFast ? `; log shows the fail-fast contract: ${failure.logLine}` : '');
  }
  if (reason === 'launcher-fail-fast') {
    return `${where} launcher exited 0 but the log shows the fail-fast contract: ${failure.logLine}`
      + ' (the process swallowed its own exit code)';
  }
  if (reason === 'launcher-exit-zero') {
    return `${where} launcher exited 0 before the port became ready (service stopped itself; check the log)`;
  }
  return `${where} launcher exited before the port became ready (exit code not captured on this platform)`;
}

/** task-1385：给「改用新栈」一个**当前存在且不是本栈**的示例 id（不改任何库）。 */
function nextStackSuggestion() {
  const candidates = STACK_IDS.filter((id) => id !== derived.stackId);
  return candidates.includes('stack-7') ? 'stack-7' : candidates[candidates.length - 1] ?? 'stack-7';
}


/* ------------------------------------------------------------------- pg */

async function ensurePg() {
  if (!args.withPg) {
    if (!(await isPortListening(ports.postgres))) {
      throw new Error(
        `PostgreSQL is not listening on ${ports.postgres}; re-run with --with-pg (or start this stack's PG first)`,
      );
    }
    return { started: false, listening: true };
  }
  console.log(`[dev-stack] starting PostgreSQL for ${derived.stackId} (compose project ${derived.composeProject}) ...`);
  assertEnvValues(childEnv, 'spawn:postgres');
  const result = spawnSync(process.execPath, [stackRun, 'pg', '--stack', derived.stackId], {
    cwd: projectRoot,
    env: childEnv,
    stdio: 'inherit',
    windowsHide: true,
  });
  if (result.status !== 0) throw new Error(`PostgreSQL start failed (exit ${result.status}); see docker compose output above`);
  const deadline = Date.now() + 60000;
  while (Date.now() < deadline) {
    if (await isPortListening(ports.postgres)) return { started: true, listening: true };
    await sleep(1000);
  }
  throw new Error(`PostgreSQL did not listen on ${ports.postgres} within 60s`);
}

/**
 * task-1385：解析本栈的 postgres 容器，并核对「项目标签 + 发布端口」两条所有权事实。
 * 破坏性动作（drop schema）只允许发生在**确认属于本栈**的容器上。
 */
function resolvePostgresContainer() {
  // 必须显式 `-p <composeProject>`：compose 默认按目录名推导项目名（会落到 stack-1 的 a03-xihe），
  // 而 XIHE_COMPOSE_PROJECT 不是 compose 认识的键 —— 少了它会在 stack-5/7 上解析到空容器。
  const ps = spawnSync('docker', ['compose', '-p', derived.composeProject, 'ps', '-q', 'postgres'], {
    cwd: projectRoot,
    env: composeEnvForThisStack(),
    encoding: 'utf8',
    windowsHide: true,
  });
  const id = String(ps.stdout ?? '').trim().split(/\r?\n/)[0];
  if (!id) {
    throw new Error(`no postgres container for ${derived.stackId}; start it first with --with-pg`);
  }
  const owner = String(
    spawnSync('docker', ['inspect', '--format', '{{index .Config.Labels "com.docker.compose.project"}}', id], {
      encoding: 'utf8',
      windowsHide: true,
    }).stdout ?? '',
  ).trim();
  const published = String(
    spawnSync('docker', ['port', id, '5432/tcp'], { encoding: 'utf8', windowsHide: true }).stdout ?? '',
  );
  const portMatches = published
    .split(/\r?\n/)
    .map((line) => line.trim())
    .some((line) => line.endsWith(`:${ports.postgres}`));
  if (owner !== derived.composeProject || !portMatches) {
    throw new Error(
      `postgres ownership mismatch for ${derived.stackId}: container=${id} project=${owner || '(none)'}`
        + ` expected=${derived.composeProject} port=${ports.postgres}`,
    );
  }
  return id;
}

/**
 * task-1385：`--reset-db` 的唯一实现。默认不调用；调用前库名闸已在 context 段跑过。
 *
 * 只做两件事：drop schema public → create schema public；随后用最小事实
 * （public schema 下的用户表数）自证「真的空了」。Flyway 迁移由 CP 启动时的既有链路完成。
 */
async function resetStackDatabase() {
  const target = validateResetDbTarget({ database: derived.database, stackIndex: derived.index });
  if (!target.ok) throw new Error(`--reset-db refused: ${target.reason}`);
  const id = resolvePostgresContainer();
  console.log(
    `[dev-stack] --reset-db: target database=${derived.database} host=127.0.0.1 port=${ports.postgres} user=xihe`
      + ` dsn=${redactDsn(derived.env.XIHE_CP_DATASOURCE_URL)}`,
  );
  console.log(
    `[dev-stack] --reset-db: DESTRUCTIVE — dropping schema public in ${derived.database} (container ${id}); Ctrl-C now to abort`,
  );
  const dropped = spawnSync(
    'docker',
    [
      'exec', id, 'psql', '-U', 'xihe', '-d', derived.database, '-v', 'ON_ERROR_STOP=1',
      '-c', 'drop schema public cascade;',
      '-c', 'create schema public;',
    ],
    { encoding: 'utf8', windowsHide: true },
  );
  if (dropped.status !== 0) {
    throw new Error(
      `--reset-db failed (docker exec psql exit ${dropped.status}): `
        + `${String(dropped.stderr ?? '').trim().slice(0, 400) || '(no stderr)'}`,
    );
  }
  const counted = spawnSync(
    'docker',
    [
      'exec', id, 'psql', '-U', 'xihe', '-d', derived.database, '-tAc',
      "select count(*) from information_schema.tables where table_schema='public'",
    ],
    { encoding: 'utf8', windowsHide: true },
  );
  const tables = Number(String(counted.stdout ?? '').trim());
  if (counted.status !== 0 || tables !== 0) {
    throw new Error(
      `--reset-db post-check failed: exit=${counted.status} public_tables=${Number.isFinite(tables) ? tables : '?'}`,
    );
  }
  console.log(`[dev-stack] --reset-db: schema public recreated on ${derived.database} (public tables=0); CP will migrate on boot`);
  return { requested: true, database: derived.database, container: id, publicTablesAfter: tables };
}

/**
 * `--fresh-review`: the slot must be cold. A running sibling must not be reset underneath
 * its own review; an acceptance-anchor slot must never be touched at all.
 */
async function assertFreshReviewStackIdle() {
  const record = readJson(pidFile) ?? {};
  const serviceFacts = [];
  for (const service of SERVICES) {
    const saved = record.services?.[service];
    serviceFacts.push({
      service,
      alive: saved ? recordAlive(saved, processAlive) : false,
      listening: await isPortListening(ports[service]),
    });
  }
  const verdict = validateFreshReviewTarget({
    stackId: derived.stackId,
    serviceFacts,
    protectedStacks: [
      ...new Set([
        ...FRESH_REVIEW_PROTECTED_STACKS,
        ...JANITOR_PROTECTED_STACKS,
        ...(args.protectNames ?? []),
      ]),
    ],
  });
  if (!verdict.ok) throw new Error(`${verdict.code}: ${verdict.reason}`);
  if (await isPortListening(ports.postgres)) {
    try {
      const id = resolvePostgresContainer();
      console.log(`[dev-stack] --fresh-review: PostgreSQL ${ports.postgres} belongs to this stack (${id}); resetting only ${derived.database}`);
    } catch (error) {
      throw new Error(
        `E_PG_FOREIGN: PostgreSQL port ${ports.postgres} is occupied but is not this stack's compose container (${error.message})`,
      );
    }
  }
  return serviceFacts;
}

/**
 * Move (never delete) the old host dataRoot and runtime state under this stack's
 * `quarantine/<stamp>/`. The move is the whole fix for the stale seed journal:
 * `.first-run-seed-status.properties` lives inside the workspaces root.
 */
function quarantineFreshReviewDataRoot() {
  const plan = planFreshReviewQuarantine({
    projectRoot,
    stackIndex: derived.index,
    hostRoot: derived.hostRoot,
    runtimeStateDir: derived.runtimeStateDir,
    env: process.env,
  });
  const moved = [];
  for (const target of plan.targets) {
    if (!existsSync(target.source)) continue;
    mkdirSync(dirname(target.destination), { recursive: true });
    try {
      renameSync(target.source, target.destination);
    } catch (error) {
      throw new Error(
        `E_QUARANTINE_FAILED: could not move ${target.source} -> ${target.destination} (${error.code ?? error.message});`
          + ' no service was spawned',
      );
    }
    moved.push({ kind: target.kind, from: target.source, to: target.destination });
    console.log(`[dev-stack] --fresh-review: quarantined ${target.kind} ${target.source} -> ${target.destination}`);
  }
  return { quarantineRoot: plan.quarantineRoot, moved, restore: plan.restore };
}

function readFreshReviewCounts(containerId) {
  const result = spawnSync(
    'docker',
    ['exec', containerId, 'psql', '-U', 'xihe', '-d', derived.database, '-tAc', FRESH_REVIEW_COUNTS_SQL],
    { encoding: 'utf8', windowsHide: true },
  );
  if (result.status !== 0) return null;
  return parseFreshReviewCounts(result.stdout);
}

/**
 * The review stack is only "fresh" when the DB — not the journal — has the defaults.
 * Each poll also hits `seed-status`; its after-response hook retries a pending group
 * (the runtime may come up after CP, leaving only the workspace group pending at boot).
 */
async function verifyFreshReviewSeed({ timeoutMs = 180000 } = {}) {
  let container = null;
  let lastError = null;
  try {
    container = resolvePostgresContainer();
  } catch (error) {
    lastError = error.message;
  }
  const deadline = Date.now() + timeoutMs;
  let seedStatus = null;
  let counts = null;
  let verdict = { ok: false, reasons: [lastError ?? 'not checked yet'] };
  while (Date.now() < deadline) {
    seedStatus = await httpJson(`http://127.0.0.1:${ports.cp}/api/v1/auth/seed-status`);
    counts = container ? readFreshReviewCounts(container) : null;
    verdict = judgeFreshReviewSeed({ seedStatus, counts });
    if (verdict.ok) break;
    await sleep(2000);
  }
  return {
    ok: verdict.ok,
    verdict: verdict.ok ? 'pass' : 'fail',
    reasons: verdict.reasons,
    database: derived.database,
    container,
    counts,
    seedStatus,
  };
}

async function stopPg() {
  console.log(`[dev-stack] stopping PostgreSQL for ${derived.stackId} (compose project ${derived.composeProject}; volume kept) ...`);
  const result = spawnSync('docker', ['compose', '-p', derived.composeProject, 'stop', 'postgres'], {
    cwd: projectRoot,
    env: composeEnvForThisStack(),
    stdio: 'inherit',
    windowsHide: true,
  });
  if (result.status !== 0) throw new Error(`failed to stop PostgreSQL (exit ${result.status})`);
}

/* ---------------------------------------------------------------- start */

/**
 * D-766 乙案最小版：让**存量库**也用上本轮注入的 dev 管理员密码。
 *
 * 为什么必须补这一步：`DataSeeder` 只在 `admin@xihe.local` 不存在时按
 * `XIHE_DEV_ADMIN_PASSWORD` 建行（只建不更）——存量库还挂着某个旧随机密码，
 * 起了栈也登不上，正是这张卡要消掉的空转。这里复用**既有**入口
 * `packages/xhkit/src/reset-admin.ps1`（内部 `ResetAdmin.java` 走 UPDATE/INSERT upsert），
 * 不新写 SQL，也不碰产品代码。
 *
 * 秘密面：密码只从子进程 env（`$env:XIHE_DEV_ADMIN_PASSWORD`）读，不进命令行；
 * 日志只打非密元数据（栈/字符数/耗时），**绝不打印密码值**。
 *
 * 失败**不阻塞起栈**：四端口就绪才是 `start` 的既有契约。失败给 WARN + 显式补救命令，
 * 让操作者能修，而不是把一次 upsert 失败升级成「栈起不来」。
 */
function applyDevAdminPassword(adminPassword, { source = 'unknown', persisted = 'none' } = {}) {
  // BL-527 护栏 A：这一层只接受**字符串**密码。事故就是解析结果对象从这里漏进 env 的，
  // 所以入口再断言一次（调用方已用 devAdminPasswordFrom() 取值，这里是第二道闸）。
  const password = assertPasswordString(adminPassword, "applyDevAdminPassword(adminPassword)");
  // D-1753 ①（task-62）：upsert 的**每条结论行**都带来源元数据。原来 `source=`/`persisted=`
  // 只在 spawn 之前那一行打过，upsert 的 ok/FAILED/skipped 行看不到 ⇒ 库里到底是哪一层的值
  // 生效，401 时只能猜（2026-11-16 三方猜谜的根因是**可答性**，不是模型错误）。
  // 两个字段都来自 resolveDevAdminPassword 的返回结构（非密元数据）；**值一律不打**。
  // task-42：结论行格式化抽成 lib 纯函数 formatDevAdminUpsertLine（常驻测试钉逐字节 golden
  // + source=/persisted= 必在 + 不含值/长度），这里只决定 log/warn 通道。
  const meta = { source, persisted };
  if (!isWindows) {
    console.log(formatDevAdminUpsertLine({ outcome: 'skipped', reason: 'non-windows', ...meta }));
    return { ok: false, skipped: 'non-windows' };
  }
  const wrapper = resetAdminWrapperPath(projectRoot);
  const { args: psArgs } = buildResetAdminCommand({ wrapperPath: wrapper, stackId: derived.stackId });
  // BL-523：密码**只经 env** 传给入口（`XIHE_RESET_ADMIN_PASSWORD`，ResetAdmin 内部优先级
  // stdin > env > --password），argv 里不再出现明文 —— 进程表 / shell 历史都看不到。
  const upsertEnv = assertEnvValues(
    resetAdminEnv({ env: withoutStackTokenEnv(childEnv), password }),
    'spawn:reset-admin',
  );
  const startedAt = Date.now();
  let result = spawnSync('pwsh', psArgs, {
    cwd: projectRoot,
    env: upsertEnv,
    stdio: ['ignore', 'pipe', 'pipe'],
    encoding: 'utf8',
    windowsHide: true,
  });
  // pwsh 7 不一定装（mise 任务用 pwsh，但 DSH/裸 shell 下的宿主可能只有 5.1）：ENOENT 时退回
  // powershell.exe，命令体对两者通用（`-Command`）。
  if (result.error?.code === 'ENOENT') {
    result = spawnSync('powershell.exe', psArgs, {
      cwd: projectRoot,
      env: upsertEnv,
      stdio: ['ignore', 'pipe', 'pipe'],
      encoding: 'utf8',
      windowsHide: true,
    });
  }
  const elapsed = Date.now() - startedAt;
  if (result.status === 0 && !result.error) {
    // BL-527 护栏 A（可观测）：把 **java 自己报的 `source=` 行回显出来**。
    // 事故当时 java 的输出只在失败时摘尾，于是「库里的密码来自哪个通道」没有任何信号；
    // 现在成功也回显（该行只含来源/邮箱，**不含密码值**）。
    const javaLine = [result.stdout, result.stderr]
      .map((chunk) => String(chunk ?? ""))
      .join("\n")
      .split(/\r?\n/)
      .map((line) => line.trim())
      .find((line) => line.startsWith("[reset-admin]") && /source=/.test(line) && !line.includes("XIHE_RESET_ADMIN_PASSWORD"));
    if (javaLine) console.log(`[dev-stack] ${javaLine}`);
    console.log(formatDevAdminUpsertLine({ outcome: 'ok', stackId: derived.stackId, elapsedMs: elapsed, ...meta }));
    return { ok: true };
  }
  // exit 3 = ResetAdmin 显式报告「用户行不存在」（BL-523：不再自建 admin 行），分叉文案在 lib 纯函数里。
  console.warn(formatDevAdminUpsertLine({
    outcome: 'failed',
    exitStatus: result.status,
    errorCode: result.error?.code,
    elapsedMs: elapsed,
    ...meta,
  }));
  // 摘最后几行便于定位（密码只走 env、stdin，入口不回显；仍只摘尾部并限行数）。
  for (const chunk of [result.stdout, result.stderr]) {
    const text = String(chunk ?? '').trim();
    if (text === '') continue;
    console.warn(text.split(/\r?\n/).slice(-3).join('\n'));
  }
  return { ok: false };
}

/* ----------------------------------- dev admin single source (PLAN-0770) */

/**
 * 上一次 `start` 的 dev-admin 对齐结果（**非密**）：`status` 用它回答
 * `upsert=ok|failed|skipped|not-run`。status 自己**不做** upsert（读命令不产生副作用）。
 */
function devAdminStateFile() {
  return join(logDir, 'dev-admin-state.json');
}

function writeDevAdminState({ source, upsert, reason }) {
  const state = {
    stackId: derived.stackId,
    database: derived.database,
    source,
    upsert,
    ...(reason ? { reason } : {}),
    at: new Date().toISOString(),
  };
  try {
    writeJson(devAdminStateFile(), state);
  } catch (error) {
    console.warn(
      `[dev-stack] dev admin state: could not record (${error?.code ?? 'ERROR'}) — status will show upsert=unknown`,
    );
  }
  return state;
}

/**
 * `status` 用的 dev-admin 元数据（PLAN-0770 INV-3）。
 *
 * 三条硬约束：①**只读**（不生成、不落盘 —— 看一眼来源不该造出一份凭据）；
 * ②来源判定**复用** `describeDevAdminSource()`（单一链条，不在 status 里重排优先级）；
 * ③只输出非密元数据（身份、层级名、相对路径、布尔）。
 */
function devAdminStatus() {
  const described = describeDevAdminSource({
    checkoutRoot: projectRoot,
    env: process.env,
    relative: (absolute) => relative(projectRoot, absolute).replace(/\\/g, '/'),
  });
  const recorded = readJson(devAdminStateFile());
  return {
    user: described.user,
    // `source` = **活视图**：如果现在再起一次栈，会取哪一层（用当前 shell 的 env 求值）。
    source: described.source,
    envFile: described.envFile,
    stack: derived.stackId,
    database: derived.database,
    persistedPath: described.persistedPath,
    hasFile: described.hasFile,
    wouldGenerate: described.wouldGenerate,
    // PLAN-0770：`upsert`/`bootSource` 来自**上一次 start 落的状态文件**，与上面的活视图是
    // 两个时间基。混在一起会被读成矛盾（例：带 XIHE_DEV_ADMIN_PASSWORD 起栈后，status 的活视图
    // 显示 source=file，而这次起栈实际用的是 env）⇒ 必须分开报，并带 bootAt 判断新鲜度。
    upsert: recorded?.upsert ?? 'not-run',
    upsertAt: recorded?.at ?? null,
    upsertReason: recorded?.reason ?? null,
    bootSource: recorded?.source ?? null,
    bootAt: recorded?.at ?? null,
  };
}

function formatDevAdminStatus(info) {
  const via = info.source === 'env-file' && info.envFile ? `(${info.envFile})` : '';
  // 只在两个时间基不一致时加尾注，避免每行都挂噪音。
  const boot =
    info.bootSource && info.bootSource !== info.source
      ? ` bootSource=${info.bootSource}(上次起栈${info.bootAt ? ` ${info.bootAt}` : ''})`
      : '';
  return (
    `  dev-admin user=${info.user} source=${info.source}${via} stack=${info.stack} db=${info.database} `
    + `hasFile=${info.hasFile} persisted=${info.persistedPath ?? 'none'} upsert=${info.upsert}`
    + (info.upsertReason ? `(${info.upsertReason})` : '')
    + boot
  );
}

async function start() {
  stackInstanceId = resolveStackInstanceId({ projectRoot, stackId: derived.stackId });
  ensureStackSecrets();
  childEnv = Object.freeze(withoutStackTokenEnv(makeChildEnv({
    stackId: derived.stackId,
    env: process.env,
    extra: {
      ...buildCommitEnv(stackBuildCommit),
      XIHE_INSTANCE_ID: stackInstanceId,
    },
  })));
  // A User-level CARGO_TARGET_DIR (common on this workstation) outranks the per-stack
  // derivation in `stack-run`, so two live stacks compile into one executable. A fresh
  // review stack must not share that directory: override it for this lane only, loudly.
  if (args.freshReview) {
    const perStackCargo = cargoTargetForStack({
      stackId: derived.stackId,
      projectRoot,
      env: { ...process.env, CARGO_TARGET_DIR: '' },
    });
    const ambientCargo = typeof process.env.CARGO_TARGET_DIR === 'string'
      ? process.env.CARGO_TARGET_DIR.trim()
      : '';
    if (perStackCargo && ambientCargo !== '' && resolve(ambientCargo) !== resolve(perStackCargo)) {
      childEnv = Object.freeze({ ...childEnv, CARGO_TARGET_DIR: perStackCargo });
      assertEnvValues(childEnv, 'childEnv+freshReviewCargoTarget');
      console.warn(
        `[dev-stack] --fresh-review: ambient CARGO_TARGET_DIR=${ambientCargo} is shared;`
          + ` using per-stack ${perStackCargo} so this stack cannot overwrite another stack's runtime exe`,
      );
    }
  } else if (derived.index !== 1) {
    const launch = cargoTargetForStackLaunch({
      stackId: derived.stackId,
      projectRoot,
      env: process.env,
    });
    if (launch.override) {
      childEnv = Object.freeze({ ...childEnv, CARGO_TARGET_DIR: launch.override.target });
      assertEnvValues(childEnv, 'childEnv+perStackCargoTarget');
      console.warn(
        `[dev-stack] ambient CARGO_TARGET_DIR=${launch.override.ambient} is the shared cargo root;`
          + ` using per-stack ${launch.override.target} so this stack cannot overwrite another stack's runtime exe`,
      );
    }
  }
  mkdirSync(logDir, { recursive: true });
  console.log(
    `[dev-stack] ${args.action} ${derived.stackId} cwd=${projectRoot} ports ui=${ports.ui} cp=${ports.cp} agent=${ports.agent} runtime=${ports.runtime} pg=${ports.postgres}`,
  );
  if (derived.databaseSource === 'env') {
    console.log(`[dev-stack] database override ${PG_DATABASE_ENV}=${derived.database} (stack ${derived.stackId} default would be xihe_${derived.index})`);
  }
  console.log(`[dev-stack] logs: ${logDir}`);
  console.log(`[dev-stack] XIHE_INSTANCE_ID=${stackInstanceId}`);
  // 卡面要求 3：起栈前只读扫一次历史栈，有 stale 就提示处置命令，但**不阻塞**启动。
  warnStaleBeforeStart();
console.log(`[dev-stack] ${'XIHE_BUILD_COMMIT'}=${stackBuildCommit.value === '' ? '(空串)' : stackBuildCommit.value} — ${describeBuildCommit(stackBuildCommit)}（注入 cp/agent/runtime 三个子进程；env-first，项目侧只读 env；verdict=${stackCpBuildAtStart.verdict} ⇒ ${stackBuildCommit.status === 'ok' ? '不重建，注入的 sha 即将要运行的构建' : '本次可能重建，故不注入旧 sha（task-61 宁缺勿假）'}）`);
if (cpNoRebuild.active) console.log(`[dev-stack] WARN ${describeCpNoRebuild(cpNoRebuild)}`);
  // D-766 乙案最小版：起栈前把**确定性**的 dev 管理员密码注入子进程环境（CP 的
  // DataSeeder 读 `XIHE_DEV_ADMIN_PASSWORD`），存量库的更新由 waitReady 之后的
  // reset-admin upsert 补上（见 applyDevAdminPassword）。0 产品面改动。
  // 日志只打来源/字符数/落盘路径 —— **绝不打印密码值**。
  //
  // D-770 / W-22 verify：解析或落盘失败发生在 spawn **之前**，原来会直接打断起栈（与文档承诺的
  // 「密码链路失败不阻塞起栈」不一致）。这里降级为 WARN + 跳过注入，`start` 继续走。
  const devAdmin = resolveDevAdminPasswordSafe({ projectRoot });
  // BL-527：这里**必须取 `.password` 字符串**。事故版本写的是 `devAdmin.ok ? devAdmin : null`，
  // 于是「解析结果对象」被塞进 `XIHE_RESET_ADMIN_PASSWORD`，Node 强转成 `"[object Object]"`
  // （15 字符，绕过 ResetAdmin 的 <12 位告警）写进库 ⇒ 任何真实密码登录都 401。
  // `devAdminPasswordFrom()` 只返回 string|null，拿不到就跳过 upsert（绝不传对象）。
  const devAdminPassword = devAdminPasswordFrom(devAdmin);
  if (devAdmin.ok) {
    // 冻结对象不能原地赋值：改走「复制 → 断言 → 替换」，仍然是单一出口。
    // task-172 (D-1532 ④): 车道显式 opt-in —— 空库起栈时由 DataSeeder 建出 admin@xihe.local。
    // 产品默认仍是「不 seed」（application.properties 的 ${XIHE_SEED_ADMIN:false}，全新安装走 /onboarding），
    // 所以开关由车道给，不由产品给。运维自己导出的 XIHE_SEED_ADMIN 优先。
    childEnv = Object.freeze({
      ...childEnv,
      XIHE_DEV_ADMIN_PASSWORD: devAdmin.password,
      ...(childEnv.XIHE_SEED_ADMIN === undefined ? { XIHE_SEED_ADMIN: 'true' } : {}),
    });
    assertEnvValues(childEnv, 'childEnv+devAdminPassword');
    console.log(formatDevAdminPassword(devAdmin));
  } else {
    console.warn(
      `[dev-stack] dev admin password: unavailable (${devAdmin.reason}) — continuing WITHOUT injection; `
        + 'run `mise run reset-admin` if you need to log in to this stack.',
    );
  }
  // task-172 约束 3：日志要能看出「这套栈的管理员从哪来」。开关关时 CP 会打
  // `Skipped the seeded admin: cp.bootstrap.seed-admin=false …`；这里再打一行，免得
  // 「谁也没权限登录」变成一次静默失败（ResetAdmin 是 UPDATE-only，没有兜底）。
  console.log(
    `[dev-stack] ${'XIHE_SEED_ADMIN'}=${childEnv.XIHE_SEED_ADMIN === undefined ? '(未设置 ⇒ CP 不建号)' : childEnv.XIHE_SEED_ADMIN}`
      + ' — 空库启动时 DataSeeder 按此建 admin@xihe.local（产品默认 false，车道默认 true）',
  );
  const cargoTarget = cargoTargetForStack({ stackId: derived.stackId, projectRoot, env: childEnv });
  console.log(
    `[dev-stack] cargo target: ${cargoTarget ? `${cargoTarget} (per-stack)` : 'default .cargo/config.toml target (shared warm cache)'}`,
  );

  if (args.freshReview) await assertFreshReviewStackIdle();
  const pg = await ensurePg();
  // task-1385：reset 必须在「PG 已就绪」之后、任何服务 spawn 之前；这样 drop 完的 schema
  // 由本次 CP 启动的 Flyway 一次性迁移，不会和正在启动的 CP 抢同一套表。
  const resetDb = args.resetDb ? await resetStackDatabase() : null;
  // 必须在 reset 之后、spawn 之前：旧 dataRoot 里的 `.first-run-seed-status.properties`
  // 会让新 DB 的 seed 误以为六个 group 都已 terminal（本次事故的根因）。
  const freshQuarantine = args.freshReview ? quarantineFreshReviewDataRoot() : null;
  const previous = readJson(pidFile) ?? {};
  const record = {
    stackId: derived.stackId,
    projectRoot,
    startedAt: previous.startedAt ?? new Date().toISOString(),
    pgStarted: pg.started || Boolean(previous.pgStarted),
    services: {},
  };

  // task-75：**spawn 之前**先认领（phase=starting），`waitReady` 通过后再翻成 started。
  // 这一段窗口（实测可达 40 s）里端口从 0 逐步涨到 4，期间没有任何租约 ⇒ 10 分钟层只能
  // 按「无主半起」报 P1。租约语义是「有人认领了这个栈」，认领时刻本就在进程之前。
  const claimed = claimStarting({ record });
  console.log(`[dev-stack] lease: phase=starting claimed before spawn (${claimed.path})`);

  // task-21: 每个本次 spawn 的服务记一份「launcher 身份」——pid 判死活，exitPath 读退出码，
  // 两份日志用于判定 fail-fast 契约。只对**本次起的**服务登记：复用已在跑的服务没有 launcher 可判。
  const launchers = {};
  // task-30: 端口事实只采一次，供「这个端口上的进程是不是我们自己的」判定复用。
  const reuseFacts = listenFacts();
  for (const service of SERVICES) {
    const prior = previous.services?.[service];
    // task-30: 复用判断认 **launcher 身份**（记录里的 launcherPid，旧记录退回 pid），不再单看 `pid`
    // 是不是 wrapper —— acquire 写进记录的是 listener，那样判必然失配并触发整栈重启。
    const own = prior ? resolveOwnLauncher(service, prior, reuseFacts) : null;
    if (own) {
      record.services[service] = makeRecordEntry({
        launcherPid: own.launcher,
        listenerPid: own.listener,
        port: ports[service],
        startedAt: prior.startedAt,
      });
      const recovered = own.via === 'ancestor-of-listener' ? ', identity recovered from the port listener' : '';
      console.log(
        `[dev-stack] ${service} already running (launcher ${own.launcher}`
          + `${own.listener ? `, listener ${own.listener}` : ''}${recovered})`,
      );
      continue;
    }
    if (await isPortListening(ports[service])) {
      // PLAN-0656 R3: a leftover process of THIS stack (e.g. the runtime orphaned by a
      // crashed stop) is cleaned here instead of failing the whole start; foreign
      // occupants are only reported, so the original error below still surfaces.
      //
      // task-30 反例实测发现：这里以前是**全栈扫**（不传 services），于是「agent 端口被外人占着」
      // 会把 cp/runtime/ui 三个**健康兄弟**也按画像杀掉 —— 拒绝路径带连坐。`classifyListener`
      // 本来就支持按服务收窄（lib 注释：healthy siblings 不是这个 guard 的事），这里传 [service]。
      sweepOrphanProcesses({ derived, reason: 'start', services: [service] });
      if (!(await waitForPortFree(ports[service]))) {
        throw new Error(
          `${service}: port ${ports[service]} is already in use by another process; stop it or use a different --stack`,
        );
      }
      console.log(`[dev-stack] ${service} port ${ports[service]} freed by the orphan sweep; continuing`);
    }
    const outPath = join(logDir, `${service}.out.log`);
    const errPath = join(logDir, `${service}.err.log`);
    const exitPath = join(logDir, `${service}.launcher-exit.txt`);
    const pid = await spawnDetached(service, outPath, errPath, exitPath);
    if (!pid) throw new Error(`${service}: launcher failed; see ${outPath} / ${errPath}`);
    launchers[service] = { pid, exitPath, outPath, errPath };
    record.services[service] = makeRecordEntry({ launcherPid: pid, port: ports[service] });
    writeJson(pidFile, record);
    console.log(`[dev-stack] started ${service} (pid ${pid}) port=${ports[service]} log=${outPath}`);
  }
  writeJson(pidFile, record);
  console.log(`[dev-stack] pid file: ${pidFile}`);
  console.log(`[dev-stack] note: CP compiles on boot (~60-120s); Runtime uses the cargo cache; waiting for readiness ...`);

  const readyWaitBegan = Date.now();
  const { ready, state, failure } = await waitReady(args.timeout, SERVICES, launchers);
  const readyWaitSeconds = Math.round((Date.now() - readyWaitBegan) / 1000);
  // task-1385：`--reset-db` 的收口自证 —— 只有「迁移后不再出现 mismatch」才算真的修好；
  // 没起来时不做这项判定（失败分类已经给出了原因与出口）。
  let resetDbVerify = null;
  if (resetDb && ready) {
    const cpTail = readLogTail(join(logDir, 'cp.out.log'), STALE_DB_SCAN_BYTES);
    const mismatch = findChecksumMismatches(cpTail);
    if (mismatch.versions.length) {
      console.error(
        `[dev-stack] --reset-db: Flyway still reports checksum mismatch for ${mismatch.versions.join(', ')};`
          + ` see ${join(logDir, 'cp.out.log')}`,
      );
      process.exitCode = 2;
      resetDbVerify = { ok: false, mismatches: mismatch.versions };
    } else {
      const applied = cpTail.match(/Successfully applied (\d+) migration/u);
      resetDbVerify = { ok: true, applied: applied ? Number(applied[1]) : 0 };
      console.log(
        `[dev-stack] --reset-db: Flyway migrate OK (${applied ? `applied ${applied[1]} migration(s)` : 'schema already up to date'})`,
      );
    }
  }
  // PLAN-0694 P0: 起栈后写租约——记录「谁、在哪、哪些 pid、CP 什么版本」的**声明**。
  // 写完不做自证；能不能算健康由 `status` 拿独立事实逐字段核对（核对不上就是 stale）。
  // task-75：这一步同时把 phase 从 starting 翻成 started —— **翻转点就在 waitReady 之后**，
  // 此后 `services<4` 不再被当成「过渡中」，回归真故障口径。
  const written = writeLease({ record, phase: 'started' });
  console.log(`[dev-stack] lease: ${written.path}`);
  // D-766 乙案最小版：CP 起来（DB 已迁移、admin 行可能已存在）之后再做 upsert ——
  // 存量库靠这一步拿到本轮注入的密码（DataSeeder 只建不更）。租约先翻 started，
  // 不让这一段 java 耗时把「phase=starting」窗口拉长。
  //
  // PLAN-0770 M2：对齐本身已在做（`ResetAdmin.java:139-146` 是纯 UPDATE，天然幂等）；
  // 这里补的是**结果可观测** —— 三种跳过原因与成败都落 state 文件，`status` 直接读，
  // 不再需要翻起栈日志才知道「上次对齐到底做没做」。
  const devAdminSource = devAdmin.ok ? devAdmin.source : 'unavailable';
  // D-1753 ①：解析失败时没有 persisted 字段 ⇒ 报 none（不是「不知道」，而是本轮确实没落盘）。
  const devAdminPersisted = devAdmin.ok ? devAdmin.persisted : 'none';
  const devAdminMeta = { source: devAdminSource, persisted: devAdminPersisted };
  let devAdminUpsert;
  if (!devAdminPassword) {
    console.log(formatDevAdminUpsertLine({ outcome: 'skipped', reason: 'no-password', ...devAdminMeta }));
    devAdminUpsert = { upsert: 'skipped', reason: 'no-password' };
  } else if (!ready) {
    console.log(formatDevAdminUpsertLine({ outcome: 'skipped', reason: 'stack-not-ready', ...devAdminMeta }));
    devAdminUpsert = { upsert: 'skipped', reason: 'stack-not-ready' };
  } else {
    const applied = applyDevAdminPassword(devAdminPassword, devAdminMeta);
    devAdminUpsert = applied.ok
      ? { upsert: 'ok' }
      : { upsert: 'failed', reason: applied.skipped ?? 'upsert-failed' };
  }
  writeDevAdminState({ source: devAdminSource, ...devAdminUpsert });
  // 默认数据是「全新栈」的一部分：必须等 seed 的 DB 行真的出现，不能只看端口 200。
  const freshReview = args.freshReview && ready
    ? await verifyFreshReviewSeed({ timeoutMs: Math.min(Math.max(args.timeout, 120), 240) * 1000 })
    : null;
  if (args.freshReview && !ready) {
    console.error('[dev-stack] --fresh-review: services are not ready; default-data verification skipped');
    process.exitCode = 2;
  } else if (freshReview && !freshReview.ok) {
    console.error(`[dev-stack] --fresh-review: default data verification FAILED: ${freshReview.reasons.join(' | ')}`);
    process.exitCode = 2;
  } else if (freshReview?.ok) {
    console.log(
      `[dev-stack] --fresh-review: default data verified (agents=${freshReview.counts?.seededAgents}`
        + ` skills=${freshReview.counts?.seededSkills} connections=${freshReview.counts?.providerConnections}`
        + ` workspaces=${freshReview.counts?.workspaces} workspaceAgents=${freshReview.counts?.workspaceAgents})`,
    );
  }
  const rows = SERVICES.map((service) => ({
    service,
    port: ports[service],
    pid: launcherPidOf(record.services[service]),
    listenerPid: listenerPidOf(record.services[service]),
    listening: state[service]?.listening ?? false,
    httpStatus: state[service]?.status ?? null,
    ready: state[service]?.ready ?? false,
  }));

  if (args.json) {
    console.log(
      JSON.stringify(
        {
          action: 'start',
          stackId: derived.stackId,
          projectRoot,
          pg,
          ready,
          // task-21: 失败必须带「分类 + launcher 退出码」，否则调用方只有 ready=false 可用，
          // 真原因（应用拒绝启动 / 编译慢 / 进程自己退了）全被抹平成同一个形状。
          failure,
          resetDb: resetDb ? { ...resetDb, verify: resetDbVerify } : null,
          freshReview: args.freshReview
            ? {
                quarantine: freshQuarantine,
                verification: freshReview,
                devAdmin: { user: 'admin@xihe.local', source: devAdminSource, persistedPath: devAdminPersisted },
              }
            : null,
          staleDbRemedies: failure?.reason === 'stale-db'
            ? staleDbReport({
                stackId: derived.stackId,
                database: derived.database,
                versions: failure.staleDb?.versions ?? [],
                composeProject: derived.composeProject,
                nextStack: nextStackSuggestion(),
              })
            : null,
          services: rows,
          logDir,
          leasePath: written.path,
          lease: {
            path: written.path,
            instanceId,
            cpVersion: written.lease.cpVersion,
            pids: written.lease.pids,
            startedAt: written.lease.startedAt,
          },
        },
        null,
        2,
      ),
    );
  } else {
    for (const row of rows) {
      console.log(
        `  ${row.service.padEnd(8)} pid=${String(row.pid ?? '-').padEnd(7)} port=${String(row.port).padEnd(6)} ` +
          `listen=${row.listening} http=${row.httpStatus ?? '-'} ready=${row.ready}`,
      );
    }
    // task-21：早退 ≠ 超时。launcher 已经死了还说 "not ready within Ns" 会把真原因又藏回超时口径里。
    const earlyExit = !ready && failure && failure.reason !== 'readiness-timeout';
    console.log(
      `[dev-stack] ${
        ready
          ? 'all four services are ready'
          : earlyExit
            ? `failed after ${readyWaitSeconds}s (${failure.reason}), not a timeout`
            : `not ready within ${args.timeout}s`
      }`,
    );
  }
  if (!ready) {
    // task-21：把分类、退出码、具体日志文件一次说清；`status` 之后还能从 pid 记录里复读。
    const described = describeStartFailure(failure);
    console.error(`[dev-stack] start FAILED (${failure?.reason ?? 'unknown'}): ${described}`);
    if (failure?.reason === 'stale-db') {
      // task-1385：不要只丢原始堆栈。三选一必须是**可直接执行**的文本（库名/栈号已填）。
      let container = '<postgres-container>';
      try {
        container = resolvePostgresContainer();
      } catch {
        /* 容器解析失败时保留占位符，报告里会给出查找命令 */
      }
      for (const line of staleDbReport({
        stackId: derived.stackId,
        database: derived.database,
        versions: failure.staleDb?.versions ?? [],
        container,
        nextStack: nextStackSuggestion(),
        composeProject: derived.composeProject,
      })) {
        console.error(`[dev-stack] ${line}`);
      }
    }
    if (failure?.logs) {
      console.error(`[dev-stack]   log: ${failure.logs.out}`);
      console.error(`[dev-stack]   log: ${failure.logs.err}`);
    } else {
      console.error(`[dev-stack]   logs: ${logDir}/*.err.log`);
    }
    record.startFailure = { ...failure, at: new Date().toISOString() };
    writeJson(pidFile, record);
    process.exitCode = 2;
  } else if (record.startFailure) {
    // 起来了就清掉上一轮的失败痕迹，避免 `status` 读到过期的死因。
    delete record.startFailure;
    writeJson(pidFile, record);
  }
}

/* --------------------------------------------------------------- status */

async function status() {
  const record = readJson(pidFile);
  const rows = [];
  for (const service of SERVICES) {
    const saved = record?.services?.[service];
    const probe = await probeService(service);
    rows.push({
      service,
      port: ports[service],
      // task-30：`pid` 仍是 launcher（旧读者不受影响），listener 单列；alive 两个身份任一在跑即为真。
      pid: launcherPidOf(saved),
      launcherPid: launcherPidOf(saved),
      listenerPid: listenerPidOf(saved),
      alive: recordAlive(saved, processAlive),
      listening: probe.listening,
      httpStatus: probe.status,
      ready: probe.ready,
    });
  }
  const pgListening = await isPortListening(ports.postgres);
  const factsOk = rows.every((row) => row.alive && row.listening) && pgListening;
  // task-76: 记录里写着、但进程已经不在的服务。status 必须点名到服务/pid，
  // 否则「租约在但进程死了」只能读成笼统的 "stack is not fully up"（无法归因）。
  const deadServices = deadRecordedServices({ record, services: SERVICES, isAlive: processAlive });
  // PLAN-0694 P0: 租约不许「回显即通过」—— 每个字段都拿独立事实核一遍，核不上就写进 mismatch。
  let lease = leaseState();
  // task-586：续租准入用**独立事实**（端口在听 + HTTP 就绪 + PG 在），**不看记录里的 pid** ——
  // 记录里的 pid 正是 incarnation-stale 要报的东西；把两者混在一起，「记录过期」就会把心跳一起冻住，
  // 那是自锁的另一半（旧代码在这里用 factsOk，而 factsOk 由 pid 记录推出 ⇒ 重启后永远续不上）。
  const liveFactsOk = rows.every((row) => row.listening && row.ready) && pgListening;
  const leaseRenewed = refreshHeartbeat(lease, { factsOk: liveFactsOk });
  // 续租后重读一次：否则同一屏里「已刷新」与「心跳=旧值 / state=cold」自相矛盾。
  if (leaseRenewed) lease = leaseState();
  // `healthy` 的必要条件：事实（进程活 + 端口听 + PG 在）+ 全部租约字段核对通过。
  const ok = factsOk && lease.checks.allOk;
  const cpBuild = cpBuildFor(projectRoot);
  const uiBuild = uiBuildFor(projectRoot);
  // G12（task-154）：`buildCommit` 是**注入口径**（下一次 start 会塞给三个子进程的值），
  // 与 `cpBuild.runningCommit`（已经跑着的 classes 的戳）并列展示 —— 两者都来自同一次
  // `readBuildInfo`，不同的是「将要注入」与「正在运行」。unknown 时必须带 reason（缺失/解析失败/非法）。
  const buildCommit = resolveBuildCommit({ targetDir: cpBuild.targetDir });
  // PLAN-0770 INV-3：一条命令回答「当前这套栈的 dev 管理员凭据取自哪一层、上次对齐结果」。
  const devAdmin = devAdminStatus();
  if (args.json) {
    console.log(
      JSON.stringify(
        {
          action: 'status',
          stackId: derived.stackId,
          projectRoot,
          pidFile,
          pidFileExists: existsSync(pidFile),
          pg: { port: ports.postgres, listening: pgListening },
          cpBuild,
          uiBuild,
          buildCommit,
          // PLAN-0770：`{user, source, envFile, stack, database, persistedPath, hasFile, upsert}`。
          // 契约：**不含密码值、不含长度、不含 hash/前后缀**（D4 值零外泄）。
          devAdmin,
          services: rows,
          factsOk,
          deadServices,
          // task-21: 上一次 start 的死因（分类 + launcher 退出码），没失败过就是 null。
          startFailure: record?.startFailure ?? null,
          verdict: lease.verdict.verdict,
          reasons: lease.verdict.reasons,
          leaseRenewed,
          lease: leaseSummary(lease),
          ok,
        },
        null,
        2,
      ),
    );
  } else {
    console.log(`[dev-stack] status ${derived.stackId} cwd=${projectRoot}`);
    for (const row of rows) {
      console.log(
        `  ${row.service.padEnd(8)} pid=${String(row.pid ?? '-').padEnd(7)} alive=${row.alive} ` +
          `port=${String(row.port).padEnd(6)} listen=${row.listening} http=${row.httpStatus ?? '-'} ready=${row.ready}`
          // task-30：listener 与 launcher 不同才显示，避免四行都挂一串等值噪音。
          + (row.listenerPid && row.listenerPid !== row.pid ? ` listener=${row.listenerPid}` : ''),
      );
    }
    console.log(`  cpBuild  ${formatCpBuild(cpBuild)}`);
    console.log(`  uiBuild  ${formatUiBuild(uiBuild)}`);
    console.log(`  buildCommit ${describeBuildCommit(buildCommit)}  (注入口径：下一次 start 注入 XIHE_BUILD_COMMIT)`);
    console.log(`  PostgreSQL port ${ports.postgres} listen=${pgListening}`);
    console.log(formatDevAdminStatus(devAdmin));
    printLease(lease);
    if (leaseRenewed) console.log('  (心跳已刷新：本次核对全绿)');
    // task-76: 「租约还在、记录也还在，但进程已死」要说清楚是哪几个，
    // 不能和「端口缺」「租约不成立」混成同一句 not fully up。
    if (!factsOk && deadServices.length > 0) {
      console.log(
        `[dev-stack] lease exists but process(es) are dead: ${deadServices.map((entry) => `${entry.service}(pid ${entry.pid})`).join(', ')}`
          + ' — 租约与 pid 记录都还在，但监听进程已退出；确认后单服务重启（mise run dev:<svc>）或 stop 收尾',
      );
    } else if (!factsOk && !existsSync(pidFile) && lease.lease !== null) {
      console.log(
        `[dev-stack] lease exists but there is no pid record (${pidFile}): task-76 之前的认领只写了租约；`
          + '重跑一次 `dev-stack acquire --stack N` 即补齐',
      );
    }
    // task-21: 上一次 start 为什么没起来（**分类 + launcher 退出码**）。没有这一行，读的人只能从
    // 「端口没起」倒推，而这正是 600s 空等掩盖真相的同一类病。
    if (!ok && record?.startFailure) {
      console.log(
        `[dev-stack] last start FAILED (${record.startFailure.reason}): ${describeStartFailure(record.startFailure)}`,
      );
    }
    console.log(
      `[dev-stack] ${ok ? 'stack is up and every lease field verifies' : factsOk ? 'stack is up but the lease does not verify' : 'stack is not fully up'}`,
    );
  }
  if (!ok) process.exitCode = 1;
}

/* ------------------------------------------------------- status --all (R4) */

/**
 * PLAN-0656 R4: dual-stack observability. Read-only overview of every registered
 * stack that has a pid file OR any listening port (idle slots are skipped), with
 * per-service port/health, the PG database/compose project, and the cargo target
 * each stack builds into (per-stack for non-default stacks, shared default for
 * stack-1). This checkout's perspective: pid files are read from this projectRoot's
 * stack log dirs.
 */
async function statusAll() {
  const stacks = [];
  /* task-1343：同一份分级判定（`stackActivityFacts` 纯函数），数据源与 `gc --stacks` 完全一致
   * —— 一次 `docker ps` + 一次 `docker inspect`，不逐栈重复探测。 */
  const allDocker = listPgContainers();
  const allActivity = allDocker.ok
    ? containerActivity(allDocker.containers.map((entry) => entry.name))
    : { ok: false, error: allDocker.error, byName: {} };
  const idleNow = Date.now();
  // One CP build per checkout in the current layout (BL-253: stacks share the classes dir), so
  // the overview prints it once and every live stack repeats it in its own row.
  const cpBuild = cpBuildFor(projectRoot);
  for (const stackId of STACK_IDS) {
    let d;
    try {
      d = applyDatabaseOverride(
        deriveStack(stackId),
        stackId === derived.stackId ? process.env : {},
      );
    } catch {
      continue;
    }
    const p = d.ports;
    const stackPidFile = join(resolve(projectRoot, d.logDir), 'dev-stack-pids.json');
    const record = readJson(stackPidFile);
    const services = [];
    for (const service of SERVICES) {
      const probe = await probeService(service, d, p);
      const saved = record?.services?.[service];
      services.push({
        service,
        port: p[service],
        // task-30：与 `status` 同口径 —— pid=launcher，listener 单列，alive 两个身份任一在跑即为真。
        pid: launcherPidOf(saved),
        listenerPid: listenerPidOf(saved),
        alive: recordAlive(saved, processAlive),
        listening: probe.listening,
        httpStatus: probe.status,
        ready: probe.ready,
      });
    }
    const pgListening = await isPortListening(p.postgres);
    const leaseFilePath = leasePath(projectRoot, d.stackId);
    if (
      !existsSync(stackPidFile)
      && !existsSync(leaseFilePath)
      && !pgListening
      && services.every((row) => !row.listening)
    ) {
      continue;
    }
    const cargoTarget = cargoTargetForStack({ stackId: d.stackId, projectRoot, env: process.env });
    const stackCpBuild = cpBuildFor(projectRoot, d.stackId);
    const stackUiBuild = uiBuildFor(projectRoot, d.stackId);
    const stackCommit = resolveBuildCommit({ targetDir: stackCpBuild.targetDir });
    // PLAN-0694 P0: 同一套核对链路，逐栈判定；`ok` 不再只看「端口在听」。
    const lease = leaseState({ d, p, cpVersion: stackCpBuild.runningCommit ?? null });
    const factsOk = services.every((row) => row.listening) && pgListening;
    /* 分级四字段：与 `gc --stacks` 同一个纯函数 + 同一批数据源（租约心跳 / 目录 mtime /
     * 本栈容器 StartedAt·FinishedAt / 本栈在线监听者启动时刻）。取不到 ⇒ unknown，不当作旧。 */
    const activityStamps = [];
    const { lease: leaseObj } = readLease(leaseFilePath);
    if (Number.isFinite(Date.parse(leaseObj?.heartbeatAt ?? ''))) {
      activityStamps.push({ source: 'lease-heartbeat', ms: Date.parse(leaseObj.heartbeatAt) });
    }
    const pidFileMs = newestMtimeMs(stackPidFile);
    if (Number.isFinite(pidFileMs)) activityStamps.push({ source: 'pid-file-mtime', ms: pidFileMs });
    const stackDirMs = newestMtimeMs(resolve(projectRoot, `.xihe-stacks/${d.index}`));
    if (Number.isFinite(stackDirMs)) activityStamps.push({ source: 'stack-dir-mtime', ms: stackDirMs });
    const stackContainers = allDocker.ok
      ? allDocker.containers.filter((entry) => entry.name.startsWith(`${d.composeProject}-`))
      : [];
    for (const container of stackContainers) {
      const ms = allActivity.byName[container.name]?.lastMs ?? null;
      if (Number.isFinite(ms)) activityStamps.push({ source: `container:${container.name}`, ms });
    }
    for (const row of services) {
      if (!row.listening) continue;
      const startedMs = Date.parse(row.startedAt ?? '');
      if (Number.isFinite(startedMs)) activityStamps.push({ source: `listener:${row.port}`, ms: startedMs });
    }
    const activity = stackActivityFacts({
      now: idleNow,
      stamps: activityStamps,
      listeners: services.filter((row) => row.listening),
      containers: stackContainers,
      claim: (leaseObj && [leaseObj.who, leaseObj.owner, leaseObj.claimedBy]
        .find((value) => typeof value === 'string' && value.trim() !== '')) ?? null,
      reservation: [d.composeProject, ...stackContainers.map((entry) => entry.name)].find((name) => isReservedName(name)) ?? null,
      hasTrace: existsSync(stackPidFile) || existsSync(leaseFilePath),
      protectedSlot: JANITOR_PROTECTED_STACKS.has(d.stackId),
    });
    stacks.push({
      stackId: d.stackId,
      pidFile: stackPidFile,
      pidFileExists: existsSync(stackPidFile),
      // task-1343 四字段（契约：monitor 与 W3 直接读，不要改名）
      lastActivityAt: activity.lastActivityAt,
      idleMinutes: activity.idleMinutes,
      hasRunningProcess: activity.hasRunningProcess,
      reclaimable: activity.reclaimable,
      activityTier: activity.tier,
      activitySkipReason: activity.skipReason,
      cargoTargetDir: cargoTarget ?? null,
      cpBuild: stackCpBuild,
      uiBuild: stackUiBuild,
      buildCommit: stackCommit,
      pg: { port: p.postgres, listening: pgListening, database: d.database, composeProject: d.composeProject },
      services,
      verdict: lease.verdict.verdict,
      reasons: lease.verdict.reasons,
      factsOk,
      lease: leaseSummary(lease),
      ok: factsOk && lease.checks.allOk,
    });
  }
  if (args.json) {
    console.log(JSON.stringify({ action: 'status-all', projectRoot, cpBuild, stacks }, null, 2));
    if (stacks.some((stack) => !stack.ok)) process.exitCode = 1;
    return;
  }
  console.log(`[dev-stack] status --all cwd=${projectRoot}`);
  console.log(`  cpBuild  ${formatCpBuild(cpBuild)}`);
  if (stacks.length === 0) console.log('  (no stack has a pid file or a listening port)');
  for (const stack of stacks) {
    console.log(
      `  ${stack.stackId} ok=${stack.ok} verdict=${stack.verdict ?? '-'} db=${stack.pg.database} compose=${stack.pg.composeProject}` +
        ` cargoTarget=${stack.cargoTargetDir ?? '(default .cargo/config.toml)'}`,
    );
    for (const row of stack.services) {
      console.log(
        `    ${row.service.padEnd(8)} port=${String(row.port).padEnd(6)} listen=${row.listening} ` +
          `http=${row.httpStatus ?? '-'} ready=${row.ready} pid=${row.pid ?? '-'}${row.alive ? '' : row.pid ? ' (record dead)' : ''}`,
      );
    }
    console.log(`    cpBuild  ${formatCpBuild(stack.cpBuild)}`);
    console.log(`    uiBuild  ${formatUiBuild(stack.uiBuild)}`);
    console.log(`    buildCommit ${describeBuildCommit(stack.buildCommit)}  (注入口径)`);
    console.log(`    PostgreSQL port ${stack.pg.port} listen=${stack.pg.listening}`);
    console.log(`    verdict  ${stack.verdict ?? '-'} (${stack.reasons.join(' ')})` +
      ` leaseExists=${stack.lease.exists} state=${stack.lease.state ?? '-'} mismatch=${stack.lease.mismatch.length}` +
      ` unverifiable=${stack.lease.unverifiable.length}`);
    const cold = coldLeaseHint({ leaseState: stack.lease.state, ageMs: stack.lease.ageMs });
    if (cold) console.log(`      ${cold}`);
    for (const entry of stack.lease.mismatch) {
      console.log(`      ${entry.code} ${entry.field} expected=${JSON.stringify(entry.expected)} actual=${JSON.stringify(entry.actual)}`);
    }
  }
  if (stacks.some((stack) => !stack.ok)) process.exitCode = 1;
}

/* ----------------------------------------------------------------- stop */

async function stop() {
  // task-75：**kill 之前**先声明「本实例正在停这个栈」（phase=stopping）。
  // 停栈时端口是 4→0 递减的，10 分钟层若恰好在中间采样，看到的就是「有租约、端口 2/4」——
  // 这正是「服务启动后死了」的形状。相位让「这叫停栈、不叫故障」有据可依；
  // 停栈失败留下的 stopping 租约随心跳过期自动失效（见 isTransitionLease），不会变成长期免报牌。
  if (setLeasePhase({ projectRoot, stackId: derived.stackId, phase: 'stopping' }).updated) {
    console.log('[dev-stack] lease: phase=stopping (declared before kill)');
  }
  const record = readJson(pidFile);
  if (!record) {
    console.log(`[dev-stack] no pid file at ${pidFile}; nothing recorded for this stack`);
  } else {
    for (const service of SERVICES) {
      const saved = record.services?.[service];
      const recorded = launcherPidOf(saved);
      const recordedListener = listenerPidOf(saved);
      if (recorded === null && recordedListener === null) continue;
      if (!recordAlive(saved, processAlive)) {
        console.log(`[dev-stack] ${service} pid ${recorded ?? recordedListener} not running`);
        continue;
      }
      // task-30：先解析身份（记录里的 launcher，或从端口监听者往上找 wrapper）。旧记录只写 listener，
      // 以前会走 "does not look like our wrapper; skipping kill" 而跳过 —— 现在能收掉整棵树。
      const own = resolveOwnLauncher(service, saved);
      const targetPid = own?.launcher ?? recorded ?? recordedListener;
      if (!own && !looksLikeOurWrapper(targetPid)) {
        console.error(`[dev-stack] WARN: pid ${targetPid} (${service}) does not look like our wrapper; skipping kill`);
        continue;
      }
      if (isWindows) {
        spawnSync('taskkill', ['/PID', String(targetPid), '/T', '/F'], { stdio: 'inherit', windowsHide: true });
      } else {
        try {
          process.kill(-targetPid, 'SIGTERM');
        } catch {
          try {
            process.kill(targetPid, 'SIGTERM');
          } catch {
            /* already gone */
          }
        }
      }
      console.log(`[dev-stack] stopped ${service} (pid ${targetPid}, tree${own?.via === 'ancestor-of-listener' ? ', launcher resolved from listener' : ''})`);
    }
  }

  // PLAN-0656 R3: after the recorded trees are down, sweep listeners that the pid file
  // never knew (crashed stop / restart leftovers). Runs even when no pid file exists —
  // that is exactly the orphan scenario that blocked the next start.
  sweepOrphanProcesses({ derived, reason: 'stop' });

  const deadline = Date.now() + 15000;
  let remaining = SERVICES.filter((service) => ports[service]);
  while (Date.now() < deadline) {
    remaining = [];
    for (const service of SERVICES) if (await isPortListening(ports[service])) remaining.push(service);
    if (remaining.length === 0) break;
    await sleep(500);
  }
  if (existsSync(pidFile)) rmSync(pidFile, { force: true });

  // PLAN-0694 P0: 正常停栈释放租约；端口没让出来 = 释放失败 ⇒ **保留租约并打标**
  // （`releaseFailed` 会被 status 核成 mismatch），绝不静默删 —— 残留 + 无租约正是 ghost 的温床。
  let leaseOutcome = { released: false, releaseFailed: false };
  if (remaining.length > 0) {
    const marked = markReleaseFailed({
      projectRoot,
      stackId: derived.stackId,
      services: remaining,
      reason: 'residual listener after stop',
    });
    leaseOutcome = { released: false, releaseFailed: marked.marked };
  } else {
    leaseOutcome = { released: releaseLease({ projectRoot, stackId: derived.stackId }).removed, releaseFailed: false };
  }

  let pg = { port: ports.postgres, listening: await isPortListening(ports.postgres), stopped: false };
  if (args.withPg) {
    await stopPg();
    pg = { port: ports.postgres, listening: await isPortListening(ports.postgres), stopped: true };
  }

  const residual = {
    listeningServices: remaining,
    pgListening: pg.listening,
    pgStopped: args.withPg,
    pidFileExists: existsSync(pidFile),
    lease: leaseOutcome,
  };
  if (args.json) {
    console.log(JSON.stringify({ action: 'stop', stackId: derived.stackId, projectRoot, ...residual }, null, 2));
  } else {
    console.log(`[dev-stack] residual: services=${remaining.length ? remaining.join(',') : 'none'} pgListening=${pg.listening} pidFile=${residual.pidFileExists}`);
    console.log(
      `[dev-stack] lease: released=${leaseOutcome.released} releaseFailed=${leaseOutcome.releaseFailed}`
        + (leaseOutcome.releaseFailed ? ' (租约保留并打标：先修掉残留端口，再 release)' : ''),
    );
    if (!args.withPg) console.log('[dev-stack] PostgreSQL left running (pass --with-pg to stop the container; volume always kept)');
  }
  if (remaining.length > 0 || residual.pidFileExists) process.exitCode = 1;
}

/* --------------------------------------------------- acquire / release / gc */

/**
 * PLAN-0694 P0: 认领一套**已经在跑**的栈（升级前起的栈、或 start 没写租约的旧栈）。
 *
 * 只从当前事实写租约：画像匹配的监听者、pid 记录、CP 构建戳。没有匹配的监听者就没有可认领的
 * 东西 —— 此时写租约会凭空造一份「意图」，那正是 ghost 误判的来源，所以直接拒绝（exit 2）。
 */
async function acquire() {
  const listeners = listenFacts();
  if (listeners.own.length === 0) {
    console.error(
      `[dev-stack] nothing to adopt on ${derived.stackId}: no profile-matched listener on ports `
        + `${SERVICES.map((service) => ports[service]).join(',')} (check --stack/--cwd, or start the stack first)`,
    );
    process.exitCode = 2;
    return;
  }
  // task-76: 认领=两份状态一起落盘。只写租约 ⇒ status 的 alive/factsOk 恒 false
  // （它只读 pidFile），认领完仍报 "stack is not fully up" —— 全绿却 exit 1 的假红。
  // 记录结构与 start() 写出的完全一致（buildAdoptedRecord，勿发明第二种格式）。
  const previous = readJson(pidFile);
  const record = buildAdoptedRecord({
    stackId: derived.stackId,
    projectRoot,
    listeners: listeners.own,
    ports,
    services: SERVICES,
    previous,
    isAlive: processAlive,
  });
  // task-30：buildAdoptedRecord 写的是 **listener** pid（认领时唯一能确认的事实），
  // 这正是「acquire 之后 start 认不出自己人」的来源。这里按端口监听者反查 launcher 补回双身份，
  // 让下一次 `start` 走快路径复用；查不到 launcher 就保留 listener 作 pid（旧行为，不猜）。
  for (const service of SERVICES) {
    const entry = record.services?.[service];
    if (!entry) continue;
    const listener = Number.isInteger(entry.listenerPid) ? entry.listenerPid : Number.isInteger(entry.pid) ? entry.pid : null;
    const previousLauncher = launcherPidOf(previous?.services?.[service]);
    const launcher =
      findLauncherAncestorPid(listener) ??
      (previousLauncher !== null && processAlive(previousLauncher) && looksLikeOurWrapper(previousLauncher)
        ? previousLauncher
        : null);
    record.services[service] = {
      ...entry,
      pid: launcher ?? entry.pid,
      launcherPid: launcher,
      listenerPid: listener,
    };
  }
  writeJson(pidFile, record);
  const written = writeLease({ record });
  // 写完立刻按同一链路自审一次：认领也得经得起核对，不是「写了就算」。
  const state = leaseState({ listeners: written.listeners });
  if (args.json) {
    console.log(
      JSON.stringify(
        {
          action: 'acquire',
          stackId: derived.stackId,
          projectRoot,
          leasePath: written.path,
          pidFile,
          adoptedListeners: listeners.own,
          lease: leaseSummary(state),
          verdict: state.verdict.verdict,
          reasons: state.verdict.reasons,
          ok: state.checks.allOk,
        },
        null,
        2,
      ),
    );
  } else {
    console.log(`[dev-stack] acquired ${derived.stackId}: lease written to ${written.path}`);
    console.log(`[dev-stack] pid record written to ${pidFile} (${Object.keys(record.services).length} services)`);
    console.log(`  adopted  ${listeners.own.map((entry) => `${entry.service}:${entry.pid}@${entry.port}`).join(' ')}`);
    printLease(state);
    console.log(`[dev-stack] ${state.checks.allOk ? 'lease verifies' : 'lease written but does NOT verify (see mismatch above)'}`);
  }
  if (!state.checks.allOk) process.exitCode = 1;
}

/** PLAN-0694 P0: 只删租约文件，绝不碰进程（停栈是 `stop` 的事，两者不混）。 */
async function release() {
  const path = leasePath(projectRoot, derived.stackId);
  if (!existsSync(path)) {
    console.log(`[dev-stack] no lease at ${path}; nothing to release`);
    if (args.json) console.log(JSON.stringify({ action: 'release', stackId: derived.stackId, projectRoot, leasePath: path, existed: false, removed: false }, null, 2));
    return;
  }
  const { removed } = releaseLease({ projectRoot, stackId: derived.stackId });
  if (args.json) {
    console.log(JSON.stringify({ action: 'release', stackId: derived.stackId, projectRoot, leasePath: path, existed: true, removed }, null, 2));
  } else {
    console.log(`[dev-stack] released lease ${path} (removed=${removed}); processes untouched`);
    console.log('[dev-stack] note: 租约删掉后仍在跑的栈会被 status 判成 ghost —— 这是设计（没人认领的端口）；用 stop 收尾。');
  }
}

/**
 * PLAN-0694 P0: **只读**回收扫描。判定口径 = 租约 + 交叉校验双基础：
 *   - `orphan`（租约在但记录进程全死、端口还占着）/ `ghost`（无可用租约、端口还占着）→ 候选；
 *   - `stale`（租约自相矛盾）只报告，不算可回收；
 *   - 没有 own 监听也没有租约/pid 记录的栈直接跳过。
 *
 * 零 kill：只打印判据与建议命令，由人来执行（`gc` 的职责是「说清楚」，不是「动手」）。
 * **归属不装作知道**：端口空间全局、租约按 checkout 隔离，别的 checkout 的活栈在本 checkout 眼里
 * 也长得像 ghost；所以候选额外带 `serving`（端口上服务是否还响应）与 `ownTrace`（本 checkout 是否
 * 有痕证），建议命令据此分流成「直接 stop」或「先确认归属再动」。`gc` 的判据仍是租约+交叉校验，
 * 不因探测结果改 verdict。
 * exit 0 = 没有候选，1 = 有候选（与 `status` 同一读取习惯）。
 */
async function gc() {
  const findings = [];
  const targets = [];
  const byPort = new Map();
  for (const stackId of STACK_IDS) {
    let d;
    try {
      d = deriveStack(stackId);
    } catch {
      continue;
    }
    if (args.explicitStack && d.stackId !== derived.stackId) continue;
    targets.push(d);
    for (const port of Object.values(d.ports)) byPort.set(port, d.stackId);
  }
  // 一次扫全部槽位端口再按栈分区：8 个栈省成 1 次系统查询（gc 要能随手跑）。
  const listenersByStack = new Map(targets.map((d) => [d.stackId, { own: [], external: [] }]));
  for (const listener of stackListeners([...byPort.keys()])) {
    const stackId = byPort.get(listener.port);
    const d = targets.find((candidate) => candidate.stackId === stackId);
    if (!d) continue;
    const decision = classifyListener(listener, { ports: d.ports });
    if (decision.kind === 'unsupported') continue;
    const bucket = listenersByStack.get(stackId);
    const base = { port: listener.port, pid: listener.pid, name: listener.name ?? '', service: decision.service ?? null };
    if (decision.kind === 'kill') bucket.own.push(base);
    else bucket.external.push(base);
  }
  for (const d of targets) {
    const p = d.ports;
    const path = leasePath(projectRoot, d.stackId);
    const pidFileForStack = join(resolve(projectRoot, d.logDir), 'dev-stack-pids.json');
    const listeners = listenersByStack.get(d.stackId) ?? { own: [], external: [] };
    const hasTrace = existsSync(path) || existsSync(pidFileForStack) || listeners.own.length > 0;
    if (!hasTrace) continue;
    const state = leaseState({ d, p, listeners });
    const verdict = state.verdict.verdict;
    const candidate = verdict === 'orphan' || verdict === 'ghost';
    // 端口上还有活服务在响应吗？端口空间是**全局**的、租约空间按 checkout 隔离，所以别的 checkout
    // 起的栈在本 checkout 眼里恰好长得像 ghost（端口占着、这里没租约）。有响应就先别当垃圾删建议。
    const served = {};
    for (const service of SERVICES) {
      if (!listeners.own.some((entry) => entry.port === p[service])) continue;
      served[service] = await httpStatus(`http://127.0.0.1:${p[service]}${ENDPOINTS[service]}`);
    }
    const serving = Object.entries(served)
      .filter(([, status]) => status !== null && status < 500)
      .map(([service]) => service);
    const ownTrace = state.lease !== null || state.corrupt || existsSync(pidFileForStack);
    const stackNumber = String(d.stackId).replace(/^stack-/, '');
    const suggestion = !candidate
      ? null
      : ownTrace || serving.length === 0
        ? `node packages/xhkit/src/dev-stack.mts stop --stack ${stackNumber} --cwd ${projectRoot}`
        : `端口上服务在响应（${serving.join(',')}），但本 checkout 没有它的租约/pid 记录 —— 可能是别的 checkout 起的栈：先到那个 checkout 执行 stop，或在此处 acquire --stack ${stackNumber} --cwd ${projectRoot} 认领`;
    findings.push({
      stackId: d.stackId,
      verdict,
      reasons: state.verdict.reasons,
      candidate,
      ownTrace,
      ownPorts: state.verdict.ownPorts,
      externalPorts: state.verdict.externalPorts,
      served,
      serving,
      leaseExists: state.lease !== null || state.corrupt,
      leasePath: path,
      pidFileExists: existsSync(pidFileForStack),
      mismatch: state.checks.mismatches,
      unverifiable: state.checks.unverifiable,
      suggestion,
    });
  }
  const candidates = findings.filter((entry) => entry.candidate);
  if (args.json) {
    // 契约（design L85）：`gc --dry-run --json` 恒含 `killed: 0`，且不提供 `--apply`。
    console.log(JSON.stringify({ action: 'gc', projectRoot, dryRun: true, killed: 0, findings, candidates: candidates.length }, null, 2));
  } else {
    console.log(`[dev-stack] gc (dry-run, read-only, killed=0) cwd=${projectRoot}`);
    if (findings.length === 0) console.log('  (no stack has a lease, a pid file or a profile-matched listener)');
    for (const entry of findings) {
      const flag = entry.candidate ? 'COLLECT' : 'keep';
      console.log(`  ${entry.stackId.padEnd(8)} ${flag} verdict=${entry.verdict ?? '-'} ownPorts=${entry.ownPorts.join(',') || '-'}`);
      console.log(`    reasons  ${entry.reasons.join(' ') || '-'}`);
      if (entry.serving.length > 0) {
        console.log(`    serving  ${entry.serving.map((service) => `${service}:${entry.served[service]}`).join(' ')}` +
          `${entry.ownTrace ? '' : ' (本 checkout 无痕证)'}`);
      }
      if (entry.externalPorts.length > 0) {
        console.log(`    external ${entry.externalPorts.join(',')} (别人家的端口：不参与判定，也不会被建议清理)`);
      }
      for (const mismatch of entry.mismatch) {
        console.log(`    mismatch ${mismatch.code} ${mismatch.field} expected=${JSON.stringify(mismatch.expected)} actual=${JSON.stringify(mismatch.actual)}`);
      }
      if (entry.suggestion) console.log(`    suggestion ${entry.suggestion}`);
    }
    console.log(
      `[dev-stack] ${candidates.length === 0 ? 'nothing to collect' : `${candidates.length} candidate(s) — 建议命令已给出，gc 不会自己 kill`}`,
    );
  }
  if (candidates.length > 0) process.exitCode = 1;
}

/* --------------------------------------------------------------- janitor */

/**
 * `docker ps -a` 一次取全部 `xihe-stack-*` 容器：名字 / 状态 / 端口 / compose 项目。
 * **只读**；返回 `ok:false` 时调用方必须把「不知道」说成不知道，不能当成「没有容器」。
 */
function listPgContainers() {
  const result = spawnSync(
    'docker',
    ['ps', '-a', '--filter', 'name=xihe-stack', '--format', '{{.Names}}|{{.State}}|{{.Ports}}|{{.Label "com.docker.compose.project"}}'],
    { encoding: 'utf8', windowsHide: true },
  );
  if (result.error || result.status !== 0) {
    return { ok: false, error: (result.error?.message ?? result.stderr ?? '').trim() || `docker ps exit ${result.status}`, containers: [] };
  }
  const containers = result.stdout
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean)
    .map((line) => {
      const [name, state, published, project] = line.split('|');
      const match = /:(\d+)->5432\/tcp/.exec(published ?? '');
      return {
        name: name ?? '',
        state: state ?? '',
        ports: published ?? '',
        project: project ?? '',
        hostPort: match ? Number(match[1]) : null,
      };
    });
  return { ok: true, error: null, containers };
}

/**
 * `gc --stacks` 的分级阈值：active < minIdle < idle <= staleMin < stale。
 * 与 janitor 的 `DEFAULT_STALE_AFTER_MS`（10 min 心跳层）**不是同一个维度**：心跳只说明
 * 「最近有人做过交叉核对」，这里问的是「这套栈还有没有人在用」。两者互不替代。
 */
const STACK_IDLE_DEFAULTS = Object.freeze({ minIdleMin: 30, staleMin: 180 });

/** 显式 reservation / 保留前缀：名字命中即**永不**被回收（W3 / e2e / 显式认领）。 */
const RESERVED_PREFIXES = Object.freeze(['xihe-w3-', 'xihe-e2e-']);

/**
 * 纯函数：idle 分钟 → 三档（+ unknown）。边界口径写死在这里，测试直接打这张表。
 * `active < minIdle <= idle <= staleMin < stale`；`idleMinutes=null`（取不到任何活动时刻）⇒ unknown。
 */
export function classifyIdleTier(idleMinutes, {
  minIdleMin = STACK_IDLE_DEFAULTS.minIdleMin,
  staleMin = STACK_IDLE_DEFAULTS.staleMin,
} = {}) {
  if (idleMinutes === null || idleMinutes === undefined || !Number.isFinite(idleMinutes)) return 'unknown';
  if (idleMinutes < minIdleMin) return 'active';
  if (idleMinutes <= staleMin) return 'idle';
  return 'stale';
}

/** 纯函数：名字是否是「别人正在用 / 显式保留」的栈容器。 */
export function isReservedName(name) {
  return RESERVED_PREFIXES.some((prefix) => String(name ?? '').startsWith(prefix));
}

/**
 * 纯函数：容器「正在被某个测试/构建进程使用」的判据（task-1343 误伤复盘）。
 *
 * 为什么必须有这一条：栈级 lastActivity 分不清「没人管的历史残留」与「某个 cargo test
 * 刚起、正在用的沙箱」——两者同 image、同 stack 标签、同 TempDir bind 形态。2026-11-27
 * 的 651 个容器就属于后者，任何落在创建窗口内的 `--apply` 都会误伤。
 *
 * 判据是**进程链**而不是容器年龄：从容器 `State.Pid`（容器 1 号进程在宿主上的 pid）往上
 * 找祖先，任一祖先的命令行命中测试/构建特征 ⇒ in-use。拿不到 pid 或进程表 ⇒ fail-closed
 * （按 in-use 处理，不回收）。
 */
export const IN_USE_CMD_RE = /(^|[\\/\s"])(cargo|rustc|mvn|mvnw|vitest|pytest|playwright)(\.exe|\.cmd)?\b|node(\.exe)?\s+.*(test|spec)|xihe-runtime-[0-9a-f]+\.exe/i;

export function isInUseByAncestor({ pid, table, maxDepth = 8 } = {}) {
  if (!Number.isInteger(pid) || pid <= 0) return { inUse: true, reason: 'pid-unknown' };
  if (!table || table.size === 0) return { inUse: true, reason: 'process-table-unavailable' };
  let current = pid;
  const seen = [];
  for (let depth = 0; depth < maxDepth && current > 0; depth += 1) {
    const info = table.get(current);
    if (!info) {
      /* 链断在中间（pid 已被回收/权限读不到）⇒ 不能证明没人用。深度 0 未命中属正常退出。 */
      return depth === 0
        ? { inUse: true, reason: 'pid-not-in-table' }
        : { inUse: false, reason: 'chain-ended', chain: seen };
    }
    const cmd = String(info.commandLine ?? '');
    seen.push({ pid: current, matched: IN_USE_CMD_RE.test(cmd) });
    if (IN_USE_CMD_RE.test(cmd)) return { inUse: true, reason: `ancestor:${current}`, chain: seen };
    current = Number(info.parentPid) || 0;
  }
  return { inUse: false, reason: 'no-ancestor-match', chain: seen };
}

/**
 * 一套栈的「活动 + 可回收」四字段（`status --all` 与 `gc --stacks` **共用同一份判定**，
 * 避免两个入口各算一套 idle —— 那正是「同一判据两份实现」的老坑）。
 *
 * 返回 `{ lastActivityAt, idleMinutes, hasRunningProcess, reclaimable, tier, skipReason }`。
 * `reclaimable` 只表示「按 idle 分级可以回收」，**不代表已经回收**：`--apply` 另开关。
 */
export function stackActivityFacts({
  now = Date.now(),
  stamps = [],
  listeners = [],
  containers = [],
  claim = null,
  reservation = null,
  hasTrace = false,
  protectedSlot = false,
  minIdleMin = STACK_IDLE_DEFAULTS.minIdleMin,
  staleMin = STACK_IDLE_DEFAULTS.staleMin,
} = {}) {
  const lastActivityAt = stamps.length === 0
    ? null
    : new Date(Math.max(...stamps.map((entry) => entry.ms))).toISOString();
  const idleMinutes = lastActivityAt === null ? null : Math.round((now - Date.parse(lastActivityAt)) / 60000);
  const hasRunningProcess = listeners.length > 0 || containers.some((entry) => entry.state === 'running');
  const tier = classifyIdleTier(idleMinutes, { minIdleMin, staleMin });
  const claimReserved = claim !== null && /^reservation:/i.test(claim);
  const skipReason = reservation !== null ? `reserved-prefix:${reservation}`
    : claimReserved ? `reservation:${claim}`
      : protectedSlot ? 'protected-slot'
        : tier === 'unknown' ? 'activity-unknown'
          : tier === 'idle' ? 'idle'
            : null;
  const reclaimable = tier === 'stale' && skipReason === null
    && (hasTrace || containers.length > 0);
  return { lastActivityAt, idleMinutes, hasRunningProcess, reclaimable, tier, skipReason };
}

/** 目录里最新一份文件 / 子目录的 mtime；读不到返回 null（不猜「刚活动过」）。 */
export function newestMtimeMs(path) {
  let newest = null;
  try {
    if (!existsSync(path)) return null;
    const st = statSync(path);
    if (!st.isDirectory()) return st.mtimeMs;
    for (const entry of readdirSync(path, { withFileTypes: true })) {
      const child = join(path, entry.name);
      let childMs = null;
      try {
        const childSt = statSync(child);
        childMs = childSt.isDirectory() ? newestMtimeMs(child) : childSt.mtimeMs;
      } catch {
        childMs = null;
      }
      if (childMs !== null && (newest === null || childMs > newest)) newest = childMs;
    }
    return newest;
  } catch {
    return newest;
  }
}

/** 本机磁盘空闲（字节）。读不到返回 null —— 调用方必须把 null 说成「不知道」。 */
function freeBytesOf(path) {
  try {
    const stats = statfsSync(path);
    return Number(stats?.bavail ?? stats?.bfree ?? 0) * Number(stats?.bsize ?? 0);
  } catch {
    return null;
  }
}

function formatBytes(bytes) {
  if (bytes === null || bytes === undefined) return 'unknown';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  let value = Number(bytes);
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit += 1;
  }
  return `${value.toFixed(unit === 0 ? 0 : 1)} ${units[unit]}`;
}

/**
 * 每套栈容器组的上次活动时刻：`docker ps` 的 `{{.Status}}` 是人类文案（"Up 36 minutes"），
 * 不可解析 ⇒ 只用 `docker inspect` 的 StartedAt / FinishedAt（ISO，机器可读）。
 */
function containerActivity(names) {
  if (names.length === 0) return { ok: true, error: null, byName: {} };
  const result = spawnSync(
    'docker',
    ['inspect', '--format', '{{.Name}}|{{.State.Status}}|{{.State.StartedAt}}|{{.State.FinishedAt}}', ...names],
    { encoding: 'utf8', windowsHide: true },
  );
  if (result.error || result.status !== 0) {
    const error = (result.stderr ?? result.error?.message ?? '').trim() || `docker inspect exit ${result.status}`;
    return { ok: false, error, byName: {} };
  }
  const byName = {};
  for (const line of String(result.stdout ?? '').split(/\r?\n/)) {
    const trimmed = line.trim().replace(/^\//, '');
    if (!trimmed) continue;
    const [name, status, startedAt, finishedAt] = trimmed.split('|');
    if (!name) continue;
    const startedMs = Date.parse(startedAt ?? '');
    const finishedMs = Date.parse(finishedAt ?? '');
    const candidates = [startedMs, finishedMs].filter((value) => Number.isFinite(value));
    byName[name] = {
      status: status ?? '',
      startedAt: Number.isFinite(startedMs) ? startedAt : null,
      finishedAt: Number.isFinite(finishedMs) ? finishedAt : null,
      lastMs: candidates.length > 0 ? Math.max(...candidates) : null,
    };
  }
  return { ok: true, error: null, byName };
}

/**
 * `gc --stacks`：按「最后活动时刻」把每套栈分成 active / idle / stale。
 *
 * 最后活动 = max(租约心跳, pid 文件/栈目录最新 mtime, 本栈容器 StartedAt/FinishedAt, 本栈端口监听者启动时刻)。
 * **取最大值而非只看心跳**：心跳只由 `status` 续，没人核对 ≠ 没人用（正在被 e2e 打的栈心跳早已过期）。
 * 一个时刻都取不到 ⇒ `tier=unknown`，绝不按「很旧」回收。
 *
 * 零副作用：`--dry-run`（默认）只读 `docker ps/inspect` 与文件 mtime；`--apply` 才真回收，
 * 且只回收 `reclaimable`（stale + 非保留前缀 + 非保留槽位 + 有东西可回收）。
 */
async function gcStacks() {
  const minIdleMin = args.minIdleMin ?? STACK_IDLE_DEFAULTS.minIdleMin;
  const staleMin = args.staleMin ?? STACK_IDLE_DEFAULTS.staleMin;
  const now = Date.now();
  const protectSet = effectiveProtectedStacks(args);
  if (args.protectNone) {
    console.error('[dev-stack] WARN --protect-none：静态保护名单已清空（stack-1/2/5 也可被回收；仅供反证，勿在收口窗使用）');
  }
  const targets = [];
  const byPort = new Map();
  for (const stackId of STACK_IDS) {
    let d;
    try {
      d = deriveStack(stackId);
    } catch {
      continue;
    }
    if (args.explicitStack && d.stackId !== derived.stackId) continue;
    targets.push(d);
    for (const port of Object.values(d.ports)) byPort.set(port, d.stackId);
  }

  const listenersByStack = new Map(targets.map((d) => [d.stackId, []]));
  const listenerPorts = args.listenerCheck === 'off' ? [] : stackListeners([...byPort.keys()]);
  for (const listener of listenerPorts) {
    const stackId = byPort.get(listener.port);
    if (!stackId) continue;
    const d = targets.find((candidate) => candidate.stackId === stackId);
    if (!d) continue;
    if (classifyListener(listener, { ports: d.ports }).kind !== 'kill') continue;
    listenersByStack.get(stackId).push(listener);
  }

  const docker = args.dockerCheck === 'off'
    ? { ok: false, error: 'not queried (--docker-check off)', containers: [] }
    : listPgContainers();
  const containerNames = docker.ok ? docker.containers.map((entry) => entry.name) : [];
  const activity = containerActivity(containerNames);
  /* in-use 判据：一次进程表 + 每个候选容器一次 `docker inspect --format {{.State.Pid}}`。
   * 只在 `--apply` 或真的存在 reclaim 候选时才付这个成本（dry-run 也要报，所以要算）。 */
  const procTable = processTable();
  const inUseOf = (containerName) => {
    const probe = spawnSync('docker', ['inspect', '--format', '{{.State.Pid}}', containerName], { encoding: 'utf8', windowsHide: true });
    if (probe.status !== 0) return { inUse: true, reason: 'state-pid-unreadable' };
    const pid = Number.parseInt(String(probe.stdout ?? '').trim(), 10);
    return isInUseByAncestor({ pid, table: procTable });
  };

  const results = [];
  for (const d of targets) {
    const leaseFile = leasePath(projectRoot, d.stackId);
    const { lease, corrupt } = readLease(leaseFile);
    const stackPidFile = join(resolve(projectRoot, d.logDir), 'dev-stack-pids.json');
    const stackStateDir = resolve(projectRoot, `.xihe-stacks/${d.index}`);
    const containers = docker.ok
      ? docker.containers.filter((entry) => entry.name.startsWith(`${d.composeProject}-`))
      : [];
    const listeners = listenersByStack.get(d.stackId) ?? [];

    const stamps = [];
    const push = (source, ms) => {
      if (Number.isFinite(ms)) stamps.push({ source, ms });
    };
    push('lease-heartbeat', Date.parse(lease?.heartbeatAt ?? ''));
    push('pid-file-mtime', newestMtimeMs(stackPidFile));
    push('stack-dir-mtime', newestMtimeMs(stackStateDir));
    for (const container of containers) push(`container:${container.name}`, activity.byName[container.name]?.lastMs ?? null);
    for (const listener of listeners) push(`listener:${listener.port}`, Date.parse(listener.startedAt ?? ''));

    const claim = (lease && [lease.who, lease.owner, lease.claimedBy]
      .find((value) => typeof value === 'string' && value.trim() !== '')) ?? null;
    const reservation = [d.composeProject, ...containers.map((entry) => entry.name)]
      .find((name) => isReservedName(name)) ?? null;
    const protectedSlot = isProtectedStack(d.stackId, protectSet);
    const facts = stackActivityFacts({
      now, stamps, listeners, containers, claim, reservation, protectedSlot,
      hasTrace: lease !== null || corrupt,
      minIdleMin, staleMin,
    });
    let { skipReason } = facts;
    let reclaimable = facts.reclaimable;
    const { lastActivityAt, idleMinutes, hasRunningProcess, tier } = facts;
    /* 误伤保护：任一容器当前被某个测试/构建进程使用 ⇒ 整栈不可回收。
     * 只有已经判成「可回收」的栈才付 docker inspect 的成本。 */
    const inUse = [];
    if (reclaimable) {
      for (const container of containers) {
        const probe = inUseOf(container.name);
        if (probe.inUse) inUse.push({ name: container.name, reason: probe.reason });
      }
      if (inUse.length > 0) {
        reclaimable = false;
        skipReason = `in-use:${inUse.map((entry) => entry.reason).join(',')}`;
      }
    }

    results.push({
      stackId: d.stackId,
      index: String(d.index),
      composeProject: d.composeProject,
      tier,
      lastActivityAt,
      idleMinutes,
      hasRunningProcess,
      claim,
      reservation,
      protectedSlot,
      protected: protectedSlot,
      reclaimable,
      skipReason,
      inUse,
      activitySources: stamps.map((entry) => ({ source: entry.source, at: new Date(entry.ms).toISOString() })),
      leaseExists: lease !== null,
      leaseCorrupt: corrupt,
      listeningPorts: listeners.map((entry) => entry.port),
      containers: containers.map((entry) => ({
        name: entry.name,
        state: entry.state,
        hostPort: entry.hostPort,
        startedAt: activity.byName[entry.name]?.startedAt ?? null,
        finishedAt: activity.byName[entry.name]?.finishedAt ?? null,
      })),
    });
  }

  const counts = {
    active: results.filter((entry) => entry.tier === 'active').length,
    idle: results.filter((entry) => entry.tier === 'idle').length,
    stale: results.filter((entry) => entry.tier === 'stale').length,
    unknown: results.filter((entry) => entry.tier === 'unknown').length,
  };
  const reclaimPlan = results.filter((entry) => entry.reclaimable);

  const dockerPsSnapshot = () => (spawnSync(
    'docker',
    ['ps', '-a', '--filter', 'name=xihe-stack', '--format', '{{.Names}}|{{.State}}'],
    { encoding: 'utf8', windowsHide: true },
  ).stdout ?? '');
  const beforeSnapshot = args.apply ? dockerPsSnapshot() : null;
  const freeBefore = args.apply ? freeBytesOf(projectRoot) : null;

  const applied = [];
  const failures = [];
  if (args.apply) {
    for (const entry of reclaimPlan) {
      /* 归属判定只按**名字前缀**（`<composeProject>-*`，由 `listPgContainers` 的 `name=xihe-stack`
       * 过滤 + 本栈 composeProject 前缀得出），不看端口 —— 已退出的历史 PG 没有发布端口，
       * 按端口过滤会把它们全漏掉，正是「历史栈收不掉」的成因。 */
      const owned = entry.containers;
      const stopArgs = [scriptPath, 'stop', '--stack', entry.index, '--cwd', projectRoot, ...(owned.length > 0 ? ['--with-pg'] : [])];
      console.log(`[dev-stack] gc --apply stop ${entry.stackId} (idle ${entry.idleMinutes}m): node packages/xhkit/src/dev-stack.mts ${stopArgs.slice(1).join(' ')}`);
      const stopResult = spawnSync(process.execPath, stopArgs, { cwd: projectRoot, encoding: 'utf8', windowsHide: true });
      for (const line of `${stopResult.stdout ?? ''}${stopResult.stderr ?? ''}`.split(/\r?\n/).filter(Boolean)) {
        console.log(`    ${line}`);
      }
      if (stopResult.status !== 0) failures.push({ stackId: entry.stackId, stage: 'stop', exit: stopResult.status });
      applied.push({ stackId: entry.stackId, stage: 'stop', exit: stopResult.status });

      /* 卷永不删除、不 prune：只 `docker rm -f` 名字精确命中的容器。 */
      for (const container of owned) {
        const removed = spawnSync('docker', ['rm', '-f', container.name], { encoding: 'utf8', windowsHide: true });
        const detail = `${removed.stdout ?? ''}${removed.stderr ?? ''}`.trim();
        if (removed.status !== 0) failures.push({ stackId: container.name, stage: 'docker-rm', exit: removed.status, detail });
        applied.push({ stackId: container.name, stage: 'docker-rm', exit: removed.status });
        console.log(`[dev-stack] docker rm -f ${container.name} => exit ${removed.status}${detail ? ` ${detail}` : ''}`);
      }
    }
  }

  const afterSnapshot = args.apply ? dockerPsSnapshot() : null;
  const freeAfter = args.apply ? freeBytesOf(projectRoot) : null;

  /* `--apply` 后必须重扫再打印：否则「已回收」的栈仍以 RECLAIM 出现在清单里，
   * 读的人会以为回收没生效（第一次实跑就踩到了）。 */
  const displayResults = args.apply
    ? results.map((entry) => {
        const stillThere = entry.containers.filter((container) => {
          const probe = spawnSync(
            'docker',
            ['inspect', '--format', '{{.State.Status}}', container.name],
            { encoding: 'utf8', windowsHide: true },
          );
          return probe.status === 0;
        });
        if (stillThere.length === entry.containers.length) return entry;
        return { ...entry, containers: stillThere, reclaimable: false, reclaimed: true };
      })
    : results;

  if (args.json) {
    console.log(JSON.stringify({
      action: 'gc',
      mode: 'stacks',
      projectRoot,
      dryRun: !args.apply,
      killed: 0,
      thresholds: { minIdleMin, staleMin },
      dockerAvailable: docker.ok,
      dockerError: docker.error,
      containerActivityError: activity.error,
      stacks: results.length,
      counts,
      reclaimable: reclaimPlan.map((entry) => entry.stackId),
      findings: results,
      applied,
      failures,
      diskFree: args.apply
        ? { before: formatBytes(freeBefore), after: formatBytes(freeAfter) }
        : null,
      dockerPs: args.apply ? { before: beforeSnapshot, after: afterSnapshot } : null,
    }, null, 2));
  } else {
    console.log(`[dev-stack] gc --stacks (${args.apply ? 'apply' : 'dry-run, read-only'}) cwd=${projectRoot}`
      + ` minIdle=${minIdleMin}m stale=${staleMin}m`);
    if (!docker.ok) console.log(`  WARN docker ps unavailable: ${docker.error}（容器侧判不了，不当作没有容器）`);
    if (!activity.ok) console.log(`  WARN docker inspect unavailable: ${activity.error}（容器活动时刻未知）`);
    for (const entry of displayResults) {
      const label = entry.reclaimed ? 'RECLAIMED' : entry.reclaimable ? 'RECLAIM' : 'keep';
      console.log(`  ${entry.stackId.padEnd(8)} ${label.padEnd(8)} tier=${entry.tier}` +
        ` idle=${entry.idleMinutes === null ? '?' : `${entry.idleMinutes}m`}` +
        ` running=${entry.hasRunningProcess}` +
        ` protected=${entry.protected}` +
        `${entry.skipReason ? ` why-skip=${entry.skipReason}` : ''}`);
      console.log(`    lastActivityAt ${entry.lastActivityAt ?? 'unknown'}` +
        `${entry.claim ? ` claim=${entry.claim}` : ''}` +
        ` ports=${entry.listeningPorts.join(',') || '-'}`);
      for (const container of entry.containers) {
        console.log(`    container ${container.name} state=${container.state}`
          + ` started=${container.startedAt ?? '-'} finished=${container.finishedAt ?? '-'}`);
      }
    }
    console.log(`[dev-stack] stacks=${results.length} active=${counts.active}/idle=${counts.idle}`
      + `/stale=${counts.stale}/unknown=${counts.unknown} reclaimable=${reclaimPlan.length}`
      + `${reclaimPlan.length > 0 ? ` (${reclaimPlan.map((entry) => entry.stackId).join(',')})` : ''}`);
    if (!args.apply && reclaimPlan.length > 0) {
      console.log('[dev-stack] 处置：node packages/xhkit/src/dev-stack.mts gc --stacks --apply（默认关闭；W3 收口前不要开）');
    }
    if (args.apply) {
      console.log(`[dev-stack] disk free ${formatBytes(freeBefore)} => ${formatBytes(freeAfter)}`);
      console.log(`[dev-stack] applied ${applied.length} step(s), failures=${failures.length}`);
      for (const failure of failures) {
        console.log(`  FAIL ${failure.stackId} ${failure.stage} exit=${failure.exit ?? '?'} ${failure.detail ?? ''}`);
      }
    }
  }
}

/**
 * `gc --orphans`：本机 `mvn`/`cargo`/`node`/`java` 里「父进程已不在进程表」的数量。
 * **只报不杀**：杀孤儿是另一件事，要单独授权（卡面要求 3）。
 *
 * 空表 = 探测失败 ⇒ exit 2 并明说「不知道」；把空表读成「没有孤儿」是本类工具最常见的假绿。
 */
/**
 * `selftest`：本文件是「import 即执行」的脚本，测试无法 import 纯函数，
 * 所以把纯判据的自测放在这里（CLI 可跑、零外部依赖、不改任何状态）。
 * 退出码 0 = 全过，1 = 有失败；`--json` 输出逐条结果。
 */
function selftest() {
  const cases = [];
  const check = (name, actual, expected) => cases.push({
    name,
    ok: JSON.stringify(actual) === JSON.stringify(expected),
    actual,
    expected,
  });
  /* 分级边界 */
  check('tier-29', classifyIdleTier(29), 'active');
  check('tier-30', classifyIdleTier(30), 'idle');
  check('tier-180', classifyIdleTier(180), 'idle');
  check('tier-181', classifyIdleTier(181), 'stale');
  check('tier-null', classifyIdleTier(null), 'unknown');
  /* 保留前缀 */
  check('reserved-w3', isReservedName('xihe-w3-postgres-1'), true);
  check('reserved-e2e', isReservedName('xihe-e2e-postgres-1'), true);
  check('reserved-normal', isReservedName('xihe-stack-4-postgres-1'), false);
  /* in-use 判据 */
  const table = new Map([
    [100, { parentPid: 200, commandLine: 'docker-entrypoint.sh sleep infinity' }],
    [200, { parentPid: 300, commandLine: '"C:\\Program Files\\nodejs\\node.exe" x.mjs' }],
    [300, { parentPid: 0, commandLine: 'cargo test -p xihe-runtime' }],
    [400, { parentPid: 0, commandLine: 'C:\\Windows\\explorer.exe' }],
  ]);
  check('in-use-via-cargo', isInUseByAncestor({ pid: 100, table }).inUse, true);
  check('in-use-none', isInUseByAncestor({ pid: 400, table }).inUse, false);
  check('in-use-pid-unknown', isInUseByAncestor({ pid: null, table }).inUse, true);
  check('in-use-empty-table', isInUseByAncestor({ pid: 100, table: new Map() }).inUse, true);
  check('in-use-pid-not-in-table', isInUseByAncestor({ pid: 999, table }).inUse, true);
  /* task-1361：静态保护名单 + fail-closed（env 无关，只测纯逻辑） */
  check('protected-none-empty', effectiveProtectedStacks({ protectNone: true }).size, 0);
  check('protected-append', effectiveProtectedStacks({ protectNames: ['stack-9'] }).has('stack-9'), true);
  check('protected-failclosed-empty', isProtectedStack('', new Set()), true);
  check('protected-hit-stack2', isProtectedStack('stack-2', new Set(['stack-2'])), true);
  check('protected-miss', isProtectedStack('stack-9', new Set(['stack-2'])), false);
  const failed = cases.filter((entry) => !entry.ok);
  if (args.json) console.log(JSON.stringify({ cases, failed: failed.length }, null, 2));
  else {
    for (const entry of cases) {
      console.log(`  ${entry.ok ? 'PASS' : 'FAIL'} ${entry.name}` +
        (entry.ok ? '' : ` actual=${JSON.stringify(entry.actual)} expected=${JSON.stringify(entry.expected)}`));
    }
    console.log(`[dev-stack] selftest ${cases.length - failed.length}/${cases.length} pass`);
  }
  if (failed.length > 0) process.exitCode = 1;
}

function gcOrphans() {
  const table = processTable();
  if (!table || table.size === 0) {
    if (args.json) console.log(JSON.stringify({ action: 'gc', mode: 'orphans', projectRoot, unknown: true, orphans: null }, null, 2));
    else console.log('[dev-stack] gc --orphans UNKNOWN：进程表探测失败（不当作「没有孤儿」）');
    process.exitCode = 2;
    return;
  }
  const FAMILIES = [
    { family: 'mvn', re: /\bmvn(\.cmd)?\b|maven/i },
    { family: 'cargo', re: /\bcargo\b|rustc/i },
    { family: 'node', re: /\bnode(\.exe)?\b/i },
    { family: 'java', re: /\bjava(w)?(\.exe)?\b/i },
  ];
  const families = { mvn: 0, cargo: 0, node: 0, java: 0 };
  const orphans = [];
  for (const [pid, info] of table) {
    if (pid === process.pid) continue;
    const cmd = String(info?.commandLine ?? '');
    if (cmd === '') continue;
    const match = FAMILIES.find((entry) => entry.re.test(cmd));
    if (!match) continue;
    families[match.family] += 1;
    const parentPid = Number(info?.parentPid) || 0;
    if (parentPid > 0 && table.has(parentPid)) continue;
    orphans.push({ pid, parentPid, family: match.family, command: cmd.slice(0, 160) });
  }
  if (args.json) {
    console.log(JSON.stringify({
      action: 'gc', mode: 'orphans', projectRoot, unknown: false,
      orphans: orphans.length, families, items: orphans,
    }, null, 2));
  } else {
    console.log(`[dev-stack] gc --orphans (report-only, 不杀任何进程) cwd=${projectRoot}`);
    console.log(`  scanned=${table.size} mvn=${families.mvn} cargo=${families.cargo} node=${families.node} java=${families.java}`);
    for (const entry of orphans) {
      console.log(`  ORPHAN ${entry.family.padEnd(5)} pid=${entry.pid} parent=${entry.parentPid} ${entry.command}`);
    }
    console.log(`[dev-stack] orphans=${orphans.length}`);
  }
}

/**
 * 扫全部栈槽位的 janitor 事实。判定口径：
 *   stale = 租约可用 AND 心跳年龄 > TTL AND 记录进程全死 AND 四个服务端口无人监听。
 * 任何一条不满足都只报 `keep/skip-*`，并写明是哪条拦住（回执要能逐条复算）。
 */
function collectJanitorFacts({ withContainers = true } = {}) {
  const now = Date.now();
  /* task-1103 的教训：`processAlive(pid)` 只说明「这个号有人用」，说明不了「还是这套栈的人」——
   * 实测 stack-7 的旧 launcher pid 已被 wslhost/tinypool 复用。所以「活」= 号还在 **且** 命令行
   * 仍是我们自己的 wrapper（`isOurWrapper`）；监听侧另由 ownPorts 兜底。 */
  const isStackPidAlive = (pid) => processAlive(pid) && isOurWrapper(pid);
  const isPidRecycled = (pid) => processAlive(pid) && !isOurWrapper(pid);
  const targets = [];
  const byPort = new Map();
  for (const stackId of STACK_IDS) {
    let d;
    try {
      d = deriveStack(stackId);
    } catch {
      continue;
    }
    if (args.explicitStack && d.stackId !== derived.stackId) continue;
    targets.push(d);
    for (const port of Object.values(d.ports)) byPort.set(port, d.stackId);
  }
  const listenersByStack = new Map(targets.map((d) => [d.stackId, { own: [], external: [] }]));
  for (const listener of stackListeners([...byPort.keys()])) {
    const stackId = byPort.get(listener.port);
    const d = targets.find((candidate) => candidate.stackId === stackId);
    if (!d) continue;
    const decision = classifyListener(listener, { ports: d.ports });
    if (decision.kind === 'unsupported') continue;
    const bucket = listenersByStack.get(stackId);
    const base = { port: listener.port, pid: listener.pid, name: listener.name ?? '', service: decision.service ?? null };
    if (decision.kind === 'kill') bucket.own.push(base);
    else bucket.external.push(base);
  }
  const docker = withContainers ? listPgContainers() : { ok: false, error: 'not queried (containers disabled)', containers: [] };
  const findings = targets.map((d) => {
    const p = d.ports;
    const path = leasePath(projectRoot, d.stackId);
    const { lease, corrupt } = readLease(path);
    const staleness = leaseStaleness(lease, { now, staleAfterMs: DEFAULT_STALE_AFTER_MS, isPidAlive: isStackPidAlive });
    const pidFileForStack = join(resolve(projectRoot, d.logDir), 'dev-stack-pids.json');
    const listeners = listenersByStack.get(d.stackId) ?? { own: [], external: [] };
    const expectedName = `${d.composeProject}-postgres-1`;
    const container = docker.containers.find((entry) => entry.name === expectedName) ?? null;
    const containerOwned = container !== null && container.project === d.composeProject && container.hostPort === p.postgres;
    const ownTrace = lease !== null || corrupt || existsSync(pidFileForStack);
    const reasons = [];
    let decision = 'keep';
    if (staleness.claim !== null) {
      decision = 'skip-claimed';
      reasons.push(`claimed-by:${staleness.claim}`);
    } else if (staleness.transition) {
      decision = 'skip-transition';
      reasons.push(`phase:${staleness.phase}-fresh`);
    } else if (!ownTrace && container === null) {
      decision = 'skip-no-trace';
      reasons.push('no-lease-no-pidfile-no-container');
    } else if (!staleness.shaped) {
      reasons.push(corrupt ? 'lease-corrupt' : 'lease-missing');
    } else if (staleness.heartbeatAgeMs === null) {
      reasons.push('heartbeat-unreadable');
    } else if (staleness.heartbeatFresh) {
      reasons.push(`heartbeat-fresh:${staleness.heartbeatAgeMs}ms`);
    } else if (staleness.pidAlive) {
      reasons.push(`pid-alive:${staleness.alivePids.join(',')}`);
    } else if (staleness.recordedPids.some((pid) => isPidRecycled(pid))) {
      reasons.push(`pid-recycled:${staleness.recordedPids.filter((pid) => isPidRecycled(pid)).join(',')}`);
      decision = listeners.own.length === 0 ? 'stale' : 'keep';
      if (decision === 'stale') reasons.push('service-ports-free');
    } else if (listeners.own.length > 0) {
      reasons.push(`own-ports-busy:${listeners.own.map((entry) => entry.port).join(',')}`);
    } else {
      decision = 'stale';
      reasons.push(`heartbeat-stale:${staleness.heartbeatAgeMs}ms`, 'all-recorded-pids-dead', 'service-ports-free');
    }
    if (decision === 'stale' && JANITOR_PROTECTED_STACKS.has(d.stackId)) {
      decision = 'skip-protected';
      reasons.push('protected-slot');
    }
    return {
      stackId: d.stackId,
      index: String(d.stackId).replace(/^stack-/, ''),
      ports: p,
      leasePath: path,
      leaseExists: lease !== null,
      leaseCorrupt: corrupt,
      phase: staleness.phase,
      heartbeatAt: staleness.heartbeatAt,
      heartbeatAgeMs: staleness.heartbeatAgeMs,
      heartbeatFresh: staleness.heartbeatFresh,
      recordedPids: staleness.recordedPids,
      alivePids: staleness.alivePids,
      pidAlive: staleness.pidAlive,
      recycledPids: staleness.recordedPids.filter((pid) => isPidRecycled(pid)),
      claim: staleness.claim,
      ownPorts: listeners.own.map((entry) => entry.port),
      externalPorts: listeners.external.map((entry) => entry.port),
      ownTrace,
      pidFileExists: existsSync(pidFileForStack),
      container,
      containerOwned,
      protected: JANITOR_PROTECTED_STACKS.has(d.stackId),
      decision,
      reasons,
    };
  });
  return { findings, docker };
}

function formatDuration(ms) {
  if (ms === null || ms === undefined) return '?';
  const seconds = Math.round(ms / 1000);
  if (seconds < 120) return `${seconds}s`;
  const minutes = Math.round(seconds / 60);
  if (minutes < 120) return `${minutes}m`;
  const hours = Math.round(minutes / 60);
  if (hours < 72) return `${hours}h`;
  return `${Math.round(hours / 24)}d`;
}

/**
 * janitor：`gc` 的判据 + **执行者**。
 *
 * 默认 dry-run（打印每条判据 + 将删清单与计数）；`--apply` 才真停。
 * 删除边界：只 `docker rm -f` **名字 = `<composeProject>-postgres-1` 且发布端口 = 本栈 postgres 端口**
 * 的容器；卷（`<composeProject>_pgdata`）永远不删、不 prune。
 */
async function janitor() {
  const { findings, docker } = collectJanitorFacts();
  const stale = findings.filter((entry) => entry.decision === 'stale');
  const plannedContainers = stale
    .filter((entry) => entry.container !== null && entry.container.state === 'running' && entry.containerOwned)
    .map((entry) => entry.container);
  const mode = args.apply ? 'apply' : 'dry-run';
  const applied = [];
  const failures = [];

  if (args.apply) {
    for (const entry of stale) {
      const hasOwnedContainer = entry.container !== null && entry.containerOwned;
      const canCompose = hasOwnedContainer && existsSync(join(projectRoot, 'docker-compose.yml'));
      const stopArgs = [scriptPath, 'stop', '--stack', entry.index, '--cwd', projectRoot, ...(canCompose ? ['--with-pg'] : [])];
      console.log(`[dev-stack] janitor stop ${entry.stackId}: node packages/xhkit/src/dev-stack.mts ${stopArgs.slice(1).join(' ')}`);
      const result = spawnSync(process.execPath, stopArgs, { cwd: projectRoot, encoding: 'utf8', windowsHide: true });
      const output = `${result.stdout ?? ''}${result.stderr ?? ''}`.trim();
      for (const line of output.split(/\r?\n/).filter(Boolean)) console.log(`    ${line}`);
      if (result.status !== 0) {
        failures.push({ stackId: entry.stackId, stage: 'stop', exit: result.status, detail: output.slice(-400) });
      }
      applied.push({ stackId: entry.stackId, stage: 'stop', exit: result.status });
    }
    if (plannedContainers.length > 0) {
      const afterStop = listPgContainers();
      if (!afterStop.ok) failures.push({ stackId: '-', stage: 'docker-ps', detail: afterStop.error });
      const names = new Set(plannedContainers.map((entry) => entry.name));
      const removable = afterStop.ok ? afterStop.containers.filter((entry) => names.has(entry.name)) : [];
      console.log(`[dev-stack] pg containers to remove (${removable.length}):`);
      for (const entry of removable) {
        console.log(`  - ${entry.name} state=${entry.state} ports=${entry.ports || '(none)'} project=${entry.project || '(none)'}`);
      }
      console.log(`[dev-stack] volumes kept (not pruned): ${stale.map((entry) => `${entry.stackId}_pgdata`).join(', ') || '(none)'}`);
      for (const entry of removable) {
        const removed = spawnSync('docker', ['rm', '-f', entry.name], { encoding: 'utf8', windowsHide: true });
        const detail = `${removed.stdout ?? ''}${removed.stderr ?? ''}`.trim();
        if (removed.status !== 0) failures.push({ stackId: entry.name, stage: 'docker-rm', exit: removed.status, detail });
        applied.push({ stackId: entry.name, stage: 'docker-rm', exit: removed.status });
        console.log(`[dev-stack] docker rm -f ${entry.name} => exit ${removed.status}${detail ? ` ${detail}` : ''}`);
      }
    }
  }

  const after = args.apply ? collectJanitorFacts() : null;
  if (args.json) {
    console.log(JSON.stringify({
      action: 'janitor',
      projectRoot,
      dryRun: !args.apply,
      mode,
      dockerAvailable: docker.ok,
      dockerError: docker.error,
      findings,
      stale: stale.length,
      plannedContainers: plannedContainers.map((entry) => entry.name),
      applied,
      failures,
      after: after === null
        ? null
        : {
            stale: after.findings.filter((entry) => entry.decision === 'stale').length,
            findings: after.findings.filter((entry) => entry.decision !== 'skip-no-trace'),
          },
    }, null, 2));
  } else {
    console.log(`[dev-stack] janitor (${mode}${args.apply ? '' : ', pass --apply to act'}) cwd=${projectRoot} ttl=${formatDuration(DEFAULT_STALE_AFTER_MS)}`);
    if (!docker.ok) console.log(`  WARN docker ps unavailable: ${docker.error}（容器侧判不了，不当作没有容器）`);
    for (const entry of findings) {
      if (entry.decision === 'skip-no-trace') continue;
      console.log(`  ${entry.stackId.padEnd(8)} ${entry.decision.padEnd(16)} lease=${entry.leaseExists ? 'yes' : entry.leaseCorrupt ? 'corrupt' : 'no'}` +
        ` phase=${entry.phase} heartbeatAge=${formatDuration(entry.heartbeatAgeMs)} heartbeatFresh=${entry.heartbeatFresh}` +
        ` pidAlive=${entry.pidAlive}${entry.alivePids.length > 0 ? `(${entry.alivePids.join(',')})` : ''}` +
        `${entry.recycledPids.length > 0 ? ` recycledPids=${entry.recycledPids.join(',')}` : ''}` +
        ` ownPorts=${entry.ownPorts.join(',') || '-'}`);
      console.log(`    reasons  ${entry.reasons.join(' ')}`);
      if (entry.container) {
        console.log(`    pg       ${entry.container.name} state=${entry.container.state} ports=${entry.container.ports || '(none)'}` +
          ` project=${entry.container.project || '(none)'} owned=${entry.containerOwned}`);
      }
    }
    console.log(`[dev-stack] stale=${stale.length}${stale.length > 0 ? ` (${stale.map((entry) => entry.stackId).join(',')})` : ''}`);
    if (!args.apply && stale.length > 0) {
      console.log('[dev-stack] 处置：node packages/xhkit/src/dev-stack.mts janitor --apply');
    }
    if (args.apply && after !== null) {
      console.log(`[dev-stack] applied ${applied.length} step(s), failures=${failures.length}`);
      for (const failure of failures) console.log(`  FAIL ${failure.stackId} ${failure.stage} exit=${failure.exit ?? '?'} ${failure.detail ?? ''}`);
      const stillStale = after.findings.filter((entry) => entry.decision === 'stale');
      console.log(`[dev-stack] after: stale=${stillStale.length}${stillStale.length > 0 ? ` (${stillStale.map((entry) => entry.stackId).join(',')})` : ''}`);
      for (const entry of after.findings.filter((item) => item.decision !== 'skip-no-trace')) {
        console.log(`  ${entry.stackId.padEnd(8)} ${entry.decision.padEnd(16)} lease=${entry.leaseExists ? 'yes' : 'no'}` +
          ` pg=${entry.container ? `${entry.container.name}:${entry.container.state}` : '(none)'}`);
      }
    }
  }
  if (!args.apply && stale.length > 0) process.exitCode = 1;
  if (args.apply) {
    const remaining = (after?.findings ?? []).filter((entry) => entry.decision === 'stale').length;
    if (failures.length > 0 || remaining > 0) process.exitCode = 1;
  }
}

/**
 * `start` 前置：**只读**扫一遍 stale 栈，有就打印处置命令，**不阻塞启动**。
 * 回收失败不能变成起栈失败（卡面要求 3）；这里的任何异常一律降级成 WARN。
 */
function warnStaleBeforeStart() {
  try {
    const { findings } = collectJanitorFacts({ withContainers: false });
    const stale = findings.filter((entry) => entry.decision === 'stale');
    for (const entry of stale) {
      console.warn(
        `[dev-stack] WARN: ${entry.stackId} 是历史栈（心跳 ${formatDuration(entry.heartbeatAgeMs)} 前，记录进程全死，服务端口空闲）`
          + ' ——不阻塞本次启动；需要回收请执行 `node packages/xhkit/src/dev-stack.mts janitor --apply`',
      );
    }
  } catch (error) {
    console.warn(`[dev-stack] WARN: stale-stack preflight skipped (${error.message})`);
  }
}

/* ----------------------------------------------------------------- main */

try {
  // task-234 A：注入失败时只提示正确启动方式（不改语义）。B 已尝试 User 级兜底，走到这里仍为空 ⇒ 真没有可用的根。
  if (!process.env[CARGO_TARGET_ROOT_ENV]) {
    console.warn(
      `[dev-stack] WARN: ${CARGO_TARGET_ROOT_ENV} 未注入（当前 shell 不继承 User 级 env，且 User 级也未配置）；` +
        `cargo 会回落 <one>/.tmp/cargo-target。请用 \`mise run dev:stack -- --stack ${args.stack ?? process.env.XIHE_STACK_ID ?? '1'}\` 启动。`,
    );
  }
  if (args.action === 'start') await start();
  else if (args.action === 'status') {
    if (args.all) await statusAll();
    else await status();
  } else if (args.action === 'stop') await stop();
  else if (args.action === 'acquire') await acquire();
  else if (args.action === 'release') await release();
  else if (args.action === 'janitor') await janitor();
  else if (args.action === 'selftest') selftest();
  else if (args.action === 'gc' && args.orphans) gcOrphans();
  else if (args.action === 'gc' && args.stacks) await gcStacks();
  else await gc();
} catch (error) {
  console.error(`[dev-stack] ERROR: ${error.message}`);
  process.exit(2);
}
