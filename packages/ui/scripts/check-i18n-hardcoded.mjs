#!/usr/bin/env node
/**
 * check-i18n-hardcoded.mjs — template-level hardcoded-copy gate.
 *
 * Parses every `.vue` template with `vue/compiler-sfc` and reports:
 *   - TEXT nodes containing CJK (any Han script character);
 *   - TEXT nodes that look like a sentence (>= 3 words, first word capitalized);
 *   - literal user-visible attributes: placeholder / aria-label / title / alt.
 *
 * Excluded by construction: `{{ }}` interpolations, `:attr` bindings, comments,
 * `<script>` / `<style>`, `__tests__` and `preview` directories, `src/i18n/index.ts`
 * (not a template anyway). No regex scanning of source text.
 *
 * 零容忍：没有任何 allowlist / 冻结清单。曾有一份按 `file:line@text-hash` 登记的存量豁免清单，
 * 2026-12 条目清零后连机制一起删除：
 * 一个空清单没有任何判断力，只剩「下次又可以往里塞」的入口。现在模板里出现硬编码用户可见文案
 * 就是红，要么 `t()`，要么把该处变成 `{{ }}` 插值。
 *
 * Usage:
 *   node scripts/check-i18n-hardcoded.mjs                 # check (exit 0/1/2)
 *   node scripts/check-i18n-hardcoded.mjs --json
 *   node scripts/check-i18n-hardcoded.mjs --selftest
 *   options: --root <dir>
 */
import { createHash } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { compileTemplate, parse } from "vue/compiler-sfc";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const UI_ROOT = path.resolve(HERE, "..");
const DEFAULT_ROOT = path.join(UI_ROOT, "src");

const VISIBLE_ATTRS = new Set(["placeholder", "aria-label", "title", "alt"]);
const SKIP_DIRS = new Set(["__tests__", "preview"]);
const HAN = /\p{Script=Han}/u;
const LETTER_OR_NUMBER = /[\p{L}\p{N}]/u;

/**
 * 退出判定：扫描集为空必须 exit 1 —— 「什么都没扫到」与「扫到 0 条命中」
 * 在旧读数上同形。纯函数，供 `--selftest` 直接反证。
 */
export function verdict({ scannedCount, hits, errors }) {
    if (scannedCount === 0) return 1;
    return hits > 0 || errors > 0 ? 1 : 0;
}

function parseArgs(argv) {
    const out = {
        root: DEFAULT_ROOT,
        json: false,
        help: false,
    };
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (arg === "--json") out.json = true;
        else if (arg === "--help" || arg === "-h") out.help = true;
        else if (arg === "--root") out.root = path.resolve(UI_ROOT, argv[++i]);
        else throw new Error(`unknown argument: ${arg}`);
    }
    return out;
}

function walkVueFiles(root) {
    const files = [];
    const visit = (dir) => {
        for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
            const full = path.join(dir, entry.name);
            if (entry.isDirectory()) {
                if (SKIP_DIRS.has(entry.name)) continue;
                visit(full);
            } else if (entry.isFile() && entry.name.endsWith(".vue")) {
                files.push(full);
            }
        }
    };
    visit(root);
    return files;
}

function textHash(text) {
    return createHash("sha256").update(text).digest("hex").slice(0, 10);
}

function keyFor(relativeFile, line, text) {
    return `${relativeFile}:${line}@${textHash(text)}`;
}

function looksLikeSentence(text) {
    const words = text.split(/\s+/u).filter((word) => LETTER_OR_NUMBER.test(word));
    return words.length >= 3 && /^[A-Z]/u.test(words[0]);
}

function isHardcoded(text) {
    return HAN.test(text) || looksLikeSentence(text);
}

function nodeText(node) {
    return typeof node.content === "string" ? node.content : "";
}

