#!/usr/bin/env node
/**
 * 对话框形态静态扫描（task-120 候选 (b)，Lead 2026-11-18 批落地；report-only 纯打印不接 ratchet）。
 *
 * ⚠️ 第一行输出即强制警示：本门只判形态，证明不了可达性。内容真实高度 / fixed 边界 / 权限门都看不到；
 * 主操作可达性由 dialog-reachability-sweep.mjs（候选 (a)，真判据）判。本门是给它减负的路障，不是替代。
 *
 * 规则（task-173 变体 D 已证伪「max-h 单独够」，故 R1 必须 overflow-y-auto|scroll）：
 *  - R1 每个 DialogContent / AlertDialogContent / SheetContent / DrawerContent 内容面板必须自带
 *    overflow-y-auto|overflow-y-scroll（或内部有明确滚动区 —— 静态判不出，标 WARN 人工确认）。
 *  - R2 有 max-h-* 时值必须视口相对（vh/dvh/calc(100vh…)），不得固定 px。
 *  - R3 overflow-hidden 只在「内部另有滚动区」结构里放行（CommandDialog / ProviderHub picker 正例）⇒ WARN。
 *  - 动态 :class 拼接覆盖不全（task-119 同边界）⇒ 站点行标 dynamic，结论降级为「无法判定」。
 *
 * 覆盖边界（脚本自己在输出里打印，防空心绿 D-1804）：
 *  - task-1553 起命中面 = vendor 四类标签 + **手写模态面板**（两条可静态识别的判据，见下 collectModalSites）。
 *    手写模态同样受既有形态判据（R1/R2/R3）约束，并新增宽度档位判据（R4）。
 *  - 只扫 `<template>` 区，且先按原偏移掩掉 HTML 注释：prose 里的 `role="dialog"` 字样不能被读成标签（假阳）。
 *  - 形态 PASS ⇏ 可达；本门仍是形态/宽度 only，可达性归 dialog-reachability-sweep.mjs（候选 (a)）。
 *  - mock 数据量决定不了真实内容高度；形态 FAIL ⇒ 一定可疑，形态 PASS ⇏ 可达。
 *
 * 宽度档位 R4（task-1553）：判据与 `dialogWidthSmVariants.spec.ts` 同源，宽度只能来自 `DIALOG_WIDTH_TIERS`
 *  —— `width="confirm|form|config|workbench"`、或引用 `dialogWidthClass` / `sheetWidthClass`。
 *  class 裸写 `max-w-*` ⇒ FAIL；固定 `w-*` 宽度（抽屉/磁贴常见）⇒ WARN 不判红；动态 `:class` ⇒ UNSURE。
 *  档位定义是 `src/components/ui/dialog/dialogWidths.ts` 的 SSOT：本脚本只 import，不改（要求 4）。
 *
 * 退出码：默认恒 0（report-only）。存量 47 条形态 FAIL 不得拦住任何人（硬裁定）。
 *  - `--enforce`：存在形态 FAIL ⇒ 1（既有语义，未接聚合，保持不变）。
 *  - `--fail-on-new`（**默认 false**，task-1553）：只拦「基线里没有的新增 FAIL」（形态轴 + 宽度轴）⇒ 1。
 *    基线缺失 ⇒ 判定不了「新增」，印 `E_BASELINE_MISSING` 后仍 exit 0（宁可漏拦，不可把他人存量判红）。
 *  - `--write-baseline` / `--baseline <path>`：只在显式要求时写盘；默认基线
 *    `packages/ui/scripts/dialog-shape-baseline.json`（**本卡未创建**，建基线需 LEAD 裁定）。
 * 转阻断前置条件（要求 3）：**FAIL 归零，或已建基线**。两者都没成立前，本门不得进 `validate`/`lint` 聚合，
 * 也不得把默认改成阻断 —— 存量红会立刻卡死所有人。
 * 用法：node scripts/check-dialog-shape.mjs [--enforce] [--fail-on-new] [--baseline <path>] [--write-baseline]
 */
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { join, resolve } from "node:path";
import {
    diff as diffCounts,
    judge as judgeRatchet,
    loadBaseline,
    writeBaseline,
} from "../../devkit-core/src/ratchet/index.mts";
import { DIALOG_WIDTH_TIERS, isDialogWidthTier } from "../src/components/ui/dialog/dialogWidths.ts";

