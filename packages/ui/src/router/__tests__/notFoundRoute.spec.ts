import { beforeEach, describe, expect, it, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import type { Router } from "vue-router";
import { LAST_LOCATION_KEY } from "../../lib/lastLocation";
import type * as apiModule from "../../composables/api";

/**
 * D-02：未知路径必须是真 404，而不是 catch-all redirect 到 /workbench 后被
 * last-location 恢复回上一会话。用真路由模块（守卫 + afterEach 都是真实现）。
 */
const WS_LAST = "22222222-2222-4222-8222-222222222222";
const SESS_LAST = "33333333-3333-4333-8333-333333333333";

let router: Router;

const bootstrapReaders = vi.hoisted(() => ({
    initialized: vi.fn<() => Promise<{ initialized: boolean }>>(),
    pending: vi.fn<() => Promise<{ pending: boolean }>>(),
}));

vi.mock("../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            bootstrapStatus: () => bootstrapReaders.initialized(),
        },
        request: async (path: string, options?: RequestInit) => {
            if (path === "/bootstrap/first-run-account/status") {
                return bootstrapReaders.pending();
            }
            return actual.request(path, options);
        },
    };
});

function seedLastLocation(): void {
    localStorage.setItem(
        LAST_LOCATION_KEY,
        JSON.stringify({
            kind: "workspace",
            workspaceId: WS_LAST,
            sessionId: SESS_LAST,
            page: null,
            at: new Date().toISOString(),
        }),
    );
}

async function freshRouter(): Promise<Router> {
    vi.resetModules();
    setActivePinia(createPinia());
    router = (await import("../index")).default;
    return router;
}

async function navigate(path: string): Promise<void> {
    window.history.replaceState({}, "", path);
    await router.push(path);
    for (let i = 0; i < 4; i++) await new Promise((resolve) => setTimeout(resolve, 0));
}

beforeEach(async () => {
    localStorage.clear();
    sessionStorage.clear();
    bootstrapReaders.initialized.mockReset();
    bootstrapReaders.pending.mockReset();
    bootstrapReaders.initialized.mockResolvedValue({ initialized: true });
    bootstrapReaders.pending.mockResolvedValue({ pending: false });
    await freshRouter();
    localStorage.setItem("xihe-token", "token");
});

describe("D-02：未知路由显示 NotFound，不静默恢复上一会话", () => {
    it("/definitely-not-a-route 落到 not-found，URL 不被改写，上一跳不恢复", async () => {
        seedLastLocation();
        const before = localStorage.getItem(LAST_LOCATION_KEY);
        await navigate("/definitely-not-a-route");

        expect(router.currentRoute.value.name).toBe("not-found");
        expect(window.location.pathname).toBe("/definitely-not-a-route");
        // 上一跳记录可以仍在 localStorage（它不是导航结果）；关键是 404 没有消费它、
        // 没有把用户送回该会话，也没有覆盖它。
        expect(router.currentRoute.value.fullPath).not.toContain(`/session/${SESS_LAST}`);
        expect(localStorage.getItem(LAST_LOCATION_KEY), "404 不得覆盖上一跳").toBe(before);
    });

    it("仍然保留显式 legacy 入口：/workspace 继续落到工作台", async () => {
        await navigate("/workspace");
        expect(router.currentRoute.value.name).toBe("workbench-home");
        expect(window.location.pathname.startsWith("/workbench")).toBe(true);
    });

    it("404 路由要求登录，未登录时由守卫送去登录而不是展示内部页面", () => {
        expect(router.resolve("/definitely-not-a-route").meta.requiresAuth).toBe(true);
    });
});

/**
 * task-2165 / WUI-002: "Messages" is a top-level, workspace-independent page.
 *
 * <p>Two contracts meet here: the route is a direct child of the root router
 * (not under `/workbench/:workspaceId`), and its guard must not perform any
 * workspace-context bounce. The latter is the real regression: a route that
 * exists but sits under a workspace shell can still be redirected to
 * `workbench-home` before the page ever mounts.</p>
 */
describe("task-2165: /notifications stays a global page without workspace context", () => {
    it("resolves to a real named route that is not nested under a workspace container", () => {
        const resolved = router.resolve("/notifications");
        expect(resolved.name).toBe("notifications");
        expect(resolved.meta.requiresAuth).toBe(true);
        expect(resolved.params.workspaceId).toBeUndefined();
        expect(
            resolved.matched.some((record) => record.path.includes("/workbench/:workspaceId")),
        ).toBe(false);
    });

    it("no workspace context + a seeded last location ⇒ stays on /notifications", async () => {
        seedLastLocation();
        await navigate("/notifications");

        expect(router.currentRoute.value.name).toBe("notifications");
        expect(router.currentRoute.value.path).toBe("/notifications");
        expect(window.location.pathname).toBe("/notifications");
    });
});
