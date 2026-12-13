#!/usr/bin/env node
/**
 * check:atom-display —— 界面不得直接把 canonical 权限原子名渲染给用户。
 *
 * 判据层选择：**源码模板层**，不是渲染层。理由：
 *   - 渲染层已有 `check:copy-leak`（需要活栈、SKIP 时不能判），本门要能进 `mise run lint` 的
 *     无栈聚合，所以必须能在源码上机械判定；
 *   - 要拦的形态是「mustache 里直接印原子字段」，`{{ expr }}` 是可穷举的形状，误报面小。
 *
 * 判据（每条命中 = 一个签名 `相对路径|<归一化表达式>`）：
 *   模板 `{{ … }}` 里出现 `.actionClass`，且**同一个插值内没有**本地化函数
 *   （`atomDisplayLabel(` / `hookActionLabel(` / `actionLabel(`）。
 *   canonical 名（`action:…` / `cap:…` / `MANAGE_…`）只用于 API 与审计，展示层必须换词。
 *
 * 存量已于 2026-12 清零（10 条全部改判）⇒ 本门现在是**零容忍**：任何命中 ⇒ exit 1。
 * 判据层不再带基线机制：唯一消费基线的就是本门，而它已无条目可记 —— 留一套
 * 「读基线 / 比对 / 写基线 / stale 检查 / 写计划」的引擎（原 `scripts/lib/ratchet` 与
 * `scripts/lib/kernel`）等于为一门零容忍的门预留一条永不走到的分支。
 *
 * 用法：
 *   node packages/ui/scripts/check-atom-display.mjs
 *   node packages/ui/scripts/check-atom-display.mjs --json .tmp/atom-display.json
 *   node packages/ui/scripts/check-atom-display.mjs --selftest
 *
 * 退出码：0 无命中；1 有命中或扫描集为空；2 结构/IO/用法错误。
 */