const ROOT = resolve(import.meta.dirname, "..");
const TAGS = ["DialogContent", "AlertDialogContent", "SheetContent", "DrawerContent"];
// task-198：删 TAG_RE 死代码——实际扫描用下方局部 re（[\s\S]*? 多行版）；TAGS 仍被 re 复用。

const ARGS = process.argv.slice(2);
const ENFORCE = ARGS.includes("--enforce");
// 硬裁定：默认 false —— 不带 flag 时本门永不因新增 FAIL 退出非 0。
const FAIL_ON_NEW = ARGS.includes("--fail-on-new");
const WRITE_BASELINE = ARGS.includes("--write-baseline");
const BASELINE_ARG_INDEX = ARGS.indexOf("--baseline");
const BASELINE =
    BASELINE_ARG_INDEX >= 0 && ARGS[BASELINE_ARG_INDEX + 1]
        ? ARGS[BASELINE_ARG_INDEX + 1]
        : join(ROOT, "scripts", "dialog-shape-baseline.json");

console.log(
    "形态 only 证明不了可达性 —— 本门只拦形态，不判主操作可达；可达性由 dialog-reachability-sweep 判（D-1721）。",
);

// task-201 方案A（Lead 批）：tracked∪未跟踪未忽略 ⇒ 新组件提交前即进形态门视野；干净树 --others 为空 ⇒ 行为不变。
function gitSrcFiles(args) {
    return execFileSync("git", args, { cwd: ROOT, encoding: "utf8", maxBuffer: 64 * 1024 * 1024 })
        .split(/\r?\n/)
        .filter(Boolean);
}
const UNTRACKED = new Set(gitSrcFiles(["ls-files", "--others", "--exclude-standard", "--", "src"]));
function listVueFiles() {
    const out = gitSrcFiles([
        "ls-files",
        "--cached",
        "--others",
        "--exclude-standard",
        "--",
        "src",
    ]);
    // 只排除四个 vendor 原语包装本体（内容 overflow 是调用方责任；同 task-173 inventory 口径）；
    // ui/ 下其它组合件（CommandDialog 等）仍是使用点，要计入。
    const PRIMITIVE =
        /src\/components\/ui\/(dialog\/(DialogContent|DialogScrollContent)|alert-dialog\/AlertDialogContent|sheet\/SheetContent|drawer\/DrawerContent)\.vue$/;
    return out.filter(
        (p) =>
            p.endsWith(".vue") &&
            !p.includes("__tests__") &&
            !p.includes("/preview/") &&
            !PRIMITIVE.test(p),
    );
}

function* tagSites(file) {
    const src = readFileSync(join(ROOT, file), "utf8");
    // 多行标签：从 <Tag 读到 >；排除 v-bind=“{ …$attrs }” 透传包装（同 inventory.mjs 口径）。
    const re = new RegExp(String.raw`<(${TAGS.join("|")})[\s\S]*?>`, "g");
    let m;
    while ((m = re.exec(src)) !== null) {
        const tag = m[0];
        if (tag.includes("$attrs")) continue;
        const line = src.slice(0, m.index).split("\n").length;
        const cls = /class="([^"]*)"/.exec(tag);
        const dcls = /:class=/.test(tag);
        yield {
            file,
            line,
            tag: m[1],
            cls: cls ? cls[1] : "",
            // task-1553：宽度轴要读属性原文（width="…" / :class 字面量），与形态轴共用同一站点。
            attrs: tag.slice(m[1].length + 1),
            dynamic: dcls,
            untracked: UNTRACKED.has(file),
        };
    }
}

// ── task-1553：手写模态命中面 + 宽度档位 R4 ────────────────────────────────

