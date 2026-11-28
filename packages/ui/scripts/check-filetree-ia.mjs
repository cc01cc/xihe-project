#!/usr/bin/env node
/**
 * check-filetree-ia.mjs — 文件面板信息架构门（task-939 / R76，用户 2026-11-24 实拍批注）。
 *
 * 为什么需要静态门：这批缺陷全是「**某个块挂在错误的容器里**」—— vitest 能测组件行为，
 * 但「文件页签里不该有 git 状态块 / 不该有整块声明卡片」是跨文件的位置契约
 * （FileTreePanel + TreeNodeList + i18n 文案），只有源码能表达。
 *
 * 规则（红 = exit 1）：
 *   FT1 文件面板不得再渲染仓库状态块：`workspace-git-readface*` 与
 *       `useWorkspaceGitReadState` 都不得出现在 FileTreePanel.vue
 *       （待提交读数的权威宿主是 dock「变更」面板 WorkspaceChangesPanel 的「待提交」tab）。
 *   FT2 文件面板不得再渲染嵌套声明卡片块：`nested-repos-panel` / `nested-repo-row` 不得出现。
 *   FT3 树行展开控件必须是 `aria-expanded`，且 `▼`/`▶` 字形不得再出现在 TreeNodeList.vue。
 *   FT4 声明动作必须在树行内（TreeNodeList 带 `nested-repo-declare`），
 *       且不得由面板顶部整块承载（与 FT2 互证：入口存在的位置必须是行内组件）。
 *   FT5 内部术语不得出屏：`声明为根` / `嵌套仓` / `Declare as root` / `Nested repo`
 *       在 zh/en 两侧的用户可见文案里都必须为 0 命中；本卡拥有的键必须两侧同时存在。
 *       取数面**跟随聚合入口** `src/i18n/index.ts`（见下方 I18N_INDEX），并且**输出两侧叶子键数**：
 *       任一 locale 取到 0 个键 ⇒ 红（task-1035 教训：「抽取为空」不等于绿）。
 *   FT6 布局读数口径（`--ax`）：文件树可见高度 ≥ 面板高度 60%（改前实测 13.5% / 9.3%）。
 *       —— 「文件树可见高度」= **树的滚动容器**与面板的相交高度（不是树的内容高：内容只有
 *       三行时恒等于 92px，量不出顶部块被挤掉的那部分）。改前该容器被 git 状态块 +
 *       两张声明卡片压到 ~59%（面板 680px − 头 32 − git 51.4 − 搜索 33 − 卡片 160.9）。
 *   FT7 迁回判据（`--ax`）：文件面板里删掉的待提交读数必须**仍可用** —— dock「变更」页签的
 *       「待提交」tab 里能看到同一个读数（计数或「不是 Git 仓库」），否则「拆 IA」就变成了「删功能」。
 *
 * 用法：
 *   node scripts/check-filetree-ia.mjs                # 静态门（FT1-FT5）
 *   node scripts/check-filetree-ia.mjs --json         # 机器读
 *   node scripts/check-filetree-ia.mjs --selftest     # 反证：把违规写回内存源码必须 FAIL
 *   node scripts/check-filetree-ia.mjs --ax <workspaceUrl>
 *       # 真浏览器读数（FT6 + FT3/FT5 的 DOM 侧实证）
 *       # 口令只从 XIHE_ADMIN_PASSWORD_FILE 或 .local/dev/admin-password 读入，绝不打印
 *
 * 退出码：0 PASS / 1 FAIL / 2 用法或环境错误（含聚合入口读不到）。
 */
import { existsSync, readFileSync } from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import process from "node:process";
import { fileURLToPath, pathToFileURL } from "node:url";

import { flattenI18nKeys } from "../src/i18n/flatten-keys.ts";

export const EXIT = { PASS: 0, RED: 1, BAD_INPUT: 2 };

const HERE = path.dirname(fileURLToPath(import.meta.url));
const UI_ROOT = path.resolve(HERE, "..");
/** 域文件的求值通道：Node 24 原生 `require()` + 类型擦除（取代 `new Function`）。 */
const requireLocal = createRequire(import.meta.url);

export const FILES = Object.freeze({
    panel: "src/features/workspace/components/FileTreePanel.vue",
    tree: "src/features/workspace/components/FileTree.vue",
    row: "src/features/workspace/components/TreeNodeList.vue",
});

