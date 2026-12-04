import { describe, expect, it } from "vitest";
import {
    TAB_WORKSPACE_VIEW_PREFIX,
    clearAllTabWorkspaceViews,
    clearTabWorkspaceViewsForUser,
    patchTabSessionView,
    readTabSessionView,
    readTabWorkspaceDocument,
    tabWorkspaceViewKey,
} from "../useTabWorkspaceView";

class MemoryStorage implements Storage {
    private readonly values = new Map<string, string>();

    get length(): number {
        return this.values.size;
    }

    clear(): void {
        this.values.clear();
    }

    getItem(key: string): string | null {
        return this.values.get(key) ?? null;
    }

    key(index: number): string | null {
        return [...this.values.keys()][index] ?? null;
    }

    removeItem(key: string): void {
        this.values.delete(key);
    }

    setItem(key: string, value: string): void {
        this.values.set(key, value);
    }
}

describe("task-1868 · tab-private workbench view", () => {
    it("keys the store by user and workspace", () => {
        expect(tabWorkspaceViewKey("user-1", "workspace-1")).toBe(
            `${TAB_WORKSPACE_VIEW_PREFIX}user-1:workspace-1`,
        );
    });

    it("keeps sessions independent and merges partial patches", () => {
        const storage = new MemoryStorage();
        patchTabSessionView(
            "user-1",
            "workspace-1",
            "session-a",
            {
                mainTabs: ["session:session-a:chat", "pane:main:code"],
                activeMainTab: "pane:main:code",
                rightTabs: ["code"],
                activeRightTab: "code",
            },
            storage,
        );
        patchTabSessionView(
            "user-1",
            "workspace-1",
            "session-b",
            { rightTabs: ["monitor"], activeRightTab: "monitor" },
            storage,
        );
        patchTabSessionView(
            "user-1",
            "workspace-1",
            "session-a",
            { dockCollapsed: false, treeCollapsed: true, activeColumn: "right" },
            storage,
        );

        expect(readTabSessionView("user-1", "workspace-1", "session-a", storage)).toMatchObject({
            mainTabs: ["session:session-a:chat", "pane:main:code"],
            activeMainTab: "pane:main:code",
            rightTabs: ["code"],
            activeRightTab: "code",
            dockCollapsed: false,
            treeCollapsed: true,
            activeColumn: "right",
        });
        expect(readTabSessionView("user-1", "workspace-1", "session-b", storage)).toMatchObject({
            rightTabs: ["monitor"],
            activeRightTab: "monitor",
            dockCollapsed: true,
        });
    });

    it("copies no view state between browser tabs", () => {
        const tabA = new MemoryStorage();
        const tabB = new MemoryStorage();

        patchTabSessionView(
            "user-1",
            "workspace-1",
            "session-a",
            {
                rightTabs: ["code"],
                activeRightTab: "code",
                activeColumn: "main",
                treeCollapsed: false,
                dockCollapsed: false,
            },
            tabA,
        );

        expect(readTabSessionView("user-1", "workspace-1", "session-a", tabB)).toBeNull();
        patchTabSessionView(
            "user-1",
            "workspace-1",
            "session-a",
            {
                rightTabs: ["monitor"],
                activeRightTab: "monitor",
                activeColumn: "right",
                treeCollapsed: true,
                dockCollapsed: false,
            },
            tabB,
        );

        expect(readTabSessionView("user-1", "workspace-1", "session-a", tabA)).toMatchObject({
            rightTabs: ["code"],
            activeRightTab: "code",
            activeColumn: "main",
            treeCollapsed: false,
        });
        expect(readTabSessionView("user-1", "workspace-1", "session-a", tabB)).toMatchObject({
            rightTabs: ["monitor"],
            activeRightTab: "monitor",
            activeColumn: "right",
            treeCollapsed: true,
        });
    });

    it("drops invalid ids and repairs stale active tabs", () => {
        const storage = new MemoryStorage();
        patchTabSessionView(
            "user-1",
            "workspace-1",
            "session-a",
            {
                mainTabs: ["session:session-a:chat", "agents", "session:session-a:chat"],
                activeMainTab: "agents" as never,
                rightTabs: ["code", "agents" as never],
                activeRightTab: "agents" as never,
            },
            storage,
        );

        expect(readTabSessionView("user-1", "workspace-1", "session-a", storage)).toMatchObject({
            mainTabs: ["session:session-a:chat"],
            activeMainTab: null,
            rightTabs: ["code"],
            activeRightTab: null,
        });
    });

    it("clears only the signed-out user, then supports a full test reset", () => {
        const storage = new MemoryStorage();
        patchTabSessionView("user-1", "workspace-1", "session-a", {}, storage);
        patchTabSessionView("user-2", "workspace-1", "session-a", {}, storage);

        clearTabWorkspaceViewsForUser("user-1", storage);
        expect(readTabWorkspaceDocument("user-1", "workspace-1", storage).sessions).toEqual({});
        expect(
            readTabWorkspaceDocument("user-2", "workspace-1", storage).sessions["session-a"],
        ).toBeDefined();

        clearAllTabWorkspaceViews(storage);
        expect(storage.length).toBe(0);
    });
});