function scanTemplate(descriptor, relativeFile, filename) {
    const template = descriptor.template;
    if (!template) return { hits: [], errors: [] };
    const compiled = compileTemplate({
        source: template.content,
        filename,
        id: relativeFile,
        // Static hoisting rewrites static subtrees into string codegen and removes their text
        // nodes from the AST, which silently drops copy inside otherwise-static v-else branches
        // (a settings panel's v-else upload copy was missed this way). Keep the full tree.
        compilerOptions: { hoistStatic: false },
    });
    if (compiled.errors?.length) {
        return {
            hits: [],
            errors: compiled.errors.map(
                (error) => `${relativeFile}: template parse failed: ${String(error)}`,
            ),
        };
    }
    const lineBase = (template.loc?.start?.line ?? 1) - 1;
    const hits = [];
    const seen = new WeakSet();
    const recordText = (node, text) => {
        const trimmed = text.trim();
        if (!trimmed || !LETTER_OR_NUMBER.test(trimmed) || !isHardcoded(trimmed)) return;
        hits.push({
            file: relativeFile,
            line: lineBase + node.loc.start.line,
            column: node.loc.start.column,
            text: trimmed,
            key: keyFor(relativeFile, lineBase + node.loc.start.line, trimmed),
        });
    };

    // compiler-sfc emits different container shapes: normal children in `children`,
    // v-if/v-else branches in IF_NODE.branches[], v-for children in FOR_NODE.children[].
    // Walk every object-valued field (except source positions and the derived `codegenNode`,
    // which duplicates the tree) so new container shapes cannot become blind spots
    // (a v-if branch missed this way turns the gate falsely green).
    // AttributeNode values are themselves TextNodes (type 2) carrying the literal value, so
    // they must be handled at the attribute node and never re-walked as element copy —
    // otherwise `class` / SVG `d="M3 7v10…"` etc. become false positives.
    const SKIP_FIELDS = new Set(["loc", "parent", "codegenNode"]);
    const visit = (node) => {
        if (!node || typeof node !== "object") return;
        if (Array.isArray(node)) {
            for (const item of node) visit(item);
            return;
        }
        if (seen.has(node)) return;
        seen.add(node);
        if (node.type === 6) {
            if (VISIBLE_ATTRS.has(node.name) && typeof node.value?.content === "string") {
                recordText(node, node.value.content);
            }
            return;
        }
        if (node.type === 2) {
            recordText(node, nodeText(node));
        }
        for (const [key, value] of Object.entries(node)) {
            if (SKIP_FIELDS.has(key)) continue;
            if (value && typeof value === "object") visit(value);
        }
    };
    visit(compiled.ast);
    return { hits, errors: [] };
}

/** Scan one SFC source string (public for unit tests; no filesystem side effects). */
export function scanSfc(source, relativeFile = "fixture.vue") {
    const parsed = parse(source, { filename: relativeFile });
    if (parsed.errors?.length) {
        return {
            hits: [],
            errors: parsed.errors.map(
                (error) => `${relativeFile}: SFC parse failed: ${String(error)}`,
            ),
        };
    }
    return scanTemplate(parsed.descriptor, relativeFile, relativeFile);
}

export function scanRoot(root = DEFAULT_ROOT) {
    const hits = [];
    const errors = [];
    const files = walkVueFiles(root);
    for (const file of files) {
        const relative = path.relative(UI_ROOT, file).split(path.sep).join("/");
        // locale 按域放在 src/i18n/**（含 messages/），整目录都不是硬编码文案扫描面。
        if (relative === "src/i18n/index.ts" || relative.startsWith("src/i18n/messages/")) continue;
        let source;
        try {
            source = fs.readFileSync(file, "utf8");
        } catch (error) {
            errors.push(`${relative}: cannot read: ${error.message}`);
            continue;
        }
        const result = scanSfc(source, relative);
        hits.push(...result.hits);
        errors.push(...result.errors);
    }
    hits.sort(
        (a, b) =>
            a.file.localeCompare(b.file) ||
            a.line - b.line ||
            a.column - b.column ||
            a.text.localeCompare(b.text),
    );
    // The allowlist key is file:line@text-hash, so two AST occurrences on one line with the same
    // text (e.g. title="粗体" + text 粗体) are one key. Keep the first, report raw occurrences.
    const occurrences = hits.length;
    const byKey = new Map();
    for (const hit of hits) {
        if (!byKey.has(hit.key)) byKey.set(hit.key, hit);
    }
    return { hits: [...byKey.values()], occurrences, errors, scannedFiles: files.length };
}