/**
 * task-1069：取数面改为**跟随聚合入口**，不再钉死 `messages/workspace.ts` 单文件。
 *
 * <p>旧写法（`FILES.i18n` + 整文件文本切分）隐含两个假设：① workspace 域永远是一个文件；
 * ② 该文件里的键顺序就是 zh/en 两块连续文本。task-1027 按域拆成 32 个文件时它侥幸还对，
 * 但 task-1062 把 `workspace.ts` 再切成分片后就会**抽到 0 个键**：键还在盘上、门却说
 * 「缺 nestedRepoDeclare」，12 条 FT5 假红（本轮实测复现过同形态）。这与 task-1035
 * 那次 `check-a11y-label-refs` 抽 3,773 → 0 却仍 exit 0 是同一族缺陷的两面 ——
 * **门的取数面必须跟着真实聚合源走**。</p>
 *
 * <p>现在按 `src/i18n/index.ts` 的 import 顺序逐域求值，只取 `workspace` 根下的叶子并按
 * locale 合并。读法与 `src/i18n/flatten-keys.ts` 的 `flattenI18nKeys` **逐字一致**：同一条
 * `DOMAIN_IMPORT` 正则、同一个 `new Function` 求值（普通域 `messages` / 分片 `shardMessages`
 * 两种导出名都认）、同一种「分片用 `i18nRoot` 声明根」的形态。口径不复制第二份实现就必然分叉，
 * 所以这里连正则字面量都保持同源；已实测两侧键集合与 `flattenI18nKeys` 完全相等
 * （zh/en 各 920，missing 0 / extra 0）。</p>
 */
export const I18N_INDEX = "src/i18n/index.ts";

/** 本门只判 `workspace` 根下的文案（文件面板的键全在这一根下）。 */
export const I18N_ROOT_NAME = "workspace";

/** 必须同时取到键的 locale；缺一或取到 0 个 ⇒ 红。 */
// task-1440：UI locale 规范值（与 src/i18n/locales.ts SSOT 派生的 message 根键一致）。
export const LOCALE_NAMES = ["zh-Hans", "en"];

/** FT6 判据：文件树可见高度占面板高度的最小比例。 */
export const TREE_MIN_RATIO = 0.6;

/** FT5 黑名单：内部术语（键名可以留，出屏的**文案值**不行）。 */
export const BANNED_COPY = [
    "声明为根",
    "嵌套仓",
    "未声明的嵌套 Git 仓库",
    "Declare as root",
    "Nested repo",
    "Undeclared nested git repositories",
];

/** 本卡独占的 i18n 键：zh/en 必须同时存在（缺一侧 ⇒ check:dev-i18n-drift 之外再钉一层）。 */
export const OWNED_KEYS = [
    "nestedRepoDeclare",
    "nestedRepoDeclareYes",
    "nestedRepoDeclareConfirm",
    "nestedRepoDeclared",
    "nestedRepoType_nested",
    "nestedRepoType_gitdir",
];

function read(root, rel) {
    return readFileSync(path.join(root, rel), "utf8");
}

/** 取 `<template>` 段：静态门只判渲染产物，注释里的历史说明不该算违规。 */
function templateOf(source) {
    const start = source.indexOf("<template>");
    if (start < 0) return source;
    return source.slice(start);
}

/** 去掉 HTML 注释（模板注释是留给人的，不是 DOM）。 */
function withoutComments(template) {
    return template.replace(/<!--[\s\S]*?-->/g, "");
}

/**
 * 与 `src/i18n/flatten-keys.ts` 同源的域导入识别正则（三种聚合入口写法都要认：
 * 普通域 `import { messages as x }`、分片具名 `import { shardMessages as x }`（task-1108）、
 * 旧分片形态 `import * as x`（保留兼容））。**勿单独改这里** ——
 * 改 `flatten-keys.ts` 必须同批改这里，否则本门与真实消费方口径分叉。
 */
export const DOMAIN_IMPORT =
    /import\s*(?:\{\s*messages\s+as\s+\w+\s*\}|\{\s*shardMessages\s+as\s+\w+\s*\}|\*\s+as\s+\w+)\s*from\s*"\.\/messages\/([^"]+)"/g;

/**
 * 求值单个域文件/分片（纯对象字面量，无运行时依赖）。
 *
 * <p>两道硬失败都是**契约**，不是容错点：</p>
 * <p>`E_DOMAIN_FILE_MISSING`：`index.ts` import 了但盘上没有 ⇒ 取数面已经不可信，禁止
 * 静默少算一个域继续判（那正是「门说绿、键其实没了」）。</p>
 * <p>`E_DOMAIN_HAS_IMPORT`：`messages/` 下的任何文件再 import 别的文件 ⇒
 * `scripts/check-i18n-key-invariant.mjs:75` 的动态 `import()` 会直接
 * `ERR_MODULE_NOT_FOUND` 崩门。这里提前点名并 exit 2，把这条未写下来的契约显式化
 * （task-1062 必读）。</p>
 *
 * <p>求值用 Node 24 的原生 `require()`（.ts 由类型擦除直接加载），不再用 `new Function`
 * —— 后者是动态求值（oxlint `no-new-func`），且拿不到模块的真实导出面。</p>
 */
