import { beforeEach, describe, expect, it, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import type { Router } from "vue-router";
import type * as apiModule from "../../composables/api";
import { FIRST_RUN_ACCOUNT_CONFIRMED_STORAGE_KEY } from "../../lib/authEntry";

/**
 * 真守卫回归：用真 `router/index.ts` 驱动，只替换 bootstrap 的 CP 读取。
 *
 * <p>本文件钉住四个入口事实：</p>
 * <ul>
 *   <li>已初始化：`/onboarding` 与陈旧 `?firstRun=1` 都必须去 login；</li>
 *   <li>明确未初始化：普通 `/onboarding` 留下建号；</li>
 *   <li>状态不可读（网络/401）：不能伪造“未初始化”，也不能让 `?firstRun=1` 建号；</li>
 *   <li>launcher 明确 pending：必须补 `firstRun=1`。</li>
 * </ul>
 */
let router: Router;

const readers = vi.hoisted(() => ({
    initialized: vi.fn<() => Promise<{ initialized: boolean }>>(),
    pending: vi.fn<() => Promise<{ pending: boolean }>>(),
}));

vi.mock("../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            bootstrapStatus: () => readers.initialized(),
        },
        request: async (path: string, options?: RequestInit) => {
            if (path === "/bootstrap/first-run-account/status") return readers.pending();
            return actual.request(path, options);
        },
    };
});

async function freshRouter(): Promise<Router> {
    vi.resetModules();
    setActivePinia(createPinia());
    router = (await import("../index")).default;
    return router;
}

async function navigate(path: string): Promise<void> {
    window.history.replaceState({}, "", path);
    await router.push(path);
    await router.isReady();
}

beforeEach(async () => {
    localStorage.clear();
    sessionStorage.clear();
    readers.initialized.mockReset();
    readers.pending.mockReset();
    readers.initialized.mockResolvedValue({ initialized: true });
    readers.pending.mockResolvedValue({ pending: false });
    await freshRouter();
});

describe("onboarding entry guard", () => {
    it("keeps the provider wizard reachable after a refresh (localStorage marker)", async () => {
        localStorage.setItem("xihe-token", "token");
        localStorage.setItem("xihe-user", JSON.stringify({ id: "user-1" }));
        localStorage.setItem("xihe:first-run-provider-setup", "1");
        await navigate("/workbench");
        expect(router.currentRoute.value.name).toBe("onboarding");
        expect(router.currentRoute.value.query.providerSetup).toBe("1");
    });

    it("does not redirect after the first-run setup marker is cleared", async () => {
        localStorage.setItem("xihe-token", "token");
        localStorage.setItem("xihe-user", JSON.stringify({ id: "user-1" }));
        await navigate("/workbench");
        expect(router.currentRoute.value.name).toBe("workbench-home");
    });

    it("initialized=true、pending=false：普通 /onboarding 去 login", async () => {
        await navigate("/onboarding");
        expect(router.currentRoute.value.name).toBe("login");
    });

    it("initialized=true、pending=false：陈旧 ?firstRun=1 也去 login", async () => {
        await navigate("/onboarding?firstRun=1");
        expect(router.currentRoute.value.name).toBe("login");
        expect(router.currentRoute.value.query.firstRun).toBeUndefined();
    });

    it("initialized=false、pending=false：普通 /onboarding 允许建号", async () => {
        readers.initialized.mockResolvedValue({ initialized: false });
        await navigate("/onboarding");
        expect(router.currentRoute.value.name).toBe("onboarding");
    });

    it("initialized=false、pending=false：陈旧 ?firstRun=1 去掉首启参数", async () => {
        readers.initialized.mockResolvedValue({ initialized: false });
        await navigate("/onboarding?firstRun=1");
        expect(router.currentRoute.value.name).toBe("onboarding");
        expect(router.currentRoute.value.query.firstRun).toBeUndefined();
    });

    it("packaged seeded admin：initialized=true 但 pending=true 仍进入首装披露", async () => {
        readers.initialized.mockResolvedValue({ initialized: true });
        readers.pending.mockResolvedValue({ pending: true });
        await navigate("/onboarding");
        expect(router.currentRoute.value.name).toBe("onboarding");
        expect(router.currentRoute.value.query.firstRun).toBe("1");
        expect(readers.pending).toHaveBeenCalled();
    });

    it("部署首装确认后回访：不再请求 status，陈旧 firstRun 参数回到 login", async () => {
        localStorage.setItem(FIRST_RUN_ACCOUNT_CONFIRMED_STORAGE_KEY, "1");
        readers.initialized.mockResolvedValue({ initialized: true });
        await navigate("/onboarding?firstRun=1");
        expect(router.currentRoute.value.name).toBe("login");
        expect(router.currentRoute.value.query.firstRun).toBeUndefined();
        expect(readers.pending).not.toHaveBeenCalled();
    });

    it("部署首装确认后回访 login：跳过 status 探测，不被 403 或本地标记挡住", async () => {
        localStorage.setItem(FIRST_RUN_ACCOUNT_CONFIRMED_STORAGE_KEY, "1");
        readers.initialized.mockResolvedValue({ initialized: true });
        await navigate("/login");
        expect(router.currentRoute.value.name).toBe("login");
        expect(readers.pending).not.toHaveBeenCalled();
    });

    it("initialized 读取失败：不得显示建号页，去 login", async () => {
        readers.initialized.mockRejectedValue(new Error("network"));
        await navigate("/onboarding");
        expect(router.currentRoute.value.name).toBe("login");
    });

    it("initialized 读取失败 + ?firstRun=1：同样不得显示首启账号组件", async () => {
        readers.initialized.mockRejectedValue(new Error("401"));
        readers.pending.mockResolvedValue({ pending: false });
        await navigate("/onboarding?firstRun=1");
        expect(router.currentRoute.value.name).toBe("login");
    });

    it("status 探测失败：按非 pending 降级，不伪造首装页", async () => {
        readers.pending.mockRejectedValue(new Error("403"));
        await navigate("/onboarding?firstRun=1");
        expect(router.currentRoute.value.name).toBe("login");
        expect(router.currentRoute.value.query.firstRun).toBeUndefined();
    });

    it("pending=true：普通入口补 firstRun=1", async () => {
        readers.initialized.mockResolvedValue({ initialized: false });
        readers.pending.mockResolvedValue({ pending: true });
        await navigate("/onboarding");
        expect(router.currentRoute.value.name).toBe("onboarding");
        expect(router.currentRoute.value.query.firstRun).toBe("1");
    });

    it("pending=true：已带 firstRun=1 不再二次重定向", async () => {
        readers.initialized.mockResolvedValue({ initialized: false });
        readers.pending.mockResolvedValue({ pending: true });
        await navigate("/onboarding?firstRun=1");
        expect(router.currentRoute.value.name).toBe("onboarding");
        expect(router.currentRoute.value.query.firstRun).toBe("1");
    });
});
