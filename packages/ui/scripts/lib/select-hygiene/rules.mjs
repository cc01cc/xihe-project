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
 * 存量基线：SH3 的 27 个调用点（首跑实测）+ SH5 的 1 组
 * （features/workspace/components/WorkspaceCreateDialog.vue 的执行模式开关按钮对）。
 * 只减不增：数量变小要删基线（WARN），变小之外任何新增都红。reviewBy 过期即失败。
 */
export const BASELINE = Object.freeze({
    reviewBy: "2027-03-31",
    entries: [
        { rule: "SH3", file: "src/components/settings/ContextTemplatesPanel.vue", count: 2 },
        {
            rule: "SH3",
            file: "src/components/settings/credentials/CredentialBindingsSection.vue",
            count: 1,
        },
        { rule: "SH3", file: "src/components/settings/InstanceCredentialsPanel.vue", count: 2 },
        { rule: "SH3", file: "src/components/settings/InstanceMcpPanel.vue", count: 2 },
        { rule: "SH3", file: "src/components/settings/RoleBindingsPanel.vue", count: 2 },
        {
            rule: "SH3",
            file: "src/features/org-members/components/OrgUnitWritePanel.vue",
            count: 3,
        },
        {
            rule: "SH3",
            file: "src/features/workspace/chat/components/DelegationDialog.vue",
            count: 1,
        },
        { rule: "SH3", file: "src/features/workspace/chat/components/PdfToolbar.vue", count: 1 },
        { rule: "SH3", file: "src/features/workspace/components/ParticipantRow.vue", count: 2 },
        {
            rule: "SH3",
            file: "src/features/workspace/components/ScheduledTaskCreateDialog.vue",
            count: 4,
        },
        // WorkspaceAgentsPanel 拆成 500/281 行后，原来这两处 `SelectTrigger`
        // （旧文件 :2898 / :3055，class 都是 `h-7 rounded-md border
        // bg-background px-2 text-xs`，同样无收缩约束）搬到 agents/ 下两个新文件里。
        // 判据与计数不变，按「文件路径」做的键 1:1 重指向：旧 1 条 count:2 →
        // 两个新文件各 1，旧条目删除（文件仍在盘、命中归零 ⇒ SHRINK 收账）。
        {
            rule: "SH3",
            file: "src/features/workspace/components/WorkspaceMembersPanel.vue",
            count: 2,
        },
        {
            rule: "SH3",
            // 环境页拆分后这段 SelectTrigger 落在 execution 卡片里，
            // 这里只**重指向**（判据与计数不变）；旧路径留着会让门扫不到对象。
            file: "src/features/workspace/components/environment/EnvironmentExecutionCard.vue",
            count: 1,
        },
        { rule: "SH3", file: "src/views/settings/AuditView.vue", count: 1 },
        // SH4 存量：7 处显式 align="end" 的菜单（都在业务页）⇒ 基线登记，只减不增；
        // 逐文件修法与行号见交付回执。
        { rule: "SH4", file: "src/components/sidebar/Sidebar.vue", count: 2 },
        { rule: "SH4", file: "src/features/workspace/chat/components/SessionItem.vue", count: 1 },
        {
            rule: "SH4",
            file: "src/features/workspace/chat/components/WorkspaceSessionGroups.vue",
            count: 1,
        },
        {
            rule: "SH4",
            file: "src/features/workspace/components/WorkspaceContainerAddButton.vue",
            count: 1,
        },
        { rule: "SH4", file: "src/features/workspace/components/WorkspaceDock.vue", count: 1 },
        {
            rule: "SH5",
            file: "src/features/workspace/components/WorkspaceCreateDialog.vue",
            count: 1,
        },
    ],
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