export function evalDomainModule(messagesDir, file) {
    const filePath = path.join(messagesDir, `${file}.ts`);
    if (!existsSync(filePath)) {
        throw new Error(
            `E_DOMAIN_FILE_MISSING 聚合入口 import 了 ${file}，但盘上没有：${filePath}`,
        );
    }
    const source = readFileSync(filePath, "utf8");
    if (/^\s*import\s/m.test(source)) {
        throw new Error(
            `E_DOMAIN_HAS_IMPORT messages/${file}.ts 含 import 语句 —— ` +
                `messages/*.ts 必须是无相对依赖的纯数据模块，否则本门求值失败、` +
                `check-i18n-key-invariant.mjs 的动态 import 也会崩`,
        );
    }
    const mod = requireLocal(filePath);
    return { file, i18nRoot: mod.i18nRoot, messages: mod.messages ?? mod.shardMessages ?? {} };
}

function walkLeaves(node, prefix, out) {
    if (typeof node === "string") {
        if (prefix) out.set(prefix, node);
        return;
    }
    if (node && typeof node === "object") {
        for (const [key, value] of Object.entries(node)) {
            walkLeaves(value, prefix ? `${prefix}.${key}` : key, out);
        }
    }
}

/**
 * 按聚合入口顺序收集 `I18N_ROOT_NAME` 根下的全部叶子文案，按 locale 分组。
 *
 * <p>同时认两种形态：① 单文件域（`messages/workspace.ts` 自带 `workspace` 根）；
 * ② 平铺兄弟分片（`messages/workspace-*.ts` 各自 `export const i18nRoot = "workspace"`）。
 * ⇒ 1062 拆或不拆、拆完再合回去，本门都读得到。</p>
 *
 * <p>同一路径被两个来源声明 ⇒ `E_ROOT_COLLISION` 抛错。这是深合并语义
 * （`src/i18n/shard-merge.ts`：同名叶子抛 `I18nMergeConflictError`）的镜像；旧文本切分
 * 写法靠「后块覆盖前块」侥幸不报，但那正是静默丢键的形态，不能留。</p>
 *
 * @returns {{byLocale: Map<string, Map<string,string>>, sources: string[], domainCount: number}}
 */
export function collectRootLeaves(root) {
    const indexSource = read(root, I18N_INDEX);
    const order = [...indexSource.matchAll(DOMAIN_IMPORT)].map((match) => match[1]);
    if (order.length === 0) {
        throw new Error(`E_AGGREGATE_NO_DOMAIN_IMPORTS ${I18N_INDEX} 里一个域 import 都没解析到`);
    }
    const messagesDir = path.join(root, "src", "i18n", "messages");
    const byLocale = new Map();
    const owners = new Map();
    const sources = [];
    for (const file of order) {
        const mod = evalDomainModule(messagesDir, file);
        for (const [locale, subtree] of Object.entries(mod.messages)) {
            if (!subtree || typeof subtree !== "object") continue;
            // 分片：根由 i18nRoot 声明，内容就是根下内容；普通域：根是它自己的顶层键。
            const node =
                mod.i18nRoot !== undefined
                    ? mod.i18nRoot === I18N_ROOT_NAME
                        ? subtree
                        : null
                    : (subtree[I18N_ROOT_NAME] ?? null);
            if (node === null || typeof node !== "object") continue;
            sources.push(mod.i18nRoot !== undefined ? `${file}(root)` : `${file}(self)`);
            if (!byLocale.has(locale)) byLocale.set(locale, new Map());
            const leaves = byLocale.get(locale);
            const fresh = new Map();
            // walkLeaves 自己负责插 `.`，这里给根名而不是「根名+点」。
            walkLeaves(node, I18N_ROOT_NAME, fresh);
            for (const [key, value] of fresh) {
                const id = `${locale}::${key}`;
                if (leaves.has(key)) {
                    throw new Error(
                        `E_ROOT_COLLISION ${id} 同时由 ${owners.get(id)} 与 ${file} 声明（深合并会在此抛错，真实消费方拿不到这一份）`,
                    );
                }
                leaves.set(key, value);
                owners.set(id, file);
            }
        }
    }
    return { byLocale, sources: [...new Set(sources)], domainCount: order.length };
}

/**
 * 与真实消费方口径对拍（task-1069）。
 *
 * <p>本门的取数面自己实现了一遍「按聚合入口读 i18n」，那就必须**机械证明**它和
 * `flattenI18nKeys`（虚拟模块 `virtual:xihe-i18n-keys` 与 `test-utils/i18nKeys.ts` 走的
 * 同一条路）看到的是同一个键集合。只把「口径同源」写在注释里等于没写 —— 注释不会在
 * 下次改判据时报警。任何一侧多键/少键都点名，并让本门 exit 1。</p>
 *
 * @returns {{ok: boolean, flattenCount: number, mineCount: number, missing: string[], extra: string[]}}
 */
