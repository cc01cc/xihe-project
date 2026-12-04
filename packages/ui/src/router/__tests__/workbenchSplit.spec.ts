import { describe, expect, it, vi } from "vitest";
import { mount } from "@vue/test-utils";
import WorkbenchView from "../../features/workspace/pages/WorkbenchView.vue";
import SessionWorkspaceView from "../../features/workspace/pages/SessionWorkspaceView.vue";
import router from "../index";

vi.mock("../../features/workspace/pages/WorkspaceRootView.vue", () => ({
    default: {
        template: '<div data-testid="workspace-root-surface" />',
    },
}));

vi.mock("../../features/workspace/pages/WorkspaceView.vue", () => ({
    default: {
        template: '<div data-testid="workspace-workbench" />',
    },
}));

describe("workbench page split", () => {
    it("mounts distinct page wrappers: workspace root vs session workbench", () => {
        const workbench = mount(WorkbenchView);
        const session = mount(SessionWorkspaceView);

        expect(workbench.find('[data-testid="workspace-root-surface"]').exists()).toBe(true);
        expect(workbench.find('[data-testid="workspace-workbench"]').exists()).toBe(false);
        expect(session.find('[data-testid="workspace-workbench"]').exists()).toBe(true);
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
