import { describe, expect, it } from "vitest";

import { WORKBENCH_PATH } from "../../lib/globalModules";
import router from "../index";

/**
 * task-1655：Workbench > Workspace 的机器判据。
 *
 * <p>正向钉住三条入口层级：`/workbench`（详情/选择器）→ `/workbench/:workspaceId`
 * （工作台页）→ `/workbench/:workspaceId/session/:sessionId`（会话页）。反向钉住旧
 * `/workspace/:workspaceId/**` 已从路由表删除，避免「URL 改了但旧路由还活着」的双活。</p>
 */
describe("task-1655：Workbench > Workspace 路由层级", () => {
    it("WORKBENCH_PATH 是 /workbench", () => {
        expect(WORKBENCH_PATH).toBe("/workbench");
    });

    it("路由表里有 /workbench 工作台详情页（name workbench-home）", () => {
        const record = router.getRoutes().find((candidate) => candidate.path === "/workbench");
        expect(record?.name).toBe("workbench-home");
    });

    it("旧模块入口 /workspace 重定向到 /workbench，且 query/hash 透传", () => {
        const legacy = router.getRoutes().find((candidate) => candidate.path === "/workspace");
        expect(typeof legacy?.redirect).toBe("function");
        const redirect = legacy?.redirect as (to: {
            query: Record<string, string>;
            hash: string;
        }) => unknown;
        expect(redirect({ query: { tab: "config" }, hash: "#mcp" })).toEqual({
            path: "/workbench",
            query: { tab: "config" },
            hash: "#mcp",
        });
    });

    it("工作区容器在 /workbench/:workspaceId/**，旧 /workspace/:workspaceId/** 不再注册", () => {
        const paths = router.getRoutes().map((candidate) => candidate.path);
        expect(paths).toContain("/workbench/:workspaceId");
        expect(paths).toContain("/workbench/:workspaceId/session/:sessionId");
        expect(paths).toContain("/workbench/:workspaceId/resources");
        expect(paths).toContain("/workbench/:workspaceId/members");
        expect(paths).not.toContain("/workbench/:workspaceId/overview");
        expect(paths).not.toContain("/workbench/:workspaceId/scratchpad");
        expect(paths).not.toContain("/workspace/:workspaceId");
        expect(paths).not.toContain("/workspace/:workspaceId/resources");
        expect(paths).not.toContain("/workspace/:workspaceId/members");
    });
});
