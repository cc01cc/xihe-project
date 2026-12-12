import fs from "node:fs";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const projectRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../..");
const uiRoot = path.join(projectRoot, "packages", "ui");
const logsDir = path.resolve(projectRoot, process.env.XIHE_LOG_DIR || "logs");
const logFile = path.join(logsDir, "ui.log");

fs.mkdirSync(logsDir, { recursive: true });
const logStream = fs.createWriteStream(logFile, { flags: "a" });
const viteEntry = path.join(uiRoot, "node_modules", "vite", "bin", "vite.js");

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
  const distIndex = path.join(uiRoot, "dist", "index.html");
  if (!fs.existsSync(distIndex)) {
    console.error(`[ui] ERROR: frozen mode needs a built dist, but ${distIndex} is missing; refusing to serve`);
    logStream.end();
    process.exit(2);
  }
  console.error(`[ui] frozen mode: serving dist via vite preview (no watcher, no HMR) port=${process.env.XIHE_UI_PORT || "12630"}`);
}
const viteArgs = mode === "frozen" ? ["preview", ...forwarded] : [...forwarded];
const spawnOptions = {
  cwd: uiRoot,
  env: process.env,
  stdio: ["inherit", "pipe", "pipe"],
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
