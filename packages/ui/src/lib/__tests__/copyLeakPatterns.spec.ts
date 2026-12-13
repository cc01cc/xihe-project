/**
 * 判据行为守卫。
 *
 * <p>9 形态只有一个来源：`src/lib/copyLeakPatterns.ts`。原先 Node 侧门脚本
 * `scripts/check-copy-leak.mjs` 另存一份字面量，本文件逐条对拍两侧正则源码；
 * 那道门从未接线（文档自称 report-only），2026-12 随 lint 清理一并退役，
 * 对拍也随之取消 —— 判据只剩一份，就没有「重复」需要守卫。</p>
 *
 * <p>保留下来的判据：形态表本身（条数、顺序、命名）与 `findLeaks` 的行为。
 * 判据不能只靠消费方测它，否则改错形态没人发现。</p>
 */
import { describe, expect, it } from "vitest";
import { LEAK_PATTERNS, findLeaks, summarizeLeaks } from "../copyLeakPatterns";

describe("LEAK_PATTERNS 判据", () => {
    it("9 条，顺序与命名固定", () => {
        expect(LEAK_PATTERNS).toHaveLength(9);
        expect(LEAK_PATTERNS.map((x) => x.name)).toEqual([
            "类名",
            "命令",
            "契约文件名",
            "源码 文件:行号",
            "接口路径",
            "权限原子/枚举常量",
            "内部票号",
            "内部术语 读面",
            "内部术语 契约",
        ]);
    });
});

describe("findLeaks 本身（判据不能只靠别人测它）", () => {
    it("干净文本 0 命中", () => {
        expect(findLeaks("知识库暂不可用；这里只读列出本工作区自建的技能定义。")).toEqual([]);
    });

    it("点名形态与命中串，同形态多次只列一次样本", () => {
        const hits = findLeaks(
            "RagProxyController 与 RagProxyService 都在，grep 一下 openapi.yaml",
        );
        expect(hits.map((h) => h.name).sort()).toEqual(["命令", "契约文件名", "类名"]);
        expect(hits.find((h) => h.name === "类名")?.count).toBe(2);
        expect(hits.find((h) => h.name === "类名")?.samples).toEqual([
            "RagProxyController",
            "RagProxyService",
        ]);
    });

    it("内部票号与权限原子都咬，普通中文不咬", () => {
        expect(findLeaks("P-189-3").map((h) => h.name)).toContain("内部票号");
        expect(findLeaks("MANAGE_SKILL_LIBRARY").map((h) => h.name)).toContain("权限原子/枚举常量");
        expect(findLeaks("这条文案讲的是界面本身，没有编号也没有代码")).toEqual([]);
    });

    it("summarizeLeaks 给一行摘要", () => {
        expect(summarizeLeaks(findLeaks("grep"))).toBe("[命令] x1 -> grep");
        expect(summarizeLeaks([])).toBe("");
    });
});
