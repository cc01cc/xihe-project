import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import { api, ApiError } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import type { AuditListResponse } from "../../../types";
import SessionAuditPanel from "../SessionAuditPanel.vue";
import { notifySessionEvent } from "../../../features/workspace/chat/sessionEvents";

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
});
