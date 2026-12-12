#!/usr/bin/env node
/**
 * Public provenance gate: the tracked tree must not leak workspace-private
 * planning identifiers or paths.
 *
 * Why: this repository is published to a public remote, while decision,
 * card and plan ledgers live outside it. A private identifier in a comment
 * or document is unreadable to every external reader and exposes internal
 * process structure. Durable rationale belongs in `spec/`; a comment links to
 * the spec section or to the code/test that enforces the rule.
 *
 * Scope: `git ls-files` only, so untracked build output and logs cannot
 * pollute the result. Generated files are scanned as-is; fix the source and
 * regenerate rather than editing generated output.
 *
 * Baseline: shrink-only per (rule, path). New identifiers, new files and
 * count growth fail; decreases are reported and can be written back. Delete
 * the baseline once every rule reaches zero.
 *
 * Usage:
 *   node packages/xhkit/src/gates/check-public-provenance.mts [--root DIR]
 *   node ... --json
 *   node ... --write-baseline [--allow-new|--allow-grow --reason TEXT]
 *
 * Exit: 0 = within baseline; 1 = new/grown violation; 2 = structural error.
 */
import { spawnSync } from "node:child_process";
import { existsSync, readFileSync, statSync } from "node:fs";
import { join, relative, resolve } from "node:path";
import { pathToFileURL } from "node:url";

import {
    compareEntries,
    growthBlocked,
    loadBaseline,
    saveBaseline,
    type RatchetComparison,
    type RatchetEntry,
} from "./lib/baseline-ratchet.mts";
import { A03_ROOT } from "../paths.mts";

export const BASELINE_SCHEMA = "public-provenance-baseline-v1";
export const DEFAULT_BASELINE = join(A03_ROOT, "packages/xhkit/src/gates/public-provenance-baseline.json");
const MAX_FILE_BYTES = 4 * 1024 * 1024;
const BINARY_EXTENSIONS = new Set([
    ".png",
    ".jpg",
    ".jpeg",
    ".gif",
    ".webp",
    ".ico",
    ".pdf",
    ".zip",
    ".gz",
    ".tar",
    ".woff",
    ".woff2",
    ".ttf",
    ".jar",
    ".class",
    ".so",
    ".dll",
    ".exe",
    ".bin",
]);

interface ContentRule {
    rule: string;
    pattern: RegExp;
}

export const CONTENT_RULES: ContentRule[] = [
    { rule: "ledger:D", pattern: /\bD-\d{1,4}\b/g },
    { rule: "ledger:task", pattern: /\btask[-_]?\d{1,4}\b/gi },
    { rule: "ledger:PLAN", pattern: /\bPLAN[-_]?\d{1,4}\b/gi },
    { rule: "ledger:CP", pattern: /\bCP-\d{1,3}\b/g },
    { rule: "ledger:BL", pattern: /\bBL-\d{1,4}\b/g },
    { rule: "ledger:T", pattern: /\bT\d+\.\d+\b/g },
    { rule: "design:D", pattern: /\bD\d{1,3}-\d{1,3}\b/g },
    { rule: "design:P", pattern: /\bP-\d{1,4}-\d{1,3}\b/g },
    {
        rule: "path:private",
        pattern: /(?:^|[^A-Za-z0-9_-])(?:internal\/A03-xihe|one\/(?:internal|docs|scripts|packages|config|AGENTS\.md))\b/g,
    },
    { rule: "path:machine", pattern: /\b[A-Za-z]:[\\/](?:zeogit|zeotmp|zeolib|Users)\b/g },
];

export const FILENAME_RULES: ContentRule[] = [
    { rule: "filename:ledger", pattern: /(?:^|[/_.-])(?:task|plan)[-_]?\d{1,4}|PLAN[-_]?\d{2,4}/gi },
    { rule: "filename:decision", pattern: /(?:^|[/_.-])D[-_]?\d{3,4}(?:[^0-9]|$)/gi },
];

export interface FileScan {
    entries: RatchetEntry[];
    samples: Record<string, number[]>;
}

export interface ScanResult {
    trackedFiles: number;
    scannedFiles: number;
    skippedFiles: number;
    entries: RatchetEntry[];
    samples: Record<string, Record<string, number[]>>;
    totals: Record<string, number>;
}

export interface GateReport {
    command: "gate.public-provenance";
    exit: number;
    root: string;
    baseline: string;
    wroteBaseline: boolean;
    scan: ScanResult;
    comparison: RatchetComparison | null;
    errors: string[];
}

function isBinary(buffer: Buffer): boolean {
    return buffer.subarray(0, 8000).includes(0);
}

