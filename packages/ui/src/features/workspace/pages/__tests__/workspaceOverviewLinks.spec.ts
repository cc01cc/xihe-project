import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import type * as apiModule from "../../../../composables/api";
import { i18n } from "../../../../i18n";
import { useAuthStore } from "../../../../stores/auth";
import { useSessionStore } from "../../../../stores/session";
import type { Session } from "../../../../types";
import { SEEDED_DEFAULT_WORKSPACE_DESCRIPTION } from "../../../../lib/workspaceName";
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
        push: vi.fn<(...args: unknown[]) => unknown>(),
        replace: vi.fn<(...args: unknown[]) => unknown>(),
        beforeEach: vi.fn<(...args: unknown[]) => unknown>(),
        afterEach: vi.fn<(...args: unknown[]) => unknown>(),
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
    const auth = useAuthStore();
    auth.workspace = {
        id: routeState.params.workspaceId,
        name: "Overview workspace",
        description: null,
    } as never;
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
    it("keeps the overview inside a controlled reading column with a flexible 3-column summary grid", async () => {
        const wrapper = mount(WorkspaceOverviewView, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        const content = wrapper.get('[data-testid="workspace-overview-content"]');
        expect(content.classes()).toContain("max-w-6xl");
        expect(content.classes()).not.toContain("max-w-5xl");
        expect(wrapper.get('[data-testid="workspace-overview-summaries"]').classes()).toContain(
            "lg:grid-cols-[repeat(3,minmax(0,1fr))]",
        );
        wrapper.unmount();
    });

    it("renders one page h1 and does not repeat the recent-sessions heading", async () => {
        const wrapper = mount(WorkspaceOverviewView, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        expect(wrapper.findAll("h1")).toHaveLength(1);
        expect(wrapper.get('[data-testid="workspace-overview-title"]').element.tagName).toBe("H1");
        expect(wrapper.text()).not.toContain(i18n.global.t("workspaceNav.breadcrumbLabel"));
        const headings = wrapper.findAll("h2").map((heading) => heading.text());
        expect(headings).toContain(i18n.global.t("workspace.overviewSessionsHeading"));
        expect(headings).toContain(i18n.global.t("workspace.overviewRecentSessions"));
        expect(
            headings.filter((text) => text === i18n.global.t("workspace.overviewRecentSessions")),
        ).toHaveLength(1);
        wrapper.unmount();
    });

    it("localizes the seeded default workspace description", async () => {
        useAuthStore().workspace = {
            id: routeState.params.workspaceId,
            name: "Default workspace",
            description: SEEDED_DEFAULT_WORKSPACE_DESCRIPTION,
        } as never;
        const wrapper = mount(WorkspaceOverviewView, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        const description = wrapper.get('[data-testid="workspace-overview-description"]');
        expect(description.text()).toBe(
            i18n.global.t("workspace.overviewSeededDefaultDescription"),
        );
        expect(description.text()).not.toContain("Seeded on first start");
        wrapper.unmount();
    });

    it("keeps the primary CTA as new-session and renders the recent-session section", async () => {
        const wrapper = mount(WorkspaceOverviewView, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        const sessions = wrapper.get('[data-testid="workspace-overview-open-sessions"]');
        expect(sessions.text()).toBe(i18n.global.t("sidebar.newChat"));
        await sessions.trigger("click");

        expect(
            wrapper.find('[data-testid="workspace-overview-recent-sessions"]').exists(),
            "the overview must render its recent-session section",
        ).toBe(true);
        expect(wrapper.emitted("new-session")).toHaveLength(1);
        expect(pushedPaths).toEqual([]);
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

    it("counts the same top-level sessions it renders and splits delegated children", async () => {
        const auth = useAuthStore();
        auth.workspace = {
            id: routeState.params.workspaceId,
            name: "Mock workspace",
        } as never;
        const store = useSessionStore();
        const first = {
            id: "11111111-1111-4111-8111-111111111112",
            title: "First",
            createdAt: "2026-12-01T00:00:00Z",
            updatedAt: "2026-12-03T00:00:00Z",
            workspaceId: routeState.params.workspaceId,
        } satisfies Session;
        const second = {
            ...first,
            id: "11111111-1111-4111-8111-111111111113",
            title: "Second",
            updatedAt: "2026-12-02T00:00:00Z",
        };
        const spawned = {
            ...first,
            id: "11111111-1111-4111-8111-111111111114",
            title: "Delegated child",
            kind: "SPAWN",
            spawnedFromSessionId: first.id,
            updatedAt: "2026-12-04T00:00:00Z",
        } satisfies Session;
        store.sessions = [spawned, first, second];

        const wrapper = mount(WorkspaceOverviewView, {
            global: { plugins: [i18n] },
        });
        await flushPromises();

        expect(wrapper.get('[data-testid="workspace-overview-session-count"]').text()).toBe("2");
        expect(
            wrapper.get('[data-testid="workspace-overview-delegated-session-count"]').text(),
        ).toContain("1");
        const rows = wrapper.findAll('[data-testid^="recent-sessions-item-"]');
        expect(rows).toHaveLength(2);
        expect(rows.map((row) => row.text()).join("\n")).not.toContain("Delegated child");
        wrapper.unmount();
    });
});
