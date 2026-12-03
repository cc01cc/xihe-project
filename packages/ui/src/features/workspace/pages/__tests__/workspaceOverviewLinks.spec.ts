import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import type * as apiModule from "../../../../composables/api";
import { i18n } from "../../../../i18n";
import WorkspaceOverviewView from "../WorkspaceOverviewView.vue";

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getWorkspaceEnvironment: vi.fn<typeof actual.api.getWorkspaceEnvironment>(),
            listWorkspaceMembers: vi.fn<typeof actual.api.listWorkspaceMembers>(),
            getWorkspaceAgents: vi.fn<typeof actual.api.getWorkspaceAgents>(),
        },
    };
});

const routeState = vi.hoisted(() => ({
    params: { workspaceId: "11111111-1111-4111-8111-111111111111" } as Record<string, string>,
}));
const pushedPaths = vi.hoisted(() => [] as string[]);

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn(),
        replace: vi.fn(),
        beforeEach: vi.fn(),
        afterEach: vi.fn(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    useRoute: () => routeState,
    useRouter: () => ({
        push: (target: string) => {
            pushedPaths.push(target);
        },
    }),
    onBeforeRouteLeave: () => undefined,
    onBeforeRouteUpdate: () => undefined,
}));

const apiMock = vi.mocked((await import("../../../../composables/api")).api, true);

beforeEach(() => {
    setActivePinia(createPinia());
    vi.clearAllMocks();
    pushedPaths.length = 0;
    apiMock.getWorkspaceEnvironment.mockResolvedValue({
        workspaceId: routeState.params.workspaceId,
        status: "ready",
        executionMode: "host",
    } as never);
    apiMock.listWorkspaceMembers.mockResolvedValue([]);
    apiMock.getWorkspaceAgents.mockResolvedValue([]);
});

describe("WorkspaceOverviewView navigation", () => {
    it("keeps the primary CTA and recent-sessions link aimed at the workspace session index", async () => {
        const wrapper = mount(WorkspaceOverviewView, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        const sessions = wrapper.get('[data-testid="workspace-overview-open-sessions"]');
        expect(sessions.text()).toBe(i18n.global.t("workspace.overviewOpenWorkbench"));
        await sessions.trigger("click");

        const recentSessions = wrapper
            .get('[data-testid="workspace-overview-sessions"]')
            .findAll("button")
            .find((button) => button.text() === i18n.global.t("workspace.overviewSeeDetail"));
        expect(
            recentSessions,
            "the recent-sessions card must expose its detail entry",
        ).toBeTruthy();
        await recentSessions!.trigger("click");

        expect(pushedPaths).toEqual([
            `/workbench/${routeState.params.workspaceId}`,
            `/workbench/${routeState.params.workspaceId}`,
        ]);
        wrapper.unmount();
    });

    it("routes environment and member detail links to their own workspace pages", async () => {
        const wrapper = mount(WorkspaceOverviewView, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        const detail = i18n.global.t("workspace.overviewSeeDetail");
        const environment = wrapper
            .get('[data-testid="workspace-overview-environment"]')
            .findAll("button")
            .find((button) => button.text() === detail);
        expect(environment, "the environment card must expose its detail entry").toBeTruthy();
        await environment!.trigger("click");

        const members = wrapper
            .get('[data-testid="workspace-overview-members"]')
            .findAll("button")
            .find((button) => button.text() === detail);
        expect(members, "the members card must expose its detail entry").toBeTruthy();
        await members!.trigger("click");

        expect(pushedPaths).toEqual([
            `/workbench/${routeState.params.workspaceId}/environment`,
            `/workbench/${routeState.params.workspaceId}/members`,
        ]);
        wrapper.unmount();
    });
});
