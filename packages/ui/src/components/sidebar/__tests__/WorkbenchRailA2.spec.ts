import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import type { Router } from "vue-router";
import SidebarRail from "../SidebarRail.vue";
import { i18n as appI18n } from "../../../i18n";
import { api } from "../../../composables/api";
import { useAgentStore } from "../../../stores/agent";
import { useAuthStore } from "../../../stores/auth";

const { pushSpy } = vi.hoisted(() => ({
    pushSpy: vi.fn<Router["push"]>(),
}));

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn<(...args: unknown[]) => unknown>(),
        replace: vi.fn<(...args: unknown[]) => unknown>(),
        beforeEach: vi.fn<(...args: unknown[]) => unknown>(),
        afterEach: vi.fn<(...args: unknown[]) => unknown>(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    useRouter: () => ({ push: pushSpy }),
}));

const i18n = createI18n({
    legacy: false,
    locale: "zh-Hans",
    fallbackLocale: "zh-Hans",
    messages: { "zh-Hans": appI18n.global.getLocaleMessage("zh-Hans") },
});

function workspace(id: string, name: string) {
    return { id, name, workspaceRole: "OWNER" as const };
}

function session(id: string, workspaceId: string, updatedAt: string, title = id) {
    return {
        id,
        title,
        workspaceId,
        archived: false,
        createdAt: updatedAt,
        updatedAt,
    };
}

function stubWorkspaceData() {
    vi.spyOn(api, "listWorkspaces").mockResolvedValue([
        workspace("ws-current", "当前项目"),
        workspace("ws-product", "产品沟通"),
        workspace("ws-release", "发布准备"),
    ] as never);
    vi.spyOn(api, "getSessions").mockImplementation((async (workspaceId?: string) => {
        const rows =
            workspaceId === "ws-product"
                ? [session("product-1", "ws-product", "2026-12-04T10:00:00Z", "产品路线")]
                : workspaceId === "ws-release"
                  ? [session("release-1", "ws-release", "2026-12-04T09:00:00Z", "发布准备")]
                  : [
                        session("current-old", "ws-current", "2026-12-01T09:00:00Z", "旧会话"),
                        session("current-active", "ws-current", "2026-12-03T09:00:00Z", "当前会话"),
                        session("current-2", "ws-current", "2026-12-04T09:00:00Z", "第二会话"),
                        session("current-3", "ws-current", "2026-12-04T08:00:00Z", "第三会话"),
                        session("current-4", "ws-current", "2026-12-02T08:00:00Z", "第四会话"),
                    ];
        return { sessions: rows, workspace: null } as never;
    }) as never);
}

async function mountRail() {
    const wrapper = mount(SidebarRail, {
        attachTo: document.body,
        global: { plugins: [i18n] },
    });
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    sessionStorage.clear();
    pushSpy.mockClear();
    vi.restoreAllMocks();
    const auth = useAuthStore();
    auth.$patch({
        token: "mock-token",
        user: { id: "u-1", email: "tester@xihe.local" },
        workspace: workspace("ws-current", "当前项目"),
    });
    stubWorkspaceData();
});

afterEach(() => {
    document.body.innerHTML = "";
});

describe("SidebarRail A2 workspace disclosure (task-1897)", () => {
    it("opens the current workspace by default and keeps others collapsed", async () => {
        const wrapper = await mountRail();

        expect(
            wrapper
                .get('[data-testid="sidebar-rail-workspace-ws-current"]')
                .attributes("aria-expanded"),
        ).toBe("true");
        expect(
            wrapper
                .get('[data-testid="sidebar-rail-workspace-ws-product"]')
                .attributes("aria-expanded"),
        ).toBe("false");
        expect(wrapper.find('[data-testid="sidebar-rail-session-current-active"]').exists()).toBe(
            true,
        );
        expect(wrapper.find('[data-testid="sidebar-rail-session-product-1"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("allows current plus one other workspace and closes the previous other group", async () => {
        const wrapper = await mountRail();
        const current = wrapper.get('[data-testid="sidebar-rail-workspace-ws-current"]');
        const product = wrapper.get('[data-testid="sidebar-rail-workspace-ws-product"]');
        const release = wrapper.get('[data-testid="sidebar-rail-workspace-ws-release"]');

        await product.trigger("click");
        await flushPromises();
        expect(current.attributes("aria-expanded")).toBe("true");
        expect(product.attributes("aria-expanded")).toBe("true");
        expect(wrapper.find('[data-testid="sidebar-rail-session-product-1"]').exists()).toBe(true);

        await release.trigger("click");
        await flushPromises();
        expect(product.attributes("aria-expanded")).toBe("false");
        expect(release.attributes("aria-expanded")).toBe("true");
        expect(wrapper.find('[data-testid="sidebar-rail-session-product-1"]').exists()).toBe(false);
        expect(pushSpy).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("shows at most four recent sessions and exposes a more entry", async () => {
        const wrapper = await mountRail();
        const visible = wrapper.findAll('[data-testid^="sidebar-rail-session-current-"]');

        expect(visible).toHaveLength(4);
        expect(wrapper.find('[data-testid="sidebar-rail-more-ws-current"]').exists()).toBe(true);
        expect(visible.map((item) => item.attributes("data-testid"))).toContain(
            "sidebar-rail-session-current-active",
        );
        expect(visible.map((item) => item.attributes("data-testid"))).not.toContain(
            "sidebar-rail-session-current-old",
        );
        wrapper.unmount();
    });

    it("aggregates pending approvals on a collapsed group and leaves session badges after open", async () => {
        const agent = useAgentStore();
        agent.$patch({
            pendingApprovalSummaries: [
                {
                    sessionId: "product-1",
                    workspaceId: "ws-product",
                    count: 2,
                    oldestRequestedAt: "2026-12-04T10:00:00Z",
                },
            ],
        });
        const wrapper = await mountRail();

        expect(wrapper.get('[data-testid="sidebar-rail-pending-ws-product"]').text()).toContain(
            "2",
        );
        await wrapper.get('[data-testid="sidebar-rail-workspace-ws-product"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="sidebar-rail-pending-ws-product"]').exists()).toBe(
            false,
        );
        expect(wrapper.get('[data-testid="sidebar-rail-session-product-1"]').text()).toContain("2");
        wrapper.unmount();
    });

    it("supports ArrowRight into the group and ArrowLeft/Escape back to the workspace", async () => {
        const wrapper = await mountRail();
        const product = wrapper.get('[data-testid="sidebar-rail-workspace-ws-product"]');

        await product.trigger("keydown", { key: "ArrowRight" });
        await flushPromises();
        expect(document.activeElement?.getAttribute("data-testid")).toBe(
            "sidebar-rail-session-product-1",
        );

        await wrapper
            .get('[data-testid="sidebar-rail-session-product-1"]')
            .trigger("keydown", { key: "ArrowLeft" });
        expect(document.activeElement?.getAttribute("data-testid")).toBe(
            "sidebar-rail-workspace-ws-product",
        );

        await product.trigger("keydown", { key: "ArrowRight" });
        await flushPromises();
        await wrapper
            .get('[data-testid="sidebar-rail-session-product-1"]')
            .trigger("keydown", { key: "Escape" });
        expect(document.activeElement?.getAttribute("data-testid")).toBe(
            "sidebar-rail-workspace-ws-product",
        );
        wrapper.unmount();
    });
});
