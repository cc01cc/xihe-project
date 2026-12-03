import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import type { Pinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";

import { i18n } from "../../../i18n";
import { request } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import { useAgentStore } from "../../../stores/agent";
import { useSessionStore } from "../../../stores/session";
import { useUserQuestionsStore } from "../../workspace/stores/userQuestions";
import NotificationsView from "../pages/NotificationsView.vue";

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: vi.fn<typeof request>(),
    };
});

const requestMock = vi.mocked(request);
let pinia: Pinia;

function question() {
    return {
        id: "22222222-2222-4222-8222-222222222222",
        sessionId: "11111111-1111-4111-8111-111111111111",
        runId: "33333333-3333-4333-8333-333333333333",
        state: "pending" as const,
        prompt: "Continue?",
        answer: null,
        expiresAt: null,
        createdAt: "2026-11-06T12:00:00Z",
        firstDeliveredAt: null,
        settledAt: null,
    };
}

function createTestRouter() {
    return createRouter({
        history: createMemoryHistory(),
        routes: [
            {
                path: "/notifications",
                component: { template: "<div />" },
            },
            {
                path: "/workbench/:workspaceId/session/:sessionId",
                component: { template: "<div />" },
            },
        ],
    });
}

async function mountPage(path = "/notifications") {
    const router = createTestRouter();
    await router.push(path);
    await router.isReady();
    const wrapper = mount(NotificationsView, {
        global: {
            plugins: [router, i18n, pinia],
            stubs: {
                UserQuestionCard: {
                    template: '<div data-testid="question-card-stub" />',
                },
            },
        },
    });
    await flushPromises();
    return { wrapper, router };
}

beforeEach(() => {
    pinia = createPinia();
    setActivePinia(pinia);
    vi.clearAllMocks();
    requestMock.mockImplementation(async (url) => {
        if (String(url).startsWith("/announcements/subscriptions")) return [];
        if (String(url).startsWith("/announcements")) return [];
        return [];
    });
    const questions = useUserQuestionsStore();
    questions.items = [];
    questions.pendingCount = 0;
    questions.loading = false;
    vi.spyOn(questions, "reload").mockResolvedValue();
    const agent = useAgentStore();
    agent.pendingApprovalSummaries = [];
    agent.pendingApprovalsLoading = false;
    agent.pendingApprovalsError = null;
    vi.spyOn(agent, "refreshPendingApprovals").mockResolvedValue([]);
});

describe("NotificationsView", () => {
    it("keeps a single focusable main landmark for the notifications page", async () => {
        const { wrapper } = await mountPage();

        expect(wrapper.findAll("#main-content")).toHaveLength(1);
        expect(wrapper.get("#main-content").element.tagName).toBe("MAIN");
        expect(wrapper.get("#main-content").attributes("tabindex")).toBe("-1");
    });

    it("aggregates pending questions and pending approvals on the notification parent page", async () => {
        const questions = useUserQuestionsStore();
        questions.items = [question()];
        questions.pendingCount = 1;
        const agent = useAgentStore();
        agent.pendingApprovalSummaries = [
            {
                sessionId: "44444444-4444-4444-8444-444444444444",
                count: 2,
                oldestRequestedAt: "2026-11-06T12:00:00Z",
            },
        ];

        const { wrapper } = await mountPage();

        expect(wrapper.find('[data-testid="notifications-questions"]').exists()).toBe(true);
        expect(wrapper.findAll('[data-testid="question-card-stub"]')).toHaveLength(1);
        expect(wrapper.find('[data-testid="notifications-approvals-total"]').text()).toContain("2");
        expect(
            wrapper
                .find(
                    '[data-testid="notifications-approval-row-44444444-4444-4444-8444-444444444444"]',
                )
                .exists(),
        ).toBe(true);
        expect(wrapper.find('[data-testid="notifications-empty"]').exists()).toBe(false);
    });

    it("distinguishes a real empty state from a loading state", async () => {
        const { wrapper } = await mountPage();

        expect(wrapper.find('[data-testid="notifications-empty"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="notifications-questions-empty"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="notifications-approvals-empty"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="notifications-loading"]').exists()).toBe(false);
    });

    it("opens an approval through the session route instead of creating a second detail surface", async () => {
        const agent = useAgentStore();
        agent.pendingApprovalSummaries = [
            {
                sessionId: "44444444-4444-4444-8444-444444444444",
                count: 1,
                oldestRequestedAt: "2026-11-06T12:00:00Z",
            },
        ];
        const session = useSessionStore();
        vi.spyOn(session, "loadSession").mockResolvedValue({
            id: "44444444-4444-4444-8444-444444444444",
            workspaceId: "55555555-5555-4555-8555-555555555555",
        } as never);

        const { wrapper, router } = await mountPage();
        await wrapper
            .get(
                '[data-testid="notifications-approvals-open-44444444-4444-4444-8444-444444444444"]',
            )
            .trigger("click");
        await flushPromises();

        expect(session.loadSession).toHaveBeenCalledWith("44444444-4444-4444-8444-444444444444");
        expect(router.currentRoute.value.path).toBe(
            "/workbench/55555555-5555-4555-8555-555555555555/session/44444444-4444-4444-8444-444444444444",
        );
    });

    it("expands and marks the announcement addressed by the shared focus contract", async () => {
        const announcementId = "66666666-6666-4666-8666-666666666666";
        requestMock.mockImplementation(async (url) => {
            if (String(url).startsWith("/announcements/subscriptions")) return [];
            if (String(url).startsWith("/announcements")) {
                return [
                    {
                        id: announcementId,
                        workspaceId: null,
                        channel: "broadcast",
                        title: "Release note",
                        body: "The focused announcement body.",
                        visibility: "instance",
                        notify: "none",
                        authorId: "user-1",
                        authorType: "human",
                        createdAt: "2026-12-03T00:00:00Z",
                        read: true,
                    },
                ];
            }
            return [];
        });

        const { wrapper } = await mountPage(
            `/notifications?section=announcements&focus=announcement:${announcementId}`,
        );

        const row = wrapper.get(`[data-testid="notifications-announcement-${announcementId}"]`);
        expect(row.attributes("data-focused")).toBe("true");
        expect(row.text()).toContain("The focused announcement body.");
        wrapper.unmount();
    });
});
