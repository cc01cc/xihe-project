#!/usr/bin/env node
/**
 * i18n 键门 —— **从源码派生真值**，不依赖任何基线清单。
 *
 * <p><b>为什么不用基线</b>：仓内曾用 `scripts/i18n-key-baseline.json`（6,055 键 × 2 locale 的快照，
 * 6,067 行）逐键比对。快照的代价是「代码一变就得重生成 + 一份永远要跟代码同步的大文件」，
 * 而它只能回答「键集合变没变」，回答不了「有没有人用了不存在的键」。2026-12 起改成派生 +
 * 抽取比对（与业界 `formatjs extract` / `i18next-parser` / `eslint-plugin-vue-i18n`
 * `no-missing-keys` 同形）：真值来自源码，账本删除。</p>
 *
 * <p><b>判据三条</b>：</p>
 * <ol>
 *   <li><b>语言一致</b>：`flattenI18nKeys()` 逐 locale 展平后，一个键应恰好出现 2 次
 *       （`zh-Hans` + `en`）。次数 ≠ 2 ⇒ `E_LOCALE_PARITY`，逐键点名。</li>
 *   <li><b>用法真实</b>：`src/**` 里 `t("字面量键")` 抽出的键必须在派生集合里；
 *       否则 `E_UNKNOWN_I18N_KEY`（`file:line 键（最相近键）`）。动态拼键（模板串 / 变量）
 *       不计入本判据，但会打进读数，避免「动态多到看不见」的假绿。</li>
 *   <li><b>真空保护</b>：派生 0 键 ⇒ `E_NOTHING_FLATTENED`；扫到 0 个字面量调用 ⇒
 *       `E_NOTHING_SCANNED`。「什么都没扫到」不等于绿。</li>
 * </ol>
 *
 * <p><b>locale 规范化（并入本门）</b>：运行层 locale 统一为书写系统标签 `zh-Hans` / `en`（SSOT = `src/i18n/locales.ts`），
 * 因此再判三件：① `src/i18n/**`、`src/lib/**`、`src/types/index.ts`、`index.html` 里不得出现 region-based 旧 locale 字面量
 * （`zh-CN` / `en-US`，大小写敏感；历史读取只许走 `locale.ts#normalizeLocale` 的小写别名 switch，故该文件豁免）⇒ `E_OLD_LOCALE_LITERAL`；
 * ② `index.html` 的静态 `<html lang>` 必须是 `zh-Hans` ⇒ `E_HTML_LANG`；③ 每个 `src/i18n/messages/*.ts` 必须有 `"zh-Hans"` 根键 ⇒ `E_MESSAGE_ROOT_KEY`。
 * 这三条原先是一道单独的脚本，与键门扫同一批目录、同一个 i18n 面，合并后少一套重复的文件遍历与自检设施。</p>
 *
 * <p>另：顶层键根碰撞由 `shard-merge.ts` 的 `mergeMessages` **碰撞即抛**保证（逐路径点名），
 * 本门把它折成 `E_TOP_LEVEL_COLLISION`，不再自己复制一份归属扫描。</p>
 *
 * <p><b>规范兜底层</b>（试点起步）：类型层（`I18nKey` + `useT()`）已经能让写错键当场 TS2322，
 * 但类型挡不住「绕过」——直接 `const { t } = useI18n()` 拿回未收窄的 `t`、用 `$t`、或强转。
 * 所以这里再判两条形态：已迁到 `useT()` 的文件不许再取未收窄的 `t`（`E_T_UNRENAMED`，
 * 判据是文件是否 import `@/i18n/useT`，所以覆盖范围随迁移自动扩张），全树禁 `$t(`（`E_DOLLAR_T`）。</p>
 *
 * 用法：
 *   node scripts/check-i18n-key-invariant.mjs                 # 判定（lint gate 用）
 *   node scripts/check-i18n-key-invariant.mjs --json <path>   # 机读结果
 *   node scripts/check-i18n-key-invariant.mjs --selftest      # 判据自检
 *
 * 退出码：0 通过 ／ 1 判定失败 ／ 2 结构/IO/用法错误。
 */
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { checkLocaleNormalization, findOldLocaleLiterals } from "./lib/i18n-locale.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const PKG_ROOT = path.resolve(HERE, "..");
const DEFAULT_I18N_DIR = path.join(PKG_ROOT, "src/i18n");
const DEFAULT_SRC_DIR = path.join(PKG_ROOT, "src");
/** 一个键正常应出现在 2 个 locale 里（`zh-Hans` + `en`，见 `src/i18n/locales.ts`）。 */
const EXPECTED_LOCALE_COUNT = 2;

