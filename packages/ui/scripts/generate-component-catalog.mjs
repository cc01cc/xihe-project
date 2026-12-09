#!/usr/bin/env node
/**
 * Generate the dev-only UI component catalog.
 *
 * <p>The catalog is a projection, not a second component registry: names come from each
 * `components/ui/<category>/index.ts` export, paths come from the filesystem, and usage counts
 * come from token references elsewhere in `src/`. The generated module is consumed only by
 * `dev-catalog.html`; it is not imported by the product router or production entry.</p>
 *
 * Usage:
 *   node scripts/generate-component-catalog.mjs
 *   node scripts/generate-component-catalog.mjs --check
 */
import { execFileSync } from "node:child_process";
import { existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from "node:fs";
import { dirname, join, relative, resolve, sep } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const UI_ROOT = resolve(HERE, "..");
const DEFAULT_SRC_ROOT = join(UI_ROOT, "src");
const DEFAULT_OUTPUT = join(UI_ROOT, "src", "preview", "catalog", "component-catalog.generated.ts");

/**
 * Native wrappers are canonical by definition: their whole job is to style the native element.
 * Only composed components that still hand-roll native controls count as bare controls.
 */
const NATIVE_PRIMITIVES = new Set(["Input", "Textarea"]);

const PREVIEW_NAMES = new Set([
    "Alert",
    "AlertDescription",
    "AlertTitle",
    "Badge",
    "Button",
    "Card",
    "CardContent",
    "CardDescription",
    "CardHeader",
    "CardTitle",
    "Checkbox",
    "Empty",
    "EmptyDescription",
    "EmptyHeader",
    "EmptyTitle",
    "Input",
    "Progress",
    "Separator",
    "Skeleton",
    "Switch",
    "Textarea",
]);

const CATEGORY_COPY = Object.freeze({
    accordion: "可折叠内容分组",
    alert: "页面内提示与告警",
    "alert-dialog": "不可逆动作确认",
    attachment: "附件展示与操作",
    badge: "紧凑状态标记",
    breadcrumb: "层级路径导航",
    bubble: "对话气泡容器",
    button: "动作与命令入口",
    card: "内容分组容器",
    checkbox: "布尔选择",
    collapsible: "可展开内容区",
    combobox: "可搜索选择器",
    command: "命令面板与快捷入口",
    "context-menu": "上下文动作菜单",
    dialog: "模态对话",
    disclosure: "轻量展开指示",
    "dropdown-menu": "下拉动作菜单",
    empty: "空态容器",
    field: "表单字段与说明",
    "hover-card": "悬停补充信息",
    input: "文本输入",
    "input-group": "带前后缀的输入组",
    label: "表单标签",
    marker: "时间线/内容锚点",
    message: "消息结构",
    "message-scroller": "流式消息滚动",
    popover: "锚点浮层",
    progress: "确定性进度",
    "radio-group": "单选组",
    "scroll-area": "自定义滚动区域",
    select: "选项选择",
    separator: "结构分隔",
    sheet: "侧边抽屉",
    sidebar: "导航侧栏原语",
    skeleton: "加载占位",
    slider: "连续数值选择",
    sonner: "瞬时通知",
    switch: "开关",
    table: "表格数据展示",
    tabs: "同级内容切换",
    textarea: "多行文本输入",
    toggle: "双态切换",
    tooltip: "短提示",
    tree: "树形层级导航",
});

function toPosix(path) {
    return path.split(sep).join("/");
}

function walkFiles(root, predicate) {
    const out = [];
    if (!existsSync(root)) return out;
    for (const entry of readdirSync(root, { withFileTypes: true })) {
        const full = join(root, entry.name);
        if (entry.isDirectory()) {
            if (entry.name === "__tests__" || entry.name === "node_modules") continue;
            out.push(...walkFiles(full, predicate));
        } else if (entry.isFile() && predicate(full)) {
            out.push(full);
        }
    }
    return out;
}

function exportNamesByFile(indexText) {
    const names = new Map();
    const re =
        /export\s*\{\s*default\s+as\s+([A-Za-z_$][\w$]*)\s*\}\s*from\s*["']\.\/([^"']+\.vue)["']/g;
    for (const match of indexText.matchAll(re)) {
        const [, name, file] = match;
        if (name && file) names.set(file, name);
    }
    return names;
}

/** Native controls rendered directly by a component file (not by its composed peers). */
function nativeControlsOf(file) {
    const text = readFileSync(file, "utf8");
    return [...text.matchAll(/<(button|input|select|textarea)\b/g)].map((match) => match[1]);
}

function usageOf(srcRoot, name) {
    const token = new RegExp(`\\b${name}\\b`, "g");
    const usedBy = [];
    let count = 0;
    const sourceFiles = walkFiles(
        srcRoot,
        (candidate) =>
            /\.(?:ts|vue)$/.test(candidate) &&
            !candidate.includes(`${sep}preview${sep}catalog${sep}`),
    );
    for (const sourceFile of sourceFiles) {
        const rel = toPosix(relative(srcRoot, sourceFile));
        if (rel.startsWith("components/ui/") || rel.startsWith("preview/catalog/")) continue;
        const text = readFileSync(sourceFile, "utf8");
        const hits = text.match(token)?.length ?? 0;
        if (hits === 0) continue;
        count += hits;
        usedBy.push(rel);
    }
    usedBy.sort();
    return { count, usedBy: usedBy.slice(0, 12) };
}

/**
 * Build the catalog from a source tree. Kept pure enough to exercise in a temp fixture.
 * @param {{srcRoot?: string}} [options]
 */
export function buildCatalog(options = {}) {
    const srcRoot = resolve(options.srcRoot ?? DEFAULT_SRC_ROOT);
    const displayRoot = srcRoot === DEFAULT_SRC_ROOT ? UI_ROOT : srcRoot;
    const uiRoot = join(srcRoot, "components", "ui");
    if (!existsSync(uiRoot)) throw new Error(`components/ui not found under ${srcRoot}`);

    const categories = [];
    for (const categoryEntry of readdirSync(uiRoot, { withFileTypes: true })) {
        if (!categoryEntry.isDirectory() || categoryEntry.name === "__tests__") continue;
        const category = categoryEntry.name;
        const categoryDir = join(uiRoot, category);
        const indexFile = join(categoryDir, "index.ts");
        const exportMap = existsSync(indexFile)
            ? exportNamesByFile(readFileSync(indexFile, "utf8"))
            : new Map();
        const components = [];
        for (const file of walkFiles(categoryDir, (candidate) => candidate.endsWith(".vue"))) {
            const basename = file.slice(file.lastIndexOf(sep) + 1);
            const indexed = exportMap.has(basename);
            const name = exportMap.get(basename) ?? basename.replace(/\.vue$/, "");
            const usage = usageOf(srcRoot, name);
            components.push({
                name,
                path: toPosix(relative(displayRoot, file)),
                usageCount: usage.count,
                usedBy: usage.usedBy,
                indexed,
                nativeControls: nativeControlsOf(file),
                hasLivePreview: PREVIEW_NAMES.has(name),
            });
        }
        if (components.length === 0) continue;
        components.sort((a, b) => a.name.localeCompare(b.name));
        categories.push({
            id: category,
            description: CATEGORY_COPY[category] ?? "UI primitive",
            components,
        });
    }
    categories.sort((a, b) => a.id.localeCompare(b.id));
    const componentCount = categories.reduce(
        (sum, category) => sum + category.components.length,
        0,
    );
    const statusCounts = { canonical: 0, "bare-control": 0, "not-indexed": 0 };
    const allComponents = categories.flatMap((category) => category.components);
    for (const component of allComponents) {
        component.status = !component.indexed
            ? "not-indexed"
            : !NATIVE_PRIMITIVES.has(component.name) && component.nativeControls.length > 0
              ? "bare-control"
              : "canonical";
        statusCounts[component.status] += 1;
    }
    return {
        schema: "xh-ui-component-catalog-v1",
        sourceRoot: "src/components/ui",
        summary: {
            categories: categories.length,
            components: componentCount,
            statuses: statusCounts,
        },
        categories,
    };
}

/** Render a deterministic TypeScript module. */
export function renderCatalogModule(catalog) {
    const source = `${[
        "/* Generated by packages/ui/scripts/generate-component-catalog.mjs. Do not edit by hand. */",
        "",
        "export interface ComponentCatalogEntry {",
        "    name: string;",
        "    path: string;",
        "    usageCount: number;",
        "    usedBy: string[];",
        "    indexed: boolean;",
        "    nativeControls: string[];",
        "    hasLivePreview: boolean;",
        '    status: "canonical" | "bare-control" | "not-indexed";',
        "}",
        "",
        "export interface ComponentCatalogCategory {",
        "    id: string;",
        "    description: string;",
        "    components: ComponentCatalogEntry[];",
        "}",
        "",
        "export interface ComponentCatalog {",
        '    schema: "xh-ui-component-catalog-v1";',
        "    sourceRoot: string;",
        "    summary: {",
        "        categories: number;",
        "        components: number;",
        '        statuses: { canonical: number; "bare-control": number; "not-indexed": number };',
        "    };",
        "    categories: ComponentCatalogCategory[];",
        "}",
        "",
        `export const COMPONENT_CATALOG: ComponentCatalog = ${JSON.stringify(catalog, null, 4)};`,
        "",
    ].join("\n")}`;
    return formatSource(source);
}

/**
 * Format the rendered module with the package formatter so the generated file stays
 * `oxfmt --check` clean. The formatter is idempotent, so the output is deterministic.
 */
function formatSource(source) {
    return execFileSync(
        process.execPath,
        [
            join(UI_ROOT, "node_modules", "oxfmt", "bin", "oxfmt"),
            "--stdin-filepath",
            DEFAULT_OUTPUT,
        ],
        { cwd: UI_ROOT, input: source, encoding: "utf8", windowsHide: true },
    );
}

function main(argv = process.argv.slice(2)) {
    const check = argv.includes("--check");
    if (argv.some((arg) => arg !== "--check")) {
        console.error("usage: node scripts/generate-component-catalog.mjs [--check]");
        return 2;
    }
    const rendered = renderCatalogModule(buildCatalog());
    if (check) {
        if (!existsSync(DEFAULT_OUTPUT) || readFileSync(DEFAULT_OUTPUT, "utf8") !== rendered) {
            console.error(`[catalog] stale: ${toPosix(relative(UI_ROOT, DEFAULT_OUTPUT))}`);
            return 1;
        }
        console.log(`[catalog] up to date: ${toPosix(relative(UI_ROOT, DEFAULT_OUTPUT))}`);
        return 0;
    }
    mkdirSync(dirname(DEFAULT_OUTPUT), { recursive: true });
    writeFileSync(DEFAULT_OUTPUT, rendered, "utf8");
    const catalog = buildCatalog();
    console.log(
        `[catalog] wrote ${toPosix(relative(UI_ROOT, DEFAULT_OUTPUT))} ` +
            `(${catalog.summary.categories} categories / ${catalog.summary.components} components)`,
    );
    return 0;
}

const invokedDirectly =
    process.argv[1] !== undefined &&
    import.meta.url === pathToFileURL(resolve(process.argv[1])).href;
if (invokedDirectly) process.exit(main());
