import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import { api, ApiError } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import type { AuditListResponse } from "../../../types";
import WorkspaceAuditPanel from "../WorkspaceAuditPanel.vue";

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

function mountPanel() {
    const pinia = createPinia();
    setActivePinia(pinia);
    return mount(WorkspaceAuditPanel, {
        props: { workspaceId: "workspace-1" },
        global: { plugins: [i18n, pinia] },
    });
}

async function expand(wrapper: ReturnType<typeof mountPanel>): Promise<void> {
    const details = wrapper.get('[data-testid="workspace-audit-panel"]');
    (details.element as HTMLDetailsElement).open = true;
    await details.trigger("toggle");
    await flushPromises();
}

describe("WorkspaceAuditPanel", () => {
    beforeEach(() => {
        vi.resetAllMocks();
    });

    it("默认折叠且不请求；展开后按当前 workspaceId 读取", async () => {
        vi.mocked(api.listAuditEntries).mockResolvedValue(list());
        const wrapper = mountPanel();
        await flushPromises();
        expect(api.listAuditEntries).not.toHaveBeenCalled();

        await expand(wrapper);
        expect(api.listAuditEntries).toHaveBeenCalledWith({
            workspaceId: "workspace-1",
            page: 0,
            size: 20,
        });
        wrapper.unmount();
    });

    it("空列表显示暂无记录，不显示无权限", async () => {
        vi.mocked(api.listAuditEntries).mockResolvedValue(list());
        const wrapper = mountPanel();
        await expand(wrapper);

        expect(wrapper.find('[data-testid="workspace-audit-empty"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-audit-denied"]').exists()).toBe(false);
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
        await expand(wrapper);

        expect(wrapper.find('[data-testid="workspace-audit-denied"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-audit-empty"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("一般错误显示加载失败与重试", async () => {
        vi.mocked(api.listAuditEntries).mockRejectedValue(new Error("503 unavailable"));
        const wrapper = mountPanel();
        await expand(wrapper);

        expect(wrapper.find('[data-testid="workspace-audit-failed"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-audit-retry"]').exists()).toBe(true);
        wrapper.unmount();
    });
});
