#!/usr/bin/env node
/**
 * Comment hygiene gate: comments must stay readable and owned.
 *
 * Rules:
 *   width        full-line comment text must fit 120 display columns (CJK counts 2);
 *                a line whose only overlong token is a URL is allowed.
 *   block        more than 24 consecutive comment lines in one run is a smell;
 *                move durable explanation to `spec/` and leave a one-line pointer.
 *   todo         待办标记必须带归属：`<标记>(owner): 原因`。
 *   ledger       workspace ledger identifiers (D-, task, PLAN, BL, CP, T<n>.<n>)
 *                do not belong in a public repository.
 *   design-code  private design codes (D<nn>-<nn>, P-<n>-<n>, R<n>-<n>) are
 *                unreadable outside the workspace; state the rule instead.
 *   private-path comments must not point into the private workspace or a
 *                machine-specific drive path.
 *   history      migration and compatibility narrative ("legacy", "deprecated",
 *                "formerly", "superseded", 已废弃/已迁移) belongs in the
 *                internal record, not in a code comment.
 *   empty        bare line comments, empty block comments or `<!-- -->` carry
 *                no information.
 *   commented-code  code-shaped lines kept behind a comment marker should be
 *                deleted; version control already keeps the history.
 *
 * Only full-line comments and block interiors are inspected. Trailing
 * comments after code are not measured yet; keep the rule in review until a
 * language-aware scanner is justified. Generated files and applied Flyway
 * migrations are skipped: their comments are not ours to rewrite.
 *
 * The gate is report-only in the registry while the existing backlog burns
 * down. The baseline is shrink-only: new or grown counts fail, decreases are
 * reported, and the file is deleted once the count reaches zero.
 *
 * Usage:
 *   node packages/xhkit/src/gates/check-comment-hygiene.mts [--root DIR]
 *   node ... --json
 *   node ... --path <prefix> [--path <prefix>...]   report one batch; no baseline write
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

export const BASELINE_SCHEMA = "comment-hygiene-baseline-v1";
export const DEFAULT_BASELINE = join(A03_ROOT, "packages/xhkit/src/gates/comment-hygiene-baseline.json");
const MAX_FILE_BYTES = 2 * 1024 * 1024;
const MAX_WIDTH = 120;
const MAX_BLOCK = 24;

const C_LIKE = new Set([".java", ".ts", ".tsx", ".vue", ".mts", ".mjs", ".js", ".jsx", ".css", ".go", ".rs"]);
const HASH_LINE = new Set([".py", ".yaml", ".yml", ".toml", ".properties", ".ps1"]);
const SQL_LIKE = new Set([".sql"]);
const TEXT_EXTENSIONS = new Set([...C_LIKE, ...HASH_LINE, ...SQL_LIKE]);

const LEDGER_PATTERNS: RegExp[] = [
    /\bD-\d{1,4}\b/,
    /\btask[-_]?\d{1,4}\b/i,
    /\bPLAN[-_]?\d{1,4}\b/i,
    /\bBL-\d{1,4}\b/,
    /\bCP-\d{1,3}\b/,
    /\bT\d+\.\d+[a-z]?\b/,
];
const DESIGN_CODE_PATTERNS: RegExp[] = [/\bD\d{1,3}-\d{1,3}\b/, /\bP-\d{1,4}-\d{1,3}\b/, /\bR\d{1,2}-\d{1,2}\b/];
const PRIVATE_PATH_PATTERNS: RegExp[] = [
    /(?:^|[^A-Za-z0-9_-])internal\/A03-xihe\b/,
    /(?:^|[^A-Za-z0-9_-])one\/(?:internal|docs|scripts|packages|config)\b/,
    /\b[A-Za-z]:[\\/](?:zeogit|zeotmp|zeolib|Users)\b/,
];
const HISTORY_WORDS =
    /\b(?:legacy|deprecated|formerly|superseded|backward[- ]compat\w*|back-compat|dual[- ]write)\b|(?:已废弃|已移除|已迁移|以前|后来|历史上)/i;
const COMMENTED_CODE =
    /^(?:if|for|while|switch|return|const|let|var|function|class|import|export|public|private|protected|static|final|SELECT|INSERT|UPDATE|DELETE|CREATE)\b.*[;{()=]|=>.*;/i;
const EMPTY_COMMENT = /^(?:\/\/|#|--)\s*$|^\/\*\s*\*\/$|^<!--\s*-->$/;

export interface CommentLine {
    line: number;
    content: string;
    blockStart: boolean;
}

export interface FileScan {
    entries: RatchetEntry[];
    samples: Record<string, number[]>;
}

export function displayWidth(text: string): number {
    let width = 0;
    for (const character of text) {
        const code = character.codePointAt(0) ?? 0;
        width += isWide(code) ? 2 : 1;
    }
    return width;
}

function isWide(code: number): boolean {
    return (
        (code >= 0x1100 && code <= 0x115f) ||
        (code >= 0x2e80 && code <= 0x303e) ||
        (code >= 0x3041 && code <= 0x33ff) ||
        (code >= 0x3400 && code <= 0x4dbf) ||
        (code >= 0x4e00 && code <= 0x9fff) ||
        (code >= 0xa000 && code <= 0xa4cf) ||
        (code >= 0xac00 && code <= 0xd7a3) ||
        (code >= 0xf900 && code <= 0xfaff) ||
        (code >= 0xfe30 && code <= 0xfe4f) ||
        (code >= 0xff00 && code <= 0xff60) ||
        (code >= 0xffe0 && code <= 0xffe6) ||
        (code >= 0x1f300 && code <= 0x1f64f) ||
        (code >= 0x1f900 && code <= 0x1f9ff) ||
        (code >= 0x20000 && code <= 0x3fffd)
    );
}

type BlockKind = "c" | "html" | "ps" | "py-double" | "py-single" | null;

function blockEnd(kind: Exclude<BlockKind, null>): string {
    if (kind === "c") return "*/";
    if (kind === "html") return "-->";
    if (kind === "ps") return "#>";
    if (kind === "py-double") return '"""';
    return "'''";
}

