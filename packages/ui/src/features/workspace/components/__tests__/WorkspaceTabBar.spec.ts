import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import type { Router } from "vue-router";
import WorkspaceTabBar from "../WorkspaceTabBar.vue";
import { useSessionStore } from "../../../../stores/session";
import { workspaceSessionsPath } from "../../../../lib/routes";
import { workspaceTabBarState } from "../workspaceTabBarContext";

const { pushSpy, routeState } = vi.hoisted(() => ({
    pushSpy: vi.fn<Router["push"]>(),
    routeState: {
        name: "workbench-session",
        path: "/workbench/workspace-1/session/session-1",
        fullPath: "/workbench/workspace-1/session/session-1",
        params: { workspaceId: "workspace-1", sessionId: "session-1" },
    },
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
    useRoute: () => routeState,
    useRouter: () => ({ push: pushSpy, replace: vi.fn<() => void>() }),
}));

const i18n = createI18n({
    legacy: false,
    locale: "en",
    messages: {
        en: {
            workspace: {
                tabBarLabel: "Workbench tabs",
                tabBarAriaLabel: "Workbench navigation",
                tabChatFallback: "Chat",
                tabClose: "Close tab",
            },
        },
    },
});

function mountBar(sessionId: string | null = "session-1") {
    return mount(WorkspaceTabBar, {
        props: { workspaceId: "workspace-1", sessionId },
        global: { plugins: [i18n] },
    });
}

function gotoSession(sessionId: string): void {
    routeState.name = "workbench-session";
    routeState.path = `/workbench/workspace-1/session/${sessionId}`;
    routeState.fullPath = `/workbench/workspace-1/session/${sessionId}`;
    routeState.params = { workspaceId: "workspace-1", sessionId };
}

function gotoWorkspace(): void {
    routeState.name = "workbench-workspace";
    routeState.path = "/workbench/workspace-1";
    routeState.fullPath = "/workbench/workspace-1";
    routeState.params = { workspaceId: "workspace-1" };
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    pushSpy.mockClear();
    gotoSession("session-1");
});

describe("WorkspaceTabBar · D-1991 session projection", () => {
    it("只显示当前路由会话，不把 workspace openTabs 当会话页签来源", async () => {
        const stored = '{"openTabs":["session:other:chat","panel:files"],"treeWidth":240}';
        localStorage.setItem("xihe-layout-ws:workspace-1", stored);

        const wrapper = mountBar();
        await flushPromises();

        const ids = wrapper.findAll("[data-tab-id]").map((node) => node.attributes("data-tab-id"));
        expect(ids).toEqual(["session:session-1:chat"]);
        expect(wrapper.find('[data-testid="workspace-tab-session-other"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="workspace-tab-bar"]').attributes("data-scope-id")).toBe(
            "session-1",
        );
        expect(localStorage.getItem("xihe-layout-ws:workspace-1")).toBe(stored);
        wrapper.unmount();
    });

    it("切换路由会话后只投影新的 session id", async () => {
        const first = mountBar();
        await flushPromises();
        expect(first.find('[data-testid="workspace-tab-session-session-2"]').exists()).toBe(false);
        first.unmount();

        gotoSession("session-2");
        const second = mountBar("session-2");
        await flushPromises();

        const ids = second.findAll("[data-tab-id]").map((node) => node.attributes("data-tab-id"));
        expect(ids).toEqual(["session:session-2:chat"]);
        expect(
            second
                .get('[data-testid="workspace-tab-session-session-2"]')
                .attributes("aria-selected"),
        ).toBe("true");
        second.unmount();
    });

    it("无会话路由时不渲染会话页签", async () => {
        gotoWorkspace();
        const wrapper = mountBar(null);
        await flushPromises();
        expect(wrapper.find('[data-testid="workspace-tab-bar"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("容器行 claim 后顶部行退场，导航仍由路由承接", async () => {
        const release = workspaceTabBarState().claim();
        const wrapper = mountBar();
        await flushPromises();
        expect(wrapper.find('[data-testid="workspace-tab-bar"]').exists()).toBe(false);
        release();
        wrapper.unmount();
    });
});

describe("WorkspaceTabBar · navigation and a11y", () => {
    it("关闭当前页签回工作台会话列表，不改 workspace 布局", async () => {
        const wrapper = mountBar();
        await flushPromises();

        await wrapper
            .get('[data-testid="workspace-tab-close-session:session-1:chat"]')
            .trigger("click");

        expect(pushSpy).toHaveBeenCalledWith(workspaceSessionsPath("workspace-1"));
        expect(pushSpy).toHaveBeenCalledTimes(1);
        expect(localStorage.getItem("xihe-layout-ws:workspace-1")).toBeNull();
        wrapper.unmount();
    });

    it("会话标题落在当前页签，并用窗口图标与侧栏会话行区分", async () => {
        useSessionStore().sessions = [
            {
                id: "session-1",
                title: "Session title",
                createdAt: new Date().toISOString(),
                updatedAt: new Date().toISOString(),
                workspaceId: "workspace-1",
                context: { agents: [] },
            } as never,
        ];
        const wrapper = mountBar();
        await flushPromises();

        const trigger = wrapper.get('[data-testid="workspace-tab-session-session-1"]');
        expect(trigger.text()).toContain("Session title");
        expect(trigger.attributes("role")).toBe("tab");
        expect(trigger.find('[data-testid="workspace-tab-identity"]').exists()).toBe(true);
        expect(trigger.classes()).toEqual(
            expect.arrayContaining([
                "data-active:bg-selected-bg!",
                "data-active:text-selected-fg!",
                "after:bg-selected-indicator!",
            ]),
        );
        wrapper.unmount();
    });

    it("关闭键命中盒 ≥24×24，图标尺寸不变", async () => {
        const wrapper = mountBar();
        await flushPromises();
        const closer = wrapper.get('[data-testid="workspace-tab-close-session:session-1:chat"]');
        expect(closer.classes()).toEqual(
            expect.arrayContaining(["min-h-7", "min-w-7", "items-center", "justify-center"]),
        );
        expect(closer.get("svg").classes()).toContain("size-3");
        wrapper.unmount();
    });
});
