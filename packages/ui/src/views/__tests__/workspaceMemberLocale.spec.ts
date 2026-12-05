import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { api, apiAuthHeaders } from "../../composables/api";
import { i18n } from "../../i18n";
import { applyLocale } from "../../i18n/locale";

/**
 * P1-04 组合验证：英文成员页的 UI 标签走英文，同时请求头把 CP 的 seed 名带成英文。
 * seed 名本身由 CP 返回，UI 不翻译用户数据，也不在页面散拼 locale 参数。
 */
describe("workspace member locale boundary", () => {
    beforeEach(() => {
        localStorage.clear();
        applyLocale("zh-Hans");
        vi.spyOn(api, "listWorkspaceMembers").mockResolvedValue([]);
    });

    afterEach(() => {
        applyLocale("zh-Hans");
        vi.restoreAllMocks();
    });

    it("英文成员页标签走英文 key，请求头携带 en-US", async () => {
        applyLocale("en");
        const { default: WorkspaceMembersPanel } =
            await import("../../features/workspace/components/WorkspaceMembersPanel.vue");
        const wrapper = mount(WorkspaceMembersPanel, {
            props: { workspaceId: "11111111-1111-4111-8111-111111111111", readonly: true },
            global: { plugins: [i18n] },
        });
        await flushPromises();
        expect(apiAuthHeaders()["Accept-Language"]).toBe("en-US");
        const title = wrapper.get('[data-testid="ws-members-add"]');
        expect(title.text()).toContain("Add member");
        expect(title.text()).not.toMatch(/[\u4e00-\u9fff]/);
        wrapper.unmount();
    });
});
