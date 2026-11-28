#!/usr/bin/env node
/**
 * task-1440 · UI locale 规范化防复发门。
 *
 * <p>UI 运行层 locale 统一为书写系统标签 `zh-Hans` / `en`（SSOT = `src/i18n/locales.ts`）。
 * 本门钉三件事：</p>
 * <ol>
 *   <li><b>无旧字面量</b>：`src/i18n/**`、`src/lib/**`、`src/types/index.ts`、`index.html` 里
 *       不得再把 region-based 旧 locale id 当作字面量（历史读取只许走 `locale.ts#normalizeLocale`
 *       的小写别名 switch，本门对大小写敏感，小写别名不触发）。</li>
 *   <li><b>&lt;html lang&gt;</b>：`index.html` 静态 lang 必须是 `zh-Hans`。</li>
 *   <li><b>message 根键</b>：每个 `src/i18n/messages/*.ts` 必须有 `"zh-Hans"` 根键（英文侧由
 *       `i18n-scan` / key-invariant 覆盖）。</li>
 * </ol>
 * 运行层之外的 CP-wire（`composables/api/_normalize.ts`，openapi 契约仍是 region-based）、
 * 语音 API、`preview*.html`、`e2e`、测试夹具**不纳入本门**（task-1440 卡面写明另卡）。</p>
 *
 * 用法：`node scripts/check-locale-normalized.mjs`（enforce）/ `--selftest`（决策 2 例）。
 */
import { readFileSync, readdirSync, statSync } from "node:fs";
import { dirname, resolve, relative } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const UI = resolve(HERE, "..");
const OLD_LOCALE = /\b(?:zh-CN|en-US)\b/g;
/** 历史读取的唯一合法落点（小写别名 switch）；大写不命中，仍保留兜底。 */
const ALLOW = new Set([resolve(UI, "src/i18n/locale.ts")]);

function findOldLocale(text) {
    const hits = [];
    OLD_LOCALE.lastIndex = 0;
    for (const m of text.matchAll(OLD_LOCALE)) {
        const line = text.slice(0, m.index).split("\n").length;
        hits.push({ line, token: m[0] });
    }
    return hits;
}

function walk(dir, out) {
    let st;
    try {
        st = statSync(dir);
    } catch {
        return;
    }
    if (!st.isDirectory()) return;
    for (const e of readdirSync(dir, { withFileTypes: true })) {
        if (e.name === "node_modules" || e.name === "__tests__") continue;
        const p = resolve(dir, e.name);
        if (e.isDirectory()) walk(p, out);
        else if (/\.(ts|vue)$/.test(e.name) && !/\.(spec|test)\./.test(e.name)) out.push(p);
    }
}

function runSelftest() {
    const bad = findOldLocale('const a = "zh-CN"; const b = "en-US"; "zh-Hans"; "en";');
    const ok = findOldLocale('"zh-Hans"; en; "zh-cn"');
    const pass = bad.length === 2 && ok.length === 0;
    console.log(`[locales] selftest ${pass ? "PASS" : "FAIL"} bad=${bad.length} ok=${ok.length}`);
    process.exit(pass ? 0 : 1);
}

function main() {
    if (process.argv.includes("--selftest")) return runSelftest();

    const files = [];
    walk(resolve(UI, "src/i18n"), files);
    walk(resolve(UI, "src/lib"), files);
    files.push(resolve(UI, "src/types/index.ts"));
    files.push(resolve(UI, "index.html"));

    const problems = [];
    for (const file of files) {
        if (ALLOW.has(file)) continue;
        let text;
        try {
            text = readFileSync(file, "utf8");
        } catch {
            continue;
        }
        for (const hit of findOldLocale(text)) {
            problems.push(`${relative(UI, file)}:${hit.line} 旧 locale 字面量 "${hit.token}"`);
        }
    }

    const html = readFileSync(resolve(UI, "index.html"), "utf8");
    if (!/<html[^>]*\blang="zh-Hans"/.test(html)) {
        problems.push('index.html 的 <html lang> 不是 "zh-Hans"');
    }

    const msgDir = resolve(UI, "src/i18n/messages");
    for (const name of readdirSync(msgDir)) {
        if (!name.endsWith(".ts")) continue;
        const text = readFileSync(resolve(msgDir, name), "utf8");
        if (!text.includes('"zh-Hans":')) {
            problems.push(`src/i18n/messages/${name} 缺 "zh-Hans" 根键`);
        }
    }

    if (problems.length > 0) {
        console.log(`[locales] FAIL：${problems.length} 项`);
        for (const p of problems.slice(0, 50)) console.log("  " + p);
        process.exit(1);
    }
    console.log(
        `[locales] PASS scanned=${files.length} files：运行层无旧 locale 字面量，<html lang>=zh-Hans，message 根键=规范值`,
    );
}

main();
