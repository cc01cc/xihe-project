#!/usr/bin/env node

import path from "node:path";

import { createContext, type ContextOverrides } from "./context.mts";
import { runDevCommand } from "./dev.mts";
import { runE2ECommand } from "./e2e.mts";
import { listGates, runGateCommand } from "./gate.mts";
import { runL2Command } from "./l2.mts";
import { runPerfCommand } from "./perf.mts";
import { runBundledScript } from "./tool.mts";

const HELP = `xhkit — A03 developer CLI

Usage:
  xhkit gate list [--json]
  xhkit gate run <id>... [--json] [--concurrency <n>] [--fail-fast]
  xhkit gate run --all [--json] [--concurrency <n>] [--fail-fast]
  xhkit dev <command> [args...]
  xhkit e2e <command> [args...]
  xhkit perf <command> [args...]
  xhkit l2 <command> [args...]
  xhkit log [--run <id> | --request <id> | --session <id>] [options]
  xhkit --help

The gate list is read from packages/devkit-core/gates.registry.json.
`;

interface ParsedArgs {
    values: Map<string, string>;
    flags: Set<string>;
    positionals: string[];
}

function parseArgs(argv: string[]): ParsedArgs {
    const values = new Map<string, string>();
    const flags = new Set<string>();
    const positionals: string[] = [];
    const valueFlags = new Set([
        "--registry",
        "--a03-root",
        "--workspace-root",
        "--concurrency",
        "--timeout-ms",
    ]);
    const booleanFlags = new Set(["--json", "--all", "--fail-fast", "--help", "-h"]);

    for (let index = 0; index < argv.length; index += 1) {
        const arg = argv[index];
        if (arg.startsWith("--") && valueFlags.has(arg)) {
            const value = argv[index + 1];
            if (value === undefined || value.startsWith("--")) {
                throw new Error(`${arg} 缺少值`);
            }
            values.set(arg, value);
            index += 1;
        } else if (booleanFlags.has(arg)) {
            flags.add(arg);
        } else if (arg.startsWith("-")) {
            throw new Error(`未知参数：${arg}`);
        } else {
            positionals.push(arg);
        }
    }
    return { values, flags, positionals };
}

function contextFrom(args: ParsedArgs): ContextOverrides {
    const registry = args.values.get("--registry");
    const a03Root = args.values.get("--a03-root");
    const workspaceRoot = args.values.get("--workspace-root");
    return {
        ...(registry === undefined ? {} : { registryPath: path.resolve(registry) }),
        ...(a03Root === undefined ? {} : { a03Root: path.resolve(a03Root) }),
        ...(workspaceRoot === undefined ? {} : { workspaceRoot: path.resolve(workspaceRoot) }),
    };
}

async function gateMain(argv: string[]): Promise<number> {
    if (argv.length === 0 || argv.includes("--help") || argv.includes("-h")) {
        process.stdout.write(HELP);
        return 0;
    }
    const subcommand = argv[0];
    let parsed: ParsedArgs;
    try {
        parsed = parseArgs(argv.slice(1));
    } catch (error) {
        process.stderr.write(`xhkit: ${error instanceof Error ? error.message : String(error)}\n`);
        return 4;
    }
    const context = createContext(contextFrom(parsed));

    try {
        if (subcommand === "list") {
            return listGates(context, { json: parsed.flags.has("--json") });
        }
        if (subcommand === "run") {
            const concurrency = parsed.values.get("--concurrency");
            const timeout = parsed.values.get("--timeout-ms");
            return await runGateCommand(context, parsed.positionals, {
                all: parsed.flags.has("--all"),
                json: parsed.flags.has("--json"),
                failFast: parsed.flags.has("--fail-fast"),
                ...(concurrency === undefined ? {} : { concurrency: Number(concurrency) }),
                ...(timeout === undefined ? {} : { timeoutMs: Number(timeout) }),
            });
        }
    } catch (error) {
        process.stderr.write(`xhkit: ${error instanceof Error ? error.message : String(error)}\n`);
        return 2;
    }

    process.stderr.write(`xhkit gate: 未知子命令 ${subcommand}\n`);
    return 4;
}

async function main(argv: string[]): Promise<number> {
    if (argv.length === 0 || argv[0] === "--help" || argv[0] === "-h") {
        process.stdout.write(HELP);
        return 0;
    }
    if (argv[0] === "gate") return gateMain(argv.slice(1));
    if (argv[0] === "dev") return runDevCommand(createContext(), argv.slice(1));
    if (argv[0] === "e2e") return runE2ECommand(createContext(), argv.slice(1));
    if (argv[0] === "perf") return runPerfCommand(createContext(), argv.slice(1));
    if (argv[0] === "l2") return runL2Command(createContext(), argv.slice(1));
    if (argv[0] === "log") return runBundledScript(createContext(), "log.mts", argv.slice(1), "log");
    process.stderr.write(`xhkit: 未知命令 ${argv[0]}\n`);
    return 4;
}

main(process.argv.slice(2)).then((code) => {
    process.exitCode = code;
});
