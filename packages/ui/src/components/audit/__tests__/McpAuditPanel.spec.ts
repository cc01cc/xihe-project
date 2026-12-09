import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import { api, ApiError } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import type { AuditListResponse } from "../../../types";
import McpAuditPanel from "../McpAuditPanel.vue";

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

function mountPanel(options: { resourceName?: string; principalId?: string } = {}) {
    return mount(McpAuditPanel, {
        props: {
            workspaceId: "workspace-1",
            resourceName: options.resourceName ?? "playwright",
            principalId: options.principalId ?? null,
        },
        global: { plugins: [i18n] },
    });
}

describe("McpAuditPanel — 默认 scope", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
        vi.resetAllMocks();
    });

    it("默认 type=mcp_invocation + workspaceId；不臆造 tool 级参数", async () => {
        vi.mocked(api.listAuditEntries).mockResolvedValue(list());
        const wrapper = mountPanel();
        await flushPromises();

        expect(api.listAuditEntries).toHaveBeenCalledTimes(1);
        const [filters] = vi.mocked(api.listAuditEntries).mock.calls[0] ?? [];
        expect(filters).toMatchObject({
            type: "mcp_invocation",
            workspaceId: "workspace-1",
            page: 0,
            size: 20,
        });
        expect(filters).not.toHaveProperty("toolName");
        expect(filters).not.toHaveProperty("serverName");
        wrapper.unmount();
    });

    it("资源名只做展示层收窄；不匹配的调用不冒充该资源", async () => {
        vi.mocked(api.listAuditEntries).mockResolvedValue(
            list([
                {
                    type: "mcp_invocation",
                    id: "inv-1",
                    status: "completed",
                    summary: "playwright__open",
                },
                {
                    type: "mcp_invocation",
                    id: "inv-2",
                    status: "completed",
                    summary: "filesystem__read",
                },
            ]),
        );
        const wrapper = mountPanel({ resourceName: "playwright" });
        await flushPromises();

        expect(wrapper.find('[data-testid="mcp-audit-entry-inv-1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="mcp-audit-entry-inv-2"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("空列表显示暂无记录，不显示无权限", async () => {
        vi.mocked(api.listAuditEntries).mockResolvedValue(list());
        const wrapper = mountPanel();
        await flushPromises();

        expect(wrapper.find('[data-testid="mcp-audit-empty"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="mcp-audit-denied"]').exists()).toBe(false);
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

        expect(wrapper.find('[data-testid="mcp-audit-denied"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="mcp-audit-empty"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("一般错误显示加载失败与重试，不显示空列表", async () => {
        vi.mocked(api.listAuditEntries).mockRejectedValue(new Error("503 unavailable"));
        const wrapper = mountPanel();
        await flushPromises();

        expect(wrapper.find('[data-testid="mcp-audit-failed"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="mcp-audit-retry"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="mcp-audit-empty"]').exists()).toBe(false);
        wrapper.unmount();
    });
});
