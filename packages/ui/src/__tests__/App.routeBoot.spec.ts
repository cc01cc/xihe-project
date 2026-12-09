/**
 * WUI-009：直达设置域 URL 时，路由要等懒加载块解析完才第一次渲染。
 * `<Suspense>` 接不住这段“路由还没 ready”的窗口，所以 App 必须在首帧自己给出
 * 一个可见的加载面，不能让 `app.mount()` 清掉静态 boot 壳后留下白屏。
 */
import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { nextTick, ref, defineComponent } from "vue";
import { createMemoryHistory, createRouter } from "vue-router";
import { i18n } from "../i18n";
import App from "../App.vue";
import type * as configModule from "../stores/config";

const routeState = vi.hoisted(() => {
    let resolveReady!: () => void;
    const ready = new Promise<void>((resolve) => {
        resolveReady = resolve;
    });
    return {
        ready,
        resolveReady: () => resolveReady(),
    };
});

vi.mock("../router", () => ({
    default: {
        isReady: () => routeState.ready,
        currentRoute: {
            value: {
                path: "/settings/instance/model-config",
                meta: { requiresAuth: true },
            },
        },
    },
}));

vi.mock("../composables/useTheme", () => ({
    useTheme: () => ({
        theme: ref("light"),
        colorMode: ref("light"),
        setColorMode: vi.fn<() => void>(),
    }),
}));
vi.mock("../composables/useMobileSafeArea", () => ({
    useMobileSafeArea: () => undefined,
}));
vi.mock("../stores/auth", () => ({
    useAuthStore: () => ({
        isAuthenticated: false,
        refreshCapabilities: vi.fn<() => Promise<void>>(() => Promise.resolve()),
        currentWorkspaceId: null,
        canReadInstanceContent: false,
    }),
}));
vi.mock("../stores/config", async (importOriginal) => {
    const actual = await importOriginal<typeof configModule>();
    return {
        ...actual,
        useConfigStore: () => ({
            loadAllDomains: vi.fn<() => Promise<void>>(() => Promise.resolve()),
        }),
    };
});
vi.mock("../stores/session", () => ({
    useSessionStore: () => ({
        loadSessions: vi.fn<() => Promise<void>>(() => Promise.resolve()),
    }),
}));
vi.mock("../stores/cpConnection", () => ({
    useCpConnectionStore: () => ({
        start: vi.fn<() => void>(),
        stop: vi.fn<() => void>(),
    }),
}));

function directRoutePlugin() {
    const router = createRouter({
        history: createMemoryHistory(),
        routes: [
            {
                path: "/settings/instance/model-config",
                component: defineComponent({
                    name: "DirectRoutePage",
                    template: '<div data-testid="direct-route-page">ready</div>',
                }),
            },
        ],
    });
    return router;
}

describe("App · 直达路由首帧（WUI-009）", () => {
    beforeEach(() => {
        document.body.innerHTML = "";
    });

    it("router.isReady 未落定前显示可见骨架，落定后交给真实路由页", async () => {
        const router = directRoutePlugin();
        await router.push("/settings/instance/model-config");
        await router.isReady();

        const wrapper = mount(App, {
            global: {
                plugins: [router, i18n],
                stubs: {
                    GlobalRail: { template: '<div data-testid="global-rail-stub" />' },
                    ModuleStage: {
                        template: '<div data-testid="module-stage-stub"><slot /></div>',
                    },
                    Toaster: { template: '<div data-testid="toaster-stub" />' },
                },
            },
        });
        await nextTick();

        const boot = wrapper.get('[data-testid="app-route-boot-loading"]');
        expect(boot.attributes("aria-busy")).toBe("true");
        expect(boot.text().trim().length).toBeGreaterThan(0);
        expect(boot.findAll('[data-slot="skeleton"]').length).toBeGreaterThan(1);
        expect(wrapper.find('[data-testid="direct-route-page"]').exists()).toBe(false);

        routeState.resolveReady();
        await flushPromises();

        expect(wrapper.find('[data-testid="app-route-boot-loading"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="direct-route-page"]').exists()).toBe(true);
        wrapper.unmount();
    });
});
