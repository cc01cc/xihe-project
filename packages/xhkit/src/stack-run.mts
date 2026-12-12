#!/usr/bin/env node
import { spawn, spawnSync } from "node:child_process";
import { fstatSync } from "node:fs";
import net from "node:net";
import { dirname, join, relative, resolve } from "node:path";
import { resolveHostRoot } from "./host-root.mts";
import {
  STACK_SECRET_KEYS,
  isRestrictedServiceEnvKey,
  withoutStackTokenEnv,
} from "./lib/service-env.mts";
import {
  describeStackSecrets,
  loadOrCreateStackSecrets,
  stackSecretEnvAll,
  stackSecretEnvForTarget,
} from "./lib/stack-secrets.mts";
import {
  buildInfoPath,
  cpTargetDir,
  evaluateCpFreshness,
  gitHead,
  mavenTargetDirArg,
  shortSha,
  writeBuildInfo,
} from "./lib/cp-build-info.mts";
import { cpBuildRoot, resolveCpTargetDir, writePointer } from "./lib/cp-build-dir.mts";
import { applySetToEnv, applyUrlSyncToEnv, parseStackSetArgs } from "./lib/stack-set.mts";
import { CARGO_TARGET_ROOT_ENV, cargoTargetForStack } from "./lib/stack-cargo-target.mts";
import { ensureEnvFromUser } from "./lib/user-env.mts";
import { mkdirSync, statSync, writeFileSync } from "node:fs";
import { formatUiBuild, readUiBuild, uiStampPath } from "./lib/ui-build-info.mts";
import {
  BUILD_COMMIT_ENV,
  buildCommitEnv,
  buildCommitForBoot,
  cpBuildForStack,
  describeBuildCommit,
} from "./lib/build-commit-env.mts";
import { recordedServiceAlive, sweepOrphanProcesses } from "./lib/stack-orphan.mts";
import { describeDevAdminSource } from "./lib/dev-admin-password.mts";
import {
  DEFAULT_STACK_ID,
  PG_DATABASE_ENV,
  STACK_IDS,
  applyDatabaseOverride,
  deriveStack,
  normalizeStackArg,
  stackEnvDefaults,
} from "./lib/stack-ports.mts";
import { resolveStackInstanceId } from "./lib/stack-instance-id.mts";

const projectRoot = resolve(process.cwd());
const xhkitSrc = join(projectRoot, "packages", "xhkit", "src");
ensureEnvFromUser(CARGO_TARGET_ROOT_ENV);

function readStackArg(args) {
  const inline = args.find((arg) => arg.startsWith("--stack="));
  if (inline) return inline.slice("--stack=".length);
  const index = args.indexOf("--stack");
  if (index >= 0) return args[index + 1];
  return undefined;
}

function resolveStack(args) {
  const raw = readStackArg(args) ?? process.env.XIHE_STACK_ID ?? DEFAULT_STACK_ID;
  return applyDatabaseOverride(deriveStack(normalizeStackArg(raw)), process.env);
}

function applyDatabaseOverrideEnv(env, derived) {
  if (derived.databaseSource !== "env") return env;
  env.XIHE_CP_DATASOURCE_URL = derived.env.XIHE_CP_DATASOURCE_URL;
  env.XIHE_PG_DSN = derived.env.XIHE_PG_DSN;
  env.POSTGRES_DB = derived.database;
  return env;
}

function resolveStackHostRoot(derived, env = process.env) {
  const source = env.XIHE_WORKSPACE_HOST_ROOT ?? derived.hostRoot;
  const resolved = resolveHostRoot(projectRoot, source);
  if (!resolved.value) {
    console.error(
      `[stack] ERROR: XIHE_WORKSPACE_HOST_ROOT resolved empty (source=${JSON.stringify(source)}, stack=${derived.stackId})`,
    );
    process.exit(2);
  }
  if (resolved.wasRelative) {
    console.error(
      `[stack] host root: ${JSON.stringify(source)} -> ${resolved.value} (resolved against ${projectRoot})`,
    );
  }
  return resolved.value;
}