function printText(hit) {
    return `${hit.file}:${hit.line}:${hit.column}  ${hit.text}`;
}

function main(argv) {
    if (argv.includes("--selftest")) return selftest();
    const args = parseArgs(argv);
    if (args.help) {
        console.log("usage: node scripts/check-i18n-hardcoded.mjs [--json] [--root <dir>]");
        return 0;
    }
    const { hits, occurrences, errors, scannedFiles } = scanRoot(args.root);

    if (args.json) {
        console.log(
            JSON.stringify(
                {
                    ok: scannedFiles > 0 && hits.length === 0 && errors.length === 0,
                    hits: hits.length,
                    occurrences,
                    scannedFiles,
                    violations: hits.map((hit) => ({ ...hit })),
                    errors,
                },
                null,
                2,
            ),
        );
    } else {
        for (const hit of hits) console.log(printText(hit));
        for (const error of errors) console.log(`ERROR ${error}`);
        console.log(
            `[i18n-hardcoded] scanned=${scannedFiles} hits=${hits.length} occurrences=${occurrences} errors=${errors.length}`,
        );
    }
    if (scannedFiles === 0) {
        console.log(
            "[i18n-hardcoded] E_NOTHING_SCANNED: 扫描集 0 个 .vue ⇒ 「什么都没扫到」不等于绿（task-1080）",
        );
    }
    const exit = verdict({
        scannedCount: scannedFiles,
        hits: hits.length,
        errors: errors.length,
    });
    if (exit === 0 && !args.json) console.log("OK 模板里没有硬编码用户可见文案");
    return errors.length > 0 ? 2 : exit;
}
/**
 * 离线反证：空集静默通过曾是本门的真实漏洞，selftest 就是钉这条缝的。
 * 用例两侧都咬：① 扫描集判定；② 真实 SFC 抽取（正例 / 反例各一）。
 */
export function selftest() {
    let bad = 0;
    const cases = [
        ["扫描集为空 ⇒ exit 1", 0, 0, 0, 1],
        ["扫到 0 命中且无错误 ⇒ exit 0", 462, 0, 0, 0],
        ["有命中 ⇒ exit 1", 462, 1, 0, 1],
        ["有读取错误 ⇒ exit 1", 462, 0, 1, 1],
    ];
    for (const [name, scanned, hits, errors, want] of cases) {
        const got = verdict({ scannedCount: scanned, hits, errors });
        const ok = got === want;
        if (!ok) bad += 1;
        console.log(`  ${ok ? "PASS" : "FAIL"} ${name} 期望=${want} 实得=${got}`);
    }
    const positive = scanSfc('<template><h2 v-if="ok">暂无工作区</h2></template>', "v-if.vue");
    const negative = scanSfc("<template><p>{{ message }}</p></template>", "interpolation.vue");
    const extractOk = positive.hits.length === 1 && negative.hits.length === 0;
    if (!extractOk) bad += 1;
    console.log(
        `  ${extractOk ? "PASS" : "FAIL"} SFC 抽取正/反两侧 ` +
            `(positive=${positive.hits.length}, negative=${negative.hits.length})`,
    );
    console.log(`SELFTEST ${bad === 0 ? "OK" : "FAIL"}（${cases.length + 1} 例）`);
    return bad === 0 ? 0 : 1;
}

if (
    process.argv[1] &&
    path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url))
) {
    try {
        process.exitCode = main(process.argv.slice(2));
    } catch (error) {
        console.error(`[i18n-hardcoded] ${error?.message ?? error}`);
        process.exitCode = 2;
    }
}