export function scanText(text: string, path: string): FileScan {
    const entries: RatchetEntry[] = [];
    const samples: Record<string, number[]> = {};
    const lines = text.split(/\r?\n/);
    for (const rule of CONTENT_RULES) {
        let count = 0;
        const hits: number[] = [];
        for (const [index, line] of lines.entries()) {
            rule.pattern.lastIndex = 0;
            const found = line.match(rule.pattern);
            if (found === null) continue;
            count += found.length;
            if (hits.length < 3) hits.push(index + 1);
        }
        if (count > 0) {
            entries.push({ rule: rule.rule, path, count });
            samples[rule.rule] = hits;
        }
    }
    return { entries, samples };
}

export function scanFilename(path: string): FileScan {
    const entries: RatchetEntry[] = [];
    const samples: Record<string, number[]> = {};
    for (const rule of FILENAME_RULES) {
        rule.pattern.lastIndex = 0;
        const found = path.match(rule.pattern);
        if (found === null) continue;
        entries.push({ rule: rule.rule, path, count: found.length });
        samples[rule.rule] = [0];
    }
    return { entries, samples };
}

function trackedFiles(root: string): string[] {
    const result = spawnSync("git", ["-C", root, "ls-files", "-z"], {
        encoding: "buffer",
        timeout: 60_000,
        windowsHide: true,
    });
    if (result.error !== undefined || result.status !== 0) {
        throw new Error(`E_NOT_GIT_TRACKED_TREE ${root}`);
    }
    return result.stdout.toString("utf8").split("\0").filter((path) => path !== "");
}

export function scanTrackedTree(root: string, baselineRelative: string): ScanResult {
    const files = trackedFiles(root);
    const entries: RatchetEntry[] = [];
    const samples: Record<string, Record<string, number[]>> = {};
    const totals: Record<string, number> = {};
    let scannedFiles = 0;
    let skippedFiles = 0;
    for (const file of files) {
        const absolute = join(root, file);
        if (!existsSync(absolute) || !statSync(absolute).isFile()) {
            skippedFiles += 1;
            continue;
        }
        if (file === baselineRelative) {
            skippedFiles += 1;
            continue;
        }
        if (BINARY_EXTENSIONS.has(file.slice(file.lastIndexOf(".")).toLowerCase())) {
            skippedFiles += 1;
            continue;
        }
        if (statSync(absolute).size > MAX_FILE_BYTES) {
            skippedFiles += 1;
            continue;
        }
        const buffer = readFileSync(absolute);
        if (isBinary(buffer)) {
            skippedFiles += 1;
            continue;
        }
        const content = scanText(buffer.toString("utf8"), file);
        const name = scanFilename(file);
        const merged = [...content.entries, ...name.entries];
        if (merged.length === 0) {
            scannedFiles += 1;
            continue;
        }
        scannedFiles += 1;
        entries.push(...merged);
        samples[file] = { ...content.samples, ...name.samples };
        for (const entry of merged) totals[entry.rule] = (totals[entry.rule] ?? 0) + entry.count;
    }
    return {
        trackedFiles: files.length,
        scannedFiles,
        skippedFiles,
        entries,
        samples,
        totals,
    };
}

interface Options {
    root: string;
    baseline: string;
    json: boolean;
    writeBaseline: boolean;
    allowNew: boolean;
    allowGrow: boolean;
    reason: string;
}

function parseArgs(argv: string[]): Options {
    const options: Options = {
        root: A03_ROOT,
        baseline: DEFAULT_BASELINE,
        json: false,
        writeBaseline: false,
        allowNew: false,
        allowGrow: false,
        reason: "",
    };
    for (let index = 0; index < argv.length; index += 1) {
        const arg = argv[index];
        if (arg === "--json") options.json = true;
        else if (arg === "--write-baseline") options.writeBaseline = true;
        else if (arg === "--allow-new") options.allowNew = true;
        else if (arg === "--allow-grow") options.allowGrow = true;
        else if (arg === "--root") options.root = resolve(argv[++index] ?? options.root);
        else if (arg === "--baseline") options.baseline = resolve(argv[++index] ?? options.baseline);
        else if (arg === "--reason") options.reason = argv[++index] ?? "";
        else throw new Error(`E_USAGE unknown argument: ${arg}`);
    }
    if ((options.allowNew || options.allowGrow) && options.reason.trim() === "") {
        throw new Error("E_USAGE --reason is required with --allow-new/--allow-grow");
    }
    return options;
}

