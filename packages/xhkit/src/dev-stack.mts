#!/usr/bin/env node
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
import { parse } from './lib/kernel/index.mts';
await new Promise((resolve) => setTimeout(resolve, 0));
import {
  findChecksumMismatches,
  redactDsn,
  staleDbReport,
  validateResetDbTarget,
} from './lib/dev-stack-stale-db.mts';

ensureEnvFromUser(CARGO_TARGET_ROOT_ENV);

const scriptPath = fileURLToPath(import.meta.url);
const scriptProjectRoot = resolve(process.cwd());
const isWindows = process.platform === 'win32';
const SERVICES = ['cp', 'runtime', 'agent', 'ui'];
const JANITOR_PROTECTED_STACKS = new Set(
  (process.env.XIHE_JANITOR_PROTECTED_STACKS ?? 'stack-1,stack-2,stack-5')
    .split(',')
    .map((entry) => entry.trim())
    .filter(Boolean),
);
function effectiveProtectedStacks(a = {}) {
  if (a.protectNone) return new Set();
  return new Set([...JANITOR_PROTECTED_STACKS, ...(a.protectNames ?? [])]);
}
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

function parseArgs(argv) {
  const args = { action: 'status', stack: undefined, cwd: undefined, withPg: false, json: false, all: false, timeout: 300 };
  const rest = [];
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
  if (values.rebuild === false) args.cpNoRebuild = true;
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

function looksLikeOurWrapper(pid) {
  return isOurWrapper(pid);
}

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

function cpBuildFor(root = projectRoot, stackId = derived.stackId) {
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

let args;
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
const stackCpBuildAtStart = cpBuildFor(projectRoot);
const stackBuildCommit = buildCommitForBoot({ cpBuild: stackCpBuildAtStart });
let stackSecretBundle = null;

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

const instanceId =
  process.env.XIHE_INSTANCE_ID ?? `${hostname().toLowerCase()}@${projectRoot.replaceAll('\\', '/').toLowerCase()}`;

function leasePorts(p = ports) {
  return Object.fromEntries(SERVICES.map((service) => [service, p[service]]));
}

function listenFacts(p = ports) {
  const own = [];
  const external = [];
  for (const listener of stackListeners(Object.values(p))) {
    const decision = classifyListener(listener, { ports: p });
    if (decision.kind === 'unsupported') break;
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

function currentCpVersion() {
  try {
    return cpBuildFor(projectRoot).runningCommit ?? null;
  } catch {
    return null;
  }
}

function observedPids(record, listeners, p = ports) {
  const pids = {};
  for (const service of SERVICES) {
    const entry = record?.services?.[service];
    const launcher = launcherPidOf(entry);
    const listener = listenerPidOf(entry) ?? listeners.own.find((item) => item.port === p[service])?.pid ?? null;
    if (launcher === null && listener === null) continue;
    pids[service] = { launcher, listener };
  }
  return pids;
}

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
    state: state.verdict.leaseState,
    cpVersion: state.lease?.cpVersion ?? null,
    pids: state.lease?.pids ?? null,
    releaseFailed: state.lease?.releaseFailed ?? null,
    checks: state.checks.checks,
    mismatch: state.checks.mismatches,
    unverifiable: state.checks.unverifiable,
    skipped: state.checks.skipped,
    allOk: state.checks.allOk,
    selfHeal: state.checks.checks.some((check) => check.code === 'lease-incarnation-stale')
      ? `node packages/xhkit/src/dev-stack.mts acquire --stack ${derived.stackId.replace(/^stack-/, '')}`
      : null,
  };
}

function refreshHeartbeat(state, { factsOk = false, d = derived } = {}) {
  if (!state.lease) return false;
  if (!factsOk) return false;
  if (state.checks.unverifiable.length > 0) return false;
  return renewLease({ projectRoot, stackId: d.stackId }).renewed;
}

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

function spawnDetached(service, outPath, errPath, exitPath) {
  const childArgs = serviceArgs({ stackRun, service, noRebuild: cpNoRebuild.active });
  const inner = `node "${stackRun}" ${childArgs.slice(1).join(' ')}`;
  if (isWindows) {
    const safeCwd = projectRoot.replace(/'/g, "''");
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

const FAIL_FAST_LOG_PATTERN = /\[IDENTITY\][^\n]*result=fail-fast/u;
const LAUNCHER_LOG_TAIL_BYTES = 65536;
const STALE_DB_SCAN_BYTES = 512 * 1024;

async function readLauncherExitCode(exitPath) {
  if (!exitPath) return null;
  for (let attempt = 0; attempt < 20; attempt += 1) {
    try {
      const raw = readFileSync(exitPath, 'utf8').trim();
      if (/^-?\d+$/u.test(raw)) return Number(raw);
    } catch {
    }
    await sleep(100);
  }
  return null;
}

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
  const logText = readLogTail(launcher.outPath) + readLogTail(launcher.errPath);
  const match = logText.match(FAIL_FAST_LOG_PATTERN);
  const failFast = Boolean(match);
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
    logLine: match ? (match[0] ?? '').slice(0, 200) : null,
    staleDb: stale.versions.length ? { versions: stale.versions } : null,
    logs: { out: launcher.outPath, err: launcher.errPath },
  };
}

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

function nextStackSuggestion() {
  const candidates = STACK_IDS.filter((id) => id !== derived.stackId);
  return candidates.includes('stack-7') ? 'stack-7' : candidates[candidates.length - 1] ?? 'stack-7';
}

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

function resolvePostgresContainer() {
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

function applyDevAdminPassword(adminPassword, { source = 'unknown', persisted = 'none' } = {}) {
  const password = assertPasswordString(adminPassword, "applyDevAdminPassword(adminPassword)");
  const meta = { source, persisted };
  if (!isWindows) {
    console.log(formatDevAdminUpsertLine({ outcome: 'skipped', reason: 'non-windows', ...meta }));
    return { ok: false, skipped: 'non-windows' };
  }
  const wrapper = resetAdminWrapperPath(projectRoot);
  const { args: psArgs } = buildResetAdminCommand({ wrapperPath: wrapper, stackId: derived.stackId });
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
  console.warn(formatDevAdminUpsertLine({
    outcome: 'failed',
    exitStatus: result.status,
    errorCode: result.error?.code,
    elapsedMs: elapsed,
    ...meta,
  }));
  for (const chunk of [result.stdout, result.stderr]) {
    const text = String(chunk ?? '').trim();
    if (text === '') continue;
    console.warn(text.split(/\r?\n/).slice(-3).join('\n'));
  }
  return { ok: false };
}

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

function devAdminStatus() {
  const described = describeDevAdminSource({
    checkoutRoot: projectRoot,
    env: process.env,
    relative: (absolute) => relative(projectRoot, absolute).replace(/\\/g, '/'),
  });
  const recorded = readJson(devAdminStateFile());
  return {
    user: described.user,
    source: described.source,
    envFile: described.envFile,
    stack: derived.stackId,
    database: derived.database,
    persistedPath: described.persistedPath,
    hasFile: described.hasFile,
    wouldGenerate: described.wouldGenerate,
    upsert: recorded?.upsert ?? 'not-run',
    upsertAt: recorded?.at ?? null,
    upsertReason: recorded?.reason ?? null,
    bootSource: recorded?.source ?? null,
    bootAt: recorded?.at ?? null,
  };
}

function formatDevAdminStatus(info) {
  const via = info.source === 'env-file' && info.envFile ? `(${info.envFile})` : '';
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
  warnStaleBeforeStart();
console.log(`[dev-stack] ${'XIHE_BUILD_COMMIT'}=${stackBuildCommit.value === '' ? '(空串)' : stackBuildCommit.value} — ${describeBuildCommit(stackBuildCommit)}（注入 cp/agent/runtime 三个子进程；env-first，项目侧只读 env；verdict=${stackCpBuildAtStart.verdict} ⇒ ${stackBuildCommit.status === 'ok' ? '不重建，注入的 sha 即将要运行的构建' : '本次可能重建，故不注入旧 sha（宁缺勿假）'}）`);
if (cpNoRebuild.active) console.log(`[dev-stack] WARN ${describeCpNoRebuild(cpNoRebuild)}`);
  const devAdmin = resolveDevAdminPasswordSafe({ projectRoot });
  const devAdminPassword = devAdminPasswordFrom(devAdmin);
  if (devAdmin.ok) {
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
  const resetDb = args.resetDb ? await resetStackDatabase() : null;
  const freshQuarantine = args.freshReview ? quarantineFreshReviewDataRoot() : null;
  const previous = readJson(pidFile) ?? {};
  const record = {
    stackId: derived.stackId,
    projectRoot,
    startedAt: previous.startedAt ?? new Date().toISOString(),
    pgStarted: pg.started || Boolean(previous.pgStarted),
    services: {},
  };

  const claimed = claimStarting({ record });
  console.log(`[dev-stack] lease: phase=starting claimed before spawn (${claimed.path})`);

  const launchers = {};
  const reuseFacts = listenFacts();
  for (const service of SERVICES) {
    const prior = previous.services?.[service];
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
  const written = writeLease({ record, phase: 'started' });
  console.log(`[dev-stack] lease: ${written.path}`);
  const devAdminSource = devAdmin.ok ? devAdmin.source : 'unavailable';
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
    const described = describeStartFailure(failure);
    console.error(`[dev-stack] start FAILED (${failure?.reason ?? 'unknown'}): ${described}`);
    if (failure?.reason === 'stale-db') {
      let container = '<postgres-container>';
      try {
        container = resolvePostgresContainer();
      } catch {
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
    delete record.startFailure;
    writeJson(pidFile, record);
  }
}

async function status() {
  const record = readJson(pidFile);
  const rows = [];
  for (const service of SERVICES) {
    const saved = record?.services?.[service];
    const probe = await probeService(service);
    rows.push({
      service,
      port: ports[service],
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
  const deadServices = deadRecordedServices({ record, services: SERVICES, isAlive: processAlive });
  let lease = leaseState();
  const liveFactsOk = rows.every((row) => row.listening && row.ready) && pgListening;
  const leaseRenewed = refreshHeartbeat(lease, { factsOk: liveFactsOk });
  if (leaseRenewed) lease = leaseState();
  const ok = factsOk && lease.checks.allOk;
  const cpBuild = cpBuildFor(projectRoot);
  const uiBuild = uiBuildFor(projectRoot);
  const buildCommit = resolveBuildCommit({ targetDir: cpBuild.targetDir });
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
          devAdmin,
          services: rows,
          factsOk,
          deadServices,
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
    if (!factsOk && deadServices.length > 0) {
      console.log(
        `[dev-stack] lease exists but process(es) are dead: ${deadServices.map((entry) => `${entry.service}(pid ${entry.pid})`).join(', ')}`
          + ' — 租约与 pid 记录都还在，但监听进程已退出；确认后单服务重启（mise run dev:<svc>）或 stop 收尾',
      );
    } else if (!factsOk && !existsSync(pidFile) && lease.lease !== null) {
      console.log(
        `[dev-stack] lease exists but there is no pid record (${pidFile}): 早先的认领只写了租约；`
          + '重跑一次 `dev-stack acquire --stack N` 即补齐',
      );
    }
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

async function statusAll() {
  const stacks = [];
  const allDocker = listPgContainers();
  const allActivity = allDocker.ok
    ? containerActivity(allDocker.containers.map((entry) => entry.name))
    : { ok: false, error: allDocker.error, byName: {} };
  const idleNow = Date.now();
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
    const lease = leaseState({ d, p, cpVersion: stackCpBuild.runningCommit ?? null });
    const factsOk = services.every((row) => row.listening) && pgListening;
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

async function stop() {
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
          }
        }
      }
      console.log(`[dev-stack] stopped ${service} (pid ${targetPid}, tree${own?.via === 'ancestor-of-listener' ? ', launcher resolved from listener' : ''})`);
    }
  }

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

const STACK_IDLE_DEFAULTS = Object.freeze({ minIdleMin: 30, staleMin: 180 });

const RESERVED_PREFIXES = Object.freeze(['xihe-w3-', 'xihe-e2e-']);

export function classifyIdleTier(idleMinutes, {
  minIdleMin = STACK_IDLE_DEFAULTS.minIdleMin,
  staleMin = STACK_IDLE_DEFAULTS.staleMin,
} = {}) {
  if (idleMinutes === null || idleMinutes === undefined || !Number.isFinite(idleMinutes)) return 'unknown';
  if (idleMinutes < minIdleMin) return 'active';
  if (idleMinutes <= staleMin) return 'idle';
  return 'stale';
}

export function isReservedName(name) {
  return RESERVED_PREFIXES.some((prefix) => String(name ?? '').startsWith(prefix));
}

export const IN_USE_CMD_RE = /(^|[\\/\s"])(cargo|rustc|mvn|mvnw|vitest|pytest|playwright)(\.exe|\.cmd)?\b|node(\.exe)?\s+.*(test|spec)|xihe-runtime-[0-9a-f]+\.exe/i;

export function isInUseByAncestor({ pid, table, maxDepth = 8 } = {}) {
  if (!Number.isInteger(pid) || pid <= 0) return { inUse: true, reason: 'pid-unknown' };
  if (!table || table.size === 0) return { inUse: true, reason: 'process-table-unavailable' };
  let current = pid;
  const seen = [];
  for (let depth = 0; depth < maxDepth && current > 0; depth += 1) {
    const info = table.get(current);
    if (!info) {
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
      const owned = entry.containers;
      const stopArgs = [scriptPath, 'stop', '--stack', entry.index, '--cwd', projectRoot, ...(owned.length > 0 ? ['--with-pg'] : [])];
      console.log(`[dev-stack] gc --apply stop ${entry.stackId} (idle ${entry.idleMinutes}m): node packages/xhkit/src/dev-stack.mts ${stopArgs.slice(1).join(' ')}`);
      const stopResult = spawnSync(process.execPath, stopArgs, { cwd: projectRoot, encoding: 'utf8', windowsHide: true });
      for (const line of `${stopResult.stdout ?? ''}${stopResult.stderr ?? ''}`.split(/\r?\n/).filter(Boolean)) {
        console.log(`    ${line}`);
      }
      if (stopResult.status !== 0) failures.push({ stackId: entry.stackId, stage: 'stop', exit: stopResult.status });
      applied.push({ stackId: entry.stackId, stage: 'stop', exit: stopResult.status });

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

function selftest() {
  const cases = [];
  const check = (name, actual, expected) => cases.push({
    name,
    ok: JSON.stringify(actual) === JSON.stringify(expected),
    actual,
    expected,
  });
  check('tier-29', classifyIdleTier(29), 'active');
  check('tier-30', classifyIdleTier(30), 'idle');
  check('tier-180', classifyIdleTier(180), 'idle');
  check('tier-181', classifyIdleTier(181), 'stale');
  check('tier-null', classifyIdleTier(null), 'unknown');
  check('reserved-w3', isReservedName('xihe-w3-postgres-1'), true);
  check('reserved-e2e', isReservedName('xihe-e2e-postgres-1'), true);
  check('reserved-normal', isReservedName('xihe-stack-4-postgres-1'), false);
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

function collectJanitorFacts({ withContainers = true } = {}) {
  const now = Date.now();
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

try {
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