const VOID = new Set([
    "area",
    "base",
    "br",
    "col",
    "embed",
    "hr",
    "img",
    "input",
    "link",
    "meta",
    "source",
    "track",
    "wbr", //
]);
/** 布局值，不是「宽度档位」语义（同 spec 白名单，另放开视口相对的图片/内容限宽）。 */
const ALLOWED_MAX_W = new Set([
    "max-w-full",
    "max-w-none",
    "max-w-[calc(100%-2rem)]",
    "max-w-[min(100%,42rem)]",
]);
const WIDTH_TOKEN =
    /(?:^|\s)((?:[a-z0-9-]+:)*max-w-(?:xs|sm|md|lg|xl|[2-7]xl|\[\d+(?:\.\d+)?px\]))(?:\s|$)/;
const FIXED_W_TOKEN = /(?:^|\s)((?:[a-z0-9-]+:)*w-(?:\d+|\[\d+(?:\.\d+)?(?:px|rem)\]))(?:\s|$)/;
const TIER_REF = /\b(DIALOG_WIDTH_TIERS|dialogWidthClass|sheetWidthClass)\b/;

const mask = (text) => text.replace(/[^\n]/g, " ");

/** 只保留 <template> 区（注释按原偏移掩掉）：脚本块 prose 与泛型不得被读成标签。 */
function templateRegion(src) {
    const start = src.indexOf("<template");
    if (start < 0) return "";
    const end = src.lastIndexOf("</template>");
    if (end < start) return "";
    const body = src.slice(start, end + 11).replace(/<!--[\s\S]*?-->/g, mask);
    return mask(src.slice(0, start)) + body + mask(src.slice(end + 11));
}

/** 开/闭标签流（引号感知，属性里含 `>` 也成立），带深度与父子关系。 */
function walkTags(text) {
    const open = [];
    const stack = [];
    const re = /<(\/?)([A-Za-z][A-Za-z0-9-]*)/g;
    let m;
    while ((m = re.exec(text)) !== null) {
        const closing = m[1] === "/";
        const name = m[2];
        let quote = null;
        let i = m.index + m[0].length;
        for (; i < text.length; i += 1) {
            const ch = text[i];
            if (quote) {
                if (ch === quote) quote = null;
                continue;
            }
            if (ch === '"' || ch === "'") quote = ch;
            else if (ch === ">") break;
        }
        if (i >= text.length) break;
        re.lastIndex = i + 1;
        if (closing) {
            for (let k = stack.length - 1; k >= 0; k -= 1) {
                if (stack[k].name === name) {
                    stack.length = k;
                    break;
                }
            }
            continue;
        }
        const selfClosed = /\/\s*$/.test(text.slice(m.index + m[0].length, i)) || VOID.has(name);
        const node = {
            name,
            attrs: text.slice(m.index + m[0].length, i),
            index: m.index,
            depth: stack.length,
            parent: stack[stack.length - 1] ?? null,
        };
        open.push(node);
        if (!selfClosed) stack.push(node);
    }
    return open;
}

/** 标签上的静态 class 值（`class="…"` / `:class="'…'"`）；表达式只记 dynamic。 */
function classValues(attrs) {
    const values = [];
    let dynamic = false;
    for (const match of attrs.matchAll(/(?<![:@\w-])class=(?:"([^"]*)"|'([^']*)')/g)) {
        values.push((match[1] ?? match[2] ?? "").trim());
    }
    for (const match of attrs.matchAll(/(?<![:@\w-]):class=(?:"([^"]*)"|'([^']*)')/g)) {
        const expr = (match[1] ?? match[2] ?? "").trim();
        const literal = stringLiteral(expr);
        if (literal !== null) values.push(literal);
        else if (/max-w-|w-\d/.test(expr)) dynamic = true;
        else if (TIER_REF.test(expr)) values.push(TIER_REF.exec(expr)[1]);
    }
    return { values, dynamic };
}

