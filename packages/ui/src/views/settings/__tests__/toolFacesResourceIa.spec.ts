import { describe, expect, it } from "vitest";
import router from "../../../router";
import { resourceGroups, resourceNavGroups, type ResourceNavItem } from "../../../lib/settingsIa";

function toolFacesItem(): ResourceNavItem {
    const item = resourceNavGroups().find((candidate) => candidate.id === "tool-faces");
    if (!item) throw new Error("tool-faces nav item missing");
    return item;
}

describe("task-1686 内置工具 IA 归位", () => {
    it("资源左栏的内置工具直达资源区，不再挂到实例审批策略", () => {
        const item = toolFacesItem();

        expect(item.path).toBe("/resources/tool-faces");
        expect(item.navGroup).toBe("tools");
        expect(item.path).not.toContain("/settings/instance/approval-policy");

        // 左栏 router-link 的落点 = 该 path；解析结果必须仍是资源区页面。
        const landing = router.resolve(item.path ?? "");
        expect(landing.name).toBe("resources-tool-faces");
        expect(landing.meta.resourceId).toBe("tool-faces");
    });

    it("资源实体清单保持四个，不因工具面多出一条假资源", () => {
        expect(resourceGroups().map((item) => item.id)).toEqual([
            "credentials",
            "mcp",
            "skills",
            "knowledge",
        ]);
    });

    it("路由把 /resources/tool-faces 注册成资源页，并把顶级旧书签 302 过去", () => {
        const live = router.resolve("/resources/tool-faces");
        expect(live.name).toBe("resources-tool-faces");
        expect(live.meta.resourceId).toBe("tool-faces");

        const old = router.resolve("/settings/tool-faces").matched.at(-1);
        expect(old?.redirect).toEqual({ name: "resources-tool-faces" });
    });

    it("审批策略的旧 ?tab=tool-faces 深链由路由守卫改道到资源页", () => {
        for (const path of [
            "/settings/instance/approval-policy",
            "/settings/workspace-default/approval-policy",
        ]) {
            const record = router.resolve(path).matched.at(-1);
            const guard = record?.beforeEnter;
            expect(typeof guard, path).toBe("function");
            const decide = guard as unknown as (to: { query: Record<string, string> }) => unknown;

            expect(decide({ query: { tab: "tool-faces" } }), path).toEqual({
                name: "resources-tool-faces",
            });
            expect(decide({ query: {} }), path).toBe(true);
        }
    });
});
