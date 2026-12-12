#!/usr/bin/env node
import { spawn, spawnSync } from "node:child_process";
import { existsSync } from "node:fs";
import { resolve } from "node:path";

const args = process.argv.slice(2);
if (args.length === 0) {
  console.error("usage: node packages/xhkit/src/mise/run-posix.mts <script.sh> [args...]");
  process.exit(2);
}

const isWindows = process.platform === "win32";

function isMsysShell(shell) {
  if (!shell) return false;
  const probe = spawnSync(shell, ["-c", "uname -s"], {
    encoding: "utf8",
    timeout: 10_000,
    windowsHide: true,
  });
  if (probe.status !== 0 || !probe.stdout) return false;
  return /(MINGW|MSYS|CYGWIN)/i.test(probe.stdout);
}

function gitBashCandidate() {
  const probe = spawnSync("git", ["--exec-path"], { encoding: "utf8", timeout: 10_000, windowsHide: true });
  if (probe.status !== 0 || !probe.stdout) return null;
  const execPath = probe.stdout.trim();
  if (!execPath) return null;
  const candidate = resolve(execPath, "..", "..", "..", "bin", "bash.exe");
  return existsSync(candidate) ? candidate : null;
}

function pickShell() {
  if (isWindows) {
    const candidate = gitBashCandidate();
    if (candidate && isMsysShell(candidate)) return candidate;
    if (isMsysShell("bash")) return "bash";
    return null;
  }
  for (const shell of ["bash", "sh"]) {
    const probe = spawnSync(shell, ["-c", "exit 0"], { timeout: 10_000 });
    if (probe.status === 0) return shell;
  }
  return null;
}

const shell = pickShell();
if (!shell) {
  console.error(
    "[run-posix] ERROR: no POSIX shell found. On Windows install Git for Windows (Git Bash) " +
      "and make sure `git --exec-path` works; `bash` on PATH may be WSL and is not accepted.",
  );
  process.exit(2);
}

const child = spawn(shell, args, { stdio: "inherit", windowsHide: true, cwd: process.cwd() });
child.once("error", (error) => {
  console.error(`[run-posix] ERROR: failed to launch ${shell}: ${error.message}`);
  process.exit(2);
});
child.once("exit", (code, signal) => {
  if (signal) {
    console.error(`[run-posix] ${shell} terminated by ${signal}`);
    process.exit(1);
  }
  process.exit(code ?? 1);
});
