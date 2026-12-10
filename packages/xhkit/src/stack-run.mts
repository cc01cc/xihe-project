#!/usr/bin/env node
/**
 * XH host 服务启动器（PLAN-0533 方案 A）。
 *
 * 职责：读 XIHE_STACK_ID（或 --stack N）→ 调 workspace SSOT 的 deriveStack()
 * → 只补缺省 env（不覆盖已存在的 env）→ 以派生后的环境启动原命令。
 *
 * 用法：
 *   node packages/xhkit/src/stack-run.mts <pg|cp|agent|runtime|ui|watch>
 *   node packages/xhkit/src/stack-run.mts env-json [--stack N]   给 PowerShell 脚本用的派生值 JSON
 *   node packages/xhkit/src/stack-run.mts slots-json            全部已登记栈槽位（给 preflight）
 *
 * 契约：本文件不定义端口，全部来自仓库内 `packages/xhkit/src/lib/stack-ports.mts` 的
 * deriveStack()（PLAN-0612：端口事实源归 A03，不再向上查找 one 工作区）。
 */
import { spawn, spawnSync } from "node:child_process";
import { fstatSync } from "node:fs";
import net from "node:net";
import { dirname, join, relative, resolve } from "node:path";
import { resolveHostRoot } from "./host-root.mts";
import {
  STACK_SERVICE_TOKEN_KEYS,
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
// task-283：单目标路径的构建戳注入。与 dev-stack.mjs:406 共用 build-commit-env.mjs 的
// **同一个**实现（D-896「能派生就不复制」）——这里只决定「什么时候调」，不重写解析逻辑。
import {
  BUILD_COMMIT_ENV,
  buildCommitEnv,
  buildCommitForBoot,
  cpBuildForStack,
  describeBuildCommit,
} from "./lib/build-commit-env.mts";
import { recordedServiceAlive, sweepOrphanProcesses } from "./lib/stack-orphan.mts";
// PLAN-0770 INV-3：dev 管理员凭据的来源可观测（只读、非密）。与 dev-stack 共用同一条解析链。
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
// task-234 B：直启路径（不经 mise）时 process env 缺 `XH_CARGO_TARGET_ROOT` ⇒ 兜底读 User 级 env，
// 否则下游 cargoTargetForStack 会回落 `<one>/.tmp/cargo-target`（fail-open：读不到保持原行为）。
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

/**
 * task-853：`XIHE_PG_DATABASE` 一旦生效，就必须压过 OS env 里可能残留的
 * `XIHE_CP_DATASOURCE_URL` / `XIHE_PG_DSN` / `POSTGRES_DB`（`stackEnvDefaults` 只补缺省，
 * 不覆盖已有值）。覆盖的是同一个栈连哪个库，端口与 compose 项目不动。
 */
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
  // Windows: a console child of a console-less parent (agent runner, detached
  // E2E, CI) otherwise pops a new terminal window for every service. Interactive
  // dev can opt back in with XIHE_DEV_SHOW_CONSOLE=1.
  const hideWindow = process.env.XIHE_DEV_SHOW_CONSOLE !== "1";
  // task-11 C: a guard needs to read the child's output, so it tees both streams back to ours.
  // Without a guard this stays exactly "inherit" (byte-for-byte the old behaviour).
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

  // task-11 C: fail as soon as the log proves the application refused to start, instead of letting
  // the caller (dev-stack) poll a port for the full readiness budget. `exit code` alone is not
  // enough on the dev runway — that is the whole point of this probe.
  let failFast = false;
  if (guard) {
    const TAIL_LIMIT = 8192;
    let tail = "";
    const scan = (chunk) => {
      // Keep a bounded tail: the marker line and its neighbours are what matters, not the whole log.
      tail = (tail + chunk.toString()).slice(-TAIL_LIMIT);
      if (failFast) return;
      const rule = guard.rules.find((candidate) => candidate.pattern.test(tail));
      if (!rule) return;
      failFast = true;
      console.error(`[stack] ERROR: ${rule.message}`);
      // Take the whole tree down: `mvn` still owns the JVM that `spring-boot:run` forked.
      if (isWindows) {
        spawnSync("taskkill", ["/PID", String(child.pid), "/T", "/F"], { stdio: "ignore" });
      } else {
        child.kill("SIGTERM");
      }
      process.exit(1);
    };
    // Tee (not swallow): the console output and dev-stack's per-service log files must not change.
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
    // The probe already decided (and exited 1); do not let the late exit event rewrite that.
    if (failFast) return;
    if (signal) {
      console.error(`[stack] ${command} terminated by ${signal}`);
      process.exit(1);
    }
    process.exit(code ?? 0);
  });
}