function stringLiteral(raw) {
    // \u0027 '  \u0022 "  \u0060 ` —— 用转义写，避免字面引号互相吃掉。
    for (const quote of ["\u0027", "\u0022", "\u0060"]) {
        if (raw.length < 2 || raw[0] !== quote || raw[raw.length - 1] !== quote) continue;
        const inner = raw.slice(1, -1);
        if (inner.includes("$") || inner.includes("\\") || inner.includes(quote)) return null;
        return inner;
    }
    return null;
}

function widthAttr(attrs) {
    const stat = attrs.match(/(?<![:@\w-])width=(?:"([^"]*)"|'([^']*)')/);
    if (stat) return { value: (stat[1] ?? stat[2] ?? "").trim(), dynamic: false };
    const bound = attrs.match(/(?<![:@\w-]):width=(?:"([^"]*)"|'([^']*)')/);
    if (!bound) return { dynamic: false };
    const literal = stringLiteral((bound[1] ?? bound[2] ?? "").trim());
    return literal === null ? { dynamic: true } : { value: literal.trim(), dynamic: false };
}

/** 纯遮罩层（backdrop）不是内容面板：没有滚动/宽度语义，判它只会造噪。 */
function isBackdrop(attrs) {
    const cls = classValues(attrs).values.join(" ");
    return (
        /\bbg-(?:black|background)\/[\d.]+/.test(cls) &&
        /\binset-0\b/.test(cls) &&
        !/\b(?:max-w-|w-\d|overflow-y-)/.test(cls)
    );
}

/**
 * overlay 子元素是否为「面板」候选。
 * 只认卡片形面板（`bg-card|bg-background|bg-popover` + `border`/`shadow`/`rounded`），
 * 这正是 task-1552 那 5 处手写模态的形状；以此排除：
 *  - 拖拽提示层 `ImageUpload.vue`（`p-8 rounded-2xl border-2 ... bg-card` 但位于 `isDragOver` 视觉提示容器，
 *    容器本身无 `@click.self` 关闭契约、只是提示）；
 *  - 装饰性媒体 `ImagePreview.vue` 的 `<img>`（img 不是容器，且由 `max-w-[95vw]` 视口相对限宽）；
 *  - `BaseModal` 的 `FocusScope` 过渡包装（真实面板在其内部且已由 ARIA 路径命中，不重复）。
 */
function isPanelChild(child) {
    if (!["div", "section", "form", "aside", "article", "main"].includes(child.name)) return false;
    const cls = classValues(child.attrs).values.join(" ");
    if (/\b(?:fixed|absolute)\b/.test(cls) && /\binset-0\b/.test(cls)) return false;
    const cardLike = /\bbg-(?:card|background|popover)\b/.test(cls);
    const panelChrome = /\b(?:border|shadow|rounded)(?:-[a-z0-9/[\]]+)?\b/.test(cls);
    return cardLike && panelChrome;
}

/**
 * 手写模态命中判据（要求 1，两条并列，均可静态识别）：
 *  A) ARIA 模态语义：`role="dialog"` / `role="alertdialog"` / `aria-modal="true"`，且不是 vendor 标签。
 *     面板自己带 class，宽度/形态就落在它身上（BaseModal / ResourcesLayout 抽屉 / SessionList 确认框）。
 *  B) `fixed inset-0` + flex/grid 居中的**容器**：取其**直接子元素**当面板
 *     （task-1552 改前 ProviderHub / FileImportDialog / WorkspaceSourceImportDialog 就是这个形状——
 *      宽度 `max-w-*` 写在子元素上，只看容器本身必然漏）。
 *     只扫直接子元素，不扫全子树：正文里 `max-w-md` 限宽的段落不是面板，判它会假阳。
 *     裸 backdrop / 无居中的 fixed 元素（AppLayout 遮罩、SessionItem 右键菜单捕获层）不进命中面。
 */
