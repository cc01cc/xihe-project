import { existsSync, readFileSync, readdirSync } from "node:fs";
import path from "node:path";

import { createI18n } from "vue-i18n";
import { describe, expect, it } from "vitest";

import { messages } from "../index";
import { flattenI18nKeys } from "../flatten-keys";
import { I18nMergeConflictError, mergeMessages } from "../shard-merge";
import { SUPPORTED_LOCALES } from "../locales";

/**
 * 大域分片的合并语义 + 清单/分片/聚合入口/键集合四向一致。
 * 这些断言都是「漏改必红」的形态：任何一片漏导入、丢键、根键写错都会失败。
 */

// jsdom 环境下 `import.meta.url` 不是 file: scheme，直接按包根（vitest 的 cwd）定位。
const I18N_DIR = path.resolve(process.cwd(), "src", "i18n");
const MESSAGES_DIR = path.join(I18N_DIR, "messages");
const SHARD_MAX_LINES = 900;

interface ShardManifest {
    domain: string;
    root: string;
    expectedLeaves: number;
    groups: Array<{ file: string; keys: string[] }>;
}

const manifests: ShardManifest[] = readdirSync(MESSAGES_DIR)
    .filter((name) => name.endsWith(".shards.json"))
    .sort()
    .map(
        (name) => JSON.parse(readFileSync(path.join(MESSAGES_DIR, name), "utf8")) as ShardManifest,
    );

type Tree = Record<string, unknown>;

function firstLeafPath(node: unknown, prefix: string): string | null {
    if (typeof node === "string") return prefix;
    if (node && typeof node === "object") {
        for (const [key, value] of Object.entries(node as Tree)) {
            const found = firstLeafPath(value, `${prefix}.${key}`);
            if (found) return found;
        }
    }
    return null;
}

describe("shard-merge 深合并语义", () => {
    it("同一根键下的不同二级键必须同时保留（浅展开会丢一片）", () => {
        const merged = mergeMessages([
            { root: "settings", messages: { colorScheme: { title: "配色" } } },
            { root: "settings", messages: { eyebrow: { audit: "审计" } } },
        ]);
        expect(merged).toEqual({
            settings: { colorScheme: { title: "配色" }, eyebrow: { audit: "审计" } },
        });
    });

    it("同一叶子路径被两个分片声明 ⇒ 抛冲突并点名路径", () => {
        const conflict = () =>
            mergeMessages([
                { root: "settings", messages: { colorScheme: { title: "配色" } } },
                { root: "settings", messages: { colorScheme: { title: "另一种配色" } } },
            ]);
        expect(conflict).toThrow(I18nMergeConflictError);
        expect(conflict).toThrow(/settings\.colorScheme\.title/);
    });

    it("叶子撞对象同样是冲突（禁止后者覆盖前者）", () => {
        expect(() =>
            mergeMessages([
                { root: "settings", messages: { colorScheme: "扁平值" } },
                { root: "settings", messages: { colorScheme: { title: "配色" } } },
            ]),
        ).toThrow(/settings\.colorScheme/);
    });
});

describe("分片清单 ↔ 分片文件 ↔ 聚合入口 ↔ 键集合", () => {
    it("清单（audit-panels / chat / resources / settings / workspace）齐全", () => {
        expect(manifests.map((item) => item.domain).sort()).toEqual([
            "audit-panels",
            "chat",
            "resources",
            "settings",
            "workspace",
        ]);
    });

    for (const manifest of manifests) {
        describe(`${manifest.domain} 分片`, () => {
            it("每个分片文件存在、行数在门限内、键数不是单键", () => {
                expect(manifest.groups.length).toBeGreaterThan(1);
                for (const group of manifest.groups) {
                    const filePath = path.join(MESSAGES_DIR, `${group.file}.ts`);
                    expect(existsSync(filePath), `${group.file}.ts 缺失`).toBe(true);
                    const source = readFileSync(filePath, "utf8");
                    const lines = source.split("\n").length - 1;
                    expect(lines, `${group.file}.ts 行数`).toBeLessThanOrEqual(SHARD_MAX_LINES);
                    expect(group.keys.length).toBeGreaterThan(1);
                    expect(source).toContain(`export const i18nRoot = "${manifest.root}";`);
                    expect(source).toContain("export const shardMessages = {");
                }
            });

            it("index.ts 导入了清单里的每一个分片", () => {
                const indexSource = readFileSync(path.join(I18N_DIR, "index.ts"), "utf8");
                for (const group of manifest.groups) {
                    expect(indexSource, `index.ts 漏导入 ${group.file}`).toContain(
                        `"./messages/${group.file}"`,
                    );
                }
            });

            it("清单声明的每个键都在运行时 messages 里（漏键必红）", () => {
                const declared = manifest.groups.flatMap((group) => group.keys);
                expect(new Set(declared).size).toBe(declared.length);
                for (const locale of SUPPORTED_LOCALES) {
                    const root = (messages[locale] as unknown as Tree)[manifest.root] as Tree;
                    expect(root, `${locale}.${manifest.root} 不存在`).toBeTruthy();
                    for (const key of declared) {
                        expect(
                            Object.hasOwn(root, key),
                            `${locale}.${manifest.root}.${key} 丢失`,
                        ).toBe(true);
                    }
                    expect(Object.keys(root).sort()).toEqual([...declared].sort());
                }
            });
        });
    }

    it("flattenI18nKeys 与运行时 messages 逐键一致（账本已删，改判两条独立求值路径）", () => {
        const collect = (node: unknown, prefix: string, out: string[]): void => {
            if (typeof node === "string") {
                if (prefix) out.push(prefix);
                return;
            }
            if (node && typeof node === "object") {
                for (const [key, value] of Object.entries(node as Tree)) {
                    collect(value, prefix ? `${prefix}.${key}` : key, out);
                }
            }
        };
        const runtime: string[] = [];
        for (const locale of SUPPORTED_LOCALES) collect(messages[locale], "", runtime);
        const flattened = flattenI18nKeys(I18N_DIR);
        expect(runtime.length).toBe(flattened.length);
        expect([...new Set(runtime)].sort()).toEqual([...new Set(flattened)].sort());
        expect(runtime.length).toBe(new Set(runtime).size * SUPPORTED_LOCALES.length);
    });
    it("运行时 i18n 能解析每个分片的代表键（每个 locale 都不落空）", () => {
        const isolated = createI18n({
            legacy: false,
            locale: SUPPORTED_LOCALES[0],
            messages,
        });
        for (const manifest of manifests) {
            for (const group of manifest.groups) {
                const root = (messages[SUPPORTED_LOCALES[0]] as unknown as Tree)[
                    manifest.root
                ] as Tree;
                let leafPath = firstLeafPath(
                    root[group.keys[0]],
                    `${manifest.root}.${group.keys[0]}`,
                );
                for (const key of group.keys.slice(1)) {
                    if (leafPath) break;
                    leafPath = firstLeafPath(root[key], `${manifest.root}.${key}`);
                }
                expect(leafPath, `${group.file} 没有可解析叶子`).toBeTruthy();
                for (const locale of SUPPORTED_LOCALES) {
                    const resolved = isolated.global.t(leafPath as string, {}, { locale });
                    expect(typeof resolved, `${locale} 解析失败：${leafPath}`).toBe("string");
                    expect(
                        String(resolved).length,
                        `${locale} 空文案：${leafPath}`,
                    ).toBeGreaterThan(0);
                }
            }
        }
    });
});