/** Same launcher shape as `launch()`, but blocking — used by the CP freshness rebuild. */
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

// task-11 C（D-949 第 24 条）：dev 形态的「进程已退出即提前失败」探针。
//
// A 让正常失败回到退出码（见 targets.cp 的 -Dspring.devtools.restart.enabled=false）；但
// **只看退出码不足以兜住 devtools**：只要 restart 又被打开（或 devtools 行为再变），`mvn
// spring-boot:run` 就会在应用已 fail-fast 之后仍然 exit 0。所以再从**日志**兜一层：见到
// `[IDENTITY] ... result=fail-fast` 立即判失败，不等 dev-stack 的 readiness 超时（默认 600s）。
//
// 只在 cp 上开：agent/runtime/ui 没有这条吞异常的路径，它们的 stdio 保持 inherit 原样。
const CP_FAIL_FAST_GUARD = {
  rules: [
    {
      // InstanceIdentityService.java:124 / :143 的固定日志行：`[IDENTITY] event=instance_identity_mismatch result=fail-fast`
      // （该行按设计不含 UUID/身份值，匹配它不会把敏感值带进日志判断）。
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
    // dev 形态必须让 ApplicationRunner 的失败可见（task-11 / D-949 第 24 条）：
    // spring-boot-devtools 的 RestartLauncher 把 forked `main` 抛出的 Throwable 存进 error 字段后
    // return（不重抛、不 System.exit），Restarter.restart() 只 return launcher.getError() ⇒ 应用打出
    // 「Application run failed」之后 `mvn spring-boot:run` 仍然 exit 0 / BUILD SUCCESS。于是
    // InstanceIdentityInitializer 的 fail-fast 契约在 dev 跑道上静默失效（M1-3 的 C7① 正是被它挡住）。
    // 关掉 devtools restart 让失败回到进程退出码；代价 = 失去 dev 热重启（本项目 CP 改代码本来就靠重启）。
    // prod 形态（`java -jar`，无 devtools）本已正确，不经过本分支，行为不变。
    //
    // 注入形态见本文件 `if (target === "cp")` 块：`JAVA_TOOL_OPTIONS` 追加
    // `-Dspring.devtools.restart.enabled=false`（JVM 在 main 前落成系统属性）。
    // 注意 mvn 命令行上的 `-Dspring.devtools.restart.enabled=false` **无效**（只到 Maven 自己），
    // 四种形态的实测记录见该块注释。
    //
    // -Dxihe.target.dir：把 CP 的构建输出（target/）放到快卷上。
    // 背景：H: 是 ReFS，每文件写 56-170ms，CP 冷编译在 H: 上要 ~8 分钟；C: 上 ~15s。
    // BL-253 L3：值来自本脚本的派生（每栈每 commit 一个目录），显式 env 仍最优先。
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
  // task-1119：默认 argv 与 HEAD 逐字节相同（`--mode dev` 是 Vite 自己的 env 档，必须保留）；
  // frozen 只**追加**一个 `--ui-mode frozen`。两个名字分开是刻意的：`--mode` 决定读哪份
  // `.env.*`（走查要看 dev 档），`--ui-mode` 只决定「dev server 还是 preview 静态服务」。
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
  console.log("       ui frozen (task-1119): --ui=frozen (or XIHE_UI_MODE=frozen) builds dist from HEAD,");
  console.log("       stamps <stack>/ui-build.json, then serves it with `vite preview` (no watcher, no HMR).");
  console.log("       Default stays the Vite dev server — argv is byte-identical when the switch is absent.");
  console.log("       --set accepts only XIHE_CP_PORT / XIHE_AGENT_PORT / XIHE_RUNTIME_PORT (1..65535),");
  console.log("       injected into the subprocess env of the target that consumes the key.");
  console.log("       cp gate (PLAN-0662): compares classes/META-INF/build-info.properties `commit` with");
  console.log("       git HEAD; stale/missing ⇒ rebuild from HEAD. --no-rebuild keeps the old classes (WARN).");
  console.log("       cp dev runway (task-11): devtools restart is disabled by appending");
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

// T3.1a A0: every entry that can spawn a service first materialises this
// stack's secrets file. Read-only subcommands (ui-argv/ui-status/slots-json)
// stay side-effect free; `env-json` reports metadata only, never values.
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

// PLAN-0574 M4: `--set KEY=VALUE` bootstrap overrides. The base env (OS env +
// derived stack defaults) is assembled first so the parser can tell launcher
// derived connection URLs (re-pointed to the new port) from user-provided ones
// (kept, with a warning). Every check runs before anything is launched; an
// unsupported key/value/target combination exits without starting a process,
// and error messages never echo the provided value.
const baseEnv = withoutStackTokenEnv({ ...process.env, ...stackEnvDefaults(derived, process.env) });
baseEnv.XIHE_INSTANCE_ID = stackInstanceId;
applyDatabaseOverrideEnv(baseEnv, derived);
if (derived.databaseSource === "env") {
  console.error(`[stack] database override ${PG_DATABASE_ENV}=${derived.database} (stack ${derived.stackId})`);
}
// task-172 (D-1532 ④): the dev lanes keep the "an empty database already has an admin"
// convention. packages/xhkit/src/dev-stack.mts (§dev 管理员密码自动注入) injects only
// XIHE_DEV_ADMIN_PASSWORD and expects DataSeeder to create the row, and reset-admin is
// UPDATE-only (missing row => exit 3) => without this the first stack start on an empty
// database leaves nobody able to log in.
// This is a **lane** decision, not the product default: application.properties still ships
// cp.bootstrap.seed-admin=${XIHE_SEED_ADMIN:false} (a fresh install must reach /onboarding).
// An explicit XIHE_SEED_ADMIN from the operator always wins (that is why this only fills
// the gap when the key is absent).
baseEnv.XIHE_SEED_ADMIN = baseEnv.XIHE_SEED_ADMIN ?? "true";
// PLAN-0656 R1: every non-default stack gets its own cargo target so its
// `cargo run --bin xihe-runtime` never overwrites the binary another stack is
// executing (BL-221: `os error 5` on the shared target-dir). CARGO_TARGET_DIR
// outranks `.cargo/config.toml`; the default stack and any pre-set override keep
// their current behavior unchanged.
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
    // task-172: same dev-lane seed default as baseEnv below, so the consumers of env-json
    // (reset-admin.ps1, ops scripts) read the same picture the spawned CP will get.
    XIHE_SEED_ADMIN: process.env.XIHE_SEED_ADMIN === undefined ? "true" : process.env.XIHE_SEED_ADMIN,
    XIHE_INSTANCE_ID: stackInstanceId,
  });
  applyDatabaseOverrideEnv(env, derived);
  // PLAN-0770：附上 dev 管理员凭据的来源元数据（**非密**：身份 / 层级 / 相对路径 / 布尔），
  // 让 `env-json` 的消费者（reset-admin.ps1、运维脚本）能一并回答「这套栈的钥匙从哪来」。
  // 只读：不生成、不落盘、不含值/长度/hash。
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

/* ------------------------------------------------ UI frozen build (task-1119) */

// 940-F14（P0）：走查被并行 lane 的 Vite HMR 打成解析错误 ⇒ 栈里从来没有「冻结构建载体」。
// 本段把「一次 build + vite preview」接成可选的 `frozen` 形态，并把 dist 与 HEAD 绑定。
//
// 为什么放在 launcher 而不是 dev-ui-host：构建判定必须只有一处（同 cp 的 build-info）。
// dev-ui-host 只负责「按形态起 vite」，它不决定用哪份 dist。
// 形态来源两个（只允许一个生效，与 `--cp-no-rebuild` 同纪律）：
//   `--ui=frozen`（只对 `stack-run.mjs ui` 直启；dev-stack 会拒绝未知参数，那边用 env）
//   `XIHE_UI_MODE=frozen`（dev-stack / mise 透传的唯一形态）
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
  // 判定只有一份实现（lib/ui-build-info.mjs）：`dev-stack status` 的 uiBuild 行用的是同一个函数。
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

/**
 * frozen 模式的前置：**先证 dist 来自 HEAD，再允许 preview 服务它**。
 * 反证（卡面要求 2）：不绑 HEAD 的 frozen = 页面看着正常、代码是旧的，比 dev server 更危险。
 */
function prepareUiFrozen(env, derived, resolvedMode) {
  if (resolvedMode.mode !== "frozen") return;
  env[UI_MODE_ENV] = "frozen";
  const before = uiBuildStatus({ derived, env });
  console.error(`[stack] ui frozen: verdict=${before.verdict} (${before.reason}) modeSource=${resolvedMode.source}`);
  // 重建集 = `absent | stale`。`dirty` **不触发重建**：脏树的戳本来就会一直 dirty，
  // 每次都重建 = 每次 start 都付一遍 build（且结果仍 dirty），代价换不来任何新信息。
  // 这里只如实标注（下面的 WARNING），由 940 的「干净树」前置负责拦掉脏快照。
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
  // `dirty` 是「这次构建的树里有未提交改动」的**如实标注**，不是失效：本卡的判据是
  // 「dist 与 HEAD 绑定」（stale ↔ fresh），而 940 的开跑前置本来就要求干净树。
  // 若把 dirty 也 fail-closed，frozen 就只能在干净树上起，无法在并行 lane 写 UI 时
  // 隔离出快照 —— 那正是本卡要解决的问题（F14 就是被并行 lane 打断的）。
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
  // 人类可读行与 `dev-stack status` 的 uiBuild 行同措辞（同一 formatUiBuild）。
  console.error(`[stack] uiBuild  ${formatUiBuild(status)}`);
  process.stdout.write(`${JSON.stringify(status, null, 2)}\n`);
  process.exit(status.verdict === "fresh" ? 0 : 1);
}

// 只读：把将要 spawn 的 UI argv 打出来。用途是**机器判定**「默认路径逐字等价」
// （卡面要求 4）——不起进程、不建 dist，因此可以在任何树、任何时刻复跑。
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

// CLI --set wins over the OS env and the derived stack defaults (priority:
// CLI --set > OS env > .env chain > defaults). The value travels as the
// subprocess's own environment variable, so every consumer (Spring placeholder
// or pure getenv, Agent import-time constant, Rust env::var) sees it. Derived
// connection URLs are re-pointed to the new port so the consuming side follows;
// user-provided URLs are kept and reported via warnings.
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
    // The generic filter exists for provider keys and database credentials.
    // The target-specific directional token was added by envForTarget above.
    if (isRestrictedServiceEnvKey(key) && !STACK_SERVICE_TOKEN_KEYS.includes(key.toUpperCase())) {
      delete env[key];
    }
  }
}

