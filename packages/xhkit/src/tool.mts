import { spawnSync } from "node:child_process";
import path from "node:path";

import type { XhkitContext } from "./context.mts";

export interface ToolCommand {
    script: string;
    summary: string;
}

export type ToolCommands = Record<string, ToolCommand>;

export interface ToolHelp {
    name: string;
    description: string;
    usage?: string;
}

export function renderToolHelp(help: ToolHelp, commands: ToolCommands): string {
    const rows = Object.entries(commands)
        .map(([name, command]) => `  xhkit ${help.name} ${name.padEnd(24)} ${command.summary}`)
        .join("\n");
    return `${help.description}\n\nUsage:\n  xhkit ${help.name} <command> [args...]\n\nCommands:\n${rows}\n\nUse --help after a command for script-specific options.\n`;
}

export function runBundledScript(
    context: XhkitContext,
    script: string,
    argv: string[],
    label: string,
): number {
    const target = path.join(context.a03Root, "packages", "xhkit", "src", script);
    const result = spawnSync(process.execPath, [target, ...argv], {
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

export function runToolCommand(
    context: XhkitContext,
    help: ToolHelp,
    commands: ToolCommands,
    argv: string[],
): number {
    if (argv.length === 0 || argv.includes("--help") || argv.includes("-h")) {
        process.stdout.write(renderToolHelp(help, commands));
        return 0;
    }

    const [name, ...rest] = argv;
    const command = commands[name];
    if (command === undefined) {
        process.stderr.write(`xhkit ${help.name}: 未知命令 ${name}\n`);
        return 4;
    }

    return runBundledScript(context, command.script, rest, `${help.name} ${name}`);
}
