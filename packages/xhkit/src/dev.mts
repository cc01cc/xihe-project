import { spawnSync } from "node:child_process";
import path from "node:path";

import type { XhkitContext } from "./context.mts";
import { renderToolHelp, runBundledScript, type ToolCommands, type ToolHelp } from "./tool.mts";

const HELP: ToolHelp = {
    name: "dev",
    description: "Run the A03 development stack and maintenance entrypoints.",
};

const COMMANDS: ToolCommands = {
    stack: {
        script: "dev-stack.mts",
        summary: "start/status/stop/acquire/release/gc/janitor a parallel dev stack",
    },
    ui: { script: "stack-run.mts", summary: "run the UI service for the active stack" },
    agent: { script: "stack-run.mts", summary: "run the Agent service for the active stack" },
    cp: { script: "stack-run.mts", summary: "run the Control Plane for the active stack" },
    runtime: { script: "stack-run.mts", summary: "run the Runtime for the active stack" },
    "wait-cp": { script: "wait-for-cp.mts", summary: "wait for Control Plane readiness" },
    watch: { script: "dev-host-watch.mts", summary: "watch the host stack and restart unhealthy services" },
    "import-config": {
        script: "dev-host-import-config.mts",
        summary: "import the local development configuration",
    },
    "cp-clean": { script: "cp-build-clean.mts", summary: "prune old Control Plane build directories" },
};

const POWER_SHELL: Record<string, string> = {
    host: "dev-host.ps1",
    stop: "dev-host.ps1",
    reset: "dev-reset.ps1",
    "reset-admin": "reset-admin.ps1",
};

function runPowerShell(context: XhkitContext, script: string, argv: string[], label: string): number {
    const target = path.join(context.a03Root, "packages", "xhkit", "src", script);
    const result = spawnSync("pwsh", ["-NoProfile", "-File", target, ...argv], {
        cwd: context.a03Root,
        env: process.env,
        stdio: "inherit",
        windowsHide: true,
    });
    if (result.error !== undefined) {
        process.stderr.write(`xhkit ${label}: ${result.error.message}\n`);
        return 2;
    }
    return result.status ?? 2;
}

export function runDevCommand(context: XhkitContext, argv: string[]): number {
    if (argv.length === 0 || argv.includes("--help") || argv.includes("-h")) {
        process.stdout.write(renderToolHelp(HELP, COMMANDS));
        process.stdout.write("\nPowerShell entrypoints: host, stop, reset, reset-admin\n");
        return 0;
    }

    const [name, ...rest] = argv;
    const command = COMMANDS[name];
    if (command !== undefined) {
        const routed = name === "ui" || name === "agent" || name === "cp" || name === "runtime"
            ? [name, ...rest]
            : rest;
        return runBundledScript(context, command.script, routed, `dev ${name}`);
    }

    const script = POWER_SHELL[name];
    if (script !== undefined) {
        return runPowerShell(context, script, name === "stop" ? ["-Stop", ...rest] : rest, `dev ${name}`);
    }

    process.stderr.write(`xhkit dev: 未知命令 ${name}\n`);
    return 4;
}
