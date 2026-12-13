/**
 * Target table and process plumbing for `stack-run`: the shell-safe launcher, the CP
 * fail-fast log guard, the per-target argv table, and UI mode resolution plus the
 * frozen-UI build. Split out of stack-run.mts to keep the entry under the 500-line
 * product budget; stack-run.mts imports the same symbols it used to declare locally.
 */
import { spawn, spawnSync } from "node:child_process";
import { mkdirSync, statSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { mavenTargetDirArg, shortSha } from "./lib/cp-build-info.mts";
import { readUiBuild, uiStampPath } from "./lib/ui-build-info.mts";

const projectRoot = resolve(process.cwd());
const xhkitSrc = join(projectRoot, "packages", "xhkit", "src");


export function quoteArg(value) {
  const text = String(value);
  return /[\s"]/u.test(text) ? `"${text.replace(/"/g, '""')}"` : text;
}

export function launch({ command, args, cwd, env, guard }) {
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

export function runToolSync(command, args, options) {
  const isWindows = process.platform === "win32";
  const direct = command === process.execPath || /\.exe$/i.test(command);
  return isWindows && !direct
    ? spawnSync(process.env.ComSpec ?? "cmd.exe", ["/d", "/s", "/c", [command, ...args].map(quoteArg).join(" ")], options)
    : spawnSync(command, args, options);
}

export function describeBuildVerdict(verdict, head) {
  return (
    `file=${verdict.file} commit=${shortSha(verdict.fileCommit) || "(none)"}`
    + ` built=${verdict.builtAt || "(none)"} dirty=${verdict.dirty === null ? "?" : verdict.dirty}`
    + ` head=${shortSha(head.commit) || "(unknown)"} verdict=${verdict.status}`
  );
}

export function describeTarget(target, derived, hostRoot) {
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

export const targets = {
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

export const UI_MODE_ENV = "XIHE_UI_MODE";
const UI_MODES = new Set(["dev", "frozen"]);

export function readUiModeFlag(args) {
  for (const arg of args) {
    if (arg.startsWith("--ui=")) return arg.slice("--ui=".length);
  }
  return undefined;
}

export function resolveUiMode({ args, env }) {
  const flag = readUiModeFlag(args);
  const rawEnv = typeof env[UI_MODE_ENV] === "string" && env[UI_MODE_ENV].trim() !== "" ? env[UI_MODE_ENV].trim() : undefined;
  if (flag !== undefined && rawEnv !== undefined) {
    throw new Error(`--ui=${flag} 与 ${UI_MODE_ENV}=${rawEnv} 同时给出：只允许一个来源生效`);
  }
  const mode = flag ?? rawEnv ?? "dev";
  if (!UI_MODES.has(mode)) throw new Error(`unknown UI mode ${JSON.stringify(mode)}; expected dev|frozen`);
  return { mode, source: flag !== undefined ? "flag" : rawEnv !== undefined ? "env" : "default" };
}

export function uiBuildStatus({ derived, env }) {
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

export function buildUiForFrozen(env) {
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

export function prepareUiFrozen(env, derived, resolvedMode) {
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