import { readFile, readdir, writeFile } from "node:fs/promises";
import { dirname, relative, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const UI_ROOT = resolve(HERE, "..");
const SRC_ROOT = resolve(UI_ROOT, "src");

const SKIP_DIRS = new Set(["__tests__", "node_modules", ".tmp"]);
const SKIP_FILES = new Set(["src/i18n/index.ts"]);
const LOCALIZERS = ["atomDisplayLabel(", "hookActionLabel(", "actionLabel("];
const MUSTACHE = /{{([\s\S]*?)}}/g;
/** 只匹配「直接打印字段」的插值表达式；函数调用/条件表达式在被本地化函数包裹时不算。 */
const RAW_ATOM = /\.actionClass\b/;

/** 退出判定：扫描集为空必须 exit 1（「没扫到」不等于绿）。纯函数，供 selftest 反证。 */
export function verdict(scannedCount) {
    return scannedCount === 0 ? 1 : 0;
}

export function scanMustaches(text) {
    const hits = [];
    for (const m of text.matchAll(MUSTACHE)) {
        const expr = m[1].replace(/\s+/g, " ").trim();
        if (!RAW_ATOM.test(expr)) continue;
        // `t("…explain.actionClass")` 是 i18n **键名**里带 actionClass，不是打印该字段。
        if (/^(?:\$t|t)\(/.test(expr)) continue;
        if (LOCALIZERS.some((fn) => expr.includes(fn))) continue;
        hits.push(expr);
    }
    return hits;
}

async function walk(dir, out = []) {
    for (const entry of await readdir(dir, { withFileTypes: true })) {
        const full = resolve(dir, entry.name);
        if (entry.isDirectory()) {
            if (SKIP_DIRS.has(entry.name)) continue;
            await walk(full, out);
            continue;
        }
        if (!/\.(vue|ts)$/.test(entry.name) || entry.name.endsWith(".spec.ts")) continue;
        out.push(full);
    }
    return out;
}

async function collect() {
    const rows = [];
    const files = await walk(SRC_ROOT);
    for (const file of files) {
        const rel = relative(UI_ROOT, file).split(sep).join("/");
        if (SKIP_FILES.has(rel)) continue;
        const text = await readFile(file, "utf8");
        for (const expr of scanMustaches(text)) rows.push({ sig: `${rel}|${expr}` });
    }
    const bySig = new Map();
    for (const row of rows) bySig.set(row.sig, (bySig.get(row.sig) ?? 0) + 1);
    return { rows, bySig, scannedFiles: files.length };
}

function selftest() {
    const cases = [
        ["{{ permission.actionClass }}", 1],
        ["{{ atomDisplayLabel(permission.actionClass) }}", 0],
        ["{{ hookActionLabel(atom) }}", 0],
        ["{{ permission.resource }}", 0],
        ['{{ t("settings.explain.actionClass") }}', 0],
        ["{{ atom.actionClass }} · {{ p.actionClass }}", 2],
    ];
    let bad = 0;
    cases.forEach(([text, want], i) => {
        const got = scanMustaches(text).length;
        const ok = got === want;
        if (!ok) bad++;
        console.log(`  ${ok ? "PASS" : "FAIL"} #${i + 1} want=${want} got=${got}`);
    });
    // 空集反证：扫描集 0 个文件必须判红
    for (const [name, scanned, want] of [
        ["empty 扫描集 ⇒ exit 1", 0, 1],
        ["有源文件 ⇒ exit 0", 844, 0],
    ]) {
        const got = verdict(scanned);
        const ok = got === want;
        if (!ok) bad++;
        console.log(`  ${ok ? "PASS" : "FAIL"} ${name} want=${want} got=${got}`);
    }
    console.log(
        `[atom-display] selftest ${cases.length + 2 - bad}/${cases.length + 2}${bad ? " 有失败" : " 全过"}`,
    );
    process.exit(bad === 0 ? 0 : 1);
}

async function main() {
    const argv = process.argv.slice(2);
    if (argv.includes("--selftest")) return selftest();
    if (argv.includes("--write-baseline")) {
        console.error(
            "[atom-display] --write-baseline 已退役：存量清零后本门零容忍，没有可写进基线的存量。",
        );
        return 2;
    }
    const jsonArg = argv.indexOf("--json");

    let collected;
    try {
        collected = await collect();
    } catch (cause) {
        console.error("[atom-display] cannot scan:", cause?.message ?? cause);
        return 2;
    }

    if (collected.scannedFiles === 0) {
        console.error(
            "[atom-display] E_NOTHING_SCANNED: 扫描集 0 个源文件 ⇒ 「什么都没扫到」不等于绿（task-1080）",
        );
        return verdict(collected.scannedFiles);
    }

    const hits = [...collected.bySig.entries()].map(([sig, count]) => ({ sig, count }));

    if (jsonArg >= 0) {
        const out = resolve(argv[jsonArg + 1] ?? ".tmp/atom-display.json");
        await writeFile(
            out,
            JSON.stringify(
                {
                    scannedFiles: collected.scannedFiles,
                    hits,
                    total: collected.rows.length,
                },
                null,
                2,
            ) + "\n",
            "utf8",
        );
        console.log(`[atom-display] json: ${out}`);
    }

    console.log(
        `[atom-display] scanned=${collected.scannedFiles} raw atom interpolations: ${collected.rows.length}`,
    );
    for (const hit of hits) {
        console.error(`  E_RAW_ATOM_DISPLAY ${hit.sig}${hit.count > 1 ? ` ×${hit.count}` : ""}`);
    }
    if (hits.length > 0) {
        console.error(
            `[atom-display] ${hits.length} 处裸显 canonical 原子名 ⇒ 用 atomDisplayLabel() / hookActionLabel() / actionLabel() 换词`,
        );
        return 1;
    }
    console.log("[atom-display] PASS (no raw atom display)");
    return 0;
}

process.exit(await main());
