import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import { useSessionStore } from "../../../stores/session";
import type { Session } from "../../../types";
import WorkspaceSessionsIndex from "../pages/WorkspaceSessionsIndex.vue";

const WORKSPACE_ID = "workspace-1";

function session(overrides: Partial<Session>): Session {
    return {
        id: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        title: "Design review",
        createdAt: "2026-12-01T00:00:00Z",
        updatedAt: "2026-12-02T00:00:00Z",
        workspaceId: WORKSPACE_ID,
        ...overrides,
    };
}

describe("WorkspaceSessionsIndex", () => {
    beforeEach(() => {
        setActivePinia(createPinia());
    });

    it("loads the workspace projection, orders rows, and opens a concrete session", async () => {
        const store = useSessionStore();
        const first = session({
            id: "11111111-1111-4111-8111-111111111111",
            title: "Older",
            updatedAt: "2026-12-01T00:00:00Z",
        });
        const second = session({
            id: "22222222-2222-4222-8222-222222222222",
            title: "Newer",
            updatedAt: "2026-12-03T00:00:00Z",
        });
        const spawned = session({
            id: "33333333-3333-4333-8333-333333333333",
            title: "Spawned child",
            kind: "SPAWN",
        });
        const load = vi.spyOn(store, "loadWorkspaceSessions").mockImplementation(async () => {
            store.sessions = [first, second, spawned];
            return [first, second, spawned];
        });

        const wrapper = mount(WorkspaceSessionsIndex, {
            props: { workspaceId: WORKSPACE_ID },
            global: { plugins: [i18n] },
        });
        await flushPromises();

        expect(wrapper.find("h1").exists()).toBe(false);
        expect(wrapper.get("h2").text()).toBe(i18n.global.t("workspace.overviewRecentSessions"));
        expect(load).toHaveBeenCalledWith(WORKSPACE_ID, true);
        const rows = wrapper.findAll('[data-testid^="recent-sessions-item-"]');
        expect(rows).toHaveLength(2);
        expect(rows[0]?.text()).toContain("Newer");
        expect(rows[0]?.attributes("aria-label")).toBe("Newer");
        expect(wrapper.text()).not.toContain("Spawned child");

        await rows[1]!.trigger("click");
        expect(wrapper.emitted("open")).toEqual([[first.id]]);

        expect(wrapper.find('[data-testid="sessions-index-new"]').exists()).toBe(false);
    });

    it("load failure: localized main copy; raw detail is present only inside technical details", async () => {
        const store = useSessionStore();
        vi.spyOn(store, "loadWorkspaceSessions").mockRejectedValue({
            problem: { code: "WORKSPACE_BUSY", detail: "raw backend detail" },
        });

        const wrapper = mount(WorkspaceSessionsIndex, {
            props: { workspaceId: WORKSPACE_ID },
            global: { plugins: [i18n] },
        });
        await flushPromises();

        const alert = wrapper.get('[role="alert"]');
        expect(alert.text()).toContain("工作区繁忙，请稍后重试");
        expect(alert.text()).toContain("技术详情");
        expect(alert.text()).not.toContain("raw backend detail");

        await wrapper.get('[data-testid="recent-sessions-error-detail-toggle"]').trigger("click");
        await flushPromises();
        expect(alert.text()).toContain("WORKSPACE_BUSY");
    });

    it("renders the localized default title when the wire sentinel is Untitled", async () => {
        const store = useSessionStore();
        const untitled = session({ title: "Untitled" });
        vi.spyOn(store, "loadWorkspaceSessions").mockResolvedValue([untitled]);
        store.sessions = [untitled];

        const wrapper = mount(WorkspaceSessionsIndex, {
            props: { workspaceId: WORKSPACE_ID },
            global: { plugins: [i18n] },
        });
        await flushPromises();

        const row = wrapper.get(`[data-testid="recent-sessions-item-${untitled.id}"]`);
        expect(row.text()).toContain(i18n.global.t("workspace.sessionDefaultTitle"));
        expect(row.text()).not.toContain("Untitled");
        expect(row.attributes("aria-label")).toBe(i18n.global.t("workspace.sessionDefaultTitle"));
    });

    it("renders the English default when a Chinese default title survives a locale switch", async () => {
        const store = useSessionStore();
        const untitled = session({ title: "未命名会话" });
        vi.spyOn(store, "loadWorkspaceSessions").mockResolvedValue([untitled]);
        store.sessions = [untitled];

        const previousLocale = i18n.global.locale.value;
        i18n.global.locale.value = "en";
        try {
            const wrapper = mount(WorkspaceSessionsIndex, {
                props: { workspaceId: WORKSPACE_ID },
                global: { plugins: [i18n] },
            });
            await flushPromises();

            const row = wrapper.get(`[data-testid="recent-sessions-item-${untitled.id}"]`);
            expect(row.text()).toContain("Untitled session");
            expect(row.text()).not.toContain("未命名会话");
            expect(row.attributes("aria-label")).toBe("Untitled session");
        } finally {
            i18n.global.locale.value = previousLocale;
        }
    });

    it("overview reuses the sidebar projection and omits a second new-chat CTA", async () => {
        const store = useSessionStore();
        const cached = session({ id: "44444444-4444-4444-8444-444444444444" });
        store.sessionsByWorkspace[WORKSPACE_ID] = [cached];
        const load = vi.spyOn(store, "loadWorkspaceSessions");

        const wrapper = mount(WorkspaceSessionsIndex, {
            props: { workspaceId: WORKSPACE_ID, limit: 8 },
            global: { plugins: [i18n] },
        });
        await flushPromises();

        expect(load).not.toHaveBeenCalled();
        expect(wrapper.find('[data-testid="sessions-index-new"]').exists()).toBe(false);
        expect(wrapper.find(`[data-testid="recent-sessions-item-${cached.id}"]`).exists()).toBe(
            true,
        );
    });
});