export function compareWithFlattenKeys(root, byLocale) {
    const flat = flattenI18nKeys(path.join(root, "src", "i18n")).filter((key) =>
        key.startsWith(`${I18N_ROOT_NAME}.`),
    );
    const mine = new Set();
    for (const leaves of byLocale.values()) {
        for (const key of leaves.keys()) mine.add(key);
    }
    const flatSet = new Set(flat);
    const missing = [...flatSet].filter((key) => !mine.has(key)).sort();
    const extra = [...mine].filter((key) => !flatSet.has(key)).sort();
    return {
        ok: missing.length === 0 && extra.length === 0,
        flattenCount: flatSet.size,
        mineCount: mine.size,
        missing,
        extra,
    };
}

export function evaluate(sources) {
    const problems = [];
    const panel = withoutComments(templateOf(sources.panel));
    const row = withoutComments(templateOf(sources.row));
    const locales = sources.locales;
    const parity = sources.parity;

    // FT1 —— 仓库状态块不得在文件面板里（含取数入口，藏块不算修）。
    if (panel.includes("workspace-git-readface")) {
        problems.push("FT1 文件面板仍渲染仓库状态块（workspace-git-readface）");
    }
    if (/useWorkspaceGitReadState|getWorkspaceGitStatus/.test(sources.panel)) {
        problems.push("FT1 文件面板仍是 git-status 的消费者（读数只归 dock「变更」面板）");
    }

    // FT2 —— 嵌套声明不得再占顶部整块。
    for (const marker of ["nested-repos-panel", "nested-repo-row"]) {
        if (panel.includes(marker)) problems.push(`FT2 文件面板仍渲染声明卡片（${marker}）`);
    }

    // FT3 —— 展开控件：aria-expanded 必须在，箭头字形必须没。
    if (!/aria-expanded/.test(row)) {
        problems.push("FT3 树行展开控件缺 aria-expanded（读屏只能念出字形）");
    }
    // 只判**渲染产物**（模板去掉注释）：历史说明写在注释里不算出屏，
    // 但写在模板里就是读屏念出来的字形。
    if (/[▼▶]/.test(row)) {
        problems.push("FT3 TreeNodeList 仍出现 ▼/▶ 文本字符（必须换成图标）");
    }

    // FT4 —— 声明入口在树行内。
    if (!row.includes("nested-repo-declare")) {
        problems.push("FT4 树行内没有声明入口（声明动作不得回到面板顶部）");
    }

    // FT5 —— 内部术语出屏 + 双语同批。
    if (parity && !parity.ok) {
        problems.push(
            `FT5 取数面与 flattenI18nKeys 口径分叉：flatten=${parity.flattenCount} mine=${parity.mineCount} ` +
                `missing=${parity.missing.length} extra=${parity.extra.length} ` +
                `[${[...parity.missing, ...parity.extra].slice(0, 5).join(", ")}]`,
        );
    }
    if (!locales || locales.size === 0) {
        // task-1035 同族：抽取为空必须红，不能「什么都没读到」当作通过。
        problems.push("FT5 取数面读到 0 个 locale（脚本口径失效，非绿）");
    } else {
        for (const name of LOCALE_NAMES) {
            const leaves = locales.get(name);
            if (!leaves || leaves.size === 0) {
                problems.push(`FT5 ${name} 取到 0 个 ${I18N_ROOT_NAME} 叶子键（取数面失效，非绿）`);
                continue;
            }
            for (const banned of BANNED_COPY) {
                // 判据与改前逐字等价：旧写法在文本里搜 `"${banned}"`，等价于「某个叶子
                // 的值整体等于该内部术语」。不做子串匹配 —— 现存的合规文案
                // `workspace.checkpointOpaqueRepos`（不参与恢复的嵌套仓库 / Nested repositories）
                // 含「嵌套仓」子串但不是出屏的内部术语标签，改成子串会把它误判成红。
                for (const [key, value] of leaves) {
                    if (value === banned) {
                        problems.push(
                            `FT5 ${name} 用户可见文案仍写内部术语「${banned}」（${key}）`,
                        );
                    }
                }
            }
            for (const key of OWNED_KEYS) {
                if (!leaves.has(`${I18N_ROOT_NAME}.${key}`)) {
                    problems.push(`FT5 ${name} 缺本卡拥有的键 ${key}（中英必须同批）`);
                }
            }
            if (leaves.has(`${I18N_ROOT_NAME}.nestedReposTitle`)) {
                problems.push(`FT5 ${name} 仍保留卡片标题键 nestedReposTitle（卡片已退场）`);
            }
        }
    }

    return problems;
}

