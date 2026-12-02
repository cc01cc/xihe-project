import { beforeEach, describe, expect, it } from "vitest";
import {
    clearTabWorkspace,
    migrateLegacyWorkspace,
    readActiveRouteWorkspaceId,
    readActiveWorkspaceId,
    readTabWorkspace,
    readTabWorkspaceId,
    resetActiveRouteWorkspaceId,
    writeActiveRouteWorkspaceId,
    writeTabWorkspace,
    writeTabWorkspaceId,
} from "../workspaceContext";

beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
    resetActiveRouteWorkspaceId();
});

describe("workspaceContext", () => {
    it("reads and writes the tab workspace", () => {
        writeTabWorkspace({ id: "ws-1", name: "One" });
        expect(readTabWorkspaceId()).toBe("ws-1");
        expect(readTabWorkspace()?.name).toBe("One");
        expect(localStorage.getItem("xihe-workspace")).toBeNull();
    });

    it("updates the id while preserving the cached name", () => {
        writeTabWorkspace({ id: "ws-1", name: "One" });
        writeTabWorkspaceId("ws-2");
        expect(readTabWorkspace()).toMatchObject({ id: "ws-2", name: "One" });
    });

    it("migrates the legacy localStorage value once and removes it", () => {
        localStorage.setItem("xihe-workspace", JSON.stringify({ id: "legacy", name: "L" }));
        migrateLegacyWorkspace();
        expect(readTabWorkspaceId()).toBe("legacy");
        expect(localStorage.getItem("xihe-workspace")).toBeNull();
    });

    it("does not overwrite an existing tab workspace during migration", () => {
        writeTabWorkspace({ id: "tab", name: "T" });
        localStorage.setItem("xihe-workspace", JSON.stringify({ id: "legacy" }));
        migrateLegacyWorkspace();
        expect(readTabWorkspaceId()).toBe("tab");
        expect(localStorage.getItem("xihe-workspace")).toBeNull();
    });

    it("clears the tab key", () => {
        writeTabWorkspace({ id: "ws-1" });
        clearTabWorkspace();
        expect(readTabWorkspaceId()).toBeNull();
    });

    it("uses the committed route id instead of an early-written tab id", () => {
        writeTabWorkspace({ id: "ws-a" });
        writeActiveRouteWorkspaceId("ws-a");
        // 导航目标先写 B：过渡期旧 A 页面仍必须用已提交的 A。
        writeTabWorkspace({ id: "ws-b" });
        expect(readActiveRouteWorkspaceId()).toBe("ws-a");
        expect(readActiveWorkspaceId()).toBe("ws-a");
        expect(readTabWorkspaceId()).toBe("ws-b");
    });

    it("falls back to the tab id only before a route is committed", () => {
        resetActiveRouteWorkspaceId();
        writeTabWorkspace({ id: "ws-b" });
        expect(readActiveWorkspaceId()).toBe("ws-b");
        // 已确认是非工作区路由后，tab id 仍是全局资源的上下文来源。
        writeActiveRouteWorkspaceId(null);
        expect(readActiveWorkspaceId()).toBe("ws-b");
    });
});
