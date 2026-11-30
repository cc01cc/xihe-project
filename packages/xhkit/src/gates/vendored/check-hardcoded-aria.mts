#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-hardcoded-aria.mjs
// sha256: fb93234be154154a3681e49d01612f6872172e26802f44cdd3736a0dcbc1e07e  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * check-hardcoded-aria.mjs — literal aria-label gate (task-759).
 *
 * Scans `A03-xihe/packages/ui/src/**\/*.vue` for a literal (non-bound) aria-label
 * whose value is not an expression. Rule (same as the card's rg probe):
 *
 *   (?<!:)aria-label="(?!\$|t\()
 *
 * Excluded: `:aria-label=` bindings, `__tests__` and `preview` directories.
 * A hit prints `file:line  text` and exits 1; a clean run prints the scanned
 * file count (so "0 hits" cannot be mistaken for "scanned nothing").
 *
 * Zero dependency. The target root is resolved from this file's location
 * (`import.meta.url`), never from cwd.
 *
 * Usage:
 *   node internal/A03-xihe/scripts/check-hardcoded-aria.mjs
 *   node internal/A03-xihe/scripts/check-hardcoded-aria.mjs --root <dir>
 */
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const SKIP_DIRS = new Set(["__tests__", "preview"]);
const HARDCODED_ARIA = /(?<!:)\baria-label="(?!\$|t\()([^"]*)"/g;

function parseArgs(argv) {
    const out = { root: null, help: false };
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (arg === "--help" || arg === "-h") out.help = true;
        else if (arg === "--root") {
            const value = argv[++i];
            if (!value) throw new Error("--root requires a directory");
            out.root = path.resolve(value);
        } else throw new Error(`unknown argument: ${arg}`);
    }
    return out;
}

function findDefaultRoot() {
    let dir = HERE;
    for (let depth = 0; depth < 8; depth += 1) {
        const candidate = path.join(dir, "A03-xihe", "packages", "ui", "src");
        if (fs.existsSync(candidate)) return candidate;
        const parent = path.dirname(dir);
        if (parent === dir) break;
        dir = parent;
    }
    return null;
}

function walkVueFiles(root) {
    const files = [];
    const visit = (dir) => {
        for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
            const full = path.join(dir, entry.name);
            if (entry.isDirectory()) {
                if (!SKIP_DIRS.has(entry.name)) visit(full);
            } else if (entry.isFile() && entry.name.endsWith(".vue")) {
                files.push(full);
            }
        }
    };
    visit(root);
    return files;
}

function scan(file) {
    const hits = [];
    const lines = fs.readFileSync(file, "utf8").split(/\r?\n/);
    for (let index = 0; index < lines.length; index += 1) {
        HARDCODED_ARIA.lastIndex = 0;
        let match;
        while ((match = HARDCODED_ARIA.exec(lines[index])) !== null) {
            hits.push({ line: index + 1, text: match[1] });
        }
    }
    return hits;
}

function main(argv) {
    let args;
    try {
        args = parseArgs(argv);
    } catch (error) {
        console.error(`[hardcoded-aria] ${error.message}`);
        return 2;
    }
    if (args.help) {
        console.log("usage: node internal/A03-xihe/scripts/check-hardcoded-aria.mjs [--root <dir>]");
        return 0;
    }

    const root = args.root ?? findDefaultRoot();
    if (!root || !fs.existsSync(root)) {
        console.error(
            `[hardcoded-aria] target root not found: ${root ?? "<A03-xihe/packages/ui/src>"}`,
        );
        return 2;
    }

    const uiRoot = path.resolve(root, "..");
    const files = walkVueFiles(root);
    // 空集守卫（task-1109）：`0 file(s) scanned` 与「全绿」在读数上同形，
    // 与 `check-i18n-hardcoded.mjs` 的 `E_NOTHING_SCANNED` 同码同判据。
    if (files.length === 0) {
        console.error(
            `[hardcoded-aria] E_NOTHING_SCANNED: 扫描集为空（0 个 .vue 文件）⇒ 什么都没检查到不等于通过：${root}`,
        );
        return 1;
    }
    const hits = [];
    for (const file of files) {
        const relative = path.relative(uiRoot, file).replace(/\\/g, "/");
        for (const hit of scan(file)) hits.push({ file: relative, ...hit });
    }

    if (hits.length === 0) {
        console.log(`[hardcoded-aria] 0 hits (${files.length} file(s) scanned)`);
        return 0;
    }

    console.error(`[hardcoded-aria] ${hits.length} hit(s) in ${files.length} file(s) scanned`);
    for (const hit of hits) console.error(`${hit.file}:${hit.line}  ${hit.text}`);
    return 1;
}

process.exitCode = main(process.argv.slice(2));