// The agent's httpx builds URLPatterns from NO_PROXY; a bracketed IPv6 entry such
// as `[::1]` is parsed as a URL and aborts startup (`Invalid port: ':1]'`).
// Drop only those malformed entries; keep the rest of the bypass list and the
// outbound proxies.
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

// task-1119：frozen 的前置（构建 + 写戳）必须在 `launch()` 之前完成；dev 路径在这里是空操作。
if (target === "ui") {
  try {
    prepareUiFrozen(env, derived, resolveUiMode({ args: rest, env }));
  } catch (error) {
    console.error(`[stack] ERROR: ${error.message}`);
    process.exit(2);
  }
}

// T3.3: PostgreSQL must belong to this stack's compose project and listen on the
// derived port. A stale container from another project on the same port would
// otherwise silently serve the wrong database.
if (target === "pg") {
  // Compose interpolates every `:?must be set` key in the file before it
  // selects a service, so the postgres-only invocation still needs all three
  // keys present in its process env. They are not passed into the container.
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
  // Every stack owns `xihe_<n>`, including stack-1 (2026-10-20 user ruling).
  // A fresh volume only creates the container's default DB, so create the
  // stack DB on first use.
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

// PLAN-0656 R5: `mise run dev` (and any direct `stack-run <service>`) launches
// services through THIS script, not through dev-stack — the R3 sweep in dev-stack never
// ran on this path, and a leftover runtime from a crashed stop blocked the port (0648
// lane, second incident). Guard every service launch the same way: if our port is busy,
// a healthy dev-stack-managed service is reported and left alone; anything else that
// matches this stack's service profile is an orphan and is swept.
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

// PLAN-0662 L2: **the** dev-stack build freshness gate, and the only one.
//
// `mise run dev` and the detached `dev:stack` supervisor all
// end up here (`dev-stack.mjs` spawns `stack-run.mjs cp`), so the decision lives in exactly one
// place. Before Maven boots the service we compare the stamp the previous build left in
// `classes/META-INF/build-info.properties` with `git rev-parse HEAD`:
//
//   fresh   → boot as-is (hot restart stays fast; BL-240 came from *pretending* an old tree was
//             current, not from restarting)
//   stale   → default **rebuild** from HEAD, so "restart" always means "latest"
//   missing → same as stale: a tree nobody stamped cannot be proven current
//   HEAD unknown (no git) → WARN and boot; rebuilding forever would not fix it
//
// `--no-rebuild` downgrades stale/missing to a WARN and continues — the escape hatch for
// "I know the tree is old and I need this stack up now", which must stay visible in the log.
// task-283：本目标的「本次构建 commit」注入态。cp 分支里在**重建之后**赋值（那时 verdict
// 才是权威的，见下方 gate 注释）；非 cp 目标在 launch 前用 .current/构建目录解析。
let cpBuildCommitState = null;

if (target === "cp") {
  const cpDir = join(projectRoot, "packages", "control-plane"),
    head = gitHead({ cwd: projectRoot }),
    noRebuild = rest.includes("--no-rebuild");
  // task-11 A（D-949 第 24 条）：dev 跑道关掉 devtools restart，让 ApplicationRunner 的失败回到退出码。
  //
  // 为什么是 JAVA_TOOL_OPTIONS —— 四种形态逐一实测（2026-11-11 20:45–20:50；判据 = 日志线程名
  // `[restartedMain]` vs `[main]` + `mvn` 退出码）：
  //   ① mvn 命令行 `-Dspring.devtools.restart.enabled=false` ⇒ 仍 restartedMain / BUILD SUCCESS（**无效**）
  //      —— 那只是 Maven 自己的属性，不进 fork 出的应用 JVM。
  //   ② env `SPRING_DEVTOOLS_RESTART_ENABLED=false`           ⇒ 仍 restartedMain / BUILD SUCCESS（**无效**）
  //      —— devtools 在 ApplicationStartingEvent 就判这个开关，早于 config 文件与命令行参数装配。
  //   ③ 程序参数 `--spring.devtools.restart.enabled=false`    ⇒ 仍 restartedMain / BUILD SUCCESS（**无效**）
  //   ④ `-Dspring-boot.run.jvmArguments=...`                  ⇒ [main] / BUILD FAILURE / exit 1（有效）
  //      但 pom 的 run goal **已配** jvmArguments（datasource url、hibernate dialect、XIHE_LOAD_DOTENV 等），
  //      命令行会整体覆盖它 ⇒ 静默丢掉那些 flag。不能用。
  //   ⑤ JAVA_TOOL_OPTIONS（本方案）                            ⇒ [main] / BUILD FAILURE / exit 1（有效）
  //      JVM 在 main 之前把 -D 落成系统属性；子进程继承 env；不碰 pom 的 jvmArguments。
  // 已有 JAVA_TOOL_OPTIONS 时**追加**而不是覆盖（别人的调优参数不能被我们抹掉）。
  const toolOptions = (env.JAVA_TOOL_OPTIONS ?? "").trim();
  const restartOff = "-Dspring.devtools.restart.enabled=false";
  if (!toolOptions.includes(restartOff)) {
    env.JAVA_TOOL_OPTIONS = toolOptions ? `${toolOptions} ${restartOff}` : restartOff;
  }
  // BL-253 L3: derive this stack's own build dir **before** Maven runs, so two stacks never
  // compile into one directory again. Priority: explicit XIHE_CP_TARGET_DIR (rollback channel,
  // untouched) → `<root>/<stackId>/<sha12>[-dirty]`. Setting it on the effective env here is what
  // also fixes the old `dev-stack` gap: detached stacks spawn this script, so they get the same
  // derivation as `mise run dev` — no second implementation, no in-checkout target/.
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
    `[stack] cp build dir (BL-253 L3): ${targetDir} source=${layout.source}`
    + ` stack=${derived.stackId} commit=${shortSha(head.commit) || "(unknown)"} dirty=${head.dirty}`,
  );
  if (layout.source === "unresolved") {
    console.error(
      `[stack] WARNING: ${layout.reason}; falling back to the in-checkout target/ (no isolation)`,
    );
  }
  let verdict = evaluateCpFreshness({ targetDir, headCommit: head.commit });
  console.error(`[stack] cp build-info: ${describeBuildVerdict(verdict, head)}`);
  // BL-325: `dirty` joins stale/missing in the rebuild set — a build stamped from the right commit
  // but a dirty tree is not what HEAD says. Consumers must branch on `!== "fresh"` here.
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
      // Stamp only after a successful compile: a failed build keeps the previous stamp, so the
      // next start sees stale classes instead of a false "fresh".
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
  // PLAN-0662 L1: one line in the stack log naming the build about to serve traffic.
  console.error(
    `[stack] cp.build commit=${shortSha(verdict.fileCommit) || "(none)"}`
    + ` built=${verdict.builtAt || "(none)"}`
    + ` dirty=${verdict.dirty === null ? "?" : verdict.dirty}`,
  );
  // BL-253 L3: record which dir this start uses. This is a **launcher-written fact about the last
  // start** (status + external-E2E assertion read it) — not an introspection of the running JVM.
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
  // task-283 **A 案**：注入点必须在**重建之后**。
  // 判据来源是上面 gate 的最终 `verdict`（重建后会重新 evaluate），所以此刻「将要运行的 classes」
  // 已经确定 ⇒ 从 `targetDir` 的戳读 commit 才是真话。task-61 的教训正是反例：在 mvn **之前**读
  // 指针里的 sha，结果跑的是 `850a011cb…` 却注入 `be2cd4e9…`。
  cpBuildCommitState = buildCommitForBoot({
    cpBuild: { verdict: verdict.status, targetDir, file: verdict.file ?? null },
  });
}