/**
 * 取数并**同时保留读数**。
 *
 * <p>`reading` 必须一路带到输出层：本门的验收口径是「输出 spec 命中数与问题数两个数」，
 * 只报 exit 0 等于换个地方假绿。上一版这里把 `collectRootLeaves` 的结果就地丢掉，
 * `--json` 就打出 `domainCount: 0 / leafCounts: {}` 却仍 exit 0 —— 正是 task-1055 的形态。</p>
 */
function loadSources(root) {
    const sources = {};
    for (const [key, rel] of Object.entries(FILES)) sources[key] = read(root, rel);
    const reading = collectRootLeaves(root);
    sources.locales = reading.byLocale;
    reading.parity = compareWithFlattenKeys(root, reading.byLocale);
    sources.parity = reading.parity;
    return { sources, reading };
}

function report(problems, json, reading) {
    const counts = {};
    for (const [locale, leaves] of [...(reading?.byLocale ?? new Map())].sort((a, b) =>
        a[0] < b[0] ? -1 : 1,
    )) {
        counts[locale] = leaves.size;
    }
    if (json) {
        process.stdout.write(
            `${JSON.stringify(
                {
                    ok: problems.length === 0,
                    problems,
                    i18n: {
                        aggregate: I18N_INDEX,
                        root: I18N_ROOT_NAME,
                        domainCount: reading?.domainCount ?? 0,
                        sources: reading?.sources ?? [],
                        leafCounts: counts,
                        i18nParity: reading?.parity ?? null,
                    },
                },
                null,
                2,
            )}\n`,
        );
    } else if (problems.length === 0) {
        const readable = Object.entries(counts)
            .map(([locale, n]) => `${locale}=${n}`)
            .join(" ");
        process.stdout.write(
            `[filetree-ia] PASS（FT1-FT5） i18n=${I18N_INDEX} domains=${reading?.domainCount ?? 0} ` +
                `roots=${reading?.sources.length ?? 0} leaf ${readable} ` +
                `parity=${reading?.parity?.ok ? "OK" : "BROKEN"}(${reading?.parity?.flattenCount ?? 0}/${reading?.parity?.mineCount ?? 0})\n`,
        );
    } else {
        process.stderr.write(`[filetree-ia] FAIL ${problems.length} 项\n`);
        for (const problem of problems) process.stderr.write(`  - ${problem}\n`);
    }
    return problems.length === 0 ? EXIT.PASS : EXIT.RED;
}