function printHuman(report: GateReport): void {
    const { scan, comparison } = report;
    process.stdout.write(
        `[public-provenance] tracked=${scan.trackedFiles} scanned=${scan.scannedFiles} ` +
            `skipped=${scan.skippedFiles} violations=${scan.entries.reduce((sum, entry) => sum + entry.count, 0)}\n`,
    );
    for (const [rule, count] of Object.entries(scan.totals).sort()) {
        process.stdout.write(`  ${rule}: ${count}\n`);
    }
    if (comparison !== null) {
        for (const rule of comparison.addedRules) {
            process.stdout.write(`  NEW rule ${rule}: ${scan.totals[rule] ?? 0}\n`);
        }
        for (const growth of comparison.grown) {
            process.stdout.write(`  GROW ${growth.rule}: ${growth.baseline} -> ${growth.current}\n`);
        }
        for (const shrink of comparison.shrunk) {
            process.stdout.write(`  SHRINK ${shrink.rule}: ${shrink.baseline} -> ${shrink.current}\n`);
        }
        if (comparison.droppedRules.length > 0) {
            process.stdout.write(`  DROPPED rules: ${comparison.droppedRules.join(", ")}\n`);
        }
        if (comparison.digestChanged && !growthBlocked(comparison)) {
            process.stdout.write("  NOTE distribution changed within totals; rerun --write-baseline to refresh digest\n");
        }
    }
    if (report.wroteBaseline) process.stdout.write(`[public-provenance] baseline written: ${report.baseline}\n`);
    if (report.errors.length > 0) {
        for (const error of report.errors) process.stdout.write(`[public-provenance] ${error}\n`);
    }
    process.stdout.write(report.exit === 0 ? "[public-provenance] PASS\n" : "[public-provenance] FAIL\n");
}

function main(argv: string[]): number {
    let options: Options;
    try {
        options = parseArgs(argv);
    } catch (error) {
        process.stderr.write(`${error instanceof Error ? error.message : String(error)}\n`);
        return 2;
    }
    const root = options.root;
    const baselineRelative = relative(root, options.baseline).replaceAll("\\", "/");
    const errors: string[] = [];
    let report: GateReport;
    try {
        const scan = scanTrackedTree(root, baselineRelative);
        if (scan.trackedFiles === 0) throw new Error(`E_EMPTY_TRACKED_TREE ${root}`);
        const baseline = loadBaseline(options.baseline, BASELINE_SCHEMA);
        let wroteBaseline = false;
        let comparison: RatchetComparison | null = null;
        let exit = 0;
        if (baseline === null) {
            if (!options.writeBaseline) {
                throw new Error(`E_BASELINE_MISSING ${options.baseline}; rerun with --write-baseline`);
            }
            saveBaseline(options.baseline, BASELINE_SCHEMA, scan.entries);
            wroteBaseline = true;
        } else {
            comparison = compareEntries(scan.entries, baseline);
            if (growthBlocked(comparison)) {
                if (options.writeBaseline) {
                    const blockedNew = comparison.addedRules.length > 0 && !options.allowNew;
                    const blockedGrow = comparison.grown.length > 0 && !options.allowGrow;
                    if (blockedNew || blockedGrow) {
                        errors.push(
                            `E_PROVENANCE_GROWTH new=${comparison.addedRules.length} grown=${comparison.grown.length}; ` +
                                "fix the identifiers or pass --allow-new/--allow-grow with --reason",
                        );
                        exit = 1;
                    } else {
                        saveBaseline(options.baseline, BASELINE_SCHEMA, scan.entries);
                        wroteBaseline = true;
                    }
                } else {
                    errors.push(
                        `E_PROVENANCE_GROWTH new=${comparison.addedRules.length} grown=${comparison.grown.length}`,
                    );
                    exit = 1;
                }
            } else if (
                options.writeBaseline &&
                (comparison.shrunk.length > 0 || comparison.droppedRules.length > 0 || comparison.digestChanged)
            ) {
                saveBaseline(options.baseline, BASELINE_SCHEMA, scan.entries);
                wroteBaseline = true;
            }
        }
        report = {
            command: "gate.public-provenance",
            exit,
            root,
            baseline: options.baseline,
            wroteBaseline,
            scan,
            comparison,
            errors,
        };
    } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        report = {
            command: "gate.public-provenance",
            exit: 2,
            root,
            baseline: options.baseline,
            wroteBaseline: false,
            scan: { trackedFiles: 0, scannedFiles: 0, skippedFiles: 0, entries: [], samples: {}, totals: {} },
            comparison: null,
            errors: [message],
        };
    }
    if (options.json) {
        process.stdout.write(`${JSON.stringify(report, null, 2)}\n`);
    } else {
        printHuman(report);
    }
    return report.exit;
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
    process.exit(main(process.argv.slice(2)));
}
