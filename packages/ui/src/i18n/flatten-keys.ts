import { existsSync, readFileSync, readdirSync } from "node:fs";
import path from "node:path";
import { runInNewContext } from "node:vm";

import { mergeMessages, type I18nMessageSource } from "./shard-merge.ts";

/**
 * 从按域拆分的 locale 模块里抽出**扁平键清单**（虚拟模块 `virtual:xihe-i18n-keys`）。
 *
 * <p>`index.ts` 只剩聚合（对象展开），源文件里没有字面量文案，因此不能求值整个 `index.ts`
 * （`export` 能剥，但无法解析 import）。改为：按 `index.ts` 的 import 顺序读取
 * `messages/<域>.ts`，逐域求值并合并，合并顺序与运行时 `index.ts` 完全一致。</p>
 *
 * <p>为什么仍用 `new Function`：这些域文件是纯对象字面量（无 import / 无运行时依赖），
 * 求值比手写 parser 更可靠。</p>
 *
 * <p>大域分片：`messages/<域>.ts` 可再拆成多个平铺兄弟分片（`settings-<组>.ts`），每片以
 * `i18nRoot` 声明自己挂在哪个顶层键下。分片之间**必须深合并**（浅展开会静默丢键），实现复用
 * `shard-merge.ts` 与运行时 `index.ts` 的同一份。分片清单的单一来源是
 * `messages/<域>.shards.json`：本函数读取显式 import 顺序后，断言「清单里的分片一个不缺、
 * 根键一致、没有未登记的根分片」，避免清单与聚合入口分叉。</p>
 */

interface LoadedDomainModule {
    /** `index.ts` 里 `./messages/<file>` 的 file 名（不含扩展名）。 */
    file: string;
    /** 分片根键；普通域文件为 undefined（自带根）。 */
    i18nRoot: string | undefined;
    messages: Record<string, Record<string, unknown>>;
}

interface ShardManifest {
    domain: string;
    root: string;
    expectedLeaves: number;
    groups: Array<{ file: string; keys: string[] }>;
}

// 聚合入口的两种写法都认：普通域 `import { messages as x }`、分片
// `import { shardMessages as x }`；命名空间写法 `import * as x` 也接受，
// 避免入口风格变化时域被静默跳过。
const DOMAIN_IMPORT =
    /import\s*(?:\{\s*messages\s+as\s+\w+\s*\}|\{\s*shardMessages\s+as\s+\w+\s*\}|\*\s+as\s+\w+)\s*from\s*"\.\/messages\/([^"]+)"/g;

function loadDomainModules(i18nDir: string): LoadedDomainModule[] {
    const indexPath = path.join(i18nDir, "index.ts");
    const indexSource = readFileSync(indexPath, "utf8");
    const order = [...indexSource.matchAll(DOMAIN_IMPORT)].map((match) => match[1]);
    if (order.length === 0) {
        throw new Error(`[i18n] 聚合入口没有域导入：${indexPath}`);
    }
    return order.map((file) => {
        const source = readFileSync(path.join(i18nDir, "messages", `${file}.ts`), "utf8");
        const body = source.replace(/\bexport\s+(const|let|var|function|class)\b/g, "$1");
        // 普通域导出 `messages`，分片导出 `shardMessages`（分片不在顶层声明根键，
        // 否则「同 locale 根键唯一」扫描会把它们的第二层键误当成根键、与真正的同名域
        // （knowledge / loadFailed / importFailed）撞车）。
        // 仍要「求值」：域文件是纯对象字面量（无 import / 无运行时依赖），用 `node:vm` 的隔离
        // 上下文求值比手写 parser 更可靠；不用 `new Function`（`eslint/no-new-func` 禁 eval 式动态函数）。
        const mod = runInNewContext(
            `(function () {\n${body}\nreturn {` +
                `messages: typeof shardMessages === "undefined" ? messages : shardMessages,` +
                `i18nRoot: typeof i18nRoot === "undefined" ? undefined : i18nRoot };\n})()`,
            {},
        ) as {
            messages: Record<string, Record<string, unknown>>;
            i18nRoot: string | undefined;
        };
        return { file, i18nRoot: mod.i18nRoot, messages: mod.messages };
    });
}

function readShardManifests(messagesDir: string): ShardManifest[] {
    if (!existsSync(messagesDir)) return [];
    return readdirSync(messagesDir)
        .filter((name) => name.endsWith(".shards.json"))
        .sort()
        .map((name) => {
            const manifest = JSON.parse(
                readFileSync(path.join(messagesDir, name), "utf8"),
            ) as ShardManifest;
            if (
                !manifest ||
                typeof manifest.root !== "string" ||
                !Array.isArray(manifest.groups) ||
                manifest.groups.length < 2
            ) {
                throw new Error(`[i18n] 分片清单形状不合法：${name}`);
            }
            return manifest;
        });
}

/**
 * 清单 ↔ 聚合入口互校验：清单声明的每片都必须在 `index.ts` 里被导入且 `i18nRoot` 与清单一致；
 * 声明了根的分片也必须在某张清单里出现。任何一侧漏改都在这里失败，而不是让键集合悄悄变小。
 */
function assertShardsMatchManifests(
    manifests: readonly ShardManifest[],
    modules: readonly LoadedDomainModule[],
): void {
    const byFile = new Map(modules.map((mod) => [mod.file, mod]));
    const declared = new Set<string>();
    for (const manifest of manifests) {
        for (const group of manifest.groups) {
            declared.add(group.file);
            const mod = byFile.get(group.file);
            if (!mod) {
                throw new Error(
                    `[i18n] 分片清单 ${manifest.domain} 声明了 ${group.file}，但 index.ts 没有导入它`,
                );
            }
            if (mod.i18nRoot !== manifest.root) {
                throw new Error(
                    `[i18n] 分片 ${group.file} 的 i18nRoot=${String(mod.i18nRoot)} 与清单根键 ${manifest.root} 不一致`,
                );
            }
        }
    }
    for (const mod of modules) {
        if (mod.i18nRoot !== undefined && !declared.has(mod.file)) {
            throw new Error(
                `[i18n] 分片 ${mod.file} 声明了 i18nRoot=${mod.i18nRoot}，但没有任何分片清单登记它`,
            );
        }
    }
}

export function flattenI18nKeys(i18nDir: string): string[] {
    const messagesDir = path.join(i18nDir, "messages");
    const modules = loadDomainModules(i18nDir);
    assertShardsMatchManifests(readShardManifests(messagesDir), modules);

    const keys: string[] = [];
    const locales: string[] = [];
    for (const mod of modules) {
        for (const locale of Object.keys(mod.messages)) {
            if (!locales.includes(locale)) locales.push(locale);
        }
    }
    const walk = (node: unknown, prefix: string): void => {
        if (typeof node === "string") {
            if (prefix) keys.push(prefix);
            return;
        }
        if (node && typeof node === "object") {
            for (const [key, value] of Object.entries(node as Record<string, unknown>)) {
                walk(value, prefix ? `${prefix}.${key}` : key);
            }
        }
    };
    // 逐 locale 展开（不能从 messages 顶层展开，否则键会带 `zh-Hans.` 前缀）
    for (const locale of locales) {
        const sources: I18nMessageSource[] = modules.map((mod) => ({
            root: mod.i18nRoot,
            messages: mod.messages[locale] ?? {},
        }));
        walk(mergeMessages(sources), "");
    }
    return keys;
}