function handwrittenSites(file, src) {
    const region = templateRegion(src);
    if (!region) return [];
    const out = [];
    const claimed = new Set();
    // 只解析一次：父子关系靠 depth + 区间判定，不能跨两次 walk 比对象引用（那是两个不同实例）。
    const all = walkTags(region);
    for (let i = 0; i < all.length; i += 1) {
        const node = all[i];
        if (TAGS.includes(node.name)) continue;
        if (node.attrs.includes("$attrs")) continue;
        const line = region.slice(0, node.index).split("\n").length;
        const cls = classValues(node.attrs);
        const clsText = cls.values.join(" ");
        const ariaModal =
            /role="(?:alert)?dialog"/.test(node.attrs) || /aria-modal="true"/.test(node.attrs);
        const overlay =
            /\bfixed\b/.test(clsText) &&
            /\binset-0\b/.test(clsText) &&
            /\b(?:flex|grid)\b/.test(clsText) &&
            /\b(?:items-center|place-items-center)\b/.test(clsText);
        if (ariaModal && !claimed.has(node.index)) {
            claimed.add(node.index);
            out.push({
                file,
                line,
                tag: node.name + " [ARIA]",
                cls: clsText,
                attrs: node.attrs,
                dynamic: cls.dynamic,
                untracked: UNTRACKED.has(file),
            });
            continue;
        }
        if (!overlay) continue;
        // 拖拽提示层（"把图片拖到这"）不是模态面板：容器无 `@click.self` 关闭契约、无 role 语义，
        // 只是拖拽状态下的视觉提示（task-1553 实测 ImageUpload.vue 的假阳）。
        if (/isDragOver|dragOver|dropActive|isDropping/.test(node.attrs)) continue;
        // 直接子元素 = 紧随其后、depth === node.depth+1 且尚未跳出本容器区间的第一个标签。
        for (let j = i + 1; j < all.length; j += 1) {
            const child = all[j];
            if (child.depth <= node.depth) break;
            if (child.depth !== node.depth + 1) continue;
            if (isBackdrop(child.attrs) || !isPanelChild(child)) continue;
            if (claimed.has(child.index) || TAGS.includes(child.name)) continue;
            claimed.add(child.index);
            out.push({
                file,
                line: region.slice(0, child.index).split("\n").length,
                tag: child.name + " [overlay-child]",
                cls: classValues(child.attrs).values.join(" "),
                attrs: child.attrs,
                dynamic: classValues(child.attrs).dynamic,
                untracked: UNTRACKED.has(file),
            });
        }
    }
    return out;
}

/** 宽度轴（R4）：与形态轴并列，不替换。返回 PASS / WARN / UNSURE / FAIL。 */
function classifyWidth(site) {
    const cls = classValues(site.attrs);
    const joined = cls.values.join(" ");
    const tokens = [];
    for (const value of cls.values) {
        for (const token of value.split(/\s+/)) {
            const hit = WIDTH_TOKEN.exec(" " + token + " ");
            if (hit && !ALLOWED_MAX_W.has(hit[1])) tokens.push(hit[1]);
        }
    }
    // 档位表引用（sheetWidthClass 等经 :class 下发）优先于裸值判定：引用即合规。
    const viaTierRef = TIER_REF.test(joined) || TIER_REF.test(site.attrs);
    const widthProp = widthAttr(site.attrs);
    if (widthProp.value !== undefined && isDialogWidthTier(widthProp.value))
        return { v: "PASS", why: 'width="' + widthProp.value + '"（档位表）' };
    if (tokens.length > 0 && !viaTierRef) {
        return {
            v: "FAIL",
            why:
                '裸写宽度 "' +
                tokens.join(" ") +
                '"（R4：宽度只能来自 width="…" 档位或 DIALOG_WIDTH_TIERS 引用，dialogWidths.ts）',
        };
    }
    if (viaTierRef) return { v: "PASS", why: "宽度来自档位表引用（dialogWidths.ts）" };
    if (widthProp.dynamic) return { v: "UNSURE", why: ":width 是表达式，静态不可判档位" };
    if (widthProp.value !== undefined) {
        return {
            v: "WARN",
            why:
                'width="' +
                widthProp.value +
                '" 不在档位表（' +
                Object.keys(DIALOG_WIDTH_TIERS).join("/") +
                "）",
        };
    }
    if (cls.dynamic) return { v: "UNSURE", why: "动态 :class 含宽度，静态覆盖不全" };
    const fixedW = FIXED_W_TOKEN.exec(" " + joined + " ");
    if (fixedW)
        return {
            v: "WARN",
            why: "固定 " + fixedW[1] + " 宽度（非档位表；抽屉/磁贴面板常见，本卡不判红）",
        };
    return { v: "PASS", why: "调用点未自带宽度（走默认档）" };
}

