import { describe, expect, it } from "vitest";
import { CONFIG_SCHEMA_CATALOG } from "../../../lib/configSchemaCatalog";
import { MOCK_VALUES } from "../data/mockValues";

/**
 * task-127：MOCK_VALUES 覆盖门 —— 每个 schema 字段必须有真实取值（禁占位）。
 * schema 事实只来自产品侧生成器 `configSchemaCatalog.ts`，不再维护预览专用副本。
 */

const UI_DOMAINS = [
    "model-config",
    "embedding",
    "rag",
    "agent-config",
    "user-preference",
    "logging",
    "approval-policy",
    "job-policy",
];

describe("MOCK_VALUES 覆盖（task-127 禁占位）", () => {
    it("UI 层矩阵内每个 schema 字段都有非空取值", () => {
        const gaps: string[] = [];
        for (const domain of UI_DOMAINS) {
            for (const field of CONFIG_SCHEMA_CATALOG[domain] ?? []) {
                const v = MOCK_VALUES[domain]?.[field.key];
                if (v === undefined || v === null || v === "") gaps.push(domain + ":" + field.key);
            }
        }
        expect(gaps, "缺值的字段: " + gaps.join(", ")).toEqual([]);
    });

    it("enum 字段取值 ∈ options", () => {
        const bad: string[] = [];
        for (const domain of UI_DOMAINS) {
            for (const field of CONFIG_SCHEMA_CATALOG[domain] ?? []) {
                if (field.type !== "enum" || !field.enumValues) continue;
                const v = String(MOCK_VALUES[domain]?.[field.key] ?? "");
                if (!field.enumValues.some((option) => option.value === v)) {
                    bad.push(domain + ":" + field.key + "=" + JSON.stringify(v));
                }
            }
        }
        expect(bad, "越界取值: " + bad.join(", ")).toEqual([]);
    });

    it("map/json 字段取值可 JSON 序列化且非空容器", () => {
        const bad: string[] = [];
        for (const domain of UI_DOMAINS) {
            for (const field of CONFIG_SCHEMA_CATALOG[domain] ?? []) {
                if (field.type !== "map" && field.type !== "json") continue;
                const v = MOCK_VALUES[domain]?.[field.key];
                if (
                    v === undefined ||
                    (typeof v === "object" && Object.keys(v as object).length === 0)
                ) {
                    bad.push(domain + ":" + field.key);
                }
                expect(() => JSON.stringify(v)).not.toThrow();
            }
        }
        expect(bad, "空容器: " + bad.join(", ")).toEqual([]);
    });
});
