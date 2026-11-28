import { describe, expect, it } from "vitest";
import { i18n } from "../../../../i18n";

/**
 * task-1420：运行追踪面（`monitor.*`）不得把 API 请求模板的 pin 说成「上下文模板」。
 *
 * <p>这三列存的是 `api-request-templates` 的 pin（CP `SessionService.bindApiTemplate()`）；
 * `context_templates` 是 service-only 域，运行追踪页不展示它。键名 `contextTemplate*` 的
 * 代码侧改名归 task-1411 —— 本卡**只改值**，所以这里同时钉「值已改」与「键名未动」。</p>
 *
 * <p>反证：把 `monitor.ts` 任一条 zh 值改回「上下文模板」或 en 值改回 `Context template`
 * ⇒ 本文件必红（精确等值 + 全树扫描两条同时拦）。</p>
 */

type Leaf = { path: string; value: string };

function leaves(node: unknown, path = ""): Leaf[] {
    if (typeof node === "string") return [{ path, value: node }];
    if (Array.isArray(node)) return node.flatMap((item, i) => leaves(item, `${path}[${i}]`));
    if (node && typeof node === "object") {
        return Object.entries(node as Record<string, unknown>).flatMap(([key, value]) =>
            leaves(value, path ? `${path}.${key}` : key),
        );
    }
    return [];
}

function objectOf(value: unknown, key: string): unknown {
    if (!value || typeof value !== "object") return {};
    return (value as Record<string, unknown>)[key] ?? {};
}

/** `monitor.trace` 子树：本卡的三个键都在这里，扫描面也只取这一段。 */
function traceOf(locale: "zh-CN" | "en-US"): unknown {
    return objectOf(objectOf(i18n.global.getLocaleMessage(locale), "monitor"), "trace");
}

function copyOf(locale: "zh-CN" | "en-US", path: string): string {
    return leaves(traceOf(locale)).find((leaf) => leaf.path === path)?.value ?? "";
}

describe("task-1420：运行追踪把 API 请求模板 pin 说成上下文模板", () => {
    it("zh 三个值用「请求模板」（层 / ID / 版本）", () => {
        expect(copyOf("zh-CN", "contextTemplateLayer")).toBe("请求模板层");
        expect(copyOf("zh-CN", "contextTemplateId")).toBe("请求模板 ID");
        expect(copyOf("zh-CN", "contextTemplateVersion")).toBe("请求模板版本");
    });

    it("en 三个值用 Request template", () => {
        expect(copyOf("en-US", "contextTemplateLayer")).toBe("Request template layer");
        expect(copyOf("en-US", "contextTemplateId")).toBe("Request template ID");
        expect(copyOf("en-US", "contextTemplateVersion")).toBe("Request template version");
    });

    it("键名本卡不动（改名归 task-1411），只改值", () => {
        const keys = new Set(leaves(traceOf("zh-CN")).map((leaf) => leaf.path));
        expect(keys.has("contextTemplateLayer")).toBe(true);
        expect(keys.has("contextTemplateId")).toBe(true);
        expect(keys.has("contextTemplateVersion")).toBe(true);
    });

    it("zh 整棵 monitor.trace 不残留「上下文模板」", () => {
        const offenders = leaves(traceOf("zh-CN"))
            .filter((leaf) => leaf.value.includes("上下文模板"))
            .map((leaf) => `${leaf.path}: ${leaf.value}`);
        expect(offenders).toEqual([]);
    });

    it("en 整棵 monitor.trace 不残留 Context template", () => {
        const offenders = leaves(traceOf("en-US"))
            .filter((leaf) => /context template/i.test(leaf.value))
            .map((leaf) => `${leaf.path}: ${leaf.value}`);
        expect(offenders).toEqual([]);
    });
});
