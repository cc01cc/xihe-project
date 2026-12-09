import fs from "node:fs";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const projectRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../..");
const uiRoot = path.join(projectRoot, "packages", "ui");
// PLAN-0533: log dir and port come from the derived stack env; defaults keep stack-1 unchanged.
const logsDir = path.resolve(projectRoot, process.env.XIHE_LOG_DIR || "logs");
const logFile = path.join(logsDir, "ui.log");

fs.mkdirSync(logsDir, { recursive: true });
const logStream = fs.createWriteStream(logFile, { flags: "a" });
const viteEntry = path.join(uiRoot, "node_modules", "vite", "bin", "vite.js");

/**
 * task-1119: `--ui-mode` 选本包装的**运行形态**，刻意**不叫** `--mode` ——
 * `--mode` 是 Vite 自己的业务 mode（决定 `loadEnv` 读哪份 `.env.*`），
 * dev 路径必须把它原样透传（HEAD 版就是 `--mode dev`）。
 * 用同一个名字会把「形态」和「env 档」绑死：frozen 想复用 `.env.dev` 就做不到。
 *
 * - `dev`（默认，逐字节保持原行为）：`vite` dev server，源码改动走 HMR。
 * - `frozen`：`vite preview` 只服务已构建的 `dist/`，**不 watch 源码、不得 HMR**。
 *   940 的 F14 就是并行 lane 的 HMR 把走查页面打成解析错误 ⇒ 走查必须跑在这个形态上。
 *   构建本身由 `packages/xhkit/src/stack-run.mts` 在启动前完成并写戳（本文件不决定「用哪份 dist」，
 *   否则就会出现第二份构建判定，和 cp 的 build-info 一样会分叉）。
 */
const UI_MODE_FLAG = "--ui-mode";

function takeUiMode(argv) {
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg === UI_MODE_FLAG) {
      return { mode: argv[index + 1], rest: [...argv.slice(0, index), ...argv.slice(index + 2)] };
    }
    if (arg.startsWith(`${UI_MODE_FLAG}=`)) {
      return { mode: arg.slice(UI_MODE_FLAG.length + 1), rest: [...argv.slice(0, index), ...argv.slice(index + 1)] };
    }
  }
  return { mode: "dev", rest: argv };
}

const parsed = takeUiMode(process.argv.slice(2));
const mode = parsed.mode === undefined ? "dev" : String(parsed.mode);
if (mode !== "dev" && mode !== "frozen") {
  console.error(`[ui] ERROR: unknown ${UI_MODE_FLAG} ${JSON.stringify(parsed.mode)}; expected dev|frozen`);
  process.exit(2);
}
const forwarded = parsed.rest;
const explicitPort = forwarded.some((arg) => arg === "--port" || arg.startsWith("--port="));
if (!explicitPort) {
  forwarded.push("--port", process.env.XIHE_UI_PORT || "12630");
}
if (mode === "frozen") {
  // preview 找不到 dist 时会起一个空服务（页面 404/空白），看上去像「产品坏了」而不是「构建没做」。
  // 所以这里 fail-closed：没有 index.html 就退出，绝不静默服务一份不存在的产物。
  const distIndex = path.join(uiRoot, "dist", "index.html");
  if (!fs.existsSync(distIndex)) {
    console.error(`[ui] ERROR: frozen mode needs a built dist, but ${distIndex} is missing; refusing to serve`);
    logStream.end();
    process.exit(2);
  }
  console.error(`[ui] frozen mode: serving dist via vite preview (no watcher, no HMR) port=${process.env.XIHE_UI_PORT || "12630"}`);
}
// frozen 走 `vite preview`（root 默认 cwd=packages/ui）；dev 仍是原来那个 `vite`（argv 逐字不变）。
const viteArgs = mode === "frozen" ? ["preview", ...forwarded] : [...forwarded];
const spawnOptions = {
  cwd: uiRoot,
  env: process.env,
  stdio: ["inherit", "pipe", "pipe"],
  // Windows: a console child of a console-less parent (agent runner, detached
  // E2E) otherwise pops a new terminal window. Interactive dev can opt back in
  // with XIHE_DEV_SHOW_CONSOLE=1.
  windowsHide: true,
};
if (process.env.XIHE_DEV_SHOW_CONSOLE === "1") spawnOptions.windowsHide = false;
const child = spawn(process.execPath, [viteEntry, ...viteArgs], spawnOptions);

function write(chunk, target) {
  target.write(chunk);
  logStream.write(chunk);
}

child.stdout?.on("data", (chunk) => write(chunk, process.stdout));
child.stderr?.on("data", (chunk) => write(chunk, process.stderr));

let stopping = false;
function stop(signal) {
  if (stopping || child.exitCode !== null) return;
  stopping = true;
  if (process.platform === "win32") {
    spawnSync("taskkill", ["/PID", String(child.pid), "/T", "/F"], {
      cwd: projectRoot,
      stdio: "ignore",
      windowsHide: true,
    });
  } else {
    child.kill(signal);
  }
}

process.once("SIGINT", () => stop("SIGINT"));
process.once("SIGTERM", () => stop("SIGTERM"));

child.once("error", (error) => {
  write(`${error.stack ?? error.message}\n`, process.stderr);
});
child.once("exit", (code, signal) => {
  logStream.end();
  process.exit(code ?? (signal ? 1 : 0));
});
