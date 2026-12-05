import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../i18n";
import { useSessionStore } from "../../stores/session";
import type { Session } from "../../types";
import WorkspaceSessionsIndex from "../../features/workspace/pages/WorkspaceSessionsIndex.vue";

/**
 * P1-05 口径：概览英文 chrome 必须走英文 locale，但用户自己写的会话标题是数据，不能翻译。
 * 这条测试同时钉住“修 UI 文案”不等于“翻译用户数据”。
 */
describe("workspace overview locale boundary", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
        vi.restoreAllMocks();
        i18n.global.locale.value = "en";
    });

    it("keeps English chrome and a user-authored Chinese session title verbatim", async () => {
        const workspaceId = "11111111-1111-4111-8111-111111111111";
        const authored = {
            id: "22222222-2222-4222-8222-222222222222",
            title: "会话层级验收",
            createdAt: "2026-12-01T00:00:00Z",
            updatedAt: "2026-12-02T00:00:00Z",
            workspaceId,
        } satisfies Session;
        const store = useSessionStore();
        vi.spyOn(store, "loadWorkspaceSessions").mockResolvedValue([authored]);
        store.sessions = [authored];

        const wrapper = mount(WorkspaceSessionsIndex, {
            props: { workspaceId },
            global: { plugins: [i18n] },
        });
        await flushPromises();

        expect(wrapper.get("h2").text()).toBe("Recent sessions");
        expect(wrapper.get("h2").text()).not.toMatch(/[\u4e00-\u9fff]/);
        const row = wrapper.get(`[data-testid="recent-sessions-item-${authored.id}"]`);
        expect(row.text()).toContain("会话层级验收");
        expect(row.attributes("aria-label")).toBe("会话层级验收");
        wrapper.unmount();
    });
});