function runSelftest(root) {
    const base = loadSources(root).sources;
    // 反证要改 locale，但 `loadSources` 只跑一次；直接改 base.locales 会让上一个反证的
    // 写回污染下一个反证（甚至让「基线不干净」检查失去意义），所以每支都要一份全新的取数。
    const freshLocales = (r) => collectRootLeaves(r).byLocale;
    const clean = evaluate(base);
    if (clean.length > 0) {
        process.stderr.write("[filetree-ia] SELFTEST FAIL 基线不干净：\n");
        for (const problem of clean) process.stderr.write(`  - ${problem}\n`);
        return EXIT.RED;
    }
    const expectFail = (name, mutate, needle) => {
        const sources = { ...base };
        mutate(sources);
        const problems = evaluate(sources);
        if (!problems.some((problem) => problem.includes(needle))) {
            process.stderr.write(`[filetree-ia] SELFTEST FAIL ${name}: 未命中 ${needle}\n`);
            return false;
        }
        process.stdout.write(`[filetree-ia] selftest ok: ${name}\n`);
        return true;
    };

    const cases = [
        // FT1：把状态块塞回文件面板（DOM 侧）。
        expectFail(
            "把仓库状态块塞回文件面板",
            (s) => {
                s.panel = s.panel.replace(
                    '<div v-if="creatingFile"',
                    '<div data-testid="workspace-git-readface"></div>\n        <div v-if="creatingFile"',
                );
            },
            "FT1",
        ),
        // FT1 反证 B：只藏块、仍取数 ⇒ 也必须红（否则「v-if=false」能骗过门）。
        expectFail(
            "藏块但保留取数通道",
            (s) => {
                s.panel = `${s.panel}\n// const gitRead = useWorkspaceGitReadState();\n`;
                // 注释不算 ⇒ 用真 import 再判一次。
                s.panel = s.panel.replace(
                    'import FileTree from "./FileTree.vue";',
                    'import FileTree from "./FileTree.vue";\nimport { useWorkspaceGitReadState } from "../composables/useWorkspaceGitReadState";',
                );
            },
            "FT1",
        ),
        // FT2：声明卡片块回到顶部。
        expectFail(
            "把声明卡片放回面板顶部",
            (s) => {
                s.panel = s.panel.replace(
                    '<div v-if="creatingFile"',
                    '<div data-testid="nested-repos-panel"></div>\n        <div v-if="creatingFile"',
                );
            },
            "FT2",
        ),
        // FT3：箭头字形回到行内 + aria-expanded 撤掉。
        expectFail(
            "展开控件退回文本箭头",
            (s) => {
                s.row = s.row.replace(
                    ":aria-expanded=\"node.type === 'directory' ? isExpanded : undefined\"",
                    "",
                );
                s.row = s.row.replace(
                    "</button>",
                    '{{ isExpanded ? "▼" : "▶" }}\n                        </button>',
                );
            },
            "FT3",
        ),
        // FT4：行内入口消失（挪回面板 ⇒ FT2 也会红，但 FT4 单独钉一次位置契约）。
        expectFail(
            "树行内不再有声明入口",
            (s) => {
                s.row = s.row.replace(/nested-repo-declare/g, "row-action-removed");
            },
            "FT4",
        ),
        // FT5：内部术语回到 zh 文案。
        expectFail(
            "zh 文案写回「声明为根」",
            (s) => {
                s.locales = freshLocales(root);
                s.locales.get("zh-CN").set("workspace.nestedRepoDeclare", "声明为根");
            },
            "FT5",
        ),
        // FT5 反证 B：只改一侧（en 漏改）⇒ 双语同批也必须红。
        expectFail(
            "只改中文不改英文",
            (s) => {
                s.locales = freshLocales(root);
                s.locales.get("en-US").set("workspace.nestedRepoDeclare", "Declare as root");
            },
            "FT5",
        ),
        // FT5 反证 C：卡片标题键复活。
        expectFail(
            "卡片标题键复活",
            (s) => {
                s.locales = freshLocales(root);
                s.locales.get("zh-CN").set("workspace.nestedReposTitle", "未声明的嵌套 Git 仓库");
            },
            "FT5",
        ),
        // FT5 反证 D（task-1069 新增，本轮实测的原始故障形态）：取数面读到 0 个键。
        // 旧写法在这种情况下只会报「缺 6 个键」，而如果 OWNED_KEYS 哪天也空了，
        // 旧门就**全绿**通过 —— 抽取为空必须独立判红（task-1035 同一条教训）。
        expectFail(
            "locale 取到 0 个叶子键（抽取为空必红）",
            (s) => {
                s.locales = new Map([
                    ["zh-CN", new Map()],
                    ["en-US", new Map()],
                ]);
            },
            "取到 0 个",
        ),
        // FT5 反证 E：整个取数面失效（一条 locale 都没有）⇒ 同样必须红。
        expectFail(
            "取数面读到 0 个 locale",
            (s) => {
                s.locales = new Map();
            },
            "FT5",
        ),
        // FT5 反证 F（task-1069）：本门取数面与真实消费方（`flattenI18nKeys`）键集合分叉
        // ⇒ 必须红。这条钉的是「注释说同源」不可信 —— 只有每次都真的对拍才不会悄悄分叉。
        expectFail(
            "取数面与 flattenI18nKeys 口径分叉",
            (s) => {
                s.parity = {
                    ok: false,
                    flattenCount: 920,
                    mineCount: 919,
                    missing: ["workspace.nestedRepoDeclare"],
                    extra: [],
                };
            },
            "口径分叉",
        ),
    ];

    if (!cases.every(Boolean)) return EXIT.RED;
    process.stdout.write(`[filetree-ia] selftest PASS（${cases.length} 组反证全部命中）\n`);
    return EXIT.PASS;
}

function assert(condition, message) {
    if (!condition) throw new Error(message);
}

/**
 * FT6 真浏览器读数：文件树可见高度 / 面板高度 ≥ 60%，并顺带实证 FT3（无箭头字形、
 * 有 aria-expanded）与 FT5（面板文本里没有内部术语）。
 */