function detectBlockStart(ext: string, trimmed: string): { kind: Exclude<BlockKind, null>; marker: string } | null {
    if (C_LIKE.has(ext) && trimmed.startsWith("/*")) return { kind: "c", marker: "/*" };
    if (ext === ".vue" && trimmed.startsWith("<!--")) return { kind: "html", marker: "<!--" };
    if (ext === ".ps1" && trimmed.startsWith("<#")) return { kind: "ps", marker: "<#" };
    if (ext === ".py" && trimmed.startsWith('"""')) return { kind: "py-double", marker: '"""' };
    if (ext === ".py" && trimmed.startsWith("'''")) return { kind: "py-single", marker: "'''" };
    return null;
}

function lineCommentContent(ext: string, trimmed: string): string | null {
    if (C_LIKE.has(ext) && trimmed.startsWith("//")) return trimmed.slice(2).trim();
    if (HASH_LINE.has(ext) && (trimmed.startsWith("#") || (ext === ".properties" && trimmed.startsWith("!")))) {
        return trimmed.slice(1).trim();
    }
    if (SQL_LIKE.has(ext) && trimmed.startsWith("--")) return trimmed.slice(2).trim();
    return null;
}

/**
 * Extract full-line comments and block interiors. The scanner is deliberately
 * line-oriented: it does not try to tell a `//` inside a string literal from a
 * real comment, because only lines that start with a comment marker are read.
 */
export function extractCommentLines(filePath: string, text: string): CommentLine[] {
    const ext = filePath.slice(filePath.lastIndexOf(".")).toLowerCase();
    if (!TEXT_EXTENSIONS.has(ext)) return [];
    const comments: CommentLine[] = [];
    let block: BlockKind = null;
    const push = (line: number, content: string, blockStart = false): void => {
        const trimmed = content.trim();
        if (trimmed !== "") comments.push({ line, content: trimmed, blockStart });
    };
    for (const [index, raw] of text.split(/\r?\n/).entries()) {
        const lineNumber = index + 1;
        const trimmed = raw.trim();
        if (block !== null) {
            const end = blockEnd(block);
            const endIndex = trimmed.indexOf(end);
            if (endIndex >= 0) {
                push(lineNumber, trimmed.slice(0, endIndex));
                block = null;
            } else {
                push(lineNumber, trimmed.replace(/^\*\s?/, ""));
            }
            continue;
        }
        const start = detectBlockStart(ext, trimmed);
        if (start !== null) {
            const rest = trimmed.slice(start.marker.length).replace(/^\*+\s?/, "");
            const end = blockEnd(start.kind);
            const endIndex = rest.indexOf(end);
            if (endIndex >= 0) {
                push(lineNumber, rest.slice(0, endIndex), true);
                continue;
            }
            push(lineNumber, rest, true);
            block = start.kind;
            continue;
        }
        const lineComment = lineCommentContent(ext, trimmed);
        if (lineComment !== null) {
            push(lineNumber, trimmed.startsWith("*") ? trimmed.replace(/^\*\s?/, "") : lineComment, true);
        } else if (C_LIKE.has(ext) && trimmed.startsWith("*")) {
            push(lineNumber, trimmed.replace(/^\*\s?/, ""));
        }
    }
    return comments;
}

