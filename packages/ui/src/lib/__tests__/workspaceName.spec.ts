import { describe, expect, it } from "vitest";
import { shortId } from "../shortId";
import { workspaceDisplayName } from "../workspaceName";

const WORKSPACE_ID = "55555555-5555-4555-8555-555555555555";

describe("workspaceDisplayName（task-1753）", () => {
    it("有名字时原样返回（不截断）", () => {
        expect(workspaceDisplayName(WORKSPACE_ID, "演示工作区")).toBe("演示工作区");
    });

    it("缺名回退短 id，而不是完整 UUID 或泛称「工作区」", () => {
        const fallback = workspaceDisplayName(WORKSPACE_ID, null);
        expect(fallback).toBe(shortId(WORKSPACE_ID));
        expect(fallback).not.toBe(WORKSPACE_ID);
        expect(fallback).not.toBe("工作区");
        expect(fallback.length).toBeLessThan(WORKSPACE_ID.length);
    });

    it("空白名字按缺名处理（两个工作区仍可区分）", () => {
        expect(workspaceDisplayName(WORKSPACE_ID, "   ")).toBe(shortId(WORKSPACE_ID));
    });

    it("没有 id 时返回空串，不伪造上下文", () => {
        expect(workspaceDisplayName(null, null)).toBe("");
        expect(workspaceDisplayName(undefined, "")).toBe("");
    });
});
