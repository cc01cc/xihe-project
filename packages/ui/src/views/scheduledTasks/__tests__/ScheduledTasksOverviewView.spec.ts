import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter, type Router } from "vue-router";
import { ApiError } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import { i18n } from "../../../i18n";
import type { ScheduledTask } from "../../../types";
import ScheduledTasksOverviewView from "../ScheduledTasksOverviewView.vue";

const apiMocks = vi.hoisted(() => ({
    request: vi.fn<(path: string) => Promise<unknown>>(),
    listWorkspaces: vi.fn<typeof apiModule.api.listWorkspaces>(),
}));

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: apiMocks.request,
        api: { ...actual.api, listWorkspaces: apiMocks.listWorkspaces },
    };
});

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const OTHER_WORKSPACE_ID = "22222222-2222-4222-8222-222222222222";

function task(overrides: Partial<ScheduledTask> = {}): ScheduledTask {
    return {
        id: "66666666-6666-4666-8666-666666666666",
        triggerKind: "cron",
        cronExpr: "0 9 * * *",
        timezone: "UTC",
        targetKind: "session_wakeup",
        targetSessionId: "33333333-3333-4333-8333-333333333333",
        prompt: "Morning report",
        status: "scheduled",
        nextFireAt: "2026-12-04T09:00:00Z",
        expiresAt: null,
        missedCount: 0,
        lastMissedAt: null,
        missedReason: null,
        lastRunId: null,
        createdBy: { name: "alice@example.com", type: "human" },
        createdAt: "2026-12-03T00:00:00Z",
        updatedAt: "2026-12-03T00:00:00Z",
        ...overrides,
    };
}

function page(
    tasks: Array<{ workspaceId: string | null; origin: "user" | "system"; task: ScheduledTask }>,
    options: { hasMore?: boolean; nextCursor?: string | null } = {},
) {
    return {
        size: 200,
        hasMore: options.hasMore ?? false,
        nextCursor: options.nextCursor ?? null,
        tasks,
    };
}

function makeRouter(): Router {
    return createRouter({
        history: createMemoryHistory(),
        routes: [
            { path: "/", component: { template: "<div />" } },
            { path: "/scheduled-tasks", component: { template: "<div />" } },
            { path: "/workspace", redirect: "/workbench" },
            { path: "/workbench", component: { template: "<div />" } },
            {
                path: "/workbench/:workspaceId/scheduled-tasks",
                component: { template: "<div />" },
            },
        ],
    });
}

async function mountPage() {
    const pinia = createPinia();
    setActivePinia(pinia);
    const router = makeRouter();
    await router.push("/scheduled-tasks");
    await router.isReady();
    const wrapper = mount(ScheduledTasksOverviewView, {
        attachTo: document.body,
        global: { plugins: [i18n, router, pinia] },
    });
    await flushPromises();
    await flushPromises();
    return { wrapper, router };
}

beforeEach(() => {
    vi.clearAllMocks();
    apiMocks.listWorkspaces.mockResolvedValue([]);
});

