#!/usr/bin/env node
/**
 * Aggregated CI / architecture / process gate runner (`check:arch-ci`, Wave 1 task-2270).
 */
import { spawnSync } from "node:child_process";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { A03_ROOT } from "../paths.mts";

export const GATES = [
    {
        name: "commit-msg",
        args: ["packages/xhkit/src/gates/check-commit-msg.mts", "--range", "a632de77..HEAD", "--enforce"],
        mode: "enforce" as const,
        summary: "Conventional commit message check",
    },
    {
        name: "spring-ctor",
        args: ["packages/xhkit/src/gates/check-spring-ctor-injection.mts"],
        mode: "enforce" as const,
        summary: "Spring constructor injection hygiene",
    },
    {
        name: "spawn-hide",
        args: ["packages/xhkit/src/gates/vendored/spawn-hide-lint.mts"],
        mode: "enforce" as const,
        summary: "Child process windowsHide check",
    },
    {
        name: "test-budget",
        args: ["packages/xhkit/src/gates/check-test-budget.mts"],
        mode: "enforce" as const,
        summary: "Test duration budget check",
    },
    {
        name: "agent-import-boundary",
        args: ["packages/xhkit/src/gates/vendored/check-agent-import-boundary.mts"],
        mode: "enforce" as const,
        summary: "Agent module import boundary (promoted to enforce)",
    },
    {
        name: "deps-cooldown",
        args: ["packages/xhkit/src/gates/vendored/check-deps-cooldown.mts"],
        mode: "report-only" as const,
        summary: "Dependency cooldown check",
    },
    {
        name: "swallowed-error",
        args: ["packages/xhkit/src/gates/check-swallowed-error.mts"],
        mode: "report-only" as const,
        summary: "Swallowed Throwable/catch check (1-iteration cleanup target)",
    },
    {
        name: "test-global-state",
        args: ["packages/xhkit/src/gates/check-test-global-state.mts"],
        mode: "report-only" as const,
        summary: "Rust test process-global state guard (BL-262; D-2044)",
    },
    {
        name: "ignored-registry",
        args: ["packages/xhkit/src/gates/check-ignored-registry.mts", "--check"],
        mode: "report-only" as const,
        summary: "Runtime #[ignore] registry ownership (D-2045)",
    },
];

export function aggregateExit(rows: Array<{ exit: number; mode: "enforce" | "report-only" }>): number {
    const enforced = rows.filter((r) => r.mode === "enforce").map((r) => r.exit);
    if (enforced.some((code) => code === 2)) return 2;
    if (enforced.some((code) => code !== 0)) return 1;
    return 0;
}

function runOne(gate: (typeof GATES)[number]) {
    const started = Date.now();
    const res = spawnSync(process.execPath, [path.join(A03_ROOT, gate.args[0]), ...gate.args.slice(1)], {
        cwd: A03_ROOT,
        stdio: "inherit",
        windowsHide: true,
    });
    return {
        name: gate.name,
        mode: gate.mode,
        exit: res.error ? 2 : (res.status ?? 2),
        elapsedMs: Date.now() - started,
        summary: gate.summary,
        error: res.error?.message,
    };
}

function main(argv: string[]): number {
    const asJson = argv.includes("--json");
    const results = GATES.map(runOne);
    const aggregate = aggregateExit(results);
    if (asJson) {
        process.stdout.write(`${JSON.stringify({ gates: results, aggregate }, null, 2)}\n`);
    } else {
        process.stdout.write(`\n[check:arch-ci] executed ${results.length}/${GATES.length} gates:\n`);
        for (const [i, r] of results.entries()) {
            const verdict = r.exit === 0 ? "OK" : r.mode === "report-only" ? "WARN" : r.exit === 1 ? "FAIL" : "ENV";
            process.stdout.write(`  ${i + 1}. ${r.name.padEnd(22)} exit=${r.exit} (${verdict}) ${r.elapsedMs}ms — ${r.summary}\n`);
        }
        process.stdout.write(`[check:arch-ci] aggregate exit=${aggregate}\n`);
    }
    return aggregate;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    process.exit(main(process.argv.slice(2)));
}