function quoteArg(value) {
  const text = String(value);
  return /[\s"]/u.test(text) ? `"${text.replace(/"/g, '""')}"` : text;
}

function launch({ command, args, cwd, env, guard }) {
  const isWindows = process.platform === "win32";
  const direct = command === process.execPath || /\.exe$/i.test(command);
  const hideWindow = process.env.XIHE_DEV_SHOW_CONSOLE !== "1";
  const stdio = guard ? ["inherit", "pipe", "pipe"] : "inherit";
  const child = isWindows && !direct
    ? spawn(process.env.ComSpec ?? "cmd.exe", ["/d", "/s", "/c", [command, ...args].map(quoteArg).join(" ")], {
        cwd,
        env,
        stdio,
        windowsHide: hideWindow,
      })
    : spawn(command, args, { cwd, env, stdio, windowsHide: hideWindow });

  child.once("error", (error) => {
    console.error(`[stack] ERROR: failed to launch ${command}: ${error.message}`);
    process.exit(1);
  });

  let failFast = false;
  if (guard) {
    const TAIL_LIMIT = 8192;
    let tail = "";
    const scan = (chunk) => {
      tail = (tail + chunk.toString()).slice(-TAIL_LIMIT);
      if (failFast) return;
      const rule = guard.rules.find((candidate) => candidate.pattern.test(tail));
      if (!rule) return;
      failFast = true;
      console.error(`[stack] ERROR: ${rule.message}`);
      if (isWindows) {
        spawnSync("taskkill", ["/PID", String(child.pid), "/T", "/F"], { stdio: "ignore" });
      } else {
        child.kill("SIGTERM");
      }
      process.exit(1);
    };
    child.stdout?.on("data", (chunk) => {
      process.stdout.write(chunk);
      scan(chunk);
    });
    child.stderr?.on("data", (chunk) => {
      process.stderr.write(chunk);
      scan(chunk);
    });
  }

  child.once("exit", (code, signal) => {
    if (failFast) return;
    if (signal) {
      console.error(`[stack] ${command} terminated by ${signal}`);
      process.exit(1);
    }
    process.exit(code ?? 0);
  });
}

function runToolSync(command, args, options) {
  const isWindows = process.platform === "win32";
  const direct = command === process.execPath || /\.exe$/i.test(command);
  return isWindows && !direct
    ? spawnSync(process.env.ComSpec ?? "cmd.exe", ["/d", "/s", "/c", [command, ...args].map(quoteArg).join(" ")], options)
    : spawnSync(command, args, options);
}

function describeBuildVerdict(verdict, head) {
  return (
    `file=${verdict.file} commit=${shortSha(verdict.fileCommit) || "(none)"}`
    + ` built=${verdict.builtAt || "(none)"} dirty=${verdict.dirty === null ? "?" : verdict.dirty}`
    + ` head=${shortSha(head.commit) || "(unknown)"} verdict=${verdict.status}`
  );
}

function describeTarget(target, derived, hostRoot) {
  const ports = derived.ports;
  console.error(
    `[stack] ${derived.stackId} target=${target} ui=${ports.ui} cp=${ports.cp} agent=${ports.agent} runtime=${ports.runtime} pg=${ports.postgres}`
    + ` compose=${derived.composeProject} db=${derived.database} log=${derived.logDir} hostRoot=${hostRoot}`,
  );
}

const CP_FAIL_FAST_GUARD = {
  rules: [
    {
      pattern: /\[IDENTITY\][^\n]*result=fail-fast/u,
      message:
        "cp fail-fast detected in the log ([IDENTITY] ... result=fail-fast): the application refused to start"
        + " (deployment identity conflict). Failing now instead of waiting for the readiness timeout.",
    },
  ],
};

const targets = {
  pg: () => ({ command: "docker", args: ["compose", "up", "-d", "--wait", "postgres"], cwd: projectRoot }),
  cp: (effectiveEnv) => ({
    command: "mvn",
    args: [
      "spring-boot:run",
      ...(effectiveEnv.XIHE_CP_TARGET_DIR
        ? ["-Dxihe.target.dir=" + mavenTargetDirArg(effectiveEnv.XIHE_CP_TARGET_DIR)]
        : []),
    ],
    cwd: join(projectRoot, "packages", "control-plane"),
    guard: CP_FAIL_FAST_GUARD,
  }),
  agent: () => ({ command: "uv", args: ["run", "python", "-m", "xihe_agent.main"], cwd: join(projectRoot, "packages", "agent") }),
  runtime: () => ({ command: "cargo", args: ["run", "--bin", "xihe-runtime"], cwd: join(projectRoot, "packages", "runtime") }),
  ui: (effectiveEnv) => {
    const base = [join(xhkitSrc, "dev-ui-host.mts"), "--mode", "dev"];
    if (effectiveEnv[UI_MODE_ENV] === "frozen") base.push("--ui-mode", "frozen");
    return {
      command: process.execPath,
      args: [...base, "--host", "127.0.0.1", "--strictPort"],
      cwd: projectRoot,
    };
  },
  watch: () => ({ command: process.execPath, args: [join(xhkitSrc, "dev-host-watch.mts")], cwd: projectRoot }),
};

const [target, ...rest] = process.argv.slice(2);

if (!target || target === "--help" || target === "-h") {
  console.log("usage: stack-run.mts <pg|cp|agent|runtime|ui|watch> [--stack N] [--set KEY=VALUE ...]");
  console.log("       stack-run.mjs cp [--no-rebuild] [--stack N]");
  console.log("       stack-run.mjs env-json [--stack N]");
  console.log("       stack-run.mjs slots-json");
  console.log("       stack-run.mjs ui-argv   [--stack N] [--ui=dev|frozen]   print the ui argv (no process)");
  console.log("       stack-run.mjs ui-status [--stack N] [--ui=dev|frozen]   dist-vs-HEAD verdict (exit 1 unless fresh)");
  console.log("       ui frozen: --ui=frozen (or XIHE_UI_MODE=frozen) builds dist from HEAD,");
  console.log("       stamps <stack>/ui-build.json, then serves it with `vite preview` (no watcher, no HMR).");
  console.log("       Default stays the Vite dev server — argv is byte-identical when the switch is absent.");
  console.log("       --set accepts only XIHE_CP_PORT / XIHE_AGENT_PORT / XIHE_RUNTIME_PORT (1..65535),");
  console.log("       injected into the subprocess env of the target that consumes the key.");
  console.log("       cp gate: compares classes/META-INF/build-info.properties `commit` with");
  console.log("       git HEAD; stale/missing ⇒ rebuild from HEAD. --no-rebuild keeps the old classes (WARN).");
  console.log("       cp dev runway: devtools restart is disabled by appending");
  console.log("       -Dspring.devtools.restart.enabled=false to JAVA_TOOL_OPTIONS (a real JVM property;");
  console.log("       mvn's own -D does NOT reach the forked app JVM — measured 2026-11-11).");
  console.log("       so an ApplicationRunner failure reaches the exit code; the log is also scanned for");
  console.log("       `[IDENTITY] ... result=fail-fast` and fails at once instead of hanging on readiness.");
  process.exit(target ? 0 : 2);
}

let derived;
try {
  derived = resolveStack(rest);
} catch (error) {
  console.error(`[stack] ERROR: ${error.message}`);
  process.exit(2);
}
let stackInstanceId;
try {
  stackInstanceId = resolveStackInstanceId({ projectRoot, stackId: derived.stackId });
} catch (error) {
  console.error(`[stack] ERROR: ${error.message}`);
  process.exit(2);
}

const STACK_SECRET_TARGETS = new Set(["env-json", "cp", "agent", "runtime", "pg"]);
let stackSecrets = null;
if (STACK_SECRET_TARGETS.has(target)) {
  try {
    stackSecrets = loadOrCreateStackSecrets({
      projectRoot,
      stackId: derived.stackId,
      env: process.env,
    });
  } catch (error) {
    console.error(`[stack] ERROR: ${error.message}`);
    process.exit(2);
  }
}

const baseEnv = withoutStackTokenEnv({ ...process.env, ...stackEnvDefaults(derived, process.env) });
baseEnv.XIHE_INSTANCE_ID = stackInstanceId;
applyDatabaseOverrideEnv(baseEnv, derived);
if (derived.databaseSource === "env") {
  console.error(`[stack] database override ${PG_DATABASE_ENV}=${derived.database} (stack ${derived.stackId})`);
}
baseEnv.XIHE_SEED_ADMIN = baseEnv.XIHE_SEED_ADMIN ?? "true";
const cargoTargetDir = cargoTargetForStack({ stackId: derived.stackId, projectRoot, env: baseEnv });
if (cargoTargetDir) baseEnv.CARGO_TARGET_DIR = cargoTargetDir;
const hostRootResolved = resolveStackHostRoot(derived, baseEnv);
baseEnv.XIHE_WORKSPACE_HOST_ROOT = hostRootResolved;

let setValues = {};
let setWarnings = [];
let setUrlSyncs = [];
try {
  ({ values: setValues, warnings: setWarnings, urlSyncs: setUrlSyncs } = parseStackSetArgs({
    args: rest,
    target,
    env: baseEnv,
    userEnv: process.env,
  }));
} catch (error) {
  console.error(`[stack] ERROR: ${error.message}`);
  process.exit(2);
}

if (target === "env-json") {
  const hostRootResolved = resolveStackHostRoot(derived);
  const env = withoutStackTokenEnv({
    ...stackEnvDefaults(derived, process.env),
    XIHE_WORKSPACE_HOST_ROOT: hostRootResolved,
    ...(cargoTargetDir ? { CARGO_TARGET_DIR: cargoTargetDir } : {}),
    XIHE_SEED_ADMIN: process.env.XIHE_SEED_ADMIN === undefined ? "true" : process.env.XIHE_SEED_ADMIN,
    XIHE_INSTANCE_ID: stackInstanceId,
  });
  applyDatabaseOverrideEnv(env, derived);
  const devAdmin = describeDevAdminSource({
    checkoutRoot: projectRoot,
    env: process.env,
    relative: (absolute) => relative(projectRoot, absolute).replace(/\\/g, "/"),
  });
  process.stdout.write(`${JSON.stringify({
    ...derived,
    env,
    hostRootResolved,
    cargoTargetDir: cargoTargetDir ?? null,
    devAdmin,
    secretsFile: relative(projectRoot, stackSecrets.file).replace(/\\/g, "/"),
    secrets: describeStackSecrets(stackSecrets),
  }, null, 2)}\n`);
  process.exit(0);
}

if (target === "slots-json") {
  process.stdout.write(`${JSON.stringify(STACK_IDS.map((id) => {
    const stack = deriveStack(id);
    return { ...stack, hostRootResolved: resolveStackHostRoot(stack, {}) };
  }), null, 2)}\n`);
  process.exit(0);
}

const UI_MODE_ENV = "XIHE_UI_MODE";
const UI_MODES = new Set(["dev", "frozen"]);

function readUiModeFlag(args) {
  for (const arg of args) {
    if (arg.startsWith("--ui=")) return arg.slice("--ui=".length);
  }
  return undefined;
}

function resolveUiMode({ args, env }) {
  const flag = readUiModeFlag(args);
  const rawEnv = typeof env[UI_MODE_ENV] === "string" && env[UI_MODE_ENV].trim() !== "" ? env[UI_MODE_ENV].trim() : undefined;
  if (flag !== undefined && rawEnv !== undefined) {
    throw new Error(`--ui=${flag} 与 ${UI_MODE_ENV}=${rawEnv} 同时给出：只允许一个来源生效`);
  }
  const mode = flag ?? rawEnv ?? "dev";
  if (!UI_MODES.has(mode)) throw new Error(`unknown UI mode ${JSON.stringify(mode)}; expected dev|frozen`);
  return { mode, source: flag !== undefined ? "flag" : rawEnv !== undefined ? "env" : "default" };
}

function uiBuildStatus({ derived, env }) {
  const head = spawnSync("git", ["rev-parse", "HEAD"], {
    cwd: projectRoot,
    encoding: "utf8",
    windowsHide: true,
  });
  const commit = head.status === 0 ? String(head.stdout ?? "").trim() || null : null;
  const dirtyOut = spawnSync("git", ["status", "--porcelain", "--", "packages/ui"], {
    cwd: projectRoot,
    encoding: "utf8",
    windowsHide: true,
  });
  const dirty = dirtyOut.status === 0 && String(dirtyOut.stdout ?? "").trim() !== "";
  void env;
  const row = readUiBuild({ projectRoot, logDir: derived.logDir, headCommit: commit });
  return { mode: "frozen", ...row, dirty };
}

function buildUiForFrozen(env) {
  console.error("[stack] ui frozen: building dist (pnpm -C packages/ui run build)");
  const result = runToolSync("pnpm", ["-C", "packages/ui", "run", "build"], {
    cwd: projectRoot,
    env,
    stdio: "inherit",
  });
  if (result.status !== 0) {
    console.error(`[stack] ERROR: ui frozen build failed (exit ${result.status ?? "null"}); refusing to serve a stale dist`);
    process.exit(result.status ?? 1);
  }
}

function prepareUiFrozen(env, derived, resolvedMode) {
  if (resolvedMode.mode !== "frozen") return;
  env[UI_MODE_ENV] = "frozen";
  const before = uiBuildStatus({ derived, env });
  console.error(`[stack] ui frozen: verdict=${before.verdict} (${before.reason}) modeSource=${resolvedMode.source}`);
  if (before.verdict === "absent" || before.verdict === "stale") {
    buildUiForFrozen(env);
    const head = spawnSync("git", ["rev-parse", "HEAD"], {
      cwd: projectRoot,
      encoding: "utf8",
      windowsHide: true,
    });
    const commit = head.status === 0 ? String(head.stdout ?? "").trim() : "";
    const dirty = spawnSync("git", ["status", "--porcelain", "--", "packages/ui"], {
      cwd: projectRoot,
      encoding: "utf8",
      windowsHide: true,
    });
    const distMtime = statSync(join(projectRoot, "packages", "ui", "dist", "index.html")).mtimeMs;
    const stamp = {
      commit,
      dirty: dirty.status === 0 && String(dirty.stdout ?? "").trim() !== "",
      builtAt: new Date().toISOString(),
      distMtimeMs: distMtime,
      distDir: join(projectRoot, "packages", "ui", "dist"),
    };
    const stampFile = uiStampPath({ projectRoot, logDir: derived.logDir });
    mkdirSync(dirname(stampFile), { recursive: true });
    writeFileSync(stampFile, `${JSON.stringify(stamp, null, 2)}\n`, "utf8");
    console.error(`[stack] ui frozen: stamped ${stampFile} commit=${shortSha(commit)}`);
  }
  const after = uiBuildStatus({ derived, env });
  if (after.verdict !== "fresh" && after.verdict !== "dirty") {
    console.error(`[stack] ERROR: ui frozen dist still ${after.verdict} (${after.reason}); refusing to serve`);
    process.exit(2);
  }
  if (after.verdict === "dirty") {
    console.error(`[stack] WARNING: ui frozen snapshot includes uncommitted packages/ui changes (${after.reason}); ` +
      "940 的走查前置要求干净树，请在收口后重建再记录 uiBuild.commit");
  }
  env.XIHE_UI_BUILD_COMMIT = after.stamp?.commit ?? "";
  env.XIHE_UI_BUILD_BUILT_AT = after.stamp?.builtAt ?? "";
  console.error(`[stack] ui frozen: serving dist commit=${shortSha(after.stamp?.commit)} built=${after.stamp?.builtAt}`);
}

if (target === "ui-status") {
  const resolvedMode = resolveUiMode({ args: rest, env: baseEnv });
  const status = uiBuildStatus({ derived, env: baseEnv });
  status.modeSource = resolvedMode.source;
  status.runningMode = resolvedMode.mode;
  console.error(`[stack] uiBuild  ${formatUiBuild(status)}`);
  process.stdout.write(`${JSON.stringify(status, null, 2)}\n`);
  process.exit(status.verdict === "fresh" ? 0 : 1);
}

if (target === "ui-argv") {
  let resolvedMode;
  try {
    resolvedMode = resolveUiMode({ args: rest, env: baseEnv });
  } catch (error) {
    console.error(`[stack] ERROR: ${error.message}`);
    process.exit(2);
  }
  const probeEnv = { ...baseEnv, [UI_MODE_ENV]: resolvedMode.mode };
  process.stdout.write(`${JSON.stringify({ mode: resolvedMode.mode, modeSource: resolvedMode.source, argv: targets.ui(probeEnv).args }, null, 2)}\n`);
  process.exit(0);
}

const factory = targets[target];
if (!factory) {
  console.error(`[stack] ERROR: unknown target ${JSON.stringify(target)}; expected ${Object.keys(targets).join(", ")}`);
  process.exit(2);
}

const env = {
  ...withoutStackTokenEnv(baseEnv),
  ...(stackSecrets ? stackSecretEnvForTarget(target, stackSecrets) : {}),
};

if (Object.keys(setValues).length > 0) {
  applySetToEnv(env, setValues);
  console.error(`[stack] --set injected into ${target}: ${Object.keys(setValues).map((key) => `${key}=***`).join(", ")}`);
}
if (setUrlSyncs.length > 0) {
  applyUrlSyncToEnv(env, setUrlSyncs);
  console.error(`[stack] --set re-pointed derived URLs for ${target}: ${setUrlSyncs.map((sync) => sync.key).join(", ")}`);
}
for (const warning of setWarnings) {
  console.error(`[stack] WARNING: ${warning}`);
}

if (target === "agent" || target === "runtime") {
  for (const key of Object.keys(env)) {
    if (isRestrictedServiceEnvKey(key) && !STACK_SECRET_KEYS.includes(key.toUpperCase())) {
      delete env[key];
    }
  }
}

if (target === "agent") {
  for (const key of ["NO_PROXY", "no_proxy"]) {
    if (typeof env[key] === "string" && /[[\]]/.test(env[key])) {
      env[key] = env[key]
        .split(",")
        .map((entry) => entry.trim())
        .filter((entry) => entry && !/[[\]]/.test(entry))
        .join(",");
    }
  }
}

describeTarget(target, derived, hostRootResolved);

if (target === "ui") {
  try {
    prepareUiFrozen(env, derived, resolveUiMode({ args: rest, env }));
  } catch (error) {
    console.error(`[stack] ERROR: ${error.message}`);
    process.exit(2);
  }
}

if (target === "pg") {
  const composeEnv = { ...env, ...(stackSecrets ? stackSecretEnvAll(stackSecrets) : {}) };
  const up = spawnSync("docker", ["compose", "up", "-d", "--wait", "postgres"], {
    cwd: projectRoot,
    env: composeEnv,
    stdio: "inherit",
    windowsHide: true,
  });
  if (up.status !== 0) {
    console.error(`[stack] ERROR: docker compose up postgres failed (exit ${up.status ?? "null"})`);
    process.exit(up.status ?? 1);
  }
  const container = spawnSync("docker", ["compose", "ps", "-q", "postgres"], {
    cwd: projectRoot,
    env: composeEnv,
    encoding: "utf8",
    windowsHide: true,
  });
  const id = (container.stdout ?? "").trim().split(/\r?\n/)[0];
  if (!id) {
    console.error(`[stack] ERROR: ${derived.stackId} postgres container not found after compose up`);
    process.exit(2);
  }
  const owner = spawnSync(
    "docker",
    ["inspect", "--format", '{{index .Config.Labels "com.docker.compose.project"}}', id],
    { encoding: "utf8", windowsHide: true },
  ).stdout.trim();
  const published = spawnSync("docker", ["port", id, "5432/tcp"], {
    encoding: "utf8",
    windowsHide: true,
  }).stdout;
  const portMatches = published
    .split(/\r?\n/)
    .map((line) => line.trim())
    .some((line) => line.endsWith(`:${derived.ports.postgres}`));
  if (owner !== derived.composeProject || !portMatches) {
    console.error(
      `[stack] ERROR: postgres ownership mismatch for ${derived.stackId}: container=${id} project=${owner || "(none)"} expected=${derived.composeProject}`
      + ` port=${derived.ports.postgres} published=${published.trim().replace(/\s+/g, " ") || "(none)"}`,
    );
    process.exit(2);
  }
  const exists = spawnSync(
    "docker",
    ["exec", id, "psql", "-U", "xihe", "-d", "postgres", "-tAc", `SELECT 1 FROM pg_database WHERE datname='${derived.database}'`],
    { encoding: "utf8", windowsHide: true },
  );
  if (exists.status !== 0) {
    console.error(`[stack] ERROR: cannot inspect databases in ${id}: ${(exists.stderr ?? "").trim()}`);
    process.exit(2);
  }
  if (!(exists.stdout ?? "").trim()) {
    const created = spawnSync("docker", ["exec", id, "createdb", "-U", "xihe", derived.database], {
      encoding: "utf8",
      windowsHide: true,
    });
    if (created.status !== 0) {
      console.error(`[stack] ERROR: createdb ${derived.database} failed: ${(created.stderr ?? "").trim()}`);
      process.exit(2);
    }
    console.log(`[stack] created database ${derived.database} in ${derived.stackId}`);
  }

  console.log(`[stack] postgres OK: ${derived.stackId} project=${derived.composeProject} port=${derived.ports.postgres} db=${derived.database}`);
  process.exit(0);
}

function isPortListening(port, timeoutMs = 500) {
  return new Promise((done) => {
    const socket = net.connect({ host: "127.0.0.1", port });
    const finish = (value) => {
      socket.removeAllListeners();
      socket.destroy();
      done(value);
    };
    socket.setTimeout(timeoutMs);
    socket.once("connect", () => finish(true));
    socket.once("timeout", () => finish(false));
    socket.once("error", () => finish(false));
  });
}

const GUARDED_TARGETS = ["cp", "runtime", "agent", "ui"];
if (GUARDED_TARGETS.includes(target) && process.platform === "win32") {
  const envPort = Number(env[`XIHE_${target.toUpperCase()}_PORT`]);
  const port = Number.isInteger(envPort) && envPort > 0 ? envPort : derived.ports[target];
  if (await isPortListening(port)) {
    if (recordedServiceAlive(projectRoot, derived, target)) {
      console.error(
        `[stack] ${derived.stackId} ${target} port ${port} is already running under dev-stack; ` +
          "not killing a healthy service — use `mise run dev:status` / `node packages/xhkit/src/cli.mts dev stack stop` first",
      );
      process.exit(2);
    }
    sweepOrphanProcesses({ derived, reason: `stack-run ${target}`, services: [target], quietWhenIdle: true });
    let freed = !(await isPortListening(port));
    const sweepDeadline = Date.now() + 3000;
    while (!freed && Date.now() < sweepDeadline) {
      await new Promise((done) => setTimeout(done, 250));
      freed = !(await isPortListening(port));
    }
    if (!freed) {
      console.error(`[stack] ${derived.stackId} ${target} port ${port} is still busy after the orphan sweep; see the WARN lines above`);
      process.exit(2);
    }
    console.error(`[stack] ${derived.stackId} ${target} port ${port} freed by the orphan sweep; continuing`);
  }
}

let cpBuildCommitState = null;

if (target === "cp") {
  const cpDir = join(projectRoot, "packages", "control-plane"),
    head = gitHead({ cwd: projectRoot }),
    noRebuild = rest.includes("--no-rebuild");
  const toolOptions = (env.JAVA_TOOL_OPTIONS ?? "").trim();
  const restartOff = "-Dspring.devtools.restart.enabled=false";
  if (!toolOptions.includes(restartOff)) {
    env.JAVA_TOOL_OPTIONS = toolOptions ? `${toolOptions} ${restartOff}` : restartOff;
  }
  const layout = resolveCpTargetDir({
    stackId: derived.stackId,
    env,
    commit: head.commit,
    dirty: head.dirty,
  });
  if (layout.source === "derived") {
    env.XIHE_CP_TARGET_DIR = layout.targetDir;
  }
  const targetDir = cpTargetDir({ projectRoot, env });
  console.error(
    `[stack] cp build dir: ${targetDir} source=${layout.source}`
    + ` stack=${derived.stackId} commit=${shortSha(head.commit) || "(unknown)"} dirty=${head.dirty}`,
  );
  if (layout.source === "unresolved") {
    console.error(
      `[stack] WARNING: ${layout.reason}; falling back to the in-checkout target/ (no isolation)`,
    );
  }
  let verdict = evaluateCpFreshness({ targetDir, headCommit: head.commit });
  console.error(`[stack] cp build-info: ${describeBuildVerdict(verdict, head)}`);
  if (verdict.status === "stale" || verdict.status === "missing" || verdict.status === "dirty") {
    const notFromHead =
      verdict.status === "dirty"
        ? `cp classes were built from a dirty tree (${verdict.reason})`
        : `cp classes are not from HEAD (${verdict.reason})`;
    if (noRebuild) {
      console.error(
        `[stack] WARNING: ${notFromHead}; --no-rebuild keeps them —`
        + " this CP may serve code that develop already fixed",
      );
    } else {
      console.error(
        `[stack] ${notFromHead}; rebuilding from HEAD`
        + " (mvn -q -DskipTests clean compile) — pass --no-rebuild to skip this",
      );
      const rebuild = runToolSync(
        "mvn",
        [
          "-q",
          "-DskipTests",
          "clean",
          "compile",
          ...(env.XIHE_CP_TARGET_DIR
            ? [`-Dxihe.target.dir=${mavenTargetDirArg(env.XIHE_CP_TARGET_DIR)}`]
            : []),
        ],
        { cwd: cpDir, env, stdio: "inherit" },
      );
      if (rebuild.status !== 0) {
        console.error(
          `[stack] ERROR: cp rebuild failed (exit ${rebuild.status ?? "null"}); refusing to boot a stale CP`,
        );
        process.exit(rebuild.status ?? 1);
      }
      if (head.commit) {
        writeBuildInfo({ targetDir, commit: head.commit, dirty: head.dirty });
        console.error(`[stack] cp rebuild OK; stamped ${buildInfoPath(targetDir)}`);
      }
      verdict = evaluateCpFreshness({ targetDir, headCommit: head.commit });
      console.error(`[stack] cp build-info after rebuild: ${describeBuildVerdict(verdict, head)}`);
    }
  } else if (verdict.status === "unverified") {
    console.error(`[stack] WARNING: cp freshness unverified (${verdict.reason}); booting as-is`);
  }
  console.error(
    `[stack] cp.build commit=${shortSha(verdict.fileCommit) || "(none)"}`
    + ` built=${verdict.builtAt || "(none)"}`
    + ` dirty=${verdict.dirty === null ? "?" : verdict.dirty}`,
  );
  try {
    writePointer({
      root: layout.root ?? cpBuildRoot({ env }),
      stackId: derived.stackId,
      pointer: {
        targetDir,
        commit: verdict.fileCommit ?? head.commit ?? null,
        dirty: verdict.dirty ?? head.dirty ?? null,
        verdict: verdict.status,
        builtAt: verdict.builtAt ?? null,
        startedAt: new Date().toISOString(),
        source: layout.source,
      },
    });
  } catch (error) {
    console.error(`[stack] WARNING: could not write the cp build pointer: ${error.message}`);
  }
  cpBuildCommitState = buildCommitForBoot({
    cpBuild: { verdict: verdict.status, targetDir, file: verdict.file ?? null },
  });
}

const currentCommitEnv =
  typeof env[BUILD_COMMIT_ENV] === "string" ? env[BUILD_COMMIT_ENV].trim() : "";

if (target !== "cp" && currentCommitEnv === "") {
  const row = cpBuildForStack({ projectRoot, stackId: derived.stackId, env });
  cpBuildCommitState = buildCommitForBoot({
    cpBuild: { verdict: row.verdict, targetDir: row.targetDir, file: row.file },
  });
}
if (cpBuildCommitState !== null) {
  const nextValue = typeof cpBuildCommitState.value === "string" ? cpBuildCommitState.value : "";
  const override = target === "cp" || currentCommitEnv === "";
  const changed = override && currentCommitEnv !== nextValue;
  if (changed) Object.assign(env, buildCommitEnv(cpBuildCommitState));
  const note = !changed
    ? "unchanged"
    : currentCommitEnv !== ""
      ? `overrode pre-set "${currentCommitEnv}" (post-build verdict wins)`
      : "injected";
  console.error(
    `[stack] ${BUILD_COMMIT_ENV} ${note} — ${describeBuildCommit(cpBuildCommitState)}`,
  );
}

const SERVING_TARGETS = ["cp", "runtime", "agent", "ui", "watch"];

function outputIsCaptured() {
  if (process.stdout.isTTY || process.stderr.isTTY) return false;
  try {
    return !(fstatSync(1).isFile() || fstatSync(2).isFile());
  } catch {
    return false;
  }
}

if (SERVING_TARGETS.includes(target) && outputIsCaptured()) {
  console.error(
    [
      `[stack] WARNING: ${target} is a long-running service, but this process was NOT started in a`,
      "        way that can keep it alive: stdout/stderr are captured by a pipe (neither a terminal",
      "        nor a log file).",
      "        Consequence: the caller owns this process tree. When it returns (job/command ends),",
      "        the tree is reaped and the service exits SILENTLY — no log file on disk, while the",
      "        pid record / lease may still report it as up.",
      "        Do this instead (managed: logs land in .xihe-stacks/<n>/logs/, status/stop work):",
      "          node packages/xhkit/src/dev-stack.mts start --stack <n>",
      "          mise run dev:stack",
      "        Foreground debugging in a terminal is fine — a TTY is not captured.",
      "        After-the-fact check: node packages/xhkit/src/dev-stack.mts status --all --json",
      "        (see AGENTS.md \"长驻服务只能走 dev-stack\")",
    ].join("\n"),
  );
}

launch({ ...factory(env), env });
