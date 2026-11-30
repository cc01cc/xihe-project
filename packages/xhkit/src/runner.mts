import { spawn } from "node:child_process";
import fs from "node:fs";
import path from "node:path";

import type { XhkitContext } from "./context.mts";
import { commandsOf, gateCwd, type Gate } from "./registry.mts";

export interface CommandResult {
    code: number;
    stdout: string;
    stderr: string;
    error?: string;
}

export interface GateResult {
    gate: Gate;
    code: number;
    elapsedMs: number;
    stdout: string;
    stderr: string;
    error?: string;
    skipped?: boolean;
}

export interface RunOptions {
    concurrency?: number;
    failFast?: boolean;
    timeoutMs?: number;
}

function hasMiseConfig(start: string): boolean {
    let current = path.resolve(start);
    for (;;) {
        if (fs.existsSync(path.join(current, "mise.toml"))) return true;
        const parent = path.dirname(current);
        if (parent === current) return false;
        current = parent;
    }
}

function isInsideMise(): boolean {
    return Object.keys(process.env).some((key) => key.startsWith("MISE_"));
}

function shellCommand(command: string): { bin: string; args: string[] } {
    if (process.platform === "win32") {
        return {
            bin: "pwsh",
            args: ["-NoProfile", "-NonInteractive", "-Command", command],
        };
    }
    return { bin: "/bin/sh", args: ["-c", command] };
}

function normalizeCommand(command: string): string {
    const trimmed = command.trim();
    return trimmed.length >= 2 && trimmed.startsWith("'") && trimmed.endsWith("'")
        ? trimmed.slice(1, -1)
        : trimmed;
}

function commandFor(command: string, cwd: string): { bin: string; args: string[] } {
    const shell = shellCommand(command);
    if (!isInsideMise() && hasMiseConfig(cwd)) {
        return { bin: "mise", args: ["exec", "--", shell.bin, ...shell.args] };
    }
    return shell;
}

export function spawnCommand(command: string, cwd: string, timeoutMs = 0): Promise<CommandResult> {
    return new Promise((resolve) => {
        const argv = commandFor(normalizeCommand(command), cwd);
        let stdout = "";
        let stderr = "";
        let settled = false;
        let timer: NodeJS.Timeout | undefined;

        const child = spawn(argv.bin, argv.args, {
            cwd,
            env: { ...process.env, MISE_TASK_TIMINGS: "1" },
            windowsHide: true,
            stdio: ["ignore", "pipe", "pipe"],
        });
        child.stdout?.setEncoding("utf8");
        child.stderr?.setEncoding("utf8");
        child.stdout?.on("data", (chunk: string) => {
            stdout += chunk;
        });
        child.stderr?.on("data", (chunk: string) => {
            stderr += chunk;
        });

        const finish = (code: number, error?: string): void => {
            if (settled) return;
            settled = true;
            if (timer !== undefined) clearTimeout(timer);
            resolve({ code, stdout, stderr, ...(error === undefined ? {} : { error }) });
        };

        child.on("error", (error) => finish(2, error.message));
        child.on("close", (code) => finish(code ?? 2));

        if (timeoutMs > 0) {
            timer = setTimeout(() => {
                child.kill();
                finish(2, `timeout after ${timeoutMs}ms`);
            }, timeoutMs);
        }
    });
}

export async function runGate(gate: Gate, context: XhkitContext, options: RunOptions = {}): Promise<GateResult> {
    const started = Date.now();
    const commands = commandsOf(gate);
    if (commands.length === 0) {
        return {
            gate,
            code: 2,
            elapsedMs: 0,
            stdout: "",
            stderr: "",
            error: "E_EMPTY_COMMAND",
        };
    }

    const cwd = gateCwd(gate, context);
    const stdout: string[] = [];
    const stderr: string[] = [];
    let code = 0;
    let error: string | undefined;
    for (const command of commands) {
        const result = await spawnCommand(command, cwd, options.timeoutMs);
        stdout.push(result.stdout);
        stderr.push(result.stderr);
        if (result.error !== undefined) {
            error = result.error;
        }
        if (result.code !== 0) {
            code = result.code;
            break;
        }
    }

    return {
        gate,
        code,
        elapsedMs: Date.now() - started,
        stdout: stdout.join(""),
        stderr: stderr.join(""),
        ...(error === undefined ? {} : { error }),
    };
}

export async function runGates(gates: Gate[], context: XhkitContext, options: RunOptions = {}): Promise<GateResult[]> {
    const concurrency = Math.max(1, Math.min(options.concurrency ?? 4, 32));
    const results: Array<GateResult | undefined> = Array.from({ length: gates.length });
    let next = 0;
    let stopped = false;

    const worker = async (): Promise<void> => {
        for (;;) {
            if (stopped) return;
            const index = next;
            next += 1;
            if (index >= gates.length) return;
            const result = await runGate(gates[index], context, options);
            results[index] = result;
            if (options.failFast && result.code !== 0) stopped = true;
        }
    };

    await Promise.all(Array.from({ length: Math.min(concurrency, gates.length) }, () => worker()));
    return results.filter((result): result is GateResult => result !== undefined);
}

export function aggregateExit(results: GateResult[]): number {
    const blocking = results.filter((result) => result.gate.mode !== "report-only");
    if (blocking.some((result) => result.code === 2)) return 2;
    if (blocking.some((result) => result.code === 1)) return 1;
    return 0;
}
