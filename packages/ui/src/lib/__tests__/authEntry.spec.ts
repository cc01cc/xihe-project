/**
 * PLAN-0612 T6.3 / PLAN-0758：入口判定（守卫两态）。
 *
 * 断言的是"未登录访问受保护路由时的入口决策"：空实例去 onboarding，其余一律 `/login`
 * （本地模式移除后不再有免密分支）。
 */
import { describe, expect, it } from "vitest";
import {
    FIRST_RUN_ACCOUNT_CONFIRMED_STORAGE_KEY,
    isFirstRunAccountConfirmed,
    readEntryBootstrap,
    resolveOnboardingEntry,
    resolveUnauthenticatedEntry,
} from "../authEntry";

describe("resolveUnauthenticatedEntry (PLAN-0612 T6.3 / PLAN-0758)", () => {
    it("普通部署仍然跳登录页", () => {
        expect(resolveUnauthenticatedEntry({ initialized: true })).toBe("login");
    });

    it("空实例先走 onboarding", () => {
        expect(resolveUnauthenticatedEntry({ initialized: false })).toBe("onboarding");
    });

    it("初始化状态不可读时 fail closed 到登录页，不能伪造空实例", () => {
        expect(resolveUnauthenticatedEntry({ initialized: null })).toBe("login");
    });
});

describe("readEntryBootstrap：三态读取", () => {
    it("明确 initialized=false 与 pending=true 原样保留", async () => {
        const bootstrap = await readEntryBootstrap({
            initialized: async () => ({ initialized: false }),
            firstRunPending: async () => ({ pending: true }),
        });
        expect(bootstrap).toEqual({ initialized: false, firstRunPending: true });
    });

    it("status 401/网络失败 ⇒ initialized=null，不能改写成 false", async () => {
        const failures: string[] = [];
        const bootstrap = await readEntryBootstrap(
            {
                initialized: async () => {
                    throw new Error("401");
                },
                firstRunPending: async () => ({ pending: false }),
            },
            (probe) => failures.push(probe),
        );
        expect(bootstrap.initialized).toBeNull();
        expect(bootstrap.firstRunPending).toBe(false);
        expect(failures).toEqual(["initialized"]);
    });

    it("account status 失败只影响 pending，不抹掉已读到的 initialized=true", async () => {
        const failures: string[] = [];
        const bootstrap = await readEntryBootstrap(
            {
                initialized: async () => ({ initialized: true }),
                firstRunPending: async () => {
                    throw new Error("403");
                },
            },
            (probe) => failures.push(probe),
        );
        expect(bootstrap.initialized).toBe(true);
        expect(bootstrap.firstRunPending).toBe(false);
        expect(failures).toEqual(["firstRunPending"]);
    });

    it("部署首装已确认 ⇒ 不再请求只在 pending 窗口开放的 status 端点", async () => {
        localStorage.setItem(FIRST_RUN_ACCOUNT_CONFIRMED_STORAGE_KEY, "1");
        const failures: string[] = [];
        const pending = vi.fn<() => Promise<{ pending: boolean }>>();
        const bootstrap = await readEntryBootstrap(
            {
                initialized: async () => ({ initialized: true }),
                firstRunPending: pending,
                firstRunConfirmed: isFirstRunAccountConfirmed,
            },
            (probe) => failures.push(probe),
        );
        expect(bootstrap).toEqual({ initialized: true, firstRunPending: false });
        expect(pending).not.toHaveBeenCalled();
        expect(failures).toEqual([]);
    });
});

describe("resolveOnboardingEntry", () => {
    it("已初始化且不 pending ⇒ 去 login，即使 URL 带陈旧 firstRun=1", () => {
        expect(
            resolveOnboardingEntry(
                { initialized: true, firstRunPending: false },
                { firstRun: "1", redirect: "/workbench" },
            ),
        ).toEqual({ name: "login", query: { redirect: "/workbench" } });
    });

    it("重定向时保留非 firstRun 参数，不吞语言/调试标记", () => {
        expect(
            resolveOnboardingEntry(
                { initialized: true, firstRunPending: false },
                { firstRun: "1", lang: "en", redirect: "/workbench?tab=tasks" },
            ),
        ).toEqual({
            name: "login",
            query: { lang: "en", redirect: "/workbench?tab=tasks" },
        });
    });

    it("已初始化且不 pending ⇒ 普通 /onboarding 也去 login", () => {
        expect(resolveOnboardingEntry({ initialized: true, firstRunPending: false }, {})).toEqual({
            name: "login",
            query: undefined,
        });
    });

    it("明确未初始化 ⇒ 普通 onboarding 允许建号", () => {
        expect(
            resolveOnboardingEntry({ initialized: false, firstRunPending: false }, {}),
        ).toBeNull();
    });

    it("明确未初始化但带陈旧 firstRun=1 ⇒ 去掉 firstRun，回到普通建号页", () => {
        expect(
            resolveOnboardingEntry(
                { initialized: false, firstRunPending: false },
                { firstRun: "1" },
            ),
        ).toEqual({ name: "onboarding", query: undefined });
    });

    it("明确 pending ⇒ 补 firstRun=1; 已带则不动", () => {
        expect(resolveOnboardingEntry({ initialized: false, firstRunPending: true }, {})).toEqual({
            name: "onboarding",
            query: { firstRun: "1" },
        });
        expect(
            resolveOnboardingEntry(
                { initialized: false, firstRunPending: true },
                { firstRun: "1" },
            ),
        ).toBeNull();
    });

    it("initialized 未知且 pending=false ⇒ 去 login，不能显示建号页", () => {
        expect(
            resolveOnboardingEntry(
                { initialized: null, firstRunPending: false },
                { firstRun: "1" },
            ),
        ).toEqual({ name: "login", query: undefined });
    });
});