async function runAx(workspaceUrl) {
    const { chromium } = await import("@playwright/test");
    const chrome =
        process.env.CHROME_BETA_PATH ??
        "C:/Program Files/Google/Chrome Beta/Application/chrome.exe";
    const passwordFile =
        process.env.XIHE_ADMIN_PASSWORD_FILE ??
        path.resolve(UI_ROOT, "../../.local/dev/admin-password");
    const password = readFileSync(passwordFile, "utf8").trim();
    const url = new URL(workspaceUrl);
    const browser = await chromium.launch({ executablePath: chrome, headless: true });
    try {
        const context = await browser.newContext({ viewport: { width: 1366, height: 768 } });
        const page = await context.newPage();
        await page.goto(`${url.origin}/login`, { waitUntil: "domcontentloaded" });
        await page.locator("#identifier").fill(process.env.XIHE_ADMIN_EMAIL ?? "admin@xihe.local");
        await page.locator("#password").fill(password);
        await page.locator('button[type="submit"]').first().click();
        await page.waitForFunction(() => localStorage.getItem("xihe-token") !== null, undefined, {
            timeout: 30000,
        });
        // 读数对象是「文件面板」，所以必须保证 files 面板真的开着（用户的持久布局可能
        // 把它关掉或停在别的页签）。写死一份布局只影响本视口，不改产品行为。
        await page.addInitScript(
            (wsId) => {
                localStorage.setItem(
                    `xihe-layout-ws:${wsId}`,
                    JSON.stringify({
                        treeCollapsed: false,
                        dockTabs: ["files", "monitor", "changes"],
                        activeDockTab: "files",
                        activeDockTabs: { main: null, right: "files" },
                        dockWidth: 360,
                        dockCollapsed: false,
                        dockFocus: false,
                    }),
                );
            },
            url.pathname.split("/").filter(Boolean)[1] ?? "",
        );
        await page.goto(workspaceUrl, { waitUntil: "domcontentloaded" });
        const panel = page.getByTestId("workspace-file-tree");
        await panel.waitFor({ state: "visible", timeout: 60000 });
        await page
            .locator('[data-testid="workspace-file-tree"] [role="treeitem"]')
            .first()
            .waitFor({ state: "visible", timeout: 60000 });
        // 等有限次动画结束再量（task-924 口径：无限循环动画不参与）。
        await page.evaluate(async () => {
            const finite = document
                .getAnimations()
                .filter((a) => a.effect?.getTiming().iterations !== Infinity);
            await Promise.race([
                Promise.allSettled(finite.map((a) => a.finished)),
                new Promise((resolve) => setTimeout(resolve, 3000)),
            ]);
        });

        const reading = await page.evaluate(() => {
            const panelEl = document.querySelector('[data-testid="workspace-file-tree"]');
            // 树的**滚动容器**（flex-1 overflow-y-auto 那一层），不是内容高。
            const scroller = document
                .querySelector('[data-testid="workspace-file-tree"] [role="tree"]')
                ?.closest(".overflow-y-auto");
            const clip = (a, b) =>
                Math.max(0, Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top));
            const panelBox = panelEl?.getBoundingClientRect();
            const scrollerBox = scroller?.getBoundingClientRect();
            const rows = Array.from(
                document.querySelectorAll('[data-testid="workspace-file-tree"] [role="treeitem"]'),
            );
            const rowButtons = rows.map((row) => row.querySelector("button")).filter(Boolean);
            const text = panelEl ? (panelEl.textContent ?? "") : "";
            return {
                panelHeight: panelBox ? panelBox.height : null,
                treeVisibleHeight: panelBox && scrollerBox ? clip(scrollerBox, panelBox) : null,
                scrollerFound: Boolean(scrollerBox),
                readfaceNodes: document.querySelectorAll('[data-testid="workspace-git-readface"]')
                    .length,
                cardNodes: document.querySelectorAll(
                    '[data-testid="nested-repos-panel"], [data-testid="nested-repo-row"]',
                ).length,
                rowButtons: rowButtons.length,
                rowsWithAriaExpanded: rowButtons.filter((b) => b.hasAttribute("aria-expanded"))
                    .length,
                glyphRows: rowButtons.filter((b) => /[▼▶]/.test(b.textContent ?? "")).length,
                declareEntries: document.querySelectorAll(
                    '[data-testid="workspace-file-tree"] [data-testid="nested-repo-declare"]',
                ).length,
                jargonHits: [
                    "声明为根",
                    "嵌套仓",
                    "仓库状态（待提交）",
                    "当前工作区不是 Git 仓库",
                ].filter((term) => text.includes(term)),
            };
        });

        assert(reading.panelHeight && reading.panelHeight > 0, "读不到文件面板高度");
        const ratio = reading.treeVisibleHeight / reading.panelHeight;
        assert(
            ratio >= TREE_MIN_RATIO,
            `FT6 文件树可见高度 ${(reading.treeVisibleHeight ?? 0).toFixed(1)}px / 面板 ${reading.panelHeight.toFixed(1)}px = ${(ratio * 100).toFixed(1)}% < ${TREE_MIN_RATIO * 100}%`,
        );
        assert(reading.readfaceNodes === 0, `FT1 文件面板仍有 ${reading.readfaceNodes} 个状态块`);
        assert(reading.cardNodes === 0, `FT2 文件面板仍有 ${reading.cardNodes} 个声明卡片`);
        assert(reading.glyphRows === 0, `FT3 仍有 ${reading.glyphRows} 行把箭头字形念出来`);
        assert(reading.rowsWithAriaExpanded > 0, "FT3 没有任何行带 aria-expanded（展开态不可读）");
        assert(
            reading.jargonHits.length === 0,
            `FT5 出屏内部术语：${reading.jargonHits.join(", ")}`,
        );

        // FT7：被移出文件面板的读数必须在 dock「变更」页签里仍然可用（否则就是删功能）。
        await page.getByTestId("dock-tab-changes").click();
        const pendingTab = page.getByTestId("workspace-diff-tab-pending");
        await pendingTab.waitFor({ state: "visible", timeout: 20000 });
        await pendingTab.click();
        const pendingCount = page.getByTestId("workspace-diff-pending-count");
        const pendingNoRepo = page.getByTestId("workspace-diff-pending-no-repo");
        await Promise.race([
            pendingCount.waitFor({ state: "visible", timeout: 20000 }).catch(() => {}),
            pendingNoRepo.waitFor({ state: "visible", timeout: 20000 }).catch(() => {}),
        ]);
        const movedFace = await page.evaluate(() => ({
            count:
                document
                    .querySelector('[data-testid="workspace-diff-pending-count"]')
                    ?.textContent?.trim() ?? null,
            noRepo:
                document
                    .querySelector('[data-testid="workspace-diff-pending-no-repo"]')
                    ?.textContent?.trim() ?? null,
            listEntries: document.querySelectorAll('[data-testid="workspace-diff-pending-entry"]')
                .length,
            error:
                document
                    .querySelector('[data-testid="workspace-diff-pending-error"]')
                    ?.textContent?.trim() ?? null,
        }));
        assert(
            movedFace.count !== null || movedFace.noRepo !== null || movedFace.listEntries > 0,
            `FT7 「变更」页签的待提交读数不可用（count/noRepo/list 全空，error=${movedFace.error ?? ""}）`,
        );

        const roundedRatio = Number(ratio.toFixed(4));
        const payload = JSON.stringify({
            ...reading,
            ratio: roundedRatio,
            changesPanel: movedFace,
        });
        process.stdout.write(
            `[filetree-ia] AX PASS ratio=${(ratio * 100).toFixed(1)}% ${payload}\n`,
        );
        return EXIT.PASS;
    } finally {
        await browser.close();
    }
}