function classify(site) {
    const c = site.cls;
    const hasOy = /overflow-y-(auto|scroll)/.test(c);
    const hasMaxH = /max-h-/.test(c);
    const maxHFixed = /max-h-\[\d+(\.\d+)?px\]/.test(c);
    const hasHidden = /overflow-hidden/.test(c);
    if (site.dynamic) return { v: "UNSURE", why: "动态 :class，静态覆盖不全" };
    if (hasOy) return { v: "PASS", why: "自带 overflow-y-auto|scroll" };
    if (hasHidden) return { v: "WARN", why: "overflow-hidden（R3：须确认内部另有滚动区）" };
    if (maxHFixed)
        return { v: "FAIL", why: "max-h 固定 px（R2：必须视口相对）且无 overflow-y（R1）" };
    if (hasMaxH)
        return {
            v: "FAIL",
            why: "max-h-only（task-173 变体 D：内容溢出盒子不可达）且无 overflow-y（R1）",
        };
    return { v: "FAIL", why: "裸面板：无 max-h 无 overflow-y（臂 A 形态）" };
}

const sites = [];
for (const f of listVueFiles()) for (const s of tagSites(f)) sites.push(s);

// task-1553：把手写模态并入命中面（vendor 标签之外的 ARIA 面板 / overlay 面板）。
// vendor 原语本体已在 PRIMITIVE 排除，这里再排除同一文件里的自引用重复命中。
const HANDWRITTEN = [];
for (const f of listVueFiles()) {
    const src = readFileSync(join(ROOT, f), "utf8");
    for (const s of handwrittenSites(f, src)) {
        if (s.file.includes("/components/ui/")) continue;
        HANDWRITTEN.push(s);
    }
}
sites.push(...HANDWRITTEN);

const groups = { PASS: [], WARN: [], FAIL: [], UNSURE: [] };
const width = { PASS: [], WARN: [], FAIL: [], UNSURE: [] };
for (const s of sites) {
    const r = classify(s);
    groups[r.v].push({ ...s, why: r.why });
    const w = classifyWidth(s);
    width[w.v].push({ ...s, why: w.why, axis: "width" });
}

for (const v of ["FAIL", "WARN", "UNSURE", "PASS"]) {
    console.log("");
    console.log("== " + v + " (" + groups[v].length + ") ==");
    for (const s of groups[v].slice(0, 80))
        console.log(
            "  " +
                s.file +
                ":" +
                s.line +
                " [" +
                s.tag +
                "] " +
                s.why +
                (s.untracked ? " [untracked]" : ""),
        );
    if (groups[v].length > 80) console.log("  … 共 " + groups[v].length + " 处，截断显示");
}

// 宽度轴单列（与形态轴并列，不替换）：task-1552 的 5 处现在应落在此处的 PASS 侧。
for (const v of ["FAIL", "WARN", "UNSURE"]) {
    console.log("");
    console.log("== 宽度 R4 " + v + " (" + width[v].length + ") ==");
    for (const s of width[v].slice(0, 80))
        console.log("  " + s.file + ":" + s.line + " [" + s.tag + "] " + s.why);
    if (width[v].length > 80) console.log("  … 共 " + width[v].length + " 处，截断显示");
}

// BaseModal 面板定向检（不在 vendor 标签内）。
try {
    const bm = readFileSync(join(ROOT, "src/components/shared/BaseModal.vue"), "utf8");
    const ok = /max-h-\[[^\]]*vh[^\]]*\]/.test(bm) && /overflow-y-auto/.test(bm);
    console.log("");
    console.log(
        "== BaseModal 面板定向检 == " +
            (ok ? "PASS（max-h vh + overflow-y-auto 在案）" : "FAIL（约束缺失）"),
    );
} catch {
    console.log("BaseModal.vue 未找到，跳过定向检");
}

