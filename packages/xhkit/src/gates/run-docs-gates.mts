#!/usr/bin/env node
/**
 * Aggregated documentation gate runner (`check:docs`, Wave 1 task-2270).
 * Runs all 7 documentation gates keep-going and aggregates exit codes (2 > 1 > 0).
 */
import { spawnSync } from "node:child_process";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { A03_ROOT } from "../paths.mts";

export const GATES = [
    {
        name: "api-docs",
        args: ["packages/xhkit/src/gates/gen-api-docs.mts", "--check"],
        summary: "API inventory vs OpenAPI parity",
    },
    {
        name: "doc-links",
        args: ["packages/xhkit/src/mise/run-posix.mts", "packages/xhkit/src/gates/check-doc-links-entry.sh", "."],
        summary: "Markdown link integrity",
    },
    {
        name: "md-tables",
        args: ["packages/xhkit/src/checks/markdown/tables.mts", "--enforce", "docs", "spec"],
        summary: "Markdown table formatting",
    },
    {
        name: "md-emphasis",
        args: ["packages/xhkit/src/checks/markdown/emphasis.mts", "--no-default", "--path", "docs", "--path", "spec"],
        summary: "Markdown emphasis pairing",
    },
    {
        name: "terms",
        args: ["packages/xhkit/src/gates/check-terminology-identifiers.mts"],
        summary: "Terminology identifier checks",
    },
    {
        name: "md-width",
        args: ["packages/xhkit/src/checks/markdown/width.mts", "--enforce"],
        summary: "Markdown line/paragraph display width",
    },
    {
        name: "doc-count-claims",
        args: ["packages/xhkit/src/gates/vendored/check-doc-count-claims.mts"],
        summary: "DEV-038 resource-family count parity",
    },
];

export function aggregateExit(exitCodes: number[]): number {
    if (exitCodes.some((code) => code === 2)) return 2;
    if (exitCodes.some((code) => code !== 0)) return 1;
    return 0;
}

function runOne(gate: (typeof GATES)[number]) {
    const started = Date.now();
    const result = spawnSync(process.execPath, [path.join(A03_ROOT, gate.args[0]), ...gate.args.slice(1)], {
        cwd: A03_ROOT,
        stdio: "inherit",
        windowsHide: true,
    });
    const elapsedMs = Date.now() - started;
    const exit = result.error ? 2 : (result.status ?? 2);
    return { name: gate.name, exit, elapsedMs, summary: gate.summary, error: result.error?.message };
}

function main(argv: string[]): number {
    const asJson = argv.includes("--json");
    const results = GATES.map(runOne);
    const aggregate = aggregateExit(results.map((r) => r.exit));
    if (asJson) {
        process.stdout.write(`${JSON.stringify({ gates: results, aggregate }, null, 2)}\n`);
    } else {
        process.stdout.write(`\n[check:docs] executed ${results.length}/${GATES.length} gates:\n`);
        for (const [i, r] of results.entries()) {
            const verdict = r.exit === 0 ? "OK" : r.exit === 1 ? "FAIL" : "ENV";
            process.stdout.write(`  ${i + 1}. ${r.name.padEnd(20)} exit=${r.exit} (${verdict}) ${r.elapsedMs}ms — ${r.summary}\n`);
        }
        process.stdout.write(`[check:docs] aggregate exit=${aggregate}\n`);
    }
    return aggregate;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    process.exit(main(process.argv.slice(2)));
}