describe("ScheduledTasksOverviewView", () => {
    it("reads the aggregate endpoint and renders a real empty state", async () => {
        apiMocks.request.mockResolvedValue(page([]));
        const { wrapper, router } = await mountPage();

        expect(apiMocks.request).toHaveBeenCalledWith("/scheduled-tasks?size=200");
        expect(wrapper.find('[data-testid="scheduled-tasks-overview-empty"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="scheduled-tasks-not-wired"]').exists()).toBe(false);
        expect(wrapper.text()).not.toContain("任务数据还没接入");
        expect(wrapper.text()).not.toContain("暂无数据");

        const action = wrapper.get('[data-testid="scheduled-tasks-overview-empty-action"]');
        expect(action.attributes("href")).toBe("/workspace");
        await action.trigger("click");
        await flushPromises();
        expect(router.currentRoute.value.path).toBe("/workbench");
        wrapper.unmount();
    });

    it("renders tasks from every visible workspace with workspace, creator and action semantics", async () => {
        apiMocks.request.mockResolvedValue(
            page([
                { workspaceId: WORKSPACE_ID, origin: "user", task: task() },
                {
                    workspaceId: OTHER_WORKSPACE_ID,
                    origin: "system",
                    task: task({
                        id: "77777777-7777-4777-8777-777777777777",
                        triggerKind: "interval",
                        cronExpr: null,
                        targetKind: "job_dispatch",
                        targetSessionId: null,
                        prompt: "Nightly cleanup",
                        status: "missed",
                        createdBy: { name: "builder-agent", type: "agent" },
                    }),
                },
            ]),
        );
        apiMocks.listWorkspaces.mockResolvedValue([
            { id: WORKSPACE_ID, name: "Alpha workspace" },
            { id: OTHER_WORKSPACE_ID, name: "Beta workspace" },
        ]);
        const { wrapper } = await mountPage();

        expect(wrapper.findAll('[data-testid="scheduled-tasks-overview-row"]')).toHaveLength(2);
        expect(wrapper.text()).toContain("Alpha workspace");
        expect(wrapper.text()).toContain("Beta workspace");
        expect(wrapper.text()).toContain("Morning report");
        expect(wrapper.text()).toContain("Nightly cleanup");
        expect(wrapper.text()).toContain("alice@example.com");
        expect(wrapper.text()).toContain("builder-agent");
        expect(wrapper.text()).toContain("cron 周期");
        expect(wrapper.text()).toContain("固定间隔");
        expect(wrapper.text()).toContain("会话唤醒");
        expect(wrapper.text()).toContain("任务执行");

        const links = wrapper.findAll('[data-testid="scheduled-tasks-overview-workspace-link"]');
        expect(links[0]?.attributes("href")).toBe(`/workbench/${WORKSPACE_ID}/scheduled-tasks`);
        expect(links[1]?.attributes("href")).toBe(
            `/workbench/${OTHER_WORKSPACE_ID}/scheduled-tasks`,
        );
        wrapper.unmount();
    });

    it("follows every aggregate cursor instead of truncating at the first page", async () => {
        apiMocks.request
            .mockResolvedValueOnce(
                page([{ workspaceId: WORKSPACE_ID, origin: "user", task: task() }], {
                    hasMore: true,
                    nextCursor: "next-page",
                }),
            )
            .mockResolvedValueOnce(
                page([
                    {
                        workspaceId: OTHER_WORKSPACE_ID,
                        origin: "user",
                        task: task({
                            id: "77777777-7777-4777-8777-777777777777",
                            prompt: "Second page task",
                        }),
                    },
                ]),
            );
        const { wrapper } = await mountPage();

        expect(apiMocks.request).toHaveBeenNthCalledWith(1, "/scheduled-tasks?size=200");
        expect(apiMocks.request).toHaveBeenNthCalledWith(
            2,
            "/scheduled-tasks?size=200&cursor=next-page",
        );
        expect(wrapper.findAll('[data-testid="scheduled-tasks-overview-row"]')).toHaveLength(2);
        expect(wrapper.text()).toContain("Second page task");
        wrapper.unmount();
    });

    it("keeps the diagnostic error surface and retries the same aggregate read", async () => {
        apiMocks.request.mockRejectedValueOnce(
            new ApiError({
                status: 500,
                code: "SCHEDULED_OVERVIEW_FAILED",
                detail: "API error 500",
                requestId: "request-1",
            }),
        );
        const { wrapper } = await mountPage();

        expect(wrapper.find('[data-testid="scheduled-tasks-overview-error"]').exists()).toBe(true);
        const copy = wrapper.get('[data-testid="scheduled-tasks-overview-error-copy"]');
        expect(copy.text()).not.toContain("SCHEDULED_OVERVIEW_FAILED");
        expect(copy.text()).not.toMatch(/API error \d+/);

        apiMocks.request.mockResolvedValueOnce(page([]));
        await wrapper.get('[data-testid="scheduled-tasks-overview-retry"]').trigger("click");
        await flushPromises();
        await flushPromises();

        expect(apiMocks.request).toHaveBeenCalledTimes(2);
        expect(wrapper.find('[data-testid="scheduled-tasks-overview-empty"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("renders the English empty state without internal identifiers", async () => {
        apiMocks.request.mockResolvedValue(page([]));
        const { wrapper } = await mountPage();
        const globalLocale = i18n.global.locale as unknown as { value: string };
        const original = globalLocale.value;
        try {
            globalLocale.value = "en";
            await flushPromises();
            const text = wrapper.text();
            expect(text).toContain("No automations yet");
            expect(text).not.toMatch(/\/api\/v1/);
            expect(text).not.toMatch(/task-\d+/);
        } finally {
            globalLocale.value = original;
            wrapper.unmount();
        }
    });
});
