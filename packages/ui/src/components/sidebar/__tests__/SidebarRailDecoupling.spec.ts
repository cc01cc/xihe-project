import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import { ref } from "vue";
import type { Router } from "vue-router";
import Sidebar from "../Sidebar.vue";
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
        name: "workspace-session",
        path: "/workspace/ws-test/session/session-1",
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
    } as Awaited<ReturnType<typeof api.getSessions>>);
    vi.spyOn(api, "getWorkspacelessSessions").mockResolvedValue({
        sessions: [],
        workspace: null,
    } as Awaited<ReturnType<typeof api.getWorkspacelessSessions>>);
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

    it("全局 rail 折叠时，折叠条按钮禁用并点名全局导航，不打开任何一栏", async () => {
        const wrapper = await mountCollapsedSidebar();
        const button = wrapper.get('[data-testid="sidebar-expand"]');

        expect(button.attributes("data-global-rail-collapsed")).toBe("true");
        expect(button.attributes("aria-disabled")).toBe("true");
        expect(button.attributes("aria-label")).toContain(appI18n.global.t("common.globalNav"));

        await button.trigger("click");

        expect(useGlobalRailState().value.open).toBe(false);
        expect(wrapper.emitted("update:open")).toBeUndefined();
        expect(wrapper.emitted("expand")).toBeUndefined();
    });

    it("全局 rail 开合只改变有效可见性，不重写工作台存储态（半塌陷可恢复）", () => {
        const storedNavOpen = ref(false);
        const navOpen = useRailAwareNavOpen(storedNavOpen);
        const rail = useGlobalRailState();

        rail.value = { open: true, width: GLOBAL_RAIL_OPEN_WIDTH_DEFAULT };
        expect(storedNavOpen.value).toBe(false);
        expect(navOpen.value).toBe(false);

        storedNavOpen.value = true;
        expect(navOpen.value).toBe(true);

        rail.value = { open: false, width: GLOBAL_RAIL_OPEN_WIDTH_DEFAULT };
        expect(navOpen.value).toBe(false);
        expect(storedNavOpen.value).toBe(true);

        rail.value = { open: true, width: GLOBAL_RAIL_OPEN_WIDTH_DEFAULT };
        expect(navOpen.value).toBe(true);
    });
});
