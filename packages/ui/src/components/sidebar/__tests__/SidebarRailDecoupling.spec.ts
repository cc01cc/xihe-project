import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import { defineComponent, h, ref } from "vue";
import type { Router } from "vue-router";
import Sidebar from "../Sidebar.vue";
import GlobalRail from "../GlobalRail.vue";
import {
    GLOBAL_RAIL_OPEN_WIDTH_DEFAULT,
    useGlobalRailState,
    useRailAwareNavOpen,
} from "../globalRailState";
import { i18n as appI18n } from "../../../i18n";
import { useAuthStore } from "../../../stores/auth";
import { api } from "../../../composables/api";

const { pushSpy } = vi.hoisted(() => ({
    pushSpy: vi.fn<Router["push"]>(),
}));

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn<() => void>(),
        replace: vi.fn<() => void>(),
        beforeEach: vi.fn<() => void>(),
        afterEach: vi.fn<() => void>(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    useRouter: () => ({ push: pushSpy }),
    useRoute: () => ({
        params: {},
        name: "workbench-session",
        path: "/workbench/ws-test/session/session-1",
    }),
}));

const messages = {
    "zh-Hans": appI18n.global.getLocaleMessage("zh-Hans"),
};

const i18n = createI18n({
    legacy: false,
    locale: "zh-Hans",
    fallbackLocale: "zh-Hans",
    messages,
});

function mockAuth() {
    const auth = useAuthStore();
    auth.$patch({
        token: "mock-token",
        user: { id: "u-1", email: "tester@xihe.local" },
        workspace: { id: "ws-test", name: "Default Workspace" },
    });
}

function stubWorkspaceData() {
    vi.spyOn(api, "listWorkspaces").mockResolvedValue([
        { id: "ws-test", name: "Default Workspace" },
    ] as Awaited<ReturnType<typeof api.listWorkspaces>>);
    vi.spyOn(api, "getSessions").mockResolvedValue({
        sessions: [],
        workspace: null,
    } as unknown as Awaited<ReturnType<typeof api.getSessions>>);
    vi.spyOn(api, "getWorkspacelessSessions").mockResolvedValue({
        sessions: [],
        workspace: null,
    } as unknown as Awaited<ReturnType<typeof api.getWorkspacelessSessions>>);
}

async function mountCollapsedSidebar() {
    const wrapper = mount(Sidebar, {
        props: { open: false, width: 280, isMobile: false },
        global: {
            plugins: [i18n],
            stubs: { Teleport: { template: "<div><slot /></div>" } },
        },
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
    useGlobalRailState().value = {
        open: false,
        width: GLOBAL_RAIL_OPEN_WIDTH_DEFAULT,
    };
    mockAuth();
    stubWorkspaceData();
});

describe("Sidebar 工作台展开与全局 rail 解耦（task-1681）", () => {
    it("全局 rail 展开时，点工作台展开只写工作台状态，不改 rail", async () => {
        useGlobalRailState().value = {
            open: true,
            width: GLOBAL_RAIL_OPEN_WIDTH_DEFAULT,
        };
        const wrapper = await mountCollapsedSidebar();
        const before = { ...useGlobalRailState().value };

        await wrapper.get('[data-testid="sidebar-expand"]').trigger("click");

        expect(useGlobalRailState().value).toEqual(before);
        expect(wrapper.emitted("update:open")?.at(-1)).toEqual([true]);
        expect(wrapper.emitted("expand")).toHaveLength(1);
    });

    it("全局 rail 折叠时，折叠条只展开工作台面板", async () => {
        const wrapper = await mountCollapsedSidebar();
        const button = wrapper.get('[data-testid="sidebar-expand"]');

        expect(button.attributes("data-global-rail-collapsed")).toBe("false");
        expect(button.attributes("aria-label")).toBe(appI18n.global.t("sidebar.expand"));

        await button.trigger("click");

        expect(useGlobalRailState().value.open).toBe(false);
        expect(wrapper.emitted("update:open")?.at(-1)).toEqual([true]);
        expect(wrapper.emitted("expand")).toHaveLength(1);
    });

    it("全局 rail 开合不改变工作台导航存储态", () => {
        const storedNavOpen = ref(true);
        const navOpen = useRailAwareNavOpen(storedNavOpen);
        const rail = useGlobalRailState();

        rail.value = { open: true, width: GLOBAL_RAIL_OPEN_WIDTH_DEFAULT };
        expect(storedNavOpen.value).toBe(true);
        expect(navOpen.value).toBe(true);

        rail.value = { open: false, width: GLOBAL_RAIL_OPEN_WIDTH_DEFAULT };
        expect(navOpen.value).toBe(true);
        expect(storedNavOpen.value).toBe(true);

        navOpen.value = false;
        expect(storedNavOpen.value).toBe(false);
        expect(rail.value.open).toBe(false);
    });

    it("选中工作台且会话面板收起时，全局 rail 仍可独立收起和展开", async () => {
        const navOpen = ref(false);
        const host = defineComponent({
            setup() {
                return () =>
                    h("div", [
                        h(GlobalRail),
                        h(Sidebar, {
                            open: navOpen.value,
                            width: 280,
                            isMobile: false,
                            "onUpdate:open": (value: boolean) => {
                                navOpen.value = value;
                            },
                        }),
                    ]);
            },
        });
        const wrapper = mount(host, {
            global: {
                plugins: [i18n],
                stubs: { Teleport: { template: "<div><slot /></div>" } },
            },
        });
        await flushPromises();

        expect(
            wrapper.get('[data-testid="global-rail-module-workbench"]').attributes("data-active"),
        ).toBe("true");
        expect(wrapper.find('[data-testid="sidebar-collapsed-strip"]').exists()).toBe(true);
        const globalToggle = wrapper.get('[data-testid="global-rail-toggle"]');

        await globalToggle.trigger("click");
        await flushPromises();
        expect(useGlobalRailState().value.open).toBe(true);
        expect(navOpen.value).toBe(false);

        await wrapper.get('[data-testid="sidebar-expand"]').trigger("click");
        await flushPromises();
        expect(navOpen.value).toBe(true);
        expect(useGlobalRailState().value.open).toBe(true);

        await wrapper.get('[data-testid="global-rail-toggle"]').trigger("click");
        await flushPromises();
        expect(useGlobalRailState().value.open).toBe(false);
        expect(navOpen.value).toBe(true);
        wrapper.unmount();
    });
});
