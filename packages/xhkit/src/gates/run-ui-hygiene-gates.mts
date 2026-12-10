#!/usr/bin/env node
/**
 * Aggregated UI hygiene gate runner (`check:ui-hygiene`, Wave 1 task-2270).
 * Runs oxlint JSON once and feeds it to `check-lint-warnings --from-json`,
 * plus UI hygiene checks (`lint:hygiene`, ui-copy, i18n-scan, a11y, atom-evaluated).
 */
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { A03_ROOT } from "../paths.mts";

export function aggregateExit(exitCodes: number[]): number {
    if (exitCodes.some((code) => code === 2)) return 2;
    if (exitCodes.some((code) => code !== 0)) return 1;
    return 0;
}

function runExec(name: string, bin: string, args: string[], cwd: string, summary: string) {
    const started = Date.now();
    const res = spawnSync(bin, args, { cwd, stdio: "inherit", windowsHide: true, shell: process.platform === "win32" && bin.endsWith(".cmd") });
    return {
        name,
        exit: res.error ? 2 : (res.status ?? 2),
        elapsedMs: Date.now() - started,
        summary,
        error: res.error?.message,
    };
}

function runLintWarningsOnce() {
    const started = Date.now();
    const uiRoot = path.join(A03_ROOT, "packages/ui");
    const oxlintBin = path.join(uiRoot, "node_modules/oxlint/bin/oxlint");
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "xh-oxlint-"));
    const jsonPath = path.join(tmpDir, "oxlint.json");
    try {
        const lint = spawnSync(process.execPath, [oxlintBin, "--format", "json", "."], {
            cwd: uiRoot,
            encoding: "utf8",
            maxBuffer: 64 << 20,
            windowsHide: true,
        });
        if (lint.error || lint.status === null || (lint.status !== 0 && lint.status !== 1)) {
            return {
                name: "lint-warnings",
                exit: 2,
                elapsedMs: Date.now() - started,
                summary: "oxlint warnings ratchet",
                error: lint.error?.message ?? `oxlint status=${lint.status}`,
            };
        }
        fs.writeFileSync(jsonPath, lint.stdout ?? "{}", "utf8");
        const check = spawnSync(
            process.execPath,
            [path.join(uiRoot, "scripts/check-lint-warnings.mjs"), "--enforce", "--from-json", jsonPath],
            { cwd: uiRoot, stdio: "inherit", windowsHide: true },
        );
        return {
            name: "lint-warnings",
            exit: check.error ? 2 : (check.status ?? 2),
            elapsedMs: Date.now() - started,
            summary: "oxlint warnings ratchet (shared JSON)",
            error: check.error?.message,
        };
    } finally {
        fs.rmSync(tmpDir, { recursive: true, force: true });
    }
}

function main(argv: string[]): number {
    const asJson = argv.includes("--json");
    const uiRoot = path.join(A03_ROOT, "packages/ui");
    const pnpmCmd = process.platform === "win32" ? "pnpm.cmd" : "pnpm";
    const results = [
        runLintWarningsOnce(),
        runExec("ui-hygiene-chain", pnpmCmd, ["run", "lint:hygiene"], uiRoot, "7 UI structural hygiene checks"),
        runExec("ui-copy", process.execPath, [path.join(A03_ROOT, "packages/xhkit/src/gates/check-ui-copy.mts")], A03_ROOT, "UI copy leak check"),
        runExec("i18n-scan", process.execPath, [path.join(A03_ROOT, "packages/xhkit/src/gates/i18n-scan.mts")], A03_ROOT, "UI i18n scan"),
        runExec("a11y-name-snapshot", process.execPath, [path.join(A03_ROOT, "packages/xhkit/src/gates/vendored/check-a11y-name-snapshot.mts"), "--check"], A03_ROOT, "A11y accessible name snapshot"),
        runExec("atom-evaluated", process.execPath, [path.join(A03_ROOT, "packages/xhkit/src/gates/vendored/check-atom-evaluated.mts")], A03_ROOT, "Permission atom evaluation coverage"),
    ];
    const aggregate = aggregateExit(results.map((r) => r.exit));
    if (asJson) {
        process.stdout.write(`${JSON.stringify({ gates: results, aggregate }, null, 2)}\n`);
    } else {
        process.stdout.write(`\n[check:ui-hygiene] executed ${results.length} groups:\n`);
        for (const [i, r] of results.entries()) {
            const verdict = r.exit === 0 ? "OK" : r.exit === 1 ? "FAIL" : "ENV";
            process.stdout.write(`  ${i + 1}. ${r.name.padEnd(20)} exit=${r.exit} (${verdict}) ${r.elapsedMs}ms — ${r.summary}\n`);
        }
        process.stdout.write(`[check:ui-hygiene] aggregate exit=${aggregate}\n`);
    }
    return aggregate;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    process.exit(main(process.argv.slice(2)));
}