function parseArgs(argv) {
    const out = {};
    for (let i = 0; i < argv.length; i += 1) {
        const token = argv[i];
        if (!token.startsWith("--")) {
            process.stderr.write(`[filetree-ia] 多余参数 ${token}\n`);
            process.exit(EXIT.BAD_INPUT);
        }
        const name = token.slice(2);
        if (["json", "selftest"].includes(name)) {
            out[name] = true;
            continue;
        }
        if (name === "ax" || name === "root") {
            const value = argv[i + 1];
            if (!value || value.startsWith("--")) {
                process.stderr.write(`[filetree-ia] --${name} 缺取值\n`);
                process.exit(EXIT.BAD_INPUT);
            }
            out[name] = value;
            i += 1;
            continue;
        }
        process.stderr.write(`[filetree-ia] 未知参数 --${name}\n`);
        process.exit(EXIT.BAD_INPUT);
    }
    return out;
}

async function main() {
    const args = parseArgs(process.argv.slice(2));
    const root = args.root ? path.resolve(args.root) : UI_ROOT;
    if (args.selftest) {
        process.exit(runSelftest(root));
    }
    if (args.ax) {
        try {
            process.exit(await runAx(args.ax));
        } catch (error) {
            process.stderr.write(`[filetree-ia] AX FAIL ${error?.message ?? error}\n`);
            process.exit(EXIT.RED);
        }
    }
    let sources;
    let reading;
    try {
        ({ sources, reading } = loadSources(root));
    } catch (error) {
        process.stderr.write(`[filetree-ia] 读文件失败：${error?.message ?? error}\n`);
        process.exit(EXIT.BAD_INPUT);
    }
    process.exit(report(evaluate(sources), Boolean(args.json), reading));
}

// task-1069：`collectRootLeaves` / `compareWithFlattenKeys` 现在是**导出**判据，反证夹具
// 需要 import 本模块而不触发真浏览器探针（`--ax`）与 `process.exit`。旧写法一 import 就
// 跑 `main()`，判据无法被复用测试 —— 这正是本轮踩到 `check-i18n-key-invariant` 时的形态。
const invokedDirectly =
    process.argv[1] !== undefined &&
    pathToFileURL(path.resolve(process.argv[1])).href === import.meta.url;
if (invokedDirectly) await main();