/** 抽 `t("…")` / `t('…')` 字面量调用。 */
const LITERAL_CALL = /\bt\(\s*(?:"((?:\\.|[^"\\])*)"|'((?:\\.|[^'\\])*)')/g;
/** 动态拼键：`t(` + 模板串或标识符（这类无法静态判定，只计数）。 */
const DYNAMIC_CALL = /\bt\(\s*(?:`|[A-Za-z_$])/g;
const UNSCOPED_T = /\{\s*t\s*\}\s*=\s*useI18n\(/;

/**
 * 去掉注释，避免把文档里举例的键当成真实调用（`<!-- … t("chat.input.*Hint") … -->` 这类）。
 * 处理 HTML 注释、块注释，以及整行 `//` 注释；行尾 `//` 注释保留（会被当作调用，代价可接受）。
 */
export function stripComments(text) {
    return text
        .replace(/<!--[\s\S]*?-->/g, "")
        .replace(/\/\*[\s\S]*?\*\//g, (block) => block.replace(/[^\n]/g, ""))
        .replace(/^[ \t]*\/\/.*$/gm, "");
}

/**
 * 从 `flattenI18nKeys()` 的产物派生键集合与语言一致性。
 * @param {string[]} flatKeys 逐 locale 展平后的键数组（同键会重复，次数 = locale 数）
 */
export function deriveKeys(flatKeys) {
    /** @type {Map<string, number>} */
    const counts = new Map();
    for (const key of flatKeys) counts.set(key, (counts.get(key) ?? 0) + 1);
    const parity = [...counts.entries()]
        .filter(([, count]) => count !== EXPECTED_LOCALE_COUNT)
        .map(([key, count]) => ({ key, count }));
    return { keys: new Set(counts.keys()), counts, parity };
}

/**
 * 扫描一段源码里的 `t()` 调用。
 * @returns {{ literals: {key: string, line: number}[], dynamic: number }}
 */
export function scanText(text) {
    const clean = stripComments(text);
    /** @type {{key: string, line: number}[]} */
    const literals = [];
    for (const match of clean.matchAll(LITERAL_CALL)) {
        const key = (match[1] ?? match[2] ?? "").replace(/\\(.)/g, "$1");
        if (!key) continue;
        literals.push({ key, line: lineOf(clean, match.index ?? 0) });
    }
    // `t(` 后面是模板串或标识符的调用无法静态判定键，只计数（不扣除字面量：正则面本就互斥）。
    const dynamic = [...clean.matchAll(DYNAMIC_CALL)].length;
    return { literals, dynamic };
}

function lineOf(text, index) {
    let line = 1;
    for (let i = 0; i < index; i++) if (text[i] === "\n") line++;
    return line;
}

/** 递归列出扫描面的源文件（`.ts` / `.vue`，排除 `.d.ts` 与测试快照目录）。 */
export function listSourceFiles(root) {
    /** @type {string[]} */
    const files = [];
    const walk = (dir) => {
        for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
            const full = path.join(dir, entry.name);
            if (entry.isDirectory()) {
                // 测试面排除：单测里常有「假翻译器 + 字符串夹具」（如 `const m = t("x")` 写在样例字符串里），
                // 那不是产品调用。已知盲区：测试里引用了不存在的键本门看不见，由用例自身断言保证。
                if (entry.name === "node_modules" || entry.name === "dist") continue;
                if (entry.name === "__tests__" || entry.name === "__fixtures__") continue;
                walk(full);
            } else if (
                /\.(?:ts|vue)$/.test(entry.name) &&
                !entry.name.endsWith(".d.ts") &&
                !entry.name.endsWith(".spec.ts") &&
                !entry.name.endsWith(".test.ts")
            ) {
                files.push(full);
            }
        }
    };
    walk(root);
    return files;
}

/** 找一个最相近的已知键（前缀最长匹配），用于错误提示。 */
export function nearestKey(unknown, keys) {
    let best = null;
    let bestScore = 0;
    for (const key of keys) {
        const shared = commonPrefixLength(unknown, key);
        if (shared > bestScore) {
            bestScore = shared;
            best = key;
        }
    }
    return bestScore >= Math.max(4, Math.floor(unknown.length / 2)) ? best : null;
}

function commonPrefixLength(a, b) {
    let i = 0;
    while (i < a.length && i < b.length && a[i] === b[i]) i++;
    return i;
}

/** 判定（供 CLI 与自检共用）。 */
export async function judge({ i18nDir = DEFAULT_I18N_DIR, srcDir = DEFAULT_SRC_DIR } = {}) {
    let flatKeys;
    try {
        const { flattenI18nKeys } = await import(
            pathToFileURL(path.join(i18nDir, "flatten-keys.ts")).href
        );
        flatKeys = flattenI18nKeys(i18nDir);
    } catch (cause) {
        const message = cause instanceof Error ? cause.message : String(cause);
        return {
            ok: false,
            code: message.includes("I18nMergeConflictError")
                ? "E_TOP_LEVEL_COLLISION"
                : "E_FLATTEN_FAILED",
            detail: message,
            findings: [],
            summary: { keys: 0, literals: 0, dynamic: 0, typedDynamic: 0, violations: 0 },
        };
    }

    const derived = deriveKeys(flatKeys);
    if (derived.keys.size === 0) {
        return {
            ok: false,
            code: "E_NOTHING_FLATTENED",
            detail: `展平结果为 0 键（i18nDir=${i18nDir}）`,
            findings: [],
            summary: { keys: 0, literals: 0, dynamic: 0, typedDynamic: 0, violations: 0 },
        };
    }
    if (derived.parity.length > 0) {
        return {
            ok: false,
            code: "E_LOCALE_PARITY",
            detail: `${derived.parity.length} 个键不是 ${EXPECTED_LOCALE_COUNT} 个 locale 都有`,
            findings: derived.parity.map((entry) => ({
                key: entry.key,
                count: entry.count,
                nearest: null,
                file: null,
                line: null,
            })),
            summary: { keys: derived.keys.size, literals: 0, dynamic: 0 },
        };
    }

    const files = listSourceFiles(srcDir);
    let literals = 0;
    let dynamic = 0;
    let typedDynamic = 0;
    let untypedFiles = 0;
    const findings = [];
    for (const file of files) {
        const text = fs.readFileSync(file, "utf8");
        const { literals: calls, dynamic: dyn } = scanText(text);
        literals += calls.length;
        dynamic += dyn;
        // 已迁 `useT()` 的文件里，动态键由编译器兜住；未迁的仍靠正则，算盲区。
        if (/from "@\/i18n\/useT"/.test(text)) typedDynamic += dyn;
        else if (UNSCOPED_T.test(stripComments(text))) untypedFiles += 1;
        for (const call of calls) {
            if (derived.keys.has(call.key)) continue;
            findings.push({
                key: call.key,
                count: 1,
                nearest: nearestKey(call.key, derived.keys),
                file: toPosix(path.relative(PKG_ROOT, file)),
                line: call.line,
            });
        }
    }

    const summary = {
        keys: derived.keys.size,
        literals,
        dynamic,
        typedDynamic,
        untypedFiles,
        violations: 0,
    };
    if (literals === 0) {
        return {
            ok: false,
            code: "E_NOTHING_SCANNED",
            detail: `扫描面 0 个字面量调用（srcDir=${srcDir}）`,
            findings: [],
            summary,
        };
    }
    const violations = scanConventions(files);
    if (violations.length > 0) {
        return {
            ok: false,
            code: violations[0].code,
            detail: `${violations.length} 处绕过类型层（规范兜底）`,
            findings: [],
            violations,
            summary: { ...summary, violations: violations.length },
        };
    }
    if (findings.length > 0) {
        return {
            ok: false,
            code: "E_UNKNOWN_I18N_KEY",
            detail: `${findings.length} 个调用用了不存在的键`,
            findings,
            violations: [],
            summary,
        };
    }
    return { ok: true, code: null, detail: "", findings: [], violations: [], summary };
}

/**
 * 规范兜底：类型挡不住「绕过」——试点目录内不许再用未收窄的 `t`，全树禁 `$t(`。
 * @returns {{ code: string, file: string, line: number, detail: string }[]}
 */
export function scanConventions(files) {
    const violations = [];
    for (const file of files) {
        const rel = toPosix(path.relative(PKG_ROOT, file));
        if (rel.startsWith("src/i18n/messages/")) continue;
        const clean = stripComments(fs.readFileSync(file, "utf8"));
        if (clean.includes("$t(")) {
            violations.push({
                code: "E_DOLLAR_T",
                file: rel,
                line: lineOf(clean, clean.indexOf("$t(")),
                detail: "禁止 $t 全局注入，走 useT()",
            });
        }
        // 全树红线：任何产品文件都不许取回未收窄的 `t`（迁移已完成，不再需要「自扩张」判据）。
        const match = /const\s*\{\s*t\s*\}\s*=\s*useI18n\(/.exec(clean);
        if (match) {
            violations.push({
                code: "E_T_UNRENAMED",
                file: rel,
                line: lineOf(clean, match.index),
                detail: "禁止 const { t } = useI18n()，改走 useT()（见 DEV-010 §4）",
            });
        }
    }
    return violations;
}

function toPosix(p) {
    return p.split(path.sep).join("/");
}

function printResult(result) {
    const tag = "[check-i18n-key-invariant]";
    const { keys, literals, dynamic, typedDynamic, untypedFiles = 0 } = result.summary;
    const violations = result.summary.violations ?? 0;
    if (result.code === "E_TOP_LEVEL_COLLISION" || result.code === "E_FLATTEN_FAILED") {
        console.error(`${tag} FAIL ${result.code}: ${result.detail}`);
        return;
    }
    console.log(
        `${tag} locales=${EXPECTED_LOCALE_COUNT} keys=${keys} literals=${literals} dynamic=${dynamic} typed=${typedDynamic} unchecked=${dynamic - (typedDynamic ?? 0)} untyped=${untypedFiles} violations=${violations}`,
    );
    if (result.ok) {
        console.log(`${tag} PASS (派生键与用法一致)`);
        return;
    }
    console.error(`${tag} FAIL ${result.code}: ${result.detail}`);
    for (const violation of (result.violations ?? []).slice(0, 25)) {
        console.error(
            `  ${violation.code} ${violation.file}:${violation.line} ${violation.detail}`,
        );
    }
    for (const finding of result.findings.slice(0, 25)) {
        const where = finding.file ? `${finding.file}:${finding.line}` : "";
        const hint = finding.nearest ? `（最相近 ${finding.nearest}）` : "";
        const count = finding.count !== 1 ? ` 出现 ${finding.count} 次` : "";
        console.error(
            `  ${result.code} ${where} ${finding.key}${count}${hint}`.replace(/ {2,}/g, " "),
        );
    }
    if (result.findings.length > 25) console.error(`  …… 其余 ${result.findings.length - 25} 条略`);
}

/**
 * 判据自检：用**真实派生键** + 临时源码夹具，验四条行为（不复制第二份判据实现）。
 * @returns {number} 退出码
 */
async function runSelftest() {
    const { keys } = deriveKeys(
        (
            await import(pathToFileURL(path.join(DEFAULT_I18N_DIR, "flatten-keys.ts")).href)
        ).flattenI18nKeys(DEFAULT_I18N_DIR),
    );
    const known = [...keys].sort()[0];
    const cases = [];
    /** 当前案子的临时目录（每个案子独立，残留会污染判定）。 */
    let caseDir = "";
    try {
        const judgeText = async (name, text) => {
            // 每个案子独立目录：残留文件会污染下一个判定（自检本身必须隔离）。
            if (caseDir) fs.rmSync(caseDir, { recursive: true, force: true });
            caseDir = fs.mkdtempSync(path.join(PKG_ROOT, ".tmp-i18n-selftest-"));
            fs.writeFileSync(path.join(caseDir, name), text);
            return judge({ srcDir: caseDir });
        };

        let result = await judgeText(
            "known.vue",
            `<template>{{ t(${JSON.stringify(known)}) }}</template>\n`,
        );
        cases.push(["已知键 ⇒ 绿", result.ok === true, result.code]);

        result = await judgeText("unknown.ts", `export const x = t("chat.__nope_not_a_key");\n`);
        const named = result.findings.some(
            (finding) => finding.key === "chat.__nope_not_a_key" && finding.line === 1,
        );
        cases.push([
            "不存在的键 ⇒ 红且点名",
            result.code === "E_UNKNOWN_I18N_KEY" && named,
            result.code,
        ]);

        result = await judgeText(
            "comment.vue",
            `<!-- 由调用方传 t("chat.input.*Hint") -->\n<template>{{ t(${JSON.stringify(known)}) }}</template>\n`,
        );
        cases.push(["注释里的举例不算调用 ⇒ 绿", result.ok === true, result.code]);

        if (caseDir) fs.rmSync(caseDir, { recursive: true, force: true });
        caseDir = fs.mkdtempSync(path.join(PKG_ROOT, ".tmp-i18n-selftest-"));
        result = await judge({ srcDir: caseDir });
        cases.push([
            "空扫描面 ⇒ E_NOTHING_SCANNED",
            result.code === "E_NOTHING_SCANNED",
            result.code,
        ]);

        result = await judgeText("fixture.spec.ts", `const m = t("chat.__nope");\\n`);
        cases.push([
            "测试文件不算产品用法 ⇒ 绿（已知盲区）",
            result.code === "E_NOTHING_SCANNED",
            result.code,
        ]);
    } finally {
        if (caseDir) fs.rmSync(caseDir, { recursive: true, force: true });
    }

    // locale 判据的两条：坏样本必须点名两个旧字面量，好样本（含小写别名）必须不命中。
    cases.push([
        "locale: 旧 region 字面量 ⇒ 判中",
        findOldLocaleLiterals('const a = "zh-CN"; const b = "en-US"; "zh-Hans"; "en";').length ===
            2,
        "bad-locale",
    ]);
    cases.push([
        "locale: 规范标签与小写别名 ⇒ 不命中",
        findOldLocaleLiterals('"zh-Hans"; en; "zh-cn"').length === 0,
        "ok-locale",
    ]);

    let failed = 0;
    for (const [name, ok, code] of cases) {
        console.log(
            `${ok ? "PASS" : "FAIL"} selftest: ${name}${ok ? "" : `（实得 ${String(code)}）`}`,
        );
        if (!ok) failed++;
    }
    return failed === 0 ? 0 : 1;
}

async function main() {
    const argv = process.argv.slice(2);
    if (argv.includes("--selftest")) return runSelftest();
    if (argv.includes("--write-baseline")) {
        console.error(
            "[check-i18n-key-invariant] --write-baseline 已退役：本门从源码派生真值，不再需要基线。",
        );
        return 2;
    }

    const result = await judge();
    const jsonAt = argv.indexOf("--json");
    if (jsonAt !== -1) {
        const out = argv[jsonAt + 1];
        if (!out) {
            console.error("[check-i18n-key-invariant] --json 需要文件路径");
            return 2;
        }
        fs.mkdirSync(path.dirname(path.resolve(out)), { recursive: true });
        fs.writeFileSync(out, JSON.stringify(result, null, 2) + "\n");
    }
    printResult(result);

    const locale = checkLocaleNormalization({
        uiRoot: PKG_ROOT,
        allowedFile: path.join(DEFAULT_I18N_DIR, "locale.ts"),
        files: [
            ...listSourceFiles(path.join(PKG_ROOT, "src/i18n")),
            ...listSourceFiles(path.join(PKG_ROOT, "src/lib")),
            path.join(PKG_ROOT, "src/types/index.ts"),
            path.join(PKG_ROOT, "index.html"),
        ],
    });
    if (locale.problems.length > 0) {
        console.error(
            `[check-i18n-key-invariant] FAIL E_LOCALE_NORMALIZED：${locale.problems.length} 项`,
        );
        for (const problem of locale.problems.slice(0, 25)) console.error(`  ${problem}`);
        return 1;
    }
    console.log(
        `[check-i18n-key-invariant] PASS locale（scanned=${locale.scanned} files, messages=${locale.messageFiles}）：无旧 locale 字面量，<html lang>=zh-Hans，message 根键=规范值`,
    );
    return result.ok ? 0 : 1;
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
    process.exitCode = await main();
}
