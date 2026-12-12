#!/usr/bin/env node
/**
 * Aggregated documentation gate runner (`check:docs`, Wave 1 task-2270).
 * Runs all 7 documentation gates keep-going and aggregates exit codes (2 > 1 > 0).
 *
 * task-2304/2313: the four markdown rules shared with the ONE workspace (tables,
 * emphasis, width) are no longer copied here. They delegate to `onekit check <id>`,
 * located through the shared git common-dir so the same invocation works from the
 * main checkout and any linked worktree. `doc-count-claims` is A03-specific and
 * lives in this package. A03 can be cloned on its own; when the ONE root or the
 * onekit CLI is absent the gate prints a non-silent skip and does not pretend the
 * rule ran.
 */
import { existsSync } from "node:fs";
import { spawnSync } from "node:child_process";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { A03_ROOT } from "../paths.mts";

interface GateStep {
    name: string;
    summary: string;
    args?: string[];
    /** Check id under `<ONE>/packages/onekit`; absent means an A03-local implementation. */
    oneCheck?: string;
}

const WIDTH_CONFIG = "packages/xhkit/src/checks/markdown/md-width.config.json";

export const GATES: GateStep[] = [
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
        oneCheck: "md-tables",
        args: ["--repo-root", A03_ROOT, "docs", "spec"],
        summary: "Markdown table formatting",
    },
    {
        name: "md-emphasis",
        oneCheck: "md-emphasis",
        args: ["--repo-root", A03_ROOT, "--no-default", "--path", "docs", "--path", "spec"],
        summary: "Markdown emphasis pairing",
    },
    {
        name: "terms",
        args: ["packages/xhkit/src/gates/check-terminology-identifiers.mts"],
        summary: "Terminology identifier checks",
    },
    {
        name: "md-width",
        oneCheck: "md-width",
        args: ["--repo=.", `--config=${WIDTH_CONFIG}`],
        summary: "Markdown line/paragraph display width",
    },
    {
        name: "doc-count-claims",
        args: ["packages/xhkit/src/gates/check-doc-count-claims.mjs"],
        summary: "DEV-038 resource-family count parity",
    },
];

export function aggregateExit(exitCodes: number[]): number {
    if (exitCodes.some((code) => code === 2)) return 2;
    if (exitCodes.some((code) => code !== 0)) return 1;
    return 0;
}

/** The ONE workspace root above this checkout, or null for a standalone A03 clone. */
export function oneRoot(): string | null {
    const common = spawnSync("git", ["rev-parse", "--path-format=absolute", "--git-common-dir"], {
        cwd: A03_ROOT,
        encoding: "utf8",
        stdio: ["ignore", "pipe", "ignore"],
        windowsHide: true,
    });
    if (common.status !== 0) return null;
    const commonDir = common.stdout.trim();
    return commonDir ? path.resolve(path.dirname(commonDir), "..") : null;
}

interface GateOutcome {
    name: string;
    exit: number;
    elapsedMs: number;
    summary: string;
    skipped?: boolean;
    error?: string;
}

function runOne(gate: GateStep, root: string | null): GateOutcome {
    const started = Date.now();
    let command: string;
    let args: string[];
    if (gate.oneCheck) {
        const cli = root ? path.join(root, "packages", "onekit", "src", "cli.mts") : null;
        if (!cli || !existsSync(cli)) {
            const where = cli ?? path.join("one", "packages", "onekit", "src", "cli.mts");
            process.stderr.write(`[check:docs] ${gate.name}: skipped — ONE workspace onekit CLI not found at ${where}\n`);
            process.stderr.write("[check:docs] this gate belongs to the ONE workspace; A03 runs standalone without it.\n");
            return { name: gate.name, exit: 0, elapsedMs: 0, summary: gate.summary, skipped: true };
        }
        command = cli;
        args = ["check", gate.oneCheck, ...(gate.args ?? [])];
    } else {
        command = path.join(A03_ROOT, gate.args?.[0] ?? "");
        args = gate.args?.slice(1) ?? [];
    }
    const result = spawnSync(process.execPath, [command, ...args], {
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
    const root = oneRoot();
    const results = GATES.map((gate) => runOne(gate, root));
    const aggregate = aggregateExit(results.map((r) => r.exit));
    if (asJson) {
        process.stdout.write(`${JSON.stringify({ gates: results, aggregate }, null, 2)}\n`);
    } else {
        process.stdout.write(`\n[check:docs] executed ${results.length}/${GATES.length} gates:\n`);
        for (const [i, r] of results.entries()) {
            const verdict = r.skipped ? "SKIP" : r.exit === 0 ? "OK" : r.exit === 1 ? "FAIL" : "ENV";
            process.stdout.write(`  ${i + 1}. ${r.name.padEnd(20)} exit=${r.exit} (${verdict}) ${r.elapsedMs}ms — ${r.summary}\n`);
        }
        process.stdout.write(`[check:docs] aggregate exit=${aggregate}\n`);
    }
    return aggregate;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    process.exit(main(process.argv.slice(2)));
}
