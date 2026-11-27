#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-select-contract.mjs
// sha256: cb023e073882352af506ba0d4f3da903ddc1af4dd9aab8d57bf17b07063765a2  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 本副本另含 --root 覆写，正文与上游有差异
/**
 * check-select-contract.mjs - XH 下拉框（Select/Combobox）契约静态门（report-only 默认）
 *
 * 背景（task-152 / task-139）：vendor 层 SelectContent 的旧默认是 position="item-aligned"，
 * 弹层以「选中项」为锚居中定位，在窄对话框里必然向上盖住字段标签、两端被裁；宽度写死
 * min-w-36 不跟触发器，背景还带惰性类 cn-menu-translucent（仓库里没有定义，属误导）。
 * 2026-11-21 第一步已把 vendor 默认改成 popper 契约；本门负责「防止回退」并给调用点打分。
 *
 * 判据分两类（红 = --enforce 下 exit 1；弱 = 只报不红，见 lead 裁定）：
 *   SC1..SC4  vendor 默认：SelectContent 必须 popper / start / sideOffset>=4 / 宽度跟触发器 / 不透明
 *   SC5..SC6  调用点：显式 position="item-aligned" 红；静态 min-w 覆写没写理由注释只报弱
 *   SC7       调用点：单块内字面 SelectItem >= 9 个 => 建议改可搜索 Combobox（弱）
 *   SC8       调用点：SearchableCombobox 的 panel-class 面板宽度覆写必须带理由注释（弱）
 *   SC9       vendor ComboboxList 同契约（不透明 / 宽度跟触发器 / 可滚动），红
 *
 * 用法：
 *   node internal/A03-xihe/scripts/check-select-contract.mjs               # report-only（恒 exit 0）
 *   node internal/A03-xihe/scripts/check-select-contract.mjs --enforce     # 红项 exit 1
 *   node internal/A03-xihe/scripts/check-select-contract.mjs --json        # 机器可读
 *   node internal/A03-xihe/scripts/check-select-contract.mjs --path <dir>  # 换扫描根（夹具/子树）
 *   node internal/A03-xihe/scripts/check-select-contract.mjs --selftest    # 每条规则正例 + 反例（>=4 例）
 *
 * 退出码：0 report-only（即使有红）/ 1 --enforce 且存在红 / 2 用法或环境错误
 */
import { mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import path from "node:path";
import process from "node:process";
import { fileURLToPath } from "node:url";

export const EXIT = { REPORT: 0, RED: 1, BAD_INPUT: 2 };

const HERE = path.dirname(fileURLToPath(import.meta.url));
const ONE = process.env.XIHE_A03_ROOT
    ? path.resolve(process.env.XIHE_A03_ROOT, "..")
    : path.resolve(HERE, "..", "..", "..");
export const DEFAULT_UI_SRC = path.join(ONE, "A03-xihe", "packages", "ui", "src");

const VENDOR_SELECT_REL = path.join("components", "ui", "select", "SelectContent.vue");
const VENDOR_COMBO_REL = path.join("components", "ui", "combobox", "ComboboxList.vue");
const SCAN_EXTS = new Set([".vue", ".ts"]);
const SKIP_DIRS = new Set([
    "node_modules",
    ".git",
    "dist",
    "coverage",
    ".tmp",
    "test-results",
    "playwright-report",
    ".output",
]);

/** 契约常量：改这些值等于改契约，必须同步证据与卡面。 */
export const CONTRACT = {
    position: "popper",
    align: "start",
    minSideOffset: 4,
    widthToken: "reka-select-trigger-width",
    comboboxWidthToken: "reka-combobox-trigger-width",
    translucentMarkers: ["cn-menu-translucent", "backdrop-blur"],
    maxLiteralItems: 8,
};

function readIfExists(abs) {
    try {
        return readFileSync(abs, "utf8");
    } catch {
        return null;
    }
}

/**
 * 去掉注释（html + 块注释 + 整行 //），避免注释里的反例把门判红（沿用 check-ui-rulings 的提及豁免）。
 *
 * 注意：注释替换成**等长空格**而不是删空——删空会让扫描文本的行号相对原文整体前移，
 * 于是 lineAt() 报的行号是错的、SC6 又在 raw 上按错误行号取上下文窗口（实测漂移 18 行，
 * 带理由的覆写仍被判「没写理由」）。替换成空格后两个文本逐字符对齐，行号与窗口都准。
 */
export function stripComments(text) {
    const blank = (match) => match.replace(/[^\n]/g, " ");
    return text
        .replace(/<!--[\s\S]*?-->/g, blank)
        .replace(/\/\*[\s\S]*?\*\//g, blank)
        .replace(/^[ \t]*\/\/.*$/gm, blank);
}

function walkFiles(root, out = []) {
    let entries;
    try {
        entries = readdirSync(root, { withFileTypes: true });
    } catch {
        return out;
    }
    for (const entry of entries) {
        if (entry.isDirectory()) {
            if (SKIP_DIRS.has(entry.name)) continue;
            walkFiles(path.join(root, entry.name), out);
            continue;
        }
        if (!SCAN_EXTS.has(path.extname(entry.name))) continue;
        out.push(path.join(root, entry.name));
    }
    return out;
}

/** 取 SelectContent / ComboboxContent 这类开标签的属性文本（到第一个不在引号内的 >）。 */
function tagChunk(text, startIndex) {
    let i = startIndex;
    let quote = null;
    while (i < text.length) {
        const ch = text[i];
        if (quote) {
            if (ch === quote) quote = null;
        } else if (ch === '"' || ch === "'") {
            quote = ch;
        } else if (ch === ">") {
            return text.slice(startIndex, i + 1);
        }
        i += 1;
    }
    return text.slice(startIndex);
}

function lineAt(text, index) {
    return text.slice(0, index).split("\n").length;
}

/** SC1-SC4：vendor SelectContent 默认契约。 */
export function scanVendorSelect(root) {
    const abs = path.join(root, VENDOR_SELECT_REL);
    const raw = readIfExists(abs);
    const hook = { id: "SC1", level: "red", file: VENDOR_SELECT_REL, line: 1 };
    if (raw === null) {
        return [{ ...hook, rule: "vendor-missing", message: "找不到 vendor SelectContent.vue（扫描根错了？）" }];
    }
    const text = stripComments(raw);
    const hits = [];

    const positionRe = /position:\s*(["'])([a-z-]+)\1/;
    const positionMatch = positionRe.exec(text);
    const position = positionMatch ? positionMatch[2] : null;
    if (position !== CONTRACT.position) {
        hits.push({
            ...hook,
            id: "SC1",
            rule: "item-aligned",
            line: positionMatch ? lineAt(text, positionMatch.index) : 1,
            message:
                "vendor 默认 position 必须是 " + CONTRACT.position + "（现值 " + String(position) +
                "；item-aligned 以选中项为锚，会向上盖住字段标签）",
        });
    }

    const alignMatch = /align:\s*(["'])([a-z-]+)\1/.exec(text);
    if (alignMatch && alignMatch[2] === "center") {
        hits.push({
            ...hook,
            id: "SC2",
            rule: "align-center",
            line: lineAt(text, alignMatch.index),
            message: "vendor 默认 align 应为 " + CONTRACT.align + "（现 center 会让窄弹层两侧各留半格）",
        });
    }

    if (!text.includes(CONTRACT.widthToken)) {
        hits.push({
            ...hook,
            id: "SC2",
            rule: "width-not-following-trigger",
            message: "vendor 内容层缺少宽度跟随（--" + CONTRACT.widthToken + "），固定 min-w 会让长选项被裁",
        });
    }

    const sideOffsetMatch = /sideOffset:\s*(\d+)/.exec(text);
    const sideOffset = sideOffsetMatch ? Number(sideOffsetMatch[1]) : null;
    if (sideOffset === null || sideOffset < CONTRACT.minSideOffset) {
        hits.push({
            ...hook,
            id: "SC3",
            rule: "missing-side-offset",
            line: sideOffsetMatch ? lineAt(text, sideOffsetMatch.index) : 1,
            message: "vendor 默认 sideOffset 必须 >= " + CONTRACT.minSideOffset + "（现值 " + String(sideOffset) + "）",
        });
    }
    if (/data-\[side=bottom\]:translate-y-/.test(text)) {
        hits.push({
            ...hook,
            id: "SC3",
            rule: "translate-offset",
            level: "weak",
            message: "内容层带 translate-y-* 位移会让 sideOffset 实测偏离（本仓实测 4 变 9），建议删",
        });
    }

    const classLike = text;
    if (!/bg-popover\b/.test(classLike)) {
        hits.push({
            ...hook,
            id: "SC4",
            rule: "background-not-opaque",
            message: "vendor 内容层必须有不透明背景（bg-popover），否则下面文字会透上来",
        });
    }
    for (const marker of CONTRACT.translucentMarkers) {
        if (classLike.includes(marker)) {
            hits.push({
                ...hook,
                id: "SC4",
                rule: "translucent-background",
                message: "内容层不能带半透明/模糊标记 " + marker + "（本仓无此 token 定义，属误导类名）",
            });
        }
    }
    if (/bg-popover\/\d/.test(classLike)) {
        hits.push({
            ...hook,
            id: "SC4",
            rule: "translucent-background",
            message: "bg-popover 带 /NN alpha 是半透明，契约要求不透明",
        });
    }
    return hits;
}

/** SC9：vendor ComboboxList 同契约（用同一把尺子量，避免「select 修好了 combobox 又踩一遍」）。 */
export function scanVendorCombobox(root) {
    const raw = readIfExists(path.join(root, VENDOR_COMBO_REL));
    if (raw === null) return [];
    const text = stripComments(raw);
    const hits = [];
    const hook = { id: "SC9", level: "red", file: VENDOR_COMBO_REL, line: 1 };
    if (!text.includes(CONTRACT.comboboxWidthToken)) {
        hits.push({
            ...hook,
            rule: "width-not-following-trigger",
            message: "ComboboxList 内容层缺少宽度跟随（--" + CONTRACT.comboboxWidthToken + "）",
        });
    }
    for (const marker of CONTRACT.translucentMarkers) {
        if (text.includes(marker)) {
            hits.push({ ...hook, rule: "translucent-background", message: "ComboboxList 不能带 " + marker });
        }
    }
    if (!/overflow-y-auto/.test(text)) {
        hits.push({
            ...hook,
            rule: "not-scrollable",
            message: "ComboboxList 必须可竖向滚动（overflow-y-auto + max-h），否则超过 8 项看不全",
        });
    }
    const alignMatch = /align:\s*(["'])([a-z-]+)\1/.exec(text);
    if (alignMatch && alignMatch[2] === "center") {
        hits.push({
            ...hook,
            rule: "align-center",
            line: lineAt(text, alignMatch.index),
            message: "ComboboxList 默认 align 应为 start",
        });
    }
    return hits;
}

/** SC5-SC7：调用点。 */
export function scanCallSites(root) {
    const hits = [];
    for (const abs of walkFiles(root)) {
        const rel = path.relative(root, abs).split(path.sep).join("/");
        if (rel.endsWith(".test.ts") || rel.includes("__tests__")) continue;
        const raw = readFileSync(abs, "utf8");
        const text = stripComments(raw);
        let cursor = 0;
        while (true) {
            const open = text.indexOf("<SelectContent", cursor);
            if (open === -1) break;
            cursor = open + 1;
            const chunk = tagChunk(text, open);
            const line = lineAt(text, open);

            if (/position\s*=\s*(["'])item-aligned\1/.test(chunk)) {
                hits.push({
                    id: "SC5",
                    level: "red",
                    rule: "item-aligned",
                    file: rel,
                    line,
                    message: "调用点显式写了 position=\"item-aligned\"（会盖住字段标签），改用默认 popper",
                });
            }

            const classMatch = /\sclass\s*=\s*"([^"]*)"/.exec(chunk);
            if (classMatch) {
                const classText = classMatch[1];
                const override = /\bmin-w-(\d+|\[[^\]]+\])/.exec(classText);
                const followsTrigger = classText.includes("trigger-width");
                if (override && !followsTrigger) {
                    const body = raw.split("\n");
                    const context = body.slice(Math.max(0, line - 4), line).join("\n");
                    const hasReason = /<!--|task-\d|原因|更宽|wider/.test(context);
                    if (!hasReason) {
                        hits.push({
                            id: "SC6",
                            level: "weak",
                            rule: "width-override-without-reason",
                            file: rel,
                            line,
                            message:
                                "静态 min-w 覆写（" + override[0] +
                                "）没有说明为什么需要更宽：请在上一行写 <!-- task-152: 原因 -->",
                        });
                    }
                }
            }

            const close = text.indexOf("</SelectContent>", open);
            const block = close === -1 ? text.slice(open) : text.slice(open, close);
            const itemCount = (block.match(/<SelectItem\b/g) || []).length;
            if (itemCount > CONTRACT.maxLiteralItems) {
                hits.push({
                    id: "SC7",
                    level: "weak",
                    rule: "too-many-literal-items",
                    file: rel,
                    line,
                    message:
                        "单块内字面 SelectItem " + String(itemCount) + " 个（阈值 " + CONTRACT.maxLiteralItems +
                        "）：建议改可搜索 Combobox（components/ui/combobox）",
                });
            }
        }
        // SC8：SearchableCombobox 的 panel-class 面板宽度覆写必须有理由注释。
        // lead 裁定（2026-11-21）：面板宽度是组件级单一真相源（min-w-[14rem] + 跟触发器），
        // 调用点覆写只允许作为已登记例外且必须写实测依据；第三次出现时停手报 lead，
        // 改为把面板宽度升成组件 tier prop，不许继续散落。
        let comboCursor = 0;
        while (true) {
            const open = text.indexOf("<SearchableCombobox", comboCursor);
            if (open === -1) break;
            comboCursor = open + 1;
            const chunk = tagChunk(text, open);
            const panelMatch = /\spanel-class\s*=\s*"([^"]*)"/.exec(chunk);
            if (!panelMatch) continue;
            const panelClass = panelMatch[1];
            if (!/(?:\bmin-w-|\bmax-w-|\bw-)/.test(panelClass)) continue;
            const line = lineAt(text, open);
            const context = raw.split("\n").slice(Math.max(0, line - 4), line).join("\n");
            if (/<!--|task-\d|原因|更宽|wider/.test(context)) continue;
            hits.push({
                id: "SC8",
                level: "weak",
                rule: "panel-override-without-reason",
                file: rel,
                line,
                message:
                    "调用点级面板宽度覆写（panel-class=" + JSON.stringify(panelClass) +
                    "）没有说明理由：请在上一行写 <!-- task-152: 原因（实测截断数 / 最长文本） -->；" +
                    "第三次出现同类覆写时停手报 lead，改为升成组件 tier prop",
            });
        }
    }
    return hits;
}

export function runScan(root) {
    const hits = [...scanVendorSelect(root), ...scanVendorCombobox(root), ...scanCallSites(root)];
    const red = hits.filter((h) => h.level !== "weak");
    const weak = hits.filter((h) => h.level === "weak");
    return { root, hits, red, weak };
}

function printResult(result, json) {
    if (json) {
        process.stdout.write(JSON.stringify(result, null, 2) + "\n");
        return;
    }
    const lines = ["[select-contract] 扫描根：" + result.root];
    if (result.red.length === 0 && result.weak.length === 0) {
        lines.push("违规 0 条 / 弱提示 0 条");
    }
    const byRule = new Map();
    for (const hit of result.hits) {
        const key = hit.id + " " + hit.rule;
        byRule.set(key, (byRule.get(key) || 0) + 1);
        lines.push(
            "  " + (hit.level === "weak" ? "[弱] " : "[红] ") + hit.file + ":" + String(hit.line) +
            "  " + hit.id + " " + hit.rule + " - " + hit.message,
        );
    }
    lines.push(
        "汇总：红 " + String(result.red.length) + " 条 / 弱 " + String(result.weak.length) + " 条",
    );
    for (const [key, count] of byRule) lines.push("  · " + key + " × " + String(count));
    process.stdout.write(lines.join("\n") + "\n");
}

const FIXTURE_VENDOR_OK = [
    "<script setup lang=\"ts\">",
    "const props = withDefaults(defineProps(), {",
    "    position: \"popper\",",
    "    align: \"start\",",
    "    sideOffset: 4,",
    "});",
    "</script>",
    "<template>",
    "    <SelectContent class=\"bg-popover w-(--reka-select-trigger-width) max-h-[min(18rem,var(--reka-select-content-available-height))] overflow-y-auto p-1\" />",
    "</template>",
].join("\n");

function makeFixture(bad) {
    return FIXTURE_VENDOR_OK.replace(bad.from, bad.to);
}

export function selftest() {
    const root = path.join(ONE, ".tmp", "xh", "select-contract-selftest");
    rmSync(root, { recursive: true, force: true });
    mkdirSync(path.join(root, "components", "ui", "select"), { recursive: true });
    mkdirSync(path.join(root, "components", "ui", "combobox"), { recursive: true });
    mkdirSync(path.join(root, "features", "demo"), { recursive: true });

    const cases = [];
    const writeVendor = (text) =>
        writeFileSync(path.join(root, VENDOR_SELECT_REL), text, "utf8");
    const cleanCalls = () =>
        writeFileSync(
            path.join(root, "features", "demo", "Clean.vue"),
            '<template><SelectContent><SelectItem value="a">A</SelectItem></SelectContent></template>',
            "utf8",
        );

    // 例 1：item-aligned 默认 => SC1 红
    writeVendor(makeFixture({ from: 'position: "popper"', to: 'position: "item-aligned"' }));
    cleanCalls();
    cases.push({
        name: "例1 default item-aligned",
        expectId: "SC1",
        red: runScan(root).red.some((h) => h.id === "SC1"),
    });

    // 例 2：固定 min-w 不跟触发器 => SC2 红
    writeVendor(
        FIXTURE_VENDOR_OK.replace("w-(--reka-select-trigger-width)", "min-w-36"),
    );
    cases.push({
        name: "例2 fixed min-w",
        expectId: "SC2",
        red: runScan(root).red.some((h) => h.id === "SC2" && h.rule === "width-not-following-trigger"),
    });

    // 例 3：半透明背景 => SC4 红
    writeVendor(
        FIXTURE_VENDOR_OK.replace("bg-popover ", "bg-popover/60 cn-menu-translucent "),
    );
    cases.push({
        name: "例3 translucent background",
        expectId: "SC4",
        red: runScan(root).red.some((h) => h.id === "SC4"),
    });

    // 例 4：缺 sideOffset => SC3 红
    writeVendor(FIXTURE_VENDOR_OK.replace("    sideOffset: 4,\n", ""));
    cases.push({
        name: "例4 missing sideOffset",
        expectId: "SC3",
        red: runScan(root).red.some((h) => h.id === "SC3"),
    });

    // 例 5：调用点显式 item-aligned => SC5 红
    writeVendor(FIXTURE_VENDOR_OK);
    writeFileSync(
        path.join(root, "features", "demo", "Bad.vue"),
        '<template><SelectContent position="item-aligned"><SelectItem value="a">A</SelectItem></SelectContent></template>',
        "utf8",
    );
    cases.push({
        name: "例5 call-site item-aligned",
        expectId: "SC5",
        red: runScan(root).red.some((h) => h.id === "SC5"),
    });

    // 例 6：min-w 覆写无理由注释 => SC6 弱；带理由注释 => 不报
    writeFileSync(
        path.join(root, "features", "demo", "Bad.vue"),
        '<template><SelectContent class="min-w-52"><SelectItem value="a">A</SelectItem></SelectContent></template>',
        "utf8",
    );
    const weakWithoutReason = runScan(root).weak.some((h) => h.id === "SC6");
    writeFileSync(
        path.join(root, "features", "demo", "Bad.vue"),
        [
            "<template>",
            "    <!-- task-152: 该下拉选项最长 148px，需要更宽的弹层 -->",
            '    <SelectContent class="min-w-52"><SelectItem value="a">A</SelectItem></SelectContent>',
            "</template>",
        ].join("\n"),
        "utf8",
    );
    const weakWithReason = runScan(root).weak.some((h) => h.id === "SC6");
    cases.push({
        name: "例6 width override reason",
        expectId: "SC6",
        red: weakWithoutReason && !weakWithReason,
    });

    // 例 7：单块 9 个字面 SelectItem => SC7 弱
    const nineItems = Array.from({ length: 9 }, (_, i) => '<SelectItem value="v' + String(i) + '">V</SelectItem>').join("");
    writeFileSync(
        path.join(root, "features", "demo", "Bad.vue"),
        "<template><SelectContent>" + nineItems + "</SelectContent></template>",
        "utf8",
    );
    cases.push({
        name: "例7 nine literal items",
        expectId: "SC7",
        red: runScan(root).weak.some((h) => h.id === "SC7"),
    });

    // 例 8：SearchableCombobox 的 panel-class 面板宽度覆写无理由注释 => SC8 弱；带理由注释 => 不报
    const overridePath = path.join(root, "features", "demo", "Override.vue");
    writeFileSync(
        overridePath,
        '<template><SearchableCombobox panel-class="min-w-[20rem]" /></template>',
        "utf8",
    );
    const panelOverrideWithoutReason = runScan(root).weak.some((h) => h.id === "SC8");
    writeFileSync(
        overridePath,
        [
            "<template>",
            "    <!-- task-152 已登记例外：50 项账号、最长 229px，面板 224px 时裁 15 项 => 提到 320px -->",
            '    <SearchableCombobox panel-class="min-w-[20rem]" />',
            "</template>",
        ].join("\n"),
        "utf8",
    );
    const panelOverrideWithReason = runScan(root).weak.some((h) => h.id === "SC8");
    // 触发器宽度类（trigger-class）不是面板覆写，不应误报
    writeFileSync(
        overridePath,
        '<template><SearchableCombobox trigger-class="min-w-56" /></template>',
        "utf8",
    );
    const triggerWidthNotPanel = runScan(root).weak.some((h) => h.id === "SC8");
    cases.push({
        name: "例8 panel override reason",
        expectId: "SC8",
        red: panelOverrideWithoutReason && !panelOverrideWithReason && !triggerWidthNotPanel,
    });

    // 例 9：干净夹具 => 0 红 0 弱
    writeVendor(FIXTURE_VENDOR_OK);
    writeFileSync(
        path.join(root, "features", "demo", "Bad.vue"),
        '<template><SelectContent><SelectItem value="a">A</SelectItem></SelectContent></template>',
        "utf8",
    );
    writeFileSync(
        path.join(root, VENDOR_COMBO_REL),
        FIXTURE_VENDOR_OK.replace("reka-select-trigger-width", "reka-combobox-trigger-width").replace(
            "SelectContent",
            "ComboboxContent",
        ),
        "utf8",
    );
    const clean = runScan(root);
    cases.push({ name: "例9 clean fixture", expectId: "-", red: clean.red.length === 0 && clean.weak.length === 0 });

    rmSync(root, { recursive: true, force: true });

    const failed = cases.filter((c) => !c.red);
    for (const c of cases) {
        process.stdout.write((c.red ? "PASS " : "FAIL ") + c.name + " (" + c.expectId + ")\n");
    }
    process.stdout.write(
        "[select-contract] selftest " + String(cases.length - failed.length) + "/" + String(cases.length) + "\n",
    );
    return failed.length === 0;
}

function main(argv) {
    const args = argv.slice(2);
    if (args.includes("--selftest")) {
        return selftest() ? EXIT.REPORT : EXIT.RED;
    }
    const json = args.includes("--json");
    const enforce = args.includes("--enforce");
    const rootFlag = args.indexOf("--root");
    const pathFlag = args.indexOf("--path");
    if (rootFlag !== -1) {
        const uiSrc = path.join(path.resolve(args[rootFlag + 1] ?? ""), "packages", "ui", "src");
        const rooted = runScan(uiSrc);
        printResult(rooted, json);
        return enforce && rooted.red.length > 0 ? EXIT.RED : EXIT.REPORT;
    }
    const root = pathFlag === -1 ? DEFAULT_UI_SRC : path.resolve(args[pathFlag + 1] ?? "");
    const result = runScan(root);
    printResult(result, json);
    return enforce && result.red.length > 0 ? EXIT.RED : EXIT.REPORT;
}

if (process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url))) {
    process.exitCode = main(process.argv);
}