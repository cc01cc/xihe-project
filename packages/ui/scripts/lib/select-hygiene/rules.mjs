/**
 * select/combobox 卫生规则常量、注释剥离与宽度判定规则。
 *
 * <p>由 `check-select-hygiene.mjs` 拆分而来。
 */
import { existsSync, readFileSync, readdirSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

export const EXIT = { PASS: 0, RED: 1, BAD_INPUT: 2 };

export const HERE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
export const DEFAULT_UI_ROOT = path.resolve(HERE, "..");

/**
 * 存量基线：已清零（SH3/SH4/SH5 全部按真实面修掉，见 task-4 交付回执）。
 *
 * 保留空表而不是删字段：门用同一条 `compareBaseline` 逻辑判「新增即红 / 存量只减」，
 * 空表即零容忍，任何新违规都会以 added 红出来；reviewBy 留在未来日期只为兼容门的字段读取，
 * 不再有任何存量可豁免。
 */
export const BASELINE = Object.freeze({
    reviewBy: "2027-03-31",
    entries: [],
});

export const SCAN_EXTS = new Set([".vue"]);
export const SKIP_DIRS = new Set([
    "node_modules",
    ".git",
    "dist",
    "coverage",
    ".tmp",
    "test-results",
    "playwright-report",
    ".output",
    "__tests__",
    "preview",
]);
export const TRIGGER_TAGS = ["SelectTrigger", "ComboboxTrigger"];
export const ALIGN_TAGS = [
    "SelectContent",
    "ComboboxContent",
    "DropdownMenuContent",
    "PopoverContent",
];
export const VENDOR_TAGS = /src\/components\/ui\/(select|combobox|dropdown-menu|popover)\//;

/** 去掉注释（保持逐字符对齐，行号不漂移）——沿用 check-select-contract 的 stripComments 口径。 */
export function stripComments(text) {
    const blank = (match) => match.replace(/[^\n]/g, " ");
    return text
        .replace(/<!--[\s\S]*?-->/g, blank)
        .replace(/\/\*[\s\S]*?\*\//g, blank)
        .replace(/^[ \t]*\/\/.*$/gm, blank);
}

export function walkFiles(root, out = []) {
    if (!existsSync(root)) return out;
    for (const entry of readdirSync(root, { withFileTypes: true })) {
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

/** 取标签开标签文本：从 `<Tag` 读到第一个不在引号内的 `>`。 */
export function tagChunk(text, startIndex) {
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

export function lineAt(text, index) {
    return text.slice(0, index).split("\n").length;
}

export function readIfExists(abs) {
    try {
        return readFileSync(abs, "utf8");
    } catch {
        return null;
    }
}

export function relFile(root, abs) {
    return path.relative(root, abs).split(path.sep).join("/");
}

/** SH3：调用点宽度约束。动态 :class 无法静态判定 ⇒ 记 dynamic，不判红。 */
export function triggerWidthVerdict(tagText) {
    const hasDynamic = /\s:class(=|\s)/.test(tagText) || /\sv-bind=/.test(tagText);
    const literal = /\sclass="([^"]*)"/.exec(tagText);
    if (!literal) return hasDynamic ? { ok: true, dynamic: true } : { ok: false, cls: "" };
    const cls = literal[1];
    const tokens = cls.split(/\s+/).filter(Boolean);
    const constraint = tokens.some((token) => {
        if (token === "w-fit" || token === "w-px" || /^w-\[[0-9.]+(px|rem)\]$/u.test(token)) {
            return false; // 固定像素宽 / 贴内容宽不是「可收缩」
        }
        return (
            token === "min-w-0" ||
            token === "truncate" ||
            token === "flex-1" ||
            token === "w-full" ||
            token === "w-max" ||
            token === "w-auto" ||
            /^(min-w|max-w)-/u.test(token) ||
            /^w-[0-9]/u.test(token) ||
            token.startsWith("w-[")
        );
    });
    return { ok: constraint, dynamic: false, cls };
}

/** SH5：同一文件里的「互斥单选误用 Checkbox / aria-pressed」。 */
export function exclusiveToggleGroups(text) {
    const groups = new Map();
    const tagRe = /<(?:Checkbox|button|Button)[\s\S]*?>/g;
    let match;
    while ((match = tagRe.exec(text)) !== null) {
        const tag = match[0];
        const line = lineAt(text, match.index);
        if (tag.startsWith("<Checkbox")) {
            const bind = /:model-value="([^"]*)"/.exec(tag);
            if (bind) collect(groupKey(bind[1]), "Checkbox", line);
            continue;
        }
        const pressed = /:aria-pressed="([^"]*)"/.exec(tag);
        if (pressed) collect(groupKey(pressed[1]), "aria-pressed", line);
    }
    function groupKey(expr) {
        const m = /([A-Za-z_$][\w.$]*)\s*(?:===|==)\s*(?:"[^"]*"|'[^']*')/u.exec(expr.trim());
        return m ? m[1] : null;
    }
    function collect(key, kind, line) {
        if (!key) return;
        const entry = groups.get(key) ?? { key, kinds: new Set(), lines: [] };
        entry.kinds.add(kind);
        entry.lines.push(line);
        groups.set(key, entry);
    }
    return [...groups.values()].filter((entry) => entry.lines.length >= 2);
}

export function pushHit(hits, hit) {
    hits.push(hit);
}

/** 主扫描：返回 red / weak / dynamic / inventory。 */