const currentCommitEnv =
  typeof env[BUILD_COMMIT_ENV] === "string" ? env[BUILD_COMMIT_ENV].trim() : "";

// task-283 **归属规则（谁说了算）** —— 这一条是「修根不许重开 task-61」的关键，不是可选优化。
//
// cp 目标：**本进程的构建门说了算**，覆盖已有的值。
//   为什么不能「调用方给了就照用」：整栈路径（`dev-stack.mjs`）在 start 前就把它对
//   `cpBuildFor()` 的**预测**塞进 childEnv，再 spawn `stack-run cp`。那个预测是**重建之前**的读数。
//   若两步之间 HEAD 前进 / 树变脏，本进程会真的执行 `clean compile`，但「不覆盖已有值」会让它保留
//   那个**旧的预测** ⇒ 跑的是新构建、报的是旧 sha ⇒ 正是 task-61 那起事故
//   （进程跑 `850a011cb…` 却注入 `be2cd4e9…`）的形状，只是换了个入口。
//   代价与取舍：`stack-run cp` 是**开发跑道**的构建门，部署面的 env-first 覆盖走 `pkg/launcher.mjs`
//   （PLAN-0534 的兼容位在那里，本文件不碰）。所以这里让构建门赢，不削弱部署契约。
//   守的是「宁可没有值，不可报错值」：verdict 非 fresh ⇒ 仍是空串，绝不凑一个 sha。
//
// 非 cp 目标（agent/runtime/ui）：**只补缺省**（与 `stackEnvDefaults` 同一口径）。它们没有自己的
//   构建戳，取本栈 CP 的戳 —— 这正是整栈路径「三个服务共用一份 childEnv」的口径，两路径读数才一致。
//
// 判据是**空串**而不是「键不存在」（判据①的接缝）：整栈路径的 `childEnv` 在 start 前就冻结，里面带
// 的是 `buildCommitEnv` 恒产出的 `''`（`unknownBuildCommit` 形态 = 「已分配但当时还不知道」）。
// 只认「键不存在」会让子进程保留那个**启动前**的空串 ⇒ `modules.agent/runtime.commit` 仍为 null，
// 而 `modules.cp.commit` 已是真值 ⇒ 同一个响应里三个模块自相矛盾。
if (target !== "cp" && currentCommitEnv === "") {
  const row = cpBuildForStack({ projectRoot, stackId: derived.stackId, env });
  cpBuildCommitState = buildCommitForBoot({
    cpBuild: { verdict: row.verdict, targetDir: row.targetDir, file: row.file },
  });
}
if (cpBuildCommitState !== null) {
  const nextValue = typeof cpBuildCommitState.value === "string" ? cpBuildCommitState.value : "";
  // cp：构建门权威（可能是空串，表示「不敢报」）；其余目标：不覆盖已有的非空值。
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

// task-64 (D-1715): a service started from a **captured** pipe dies with its caller.
//
// This script is a first-class entry — the `dev:start:*` mise tasks and PLAN-0656 R5's
// "any direct `stack-run <service>`" both run it — and by design it never opens a log file:
// the destination is the CALLER's stdout/stderr (see `launch()`: `stdio: "inherit"` unless a
// guard demands pipes). `dev-stack.mjs` is therefore what owns the log files: it redirects our
// stdout/stderr into `.xihe-stacks/<n>/logs/*.{out,err}.log` *before* spawning us (Windows:
// `cmd 1> file 2> file`; POSIX: `openSync` fds) and detaches the whole tree.
//
// The trap this warns about: a one-shot caller that captures us through a **pipe** (a background
// job, an agent tool call, `| tee`) gets neither — nothing lands on disk, and the tree is reaped
// the moment the caller returns, so the service exits SILENTLY while the pid record / lease still
// claim it is up (ui-5 hit exactly this: log frozen *before* the start line, agent pid recorded
// but dead, lease still `phase: started`).
// We cannot detect "my caller will reap me"; "my output is captured by a pipe" IS measurable and
// is precisely the shape that cannot survive — so say it out loud instead of starting a doomed
// process quietly. Warn only (never refuse): a pipe is not proof of a bad caller, and refusing
// here would break `mise run dev:start:*` under any harness that captures task output.
const SERVING_TARGETS = ["cp", "runtime", "agent", "ui", "watch"];

function outputIsCaptured() {
  // A terminal (foreground debugging) and a regular file (dev-stack's redirection) both keep us
  // observable; only a pipe/socket means "another process owns this tree and is reading my output".
  if (process.stdout.isTTY || process.stderr.isTTY) return false;
  try {
    return !(fstatSync(1).isFile() || fstatSync(2).isFile());
  } catch {
    // fstat unavailable (fd closed/replaced) — stay silent rather than invent a warning.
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
      "        (task-64 / D-1715; see AGENTS.md \"长驻服务只能走 dev-stack\")",
    ].join("\n"),
  );
}

launch({ ...factory(env), env });
