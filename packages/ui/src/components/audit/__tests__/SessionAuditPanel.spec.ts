import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import { api, ApiError } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import type { AuditListFilters, AuditListResponse } from "../../../types";
import SessionAuditPanel from "../SessionAuditPanel.vue";
import { notifySessionEvent } from "../../../features/workspace/chat/sessionEvents";
import { useChatStore } from "../../../features/workspace/chat/stores/chat";
import { useSessionParticipantsStore } from "../../../features/workspace/stores/sessionParticipants";
import { runShortCode } from "../../../features/workspace/chat/runView";
import { clearRequestedAuditRun, requestAuditRun } from "../auditNavigation";

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            listAuditEntries: vi.fn<typeof apiModule.api.listAuditEntries>(),
            getAuditEntry: vi.fn<typeof apiModule.api.getAuditEntry>(),
        },
    };
});

function list(entries: AuditListResponse["entries"] = []): AuditListResponse {
    return { entries, page: 0, size: 20, totalElements: entries.length, totalPages: 1 };
}

function mountPanel(sessionId: string | null = "session-1") {
    return mount(SessionAuditPanel, {
        props: { sessionId },
        global: { plugins: [i18n] },
    });
}

describe("SessionAuditPanel — 默认 scope 与会话过滤", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
        vi.resetAllMocks();
    });

    it("默认只用当前 sessionId，不带 workspaceId / principalId", async () => {
        vi.mocked(api.listAuditEntries).mockResolvedValue(list());
        const wrapper = mountPanel("session-1");
        await flushPromises();

        const calls = vi.mocked(api.listAuditEntries).mock.calls.map(([filters]) => filters);
        expect(calls).toHaveLength(3);
        for (const filters of calls) {
            expect(filters).toMatchObject({ sessionId: "session-1", page: 0, size: 20 });
            expect(filters).not.toHaveProperty("workspaceId");
            expect(filters).not.toHaveProperty("principalId");
        }
        expect(calls.map((filters) => filters!.type).sort()).toEqual([
            "approval",
            "chat_run",
            "mcp_invocation",
        ]);
        wrapper.unmount();
    });

    it("空列表显示「暂无记录」，不显示无权限", async () => {
        vi.mocked(api.listAuditEntries).mockResolvedValue(list());
        const wrapper = mountPanel();
        await flushPromises();

        expect(wrapper.find('[data-testid="session-audit-empty"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="session-audit-denied"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="session-audit-failed"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("会话 run 完成后重新拉取，不需要切换会话", async () => {
        vi.mocked(api.listAuditEntries).mockResolvedValue(list());
        const wrapper = mountPanel("session-1");
        await flushPromises();
        expect(vi.mocked(api.listAuditEntries)).toHaveBeenCalledTimes(3);

        notifySessionEvent("session-1");
        await new Promise((resolve) => setTimeout(resolve, 450));
        await flushPromises();

        // Three types per refresh: the SSE signal must trigger exactly one newer read.
        expect(vi.mocked(api.listAuditEntries)).toHaveBeenCalledTimes(6);
        wrapper.unmount();
    });

    it("403 显示无权限，不显示空列表", async () => {
        vi.mocked(api.listAuditEntries).mockRejectedValue(
            new ApiError({
                status: 403,
                code: "FORBIDDEN",
                detail: "denied",
                requestId: "t",
            }),
        );
        const wrapper = mountPanel();
        await flushPromises();

        expect(wrapper.find('[data-testid="session-audit-denied"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="session-audit-empty"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("一般错误显示加载失败与重试，不显示无权限", async () => {
        vi.mocked(api.listAuditEntries).mockRejectedValue(new Error("503 unavailable"));
        const wrapper = mountPanel();
        await flushPromises();

        expect(wrapper.find('[data-testid="session-audit-failed"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="session-audit-retry"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="session-audit-denied"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("无 session 时不发请求，并给出明确说明", async () => {
        const wrapper = mountPanel(null);
        await flushPromises();

        expect(api.listAuditEntries).not.toHaveBeenCalled();
        expect(wrapper.find('[data-testid="session-audit-no-session"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("列表行带 run 短码、actor、TO/CC、动作、状态与时间", async () => {
        const runId = "3f2a9c11-aaaa-bbbb-cccc-dddddddddddd";
        vi.mocked(api.listAuditEntries).mockImplementation(
            async ({ type }: AuditListFilters = {}) =>
                list(
                    type === "chat_run"
                        ? [
                              {
                                  type: "chat_run",
                                  id: "entry-run-1",
                                  runId,
                                  status: "succeeded",
                                  summary: "deepseek-flash",
                                  createdAt: "2026-12-10T12:00:00.000Z",
                              },
                          ]
                        : [],
                ),
        );
        const chat = useChatStore();
        chat.messages["session-1"] = [
            {
                id: "u1",
                sessionId: "session-1",
                role: "user",
                content: "hi",
                timestamp: "2026-12-10T12:00:00.000Z",
                runId,
                delivery: { to: ["p-lead"], cc: ["p-observer"] },
            },
            {
                id: "a1",
                sessionId: "session-1",
                role: "assistant",
                content: "done",
                timestamp: "2026-12-10T12:00:01.000Z",
                runId,
                participantId: "p-atlas",
            },
        ];
        useSessionParticipantsStore().participants = [
            {
                participantId: "p-atlas",
                principalKind: "AGENT",
                principalId: "principal-atlas",
                displayName: "Atlas",
                role: "MEMBER",
                orderIndex: 10,
                wakePolicy: "ALL_MESSAGES",
                respondPolicy: "ALWAYS",
            },
            {
                participantId: "p-lead",
                principalKind: "AGENT",
                principalId: "principal-lead",
                displayName: "Lead",
                role: "MEMBER",
                orderIndex: 20,
                wakePolicy: "ALL_MESSAGES",
                respondPolicy: "ALWAYS",
            },
            {
                participantId: "p-observer",
                principalKind: "AGENT",
                principalId: "principal-observer",
                displayName: "Observer",
                role: "GUARD",
                orderIndex: 30,
                wakePolicy: "ALL_MESSAGES",
                respondPolicy: "ALWAYS",
            },
        ];

        const wrapper = mountPanel();
        await flushPromises();

        const text = wrapper.text();
        expect(text).toContain(`run-${runShortCode(runId)}`);
        expect(text).toContain("Atlas");
        expect(text).toContain("Lead");
        expect(text).toContain("Observer");
        expect(text).toContain("对话运行");
        expect(text).toContain("已完成");
        expect(text).toContain("2026");
        wrapper.unmount();
    });

    it("失败行显示错误码、摘要、重试；执行链为空写明未采集", async () => {
        const runId = "4f2a9c11-aaaa-bbbb-cccc-dddddddddddd";
        const failedEntry = {
            type: "chat_run" as const,
            id: "entry-run-failed",
            runId,
            status: "failed",
            summary: "deepseek-flash",
            errorCode: "RUN_TIMEOUT",
            createdAt: "2026-12-10T12:00:00.000Z",
        };
        vi.mocked(api.listAuditEntries).mockImplementation(
            async ({ type }: AuditListFilters = {}) =>
                list(type === "chat_run" ? [failedEntry] : []),
        );
        vi.mocked(api.getAuditEntry).mockResolvedValue({
            entry: failedEntry,
            timeline: [],
            attempts: [],
        });

        const wrapper = mountPanel();
        await flushPromises();

        const failure = wrapper.get('[data-testid="session-audit-failure"]');
        expect(failure.text()).toContain("RUN_TIMEOUT");
        expect(failure.text()).toContain("deepseek-flash");
        expect(wrapper.find('[data-testid="session-audit-trace-retry"]').exists()).toBe(true);

        await wrapper.get('[data-testid="session-audit-toggle-trace"]').trigger("click");
        await flushPromises();

        expect(wrapper.get('[data-testid="audit-trace-empty"]').text()).toBe("未采集");
        wrapper.unmount();
    });

    it("点击行跳到对应 run 容器", async () => {
        const runId = "5f2a9c11-aaaa-bbbb-cccc-dddddddddddd";
        vi.mocked(api.listAuditEntries).mockImplementation(
            async ({ type }: AuditListFilters = {}) =>
                list(
                    type === "chat_run"
                        ? [{ type: "chat_run", id: "entry-run-jump", runId, status: "succeeded" }]
                        : [],
                ),
        );
        vi.mocked(api.getAuditEntry).mockResolvedValue({
            entry: { type: "chat_run", id: "entry-run-jump", runId, status: "succeeded" },
            timeline: [],
            attempts: [],
        });
        const target = document.createElement("div");
        target.setAttribute("data-run-block", runId);
        const scrollIntoView = vi.fn<(options?: ScrollIntoViewOptions) => void>();
        target.scrollIntoView = scrollIntoView;
        document.body.appendChild(target);

        const wrapper = mountPanel();
        await flushPromises();
        await wrapper
            .get('[data-testid="session-audit-entry-chat_run-entry-run-jump"]')
            .trigger("click");
        await flushPromises();

        expect(scrollIntoView).toHaveBeenCalled();
        target.remove();
        wrapper.unmount();
    });

    it("消费 run 头请求后定位并展开对应 run", async () => {
        const runId = "6f2a9c11-aaaa-bbbb-cccc-dddddddddddd";
        const entry = {
            type: "chat_run" as const,
            id: "entry-run-focus",
            runId,
            status: "succeeded",
        };
        vi.mocked(api.listAuditEntries).mockImplementation(
            async ({ type }: AuditListFilters = {}) => list(type === "chat_run" ? [entry] : []),
        );
        vi.mocked(api.getAuditEntry).mockResolvedValue({
            entry,
            timeline: [],
            attempts: [],
        });
        requestAuditRun(runId, "session-1");

        const wrapper = mountPanel();
        await flushPromises();
        await flushPromises();

        expect(api.getAuditEntry).toHaveBeenCalledWith("chat_run", "entry-run-focus");
        expect(wrapper.get('[data-testid="audit-trace-empty"]').text()).toBe("未采集");
        clearRequestedAuditRun(runId);
        wrapper.unmount();
    });
});