function isDecorative(content: string): boolean {
    return /^[=\-*#_~/\s]+$/.test(content);
}

function widthViolation(content: string, maxWidth: number): boolean {
    if (isDecorative(content)) return false;
    const withoutUrls = content.replace(/https?:\/\/\S+/g, "");
    return displayWidth(withoutUrls.trim()) > maxWidth;
}

function todoViolation(content: string): boolean {
    if (!/\b(TODO|FIXME|HACK|XXX)\b/.test(content)) return false;
    return !/\b(?:TODO|FIXME|HACK|XXX)\([A-Za-z0-9._/-]+\):/.test(content);
}

function matchesAny(content: string, patterns: RegExp[]): boolean {
    return patterns.some((pattern) => pattern.test(content));
}

function historyViolation(content: string): boolean {
    const withoutCode = content.replace(/`[^`]*`/g, "");
    return HISTORY_WORDS.test(withoutCode);
}

function commentedCodeViolation(content: string): boolean {
    if (/^(?:TODO|FIXME|HACK|NOTE|See|Example|Returns?|Throws?)\b/i.test(content)) return false;
    return COMMENTED_CODE.test(content);
}

function emptyCommentViolation(line: string): boolean {
    return EMPTY_COMMENT.test(line.trim());
}

export function scanCommentText(filePath: string, text: string, maxWidth = MAX_WIDTH, maxBlock = MAX_BLOCK): FileScan {
    const comments = extractCommentLines(filePath, text);
    let widthCount = 0;
    let todoCount = 0;
    let blockCount = 0;
    const ruleCounts: Record<string, number> = {
        ledger: 0,
        "design-code": 0,
        "private-path": 0,
        history: 0,
        empty: 0,
        "commented-code": 0,
    };
    const ruleLines: Record<string, number[]> = {};
    const widthLines: number[] = [];
    const todoLines: number[] = [];
    const blockLines: number[] = [];
    let run = 0;
    let runStart = 0;
    const flushRun = (): void => {
        if (run > maxBlock) {
            blockCount += 1;
            if (blockLines.length < 3) blockLines.push(runStart);
        }
        run = 0;
    };
    const record = (rule: string, line: number): void => {
        ruleCounts[rule] += 1;
        const lines = ruleLines[rule] ?? (ruleLines[rule] = []);
        if (lines.length < 3) lines.push(line);
    };
    let previousLine = 0;
    for (const comment of comments) {
        if (previousLine !== 0 && comment.line > previousLine + 1) flushRun();
        previousLine = comment.line;
        if (widthViolation(comment.content, maxWidth)) {
            widthCount += 1;
            if (widthLines.length < 3) widthLines.push(comment.line);
        }
        if (todoViolation(comment.content)) {
            todoCount += 1;
            if (todoLines.length < 3) todoLines.push(comment.line);
        }
        if (matchesAny(comment.content, LEDGER_PATTERNS)) record("ledger", comment.line);
        if (matchesAny(comment.content, DESIGN_CODE_PATTERNS)) record("design-code", comment.line);
        if (matchesAny(comment.content, PRIVATE_PATH_PATTERNS)) record("private-path", comment.line);
        if (historyViolation(comment.content)) record("history", comment.line);
        if (commentedCodeViolation(comment.content)) record("commented-code", comment.line);
        if (run === 0) runStart = comment.line;
        run += 1;
    }
    flushRun();
    for (const [index, raw] of text.split(/\r?\n/).entries()) {
        if (emptyCommentViolation(raw)) record("empty", index + 1);
    }
    const entries: RatchetEntry[] = [];
    const samples: Record<string, number[]> = {};
    if (widthCount > 0) {
        entries.push({ rule: "width", path: filePath, count: widthCount });
        samples.width = widthLines;
    }
    if (blockCount > 0) {
        entries.push({ rule: "block", path: filePath, count: blockCount });
        samples.block = blockLines;
    }
    if (todoCount > 0) {
        entries.push({ rule: "todo", path: filePath, count: todoCount });
        samples.todo = todoLines;
    }
    for (const [rule, count] of Object.entries(ruleCounts)) {
        if (count === 0) continue;
        entries.push({ rule, path: filePath, count });
        samples[rule] = ruleLines[rule] ?? [];
    }
    return { entries, samples };
}

function isBinary(buffer: Buffer): boolean {
    return buffer.subarray(0, 8000).includes(0);
}

function isGeneratedPath(file: string): boolean {
    return (
        file.includes("/types/generated/") ||
        file.includes("/gates/vendored/") ||
        file.includes("/src/main/resources/db/migration/") ||
        file.endsWith(".generated.md") ||
        file.endsWith(".gen.go")
    );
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

export interface ScanResult {
    trackedFiles: number;
    scannedFiles: number;
    skippedFiles: number;
    entries: RatchetEntry[];
    samples: Record<string, Record<string, number[]>>;
    totals: Record<string, number>;
}

export function scanTrackedTree(
    root: string,
    baselineRelative: string,
    maxWidth = MAX_WIDTH,
    maxBlock = MAX_BLOCK,
    prefixes: string[] = [],
): ScanResult {
    const files = trackedFiles(root);
    const entries: RatchetEntry[] = [];
    const samples: Record<string, Record<string, number[]>> = {};
    const totals: Record<string, number> = {};
    let scannedFiles = 0;
    let skippedFiles = 0;
    for (const file of files) {
        if (isGeneratedPath(file)) {
            skippedFiles += 1;
            continue;
        }
        const extension = file.slice(file.lastIndexOf(".")).toLowerCase();
        if (!TEXT_EXTENSIONS.has(extension)) {
            skippedFiles += 1;
            continue;
        }
        if (file === baselineRelative) {
            skippedFiles += 1;
            continue;
        }
        if (prefixes.length > 0 && !prefixes.some((prefix) => file === prefix || file.startsWith(prefix))) {
            skippedFiles += 1;
            continue;
        }
        const absolute = join(root, file);
        if (!existsSync(absolute) || !statSync(absolute).isFile() || statSync(absolute).size > MAX_FILE_BYTES) {
            skippedFiles += 1;
            continue;
        }
        const buffer = readFileSync(absolute);
        if (isBinary(buffer)) {
            skippedFiles += 1;
            continue;
        }
        const result = scanCommentText(file, buffer.toString("utf8"), maxWidth, maxBlock);
        scannedFiles += 1;
        if (result.entries.length === 0) continue;
        entries.push(...result.entries);
        samples[file] = result.samples;
        for (const entry of result.entries) totals[entry.rule] = (totals[entry.rule] ?? 0) + entry.count;
    }
    return { trackedFiles: files.length, scannedFiles, skippedFiles, entries, samples, totals };
}

interface Options {
    root: string;
    baseline: string;
    json: boolean;
    writeBaseline: boolean;
    allowNew: boolean;
    allowGrow: boolean;
    reason: string;
    maxWidth: number;
    maxBlock: number;
    paths: string[];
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
        maxWidth: MAX_WIDTH,
        maxBlock: MAX_BLOCK,
        paths: [],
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
        else if (arg === "--max-width") options.maxWidth = Number(argv[++index] ?? options.maxWidth);
        else if (arg === "--max-block") options.maxBlock = Number(argv[++index] ?? options.maxBlock);
        else if (arg === "--path") options.paths.push(argv[++index] ?? "");
        else throw new Error(`E_USAGE unknown argument: ${arg}`);
    }
    if ((options.allowNew || options.allowGrow) && options.reason.trim() === "") {
        throw new Error("E_USAGE --reason is required with --allow-new/--allow-grow");
    }
    if (options.paths.length > 0 && options.writeBaseline) {
        throw new Error("E_USAGE --path is a report-mode filter; do not combine it with --write-baseline");
    }
    if (!Number.isInteger(options.maxWidth) || options.maxWidth < 40) throw new Error("E_USAGE --max-width invalid");
    if (!Number.isInteger(options.maxBlock) || options.maxBlock < 4) throw new Error("E_USAGE --max-block invalid");
    return options;
}

export interface GateReport {
    command: "gate.comment-hygiene";
    exit: number;
    root: string;
    baseline: string;
    wroteBaseline: boolean;
    scan: ScanResult;
    comparison: RatchetComparison | null;
    errors: string[];
}

function main(argv: string[]): number {
    let options: Options;
    try {
        options = parseArgs(argv);
    } catch (error) {
        process.stderr.write(`${error instanceof Error ? error.message : String(error)}\n`);
        return 2;
    }
    const baselineRelative = relative(options.root, options.baseline).replaceAll("\\", "/");
    const errors: string[] = [];
    let report: GateReport;
    try {
        const scan = scanTrackedTree(options.root, baselineRelative, options.maxWidth, options.maxBlock, options.paths);
        if (scan.trackedFiles === 0) throw new Error(`E_EMPTY_TRACKED_TREE ${options.root}`);
        let wroteBaseline = false;
        let comparison: RatchetComparison | null = null;
        let exit = 0;
        if (options.paths.length === 0) {
            const baseline = loadBaseline(options.baseline, BASELINE_SCHEMA);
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
                                `E_COMMENT_GROWTH new=${comparison.addedRules.length} grown=${comparison.grown.length}; ` +
                                    "fix the comments or pass --allow-new/--allow-grow with --reason",
                            );
                            exit = 1;
                        } else {
                            saveBaseline(options.baseline, BASELINE_SCHEMA, scan.entries);
                            wroteBaseline = true;
                        }
                    } else {
                        errors.push(
                            `E_COMMENT_GROWTH new=${comparison.addedRules.length} grown=${comparison.grown.length}`,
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
        }
        report = {
            command: "gate.comment-hygiene",
            exit,
            root: options.root,
            baseline: options.baseline,
            wroteBaseline,
            scan,
            comparison,
            errors,
        };
    } catch (error) {
        report = {
            command: "gate.comment-hygiene",
            exit: 2,
            root: options.root,
            baseline: options.baseline,
            wroteBaseline: false,
            scan: { trackedFiles: 0, scannedFiles: 0, skippedFiles: 0, entries: [], samples: {}, totals: {} },
            comparison: null,
            errors: [error instanceof Error ? error.message : String(error)],
        };
    }
    if (options.json) {
        process.stdout.write(`${JSON.stringify(report, null, 2)}\n`);
    } else {
        process.stdout.write(
            `[comment-hygiene] tracked=${report.scan.trackedFiles} scanned=${report.scan.scannedFiles} ` +
                `violations=${report.scan.entries.reduce((sum, entry) => sum + entry.count, 0)}\n`,
        );
        for (const [rule, count] of Object.entries(report.scan.totals).sort()) {
            process.stdout.write(`  ${rule}: ${count}\n`);
        }
        if (report.comparison !== null) {
            for (const rule of report.comparison.addedRules) {
                process.stdout.write(`  NEW rule ${rule}: ${report.scan.totals[rule] ?? 0}\n`);
            }
            for (const growth of report.comparison.grown) {
                process.stdout.write(`  GROW ${growth.rule}: ${growth.baseline} -> ${growth.current}\n`);
            }
            for (const shrink of report.comparison.shrunk) {
                process.stdout.write(`  SHRINK ${shrink.rule}: ${shrink.baseline} -> ${shrink.current}\n`);
            }
            if (report.comparison.digestChanged && !growthBlocked(report.comparison)) {
                process.stdout.write(
                    "  NOTE distribution changed within totals; rerun --write-baseline to refresh digest\n",
                );
            }
        }
        if (report.wroteBaseline) process.stdout.write(`[comment-hygiene] baseline written: ${report.baseline}\n`);
        for (const error of report.errors) process.stdout.write(`[comment-hygiene] ${error}\n`);
        process.stdout.write(report.exit === 0 ? "[comment-hygiene] PASS\n" : "[comment-hygiene] FAIL\n");
    }
    return report.exit;
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
    process.exit(main(process.argv.slice(2)));
}
