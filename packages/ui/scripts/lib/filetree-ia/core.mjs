/**
 * filetree IA 的常量、消息抽取与叶子/键比对内核。
 *
 * <p>由 `check-filetree-ia.mjs` 拆分而来。
 */
import { createRequire } from "node:module";
import { existsSync, readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { flattenI18nKeys } from "../../../src/i18n/flatten-keys.ts";
import path from "node:path";
import process from "node:process";

export const EXIT = { PASS: 0, RED: 1, BAD_INPUT: 2 };

export const HERE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
export const UI_ROOT = path.resolve(HERE, "..");
/** 域文件的求值通道：Node 24 原生 `require()` + 类型擦除（取代 `new Function`）。 */
export const requireLocal = createRequire(import.meta.url);

export const FILES = Object.freeze({
    panel: "src/features/workspace/components/FileTreePanel.vue",
    tree: "src/features/workspace/components/FileTree.vue",
    row: "src/features/workspace/components/TreeNodeList.vue",
});

/**
 * 取数面**跟随聚合入口**，不再钉死 `messages/workspace.ts` 单文件。
 *
 * <p>旧写法（`FILES.i18n` + 整文件文本切分）隐含两个假设：① workspace 域永远是一个文件；
 * ② 该文件里的键顺序就是 zh/en 两块连续文本。按域拆文件、再把 `workspace.ts` 切成分片后
 * 就会**抽到 0 个键**：键还在盘上、门却说「缺 nestedRepoDeclare」，12 条 FT5 假红。
 * 这与「抽取 3,773 → 0 却仍 exit 0」是同一族缺陷的两面 ——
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
// UI locale 规范值（与 src/i18n/locales.ts SSOT 派生的 message 根键一致）。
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

export function read(root, rel) {
    return readFileSync(path.join(root, rel), "utf8");
}

/** 取 `<template>` 段：静态门只判渲染产物，注释里的历史说明不该算违规。 */
export function templateOf(source) {
    const start = source.indexOf("<template>");
    if (start < 0) return source;
    return source.slice(start);
}

/** 去掉 HTML 注释（模板注释是留给人的，不是 DOM）。 */
export function withoutComments(template) {
    return template.replace(/<!--[\s\S]*?-->/g, "");
}

/**
 * 与 `src/i18n/flatten-keys.ts` 同源的域导入识别正则（三种聚合入口写法都要认：
 * 普通域 `import { messages as x }`、分片具名 `import { shardMessages as x }`、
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
 * `ERR_MODULE_NOT_FOUND` 崩门。这里提前点名并 exit 2，把这条未写下来的契约显式化。</p>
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

export function walkLeaves(node, prefix, out) {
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
 * ⇒ 拆或不拆、拆完再合回去，本门都读得到。</p>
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
 * 与真实消费方口径对拍。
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
    if (/getWorkspaceGitStatus/.test(sources.panel)) {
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
        // 抽取为空必须红，不能「什么都没读到」当作通过。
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
 * `--json` 就打出 `domainCount: 0 / leafCounts: {}` 却仍 exit 0 —— 只报 exit 0 等于换个地方假绿。</p>
 */
export function loadSources(root) {
    const sources = {};
    for (const [key, rel] of Object.entries(FILES)) sources[key] = read(root, rel);
    const reading = collectRootLeaves(root);
    sources.locales = reading.byLocale;
    reading.parity = compareWithFlattenKeys(root, reading.byLocale);
    sources.parity = reading.parity;
    return { sources, reading };
}

export function report(problems, json, reading) {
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

export function assert(condition, message) {
    if (!condition) throw new Error(message);
}
