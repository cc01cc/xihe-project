import { describe, expect, it, vi } from "vitest";
import { mount } from "@vue/test-utils";

vi.mock("../../features/workspace/pages/WorkspaceView.vue", () => ({
    default: {
        props: { mode: { type: String, default: "" } },
        template: '<div data-testid="workspace-surface" :data-mode="mode" />',
    },
}));

import WorkbenchView from "../../features/workspace/pages/WorkbenchView.vue";
import SessionWorkspaceView from "../../features/workspace/pages/SessionWorkspaceView.vue";
import router from "../index";

describe("workbench page split", () => {
    it("mounts distinct wrappers with explicit page modes", () => {
        const workbench = mount(WorkbenchView);
        const session = mount(SessionWorkspaceView);

        expect(workbench.get('[data-testid="workspace-surface"]').attributes("data-mode")).toBe(
            "workbench",
        );
        expect(session.get('[data-testid="workspace-surface"]').attributes("data-mode")).toBe(
            "session",
        );
    });

    it("maps the workbench root and /session/:id to different route components", async () => {
        const workbench = router.getRoutes().find((route) => route.name === "workbench-workspace");
        const session = router.getRoutes().find((route) => route.name === "workbench-session");

        const loadWorkbench = workbench?.components?.default as
            | (() => Promise<{ default: { __name?: string } }>)
            | undefined;
        const loadSession = session?.components?.default as
            | (() => Promise<{ default: { __name?: string } }>)
            | undefined;

        expect(loadWorkbench).toBeTypeOf("function");
        expect(loadSession).toBeTypeOf("function");
        expect(loadWorkbench).not.toBe(loadSession);
        expect((await loadWorkbench!()).default.__name).toBe("WorkbenchView");
        expect((await loadSession!()).default.__name).toBe("SessionWorkspaceView");
    });
});
