import type { XhkitContext } from "./context.mts";
import { loadRegistry, type Gate, type GateRegistry } from "./registry.mts";
import { aggregateExit, runGates, type GateResult, type RunOptions } from "./runner.mts";

export interface GateListOptions {
    json?: boolean;
}

export interface GateRunOptions extends RunOptions {
    all?: boolean;
    json?: boolean;
}

export function selectGates(registry: GateRegistry, ids: string[], all = false): Gate[] {
    if (all || ids.length === 0) return registry.gates.filter((gate) => gate.aggregate !== false);
    const byId = new Map(registry.gates.map((gate) => [gate.id, gate]));
    const missing = ids.filter((id) => !byId.has(id));
    if (missing.length > 0) {
        throw new Error(`未知门：${missing.join(", ")}`);
    }
    return ids.map((id) => byId.get(id) as Gate);
}

export function listGates(context: XhkitContext, options: GateListOptions = {}): number {
    const registry = loadRegistry(context.registryPath, context.workspaceRoot);
    if (options.json) {
        process.stdout.write(
            JSON.stringify(
                {
                    schema: registry.schema,
                    gates: registry.gates.map((gate) => ({
                        id: gate.id,
                        mode: gate.mode,
                        aggregate: gate.aggregate,
                        category: gate.category,
                        command: gate.command,
                        commands: gate.commands,
                    })),
                },
                null,
                2,
            ) + "\n",
        );
        return 0;
    }
    for (const gate of registry.gates) {
        process.stdout.write(`${gate.id}\t${gate.mode}\t${gate.category ?? "-"}\n`);
    }
    process.stdout.write(`${registry.gates.length} gates\n`);
    return 0;
}

export async function runGateCommand(
    context: XhkitContext,
    ids: string[],
    options: GateRunOptions = {},
): Promise<number> {
    const registry = loadRegistry(context.registryPath, context.workspaceRoot);
    let gates: Gate[];
    try {
        gates = selectGates(registry, ids, options.all);
    } catch (error) {
        process.stderr.write(`xhkit gate run: ${error instanceof Error ? error.message : String(error)}\n`);
        return 4;
    }
    if (gates.length === 0) {
        process.stderr.write("xhkit gate run: 门清单为空，按用法错误退出\n");
        return 4;
    }

    const results = await runGates(gates, context, options);
    const exit = aggregateExit(results);
    if (options.json) {
        process.stdout.write(
            JSON.stringify(
                {
                    command: "gate.run",
                    exit,
                    results: results.map((result) => ({
                        id: result.gate.id,
                        mode: result.gate.mode,
                        code: result.code,
                        elapsedMs: result.elapsedMs,
                        error: result.error,
                    })),
                },
                null,
                2,
            ) + "\n",
        );
        return exit;
    }

    for (const result of results) {
        const status =
            result.gate.mode === "report-only"
                ? result.code === 0
                    ? "PASS"
                    : "WARN"
                : result.code === 0
                  ? "PASS"
                  : "FAIL";
        process.stdout.write(`${status}  ${result.gate.id}  exit=${result.code}  ${result.elapsedMs}ms\n`);
        if (result.stdout !== "") process.stdout.write(result.stdout);
        if (result.stderr !== "") process.stderr.write(result.stderr);
        if (result.error !== undefined) process.stderr.write(`xhkit: ${result.gate.id}: ${result.error}\n`);
    }
    process.stdout.write(`xhkit gate run: ${results.length} gates, exit=${exit}\n`);
    return exit;
}

export function resultSummary(results: GateResult[]): Array<Record<string, unknown>> {
    return results.map((result) => ({
        id: result.gate.id,
        mode: result.gate.mode,
        code: result.code,
        elapsedMs: result.elapsedMs,
        error: result.error,
    }));
}
