import fs from "node:fs";
import path from "node:path";

import type { XhkitContext } from "./context.mts";

export type GateMode = "enforce" | "report-only";
export type ExecutorKind = "script" | "package-script" | "tool";

export interface GateExecutor {
    kind: ExecutorKind;
    file: string;
    args?: string[];
}

export interface Gate {
    id: string;
    mode: GateMode;
    aggregate?: boolean;
    category?: string;
    miseFile?: string;
    dir?: string;
    executor?: GateExecutor;
    command?: string;
    commands?: string[];
}

export interface GateRegistry {
    schema: string;
    gates: Gate[];
    [key: string]: unknown;
}

export class RegistryError extends Error {
    readonly code = "E_REGISTRY";

    constructor(message: string) {
        super(message);
        this.name = "RegistryError";
    }
}

export function loadRegistry(file: string, workspaceRoot: string): GateRegistry {
    let raw: string;
    try {
        raw = fs.readFileSync(file, "utf8");
    } catch (error) {
        throw new RegistryError(`无法读取门注册表 ${file}: ${error instanceof Error ? error.message : String(error)}`);
    }

    let value: unknown;
    try {
        value = JSON.parse(raw);
    } catch (error) {
        throw new RegistryError(`门注册表不是合法 JSON ${file}: ${error instanceof Error ? error.message : String(error)}`);
    }

    const problems = validateRegistry(value);
    if (problems.length === 0) {
        problems.push(...validateExecutorFiles(value as GateRegistry, workspaceRoot));
    }
    if (problems.length > 0) {
        throw new RegistryError(problems.join("\n"));
    }
    return value as GateRegistry;
}

export function validateExecutorFiles(registry: GateRegistry, workspaceRoot: string): string[] {
    const problems: string[] = [];
    registry.gates.forEach((gate, index) => {
        if (gate.executor === undefined) return;
        const target = resolveExecutorPath(workspaceRoot, gate.executor.file);
        if (!fs.existsSync(target)) {
            problems.push(`gates[${index}].executor.file 不存在：${gate.executor.file}（${target}）`);
        }
    });
    return problems;
}

/**
 * registry 的 `executor.file` 以 `A03-xihe/` 开头（相对 one 工作区）。
 * 当 `--root` 直接指向 A03 checkout 时，`workspaceRoot` 实际是 A03 根；
 * 先试「workspaceRoot 下含 A03-xihe」的标准布局，再试「A03 checkout 本身」。
 */
export function resolveExecutorPath(workspaceRoot: string, file: string): string {
    const standard = path.resolve(workspaceRoot, file);
    if (fs.existsSync(standard)) return standard;
    if (!file.startsWith("A03-xihe/")) return standard;
    const local = path.resolve(workspaceRoot, file.slice("A03-xihe/".length));
    return fs.existsSync(local) ? local : standard;
}

export function validateRegistry(value: unknown): string[] {
    if (!value || typeof value !== "object" || Array.isArray(value)) {
        return ["registry 必须是对象"];
    }
    const registry = value as Record<string, unknown>;
    const problems: string[] = [];
    if (registry.schema !== "devkit-gates/2") {
        problems.push(`schema 必须是 devkit-gates/2，实际 ${JSON.stringify(registry.schema)}`);
    }
    if (!Array.isArray(registry.gates)) {
        problems.push("gates 必须是数组");
        return problems;
    }
    if (registry.gates.length === 0) {
        problems.push("gates 不能为空");
    }

    const seen = new Set<string>();
    registry.gates.forEach((item, index) => {
        const at = `gates[${index}]`;
        if (!item || typeof item !== "object" || Array.isArray(item)) {
            problems.push(`${at} 必须是对象`);
            return;
        }
        const gate = item as Record<string, unknown>;
        if (typeof gate.id !== "string" || gate.id.trim() === "") {
            problems.push(`${at}.id 缺失`);
        } else if (seen.has(gate.id)) {
            problems.push(`${at}.id 重复：${gate.id}`);
        } else {
            seen.add(gate.id);
        }
        if (gate.mode !== "enforce" && gate.mode !== "report-only") {
            problems.push(`${at}.mode 非法：${JSON.stringify(gate.mode)}`);
        }
        if (gate.aggregate !== undefined && typeof gate.aggregate !== "boolean") {
            problems.push(`${at}.aggregate 必须是布尔值`);
        }
        if (gate.command !== undefined && typeof gate.command !== "string") {
            problems.push(`${at}.command 必须是字符串`);
        }
        if (gate.commands !== undefined) {
            if (!Array.isArray(gate.commands) || gate.commands.some((command) => typeof command !== "string")) {
                problems.push(`${at}.commands 必须是字符串数组`);
            }
        }
        if (typeof gate.command !== "string" && !Array.isArray(gate.commands)) {
            problems.push(`${at} 必须提供 command 或 commands`);
        }
        if (gate.executor !== undefined) {
            if (!gate.executor || typeof gate.executor !== "object" || Array.isArray(gate.executor)) {
                problems.push(`${at}.executor 必须是对象`);
            } else {
                const executor = gate.executor as Record<string, unknown>;
                if (executor.kind !== "script" && executor.kind !== "package-script" && executor.kind !== "tool") {
                    problems.push(`${at}.executor.kind 非法：${JSON.stringify(executor.kind)}`);
                }
                if (typeof executor.file !== "string" || executor.file.trim() === "") {
                    problems.push(`${at}.executor.file 缺失`);
                }
            }
        }
    });
    return problems;
}

export function commandsOf(gate: Gate): string[] {
    if (Array.isArray(gate.commands) && gate.commands.length > 0) {
        return gate.commands;
    }
    return typeof gate.command === "string" && gate.command.trim() !== "" ? [gate.command] : [];
}

export function gateCwd(gate: Gate, context: XhkitContext): string {
    const base = gate.miseFile === "mise.toml" ? context.workspaceRoot : context.a03Root;
    const dir = gate.dir === undefined || gate.dir === "" || gate.dir === "{{config_root}}" ? "." : gate.dir;
    return path.resolve(base, dir);
}
