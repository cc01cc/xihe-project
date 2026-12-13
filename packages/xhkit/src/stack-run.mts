#!/usr/bin/env node
import { spawnSync } from "node:child_process";
import { fstatSync } from "node:fs";
import net from "node:net";
import { relative, resolve } from "node:path";
import { resolveHostRoot } from "./host-root.mts";
import {
  STACK_SECRET_KEYS,
  isRestrictedServiceEnvKey,
  withoutStackTokenEnv,
} from "./lib/env.mts";
import {
  describeStackSecrets,
  loadOrCreateStackSecrets,
  stackSecretEnvAll,
  stackSecretEnvForTarget,
} from "./lib/stack-secrets.mts";
import { ensureEnvFromUser } from "./lib/env.mts";
import { applySetToEnv, applyUrlSyncToEnv, parseStackSetArgs } from "./lib/stack-set.mts";
import { CARGO_TARGET_ROOT_ENV, cargoTargetForStack } from "./lib/stack-cargo-target.mts";
import { recordedServiceAlive, sweepOrphanProcesses } from "./lib/stack-orphan.mts";
import { describeDevAdminSource } from "./lib/dev-admin-password.mts";
import {
  BUILD_COMMIT_ENV,
  buildCommitEnv,
  buildCommitForBoot,
  cpBuildForStack,
  describeBuildCommit,
} from "./lib/build-commit-env.mts";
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
import { formatUiBuild } from "./lib/ui-build-info.mts";
import {
  UI_MODE_ENV,
  describeTarget,
  launch,
  prepareUiFrozen,
  resolveUiMode,
  targets,
  uiBuildStatus,
} from "./stack-run-targets.mts";
import { prepareCpBoot } from "./stack-run-cp.mts";

const projectRoot = resolve(process.cwd());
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
  cpBuildCommitState = prepareCpBoot({ rest, env, derived, projectRoot });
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