console.log("");
console.log(
    "边界重申：手写模态自 task-1553 起按 ARIA/overlay 两条判据命中（仍非穷尽：动态拼接的模态需 (a) 门实测）；" +
        "形态 PASS ⇏ 可达；mock 数据量 ≠ 真实内容高度。",
);
const untrackedSites = sites.filter((s) => s.untracked).length;
if (untrackedSites > 0)
    console.log(
        "含 untracked 未提交面板站点 " + untrackedSites + " 处（提交前可见，行尾 [untracked] 标）",
    );
console.log(
    "summary: total=" +
        sites.length +
        " handwritten=" +
        HANDWRITTEN.length +
        " FAIL=" +
        groups.FAIL.length +
        " WARN=" +
        groups.WARN.length +
        " UNSURE=" +
        groups.UNSURE.length +
        " PASS=" +
        groups.PASS.length +
        " | 宽度R4 FAIL=" +
        width.FAIL.length +
        " WARN=" +
        width.WARN.length +
        " UNSURE=" +
        width.UNSURE.length +
        (FAIL_ON_NEW ? " (fail-on-new)" : " (report-only)"),
);

// 两条轴的 FAIL 合成一份 findings（键 = 文件:行:轴），供 --fail-on-new 与基线对账。
const findings = [...groups.FAIL, ...width.FAIL].map((s) => ({
    key: s.file + ":" + s.line + ":" + (s.axis ?? "shape"),
    line: s.file + ":" + s.line,
    why: s.why,
}));
const grouped = {};
for (const f of findings) grouped[f.key] = (grouped[f.key] ?? 0) + 1;

if (WRITE_BASELINE) {
    const written = writeBaseline({
        file: BASELINE,
        entries: grouped,
        plan: { all: true, prune: true, requireEntries: false, reason: "gate rewrite" },
    });
    if (!written.wrote) {
        console.error("FAIL refusing to rewrite baseline: " + written.reason);
        process.exit(written.exitCode || 2);
    }
    console.log(
        "baseline written: " +
            BASELINE +
            " — " +
            Object.keys(grouped).length +
            " entries (" +
            findings.length +
            " findings)",
    );
    process.exit(0);
}

if (ENFORCE && groups.FAIL.length > 0) process.exit(1);

if (FAIL_ON_NEW) {
    const loaded = loadBaseline({
        file: BASELINE,
        allowMissing: true,
        project: (doc) => (doc && typeof doc.entries === "object" ? doc.entries : {}),
    });
    if (!loaded.ok) {
        console.error("E_BASELINE_LOAD: " + (loaded.error ?? "unreadable baseline"));
        process.exit(2);
    }
    if (loaded.missing) {
        // 硬裁定「不把存量判红」优先于「拦新增」：没有基线就没有「新增」的定义，只能报告不判红。
        console.log(
            "E_BASELINE_MISSING: " +
                BASELINE +
                " 不存在 ⇒ 无法区分新增/存量（存量 FAIL=" +
                findings.length +
                "），按 report-only 处理，exit=0。转阻断前须先 --write-baseline 建基线或 FAIL 归零。",
        );
        process.exit(0);
    }
    const verdict = judgeRatchet(diffCounts(loaded.entries, grouped), {
        mode: "enforce",
        failOnRemoved: false,
    });
    console.log(
        "fail-on-new: 基线 " +
            loaded.count +
            " 条 / 当前 " +
            findings.length +
            " 条 ⇒ 新增 " +
            verdict.report.blocking.length,
    );
    for (const row of verdict.report.blocking.slice(0, 40)) console.log("  NEW " + row.key);
    if (verdict.report.blocking.length > 40)
        console.log("  … 共 " + verdict.report.blocking.length + " 条新增，截断显示");
    process.exit(verdict.exitCode);
}

process.exit(0);
