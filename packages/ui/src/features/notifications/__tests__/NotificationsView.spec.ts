import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import type { Pinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";

import { useAuthStore } from "../../../stores/auth";
import { i18n } from "../../../i18n";
import { messages as userQuestionMessages } from "../../../i18n/messages/userQuestions";
import { ApiError, request } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import { useAgentStore } from "../../../stores/agent";
import { useSessionStore } from "../../../stores/session";
import { useUserQuestionsStore } from "../../workspace/stores/userQuestions";
import { useSecurityNotices } from "../useSecurityNotices";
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

function flattenKeys(value: unknown, prefix = ""): string[] {
    if (!value || typeof value !== "object") return [prefix];
    return Object.entries(value as Record<string, unknown>).flatMap(([key, child]) =>
        flattenKeys(child, prefix ? `${prefix}.${key}` : key),
    );
}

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
    sessionStorage.clear();
    sessionStorage.setItem(
        "xihe-workspace",
        JSON.stringify({ id: "55555555-5555-4555-8555-555555555555" }),
    );
    useAuthStore().$patch({ user: { id: "user-a" } as never });
    useSecurityNotices().dispose();
    requestMock.mockImplementation(async (url) => {
        if (String(url).startsWith("/announcements/subscriptions")) return [];
        if (String(url).startsWith("/announcements")) return [];
        if (String(url).startsWith("/user-notifications/security-access")) {
            return { items: [], unreadCount: 0, nextCursor: null };
        }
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
    it("separation: shows security-access notices beside the existing groups", async () => {
        requestMock.mockImplementation(async (url) => {
            if (String(url).startsWith("/announcements/subscriptions")) return [];
            if (String(url).startsWith("/announcements")) return [];
            if (String(url).startsWith("/user-notifications/security-access")) {
                return {
                    items: [
                        {
                            id: "77777777-7777-4777-8777-777777777777",
                            notificationType: "agent_owner_access",
                            actorUserId: "11111111-1111-4111-8111-111111111111",
                            agentPrincipalId: null,
                            resourceType: "memory",
                            resourceId: "memory-1",
                            reason: "review request",
                            result: "allowed",
                            accessedAt: "2026-12-06T04:00:00Z",
                            readAt: null,
                        },
                    ],
                    unreadCount: 1,
                    nextCursor: null,
                };
            }
            return [];
        });

        const { wrapper } = await mountPage();

        expect(wrapper.find('[data-testid="notifications-security-access"]').exists()).toBe(true);
        expect(
            wrapper
                .find(
                    '[data-testid="notifications-security-access-77777777-7777-4777-8777-777777777777"]',
                )
                .exists(),
        ).toBe(true);
        expect(
            wrapper.get('[data-testid="notifications-security-access-unread"]').text(),
        ).toContain("1");
        expect(wrapper.find('[data-testid="notifications-security-access-empty"]').exists()).toBe(
            false,
        );
    });

    it("security-access empty state stays distinct from page loading", async () => {
        const { wrapper } = await mountPage();
        expect(wrapper.find('[data-testid="notifications-security-access-empty"]').exists()).toBe(
            true,
        );
        expect(wrapper.find('[data-testid="notifications-security-access-loading"]').exists()).toBe(
            false,
        );
    });

    it("security-access 403 走既有 notifications-forbidden，不显示为错误或空态", async () => {
        requestMock.mockImplementation(async (url) => {
            if (String(url).startsWith("/announcements/subscriptions")) return [];
            if (String(url).startsWith("/announcements")) return [];
            if (String(url).startsWith("/user-notifications/security-access")) {
                throw new ApiError({
                    status: 403,
                    code: "FORBIDDEN",
                    detail: "denied",
                    requestId: "test-request",
                });
            }
            return [];
        });
        const { wrapper } = await mountPage();
        expect(wrapper.find('[data-testid="notifications-forbidden"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="notifications-security-access-error"]').exists()).toBe(
            false,
        );
        expect(wrapper.find('[data-testid="notifications-security-access-empty"]').exists()).toBe(
            false,
        );
    });

    it("keeps notification-page keys identical in zh-Hans and en", () => {
        const zh = flattenKeys(userQuestionMessages["zh-Hans"].userQuestions);
        const en = flattenKeys(userQuestionMessages.en.userQuestions);
        expect(en.sort()).toEqual(zh.sort());
    });

    it("does not leak Chinese or bare keys anywhere on the English page", async () => {
        const previousLocale = i18n.global.locale.value;
        i18n.global.locale.value = "en";
        try {
            const { wrapper } = await mountPage();
            const page = wrapper.get('[data-testid="notifications-page"]').text();
            expect(page).not.toMatch(/[\u3400-\u9fff]/);
            expect(page).not.toContain("userQuestions.");
        } finally {
            i18n.global.locale.value = previousLocale;
        }
    });

    it("renders announcement chrome in English without Chinese or bare keys", async () => {
        const previousLocale = i18n.global.locale.value;
        i18n.global.locale.value = "en";
        try {
            const { wrapper } = await mountPage();
            const section = wrapper.get('[data-testid="notifications-announcements"]');
            expect(section.text()).toContain("Announcements");
            expect(section.text()).toContain("Publish announcement");
            expect(section.text()).not.toMatch(/[\u3400-\u9fff]/);
            expect(section.text()).not.toContain("userQuestions.announcements");

            await wrapper
                .get('[data-testid="notifications-announcements-publish"]')
                .trigger("click");
            await flushPromises();
            const composer = wrapper.get('[data-testid="notifications-announcements-composer"]');
            expect(composer.text()).toContain("Workspace");
            expect(composer.text()).toContain("Channel");
            expect(composer.text()).toContain("Visibility");
            expect(composer.text()).not.toMatch(/[\u3400-\u9fff]/);
        } finally {
            i18n.global.locale.value = previousLocale;
        }
    });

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
                workspaceId: "55555555-5555-4555-8555-555555555555",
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

    it("does not query workspace-scoped approvals without a workspace context", async () => {
        sessionStorage.clear();
        const agent = useAgentStore();
        const { wrapper, router } = await mountPage();

        expect(agent.refreshPendingApprovals).not.toHaveBeenCalled();
        expect(wrapper.find('[data-testid="notifications-approvals-unavailable"]').exists()).toBe(
            true,
        );
        expect(wrapper.find('[data-testid="notifications-approvals-empty"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="notifications-approvals-total"]').exists()).toBe(false);
        // 审批投影不可读时不能把整页判成「确实没有待办」。
        expect(wrapper.find('[data-testid="notifications-empty"]').exists()).toBe(false);
        // 页面留在 /notifications，不触发全局 409 回弹。
        expect(router.currentRoute.value.path).toBe("/notifications");
    });

    it("opens an approval through the session route instead of creating a second detail surface", async () => {
        const agent = useAgentStore();
        agent.pendingApprovalSummaries = [
            {
                sessionId: "44444444-4444-4444-8444-444444444444",
                workspaceId: "55555555-5555-4555-8555-555555555555",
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

    it("locates a pending question at its run anchor in the session", async () => {
        const row = question();
        const questions = useUserQuestionsStore();
        questions.items = [row];
        const session = useSessionStore();
        vi.spyOn(session, "loadSession").mockResolvedValue({
            id: row.sessionId,
            workspaceId: "55555555-5555-4555-8555-555555555555",
        } as never);

        const { wrapper, router } = await mountPage();
        await wrapper.get(`[data-testid="notifications-go-answer-${row.id}"]`).trigger("click");
        await flushPromises();

        expect(router.currentRoute.value.path).toBe(
            `/workbench/55555555-5555-4555-8555-555555555555/session/${row.sessionId}`,
        );
        expect(router.currentRoute.value.query.focus).toBe(`run:${row.runId}`);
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
        expect(
            row
                .get(`[data-testid="notifications-announcement-link-${announcementId}"]`)
                .attributes("href"),
        ).toBe(
            `/notifications?section=announcements&focus=${encodeURIComponent(
                `announcement:${announcementId}`,
            )}`,
        );
        wrapper.unmount();
    });
});
