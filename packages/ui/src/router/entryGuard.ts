import type { RouteLocationRaw } from "vue-router";
import { api, request } from "../composables/api";
import { logger } from "../lib/logger";
import {
    isFirstRunAccountConfirmed,
    readEntryBootstrap,
    resolveOnboardingEntry,
    resolveUnauthenticatedEntry,
    type EntryBootstrap,
} from "../lib/authEntry";
import { isEntryRouteName, shouldBounceEntryToWorkspace } from "./loginEntry";
import { loginRedirectTarget } from "./safeRedirect";

/**
 * 首启 provider 向导的续跑标记。
 *
 * <p>写在 `localStorage` 而不是 `sessionStorage`：刷新会清掉 sessionStorage，向导就被
 * 静默放弃；标记必须跨刷新存活，直到向导完成或被显式清除。</p>
 */
export const FIRST_RUN_PROVIDER_SETUP_MARKER = "xihe:first-run-provider-setup";

/**
 * `initialized` 成功读数每页只解析一次；失败**不缓存**，否则一时的 401/网络抖动会把
 * “未知”固化到整页生命周期。`firstRunPending` 也不缓存，但部署确认完成后由持久标记
 * 直接跳过 status 探测：该端点在 prod 的 pending 窗口关闭后只会返回 403。
 */
/**
 * `undefined` = 尚未成功读取；`null` 不能当 cache 键，因为它也表示“读取失败/不可读”。
 */
let initializedCache: boolean | null | undefined;

export async function resolveEntryBootstrap(): Promise<EntryBootstrap> {
    return readEntryBootstrap(
        {
            initialized: async () => {
                if (initializedCache !== undefined) {
                    return { initialized: initializedCache };
                }
                const status = await api.bootstrapStatus();
                // 只缓存 `true`。`false` 会在同页注册/换账号后变成过期事实，
                // 下一轮入口必须重新问 CP，而不是把用户再次送进建号页。
                if (status.initialized === true) {
                    initializedCache = true;
                }
                return status;
            },
            firstRunPending: () =>
                request<{ pending: boolean }>("/bootstrap/first-run-account/status", {
                    cache: "no-store",
                }),
            firstRunConfirmed: isFirstRunAccountConfirmed,
        },
        (probe, error) => {
            logger.warn("auth_entry_bootstrap_failed", {
                probe,
                errorCode: error instanceof Error ? error.name : "UnknownError",
            });
        },
    );
}

/**
 * 入口守卫读取的最小路由形状。
 *
 * <p>structural（而不是 `RouteLocationNormalized`）让入口判定保持可单测：调用方给一个
 * `name / query / fullPath` 三字段对象就能复现守卫分支，不必搭真 router。</p>
 */
export interface EntryRouteLike {
    name: unknown;
    query: Record<string, unknown>;
    fullPath: string;
}

export interface EntryGuardInput {
    to: EntryRouteLike;
    token: string | null;
    requiresAuth: boolean;
}

function cachedUserPresent(): boolean {
    return localStorage.getItem("xihe-user") !== null;
}

function pendingFirstRunProviderSetup(token: string | null): boolean {
    return (
        Boolean(token) &&
        cachedUserPresent() &&
        localStorage.getItem(FIRST_RUN_PROVIDER_SETUP_MARKER) === "1"
    );
}

/**
 * 入口守卫（login / register / onboarding + 未登录访问受保护页）。
 *
 * <p>行为逐条对应抽取前的 `router/index.ts` 分支，顺序不可调换：</p>
 * <ol>
 *   <li>首启 provider 向导未完成 ⇒ 去 `onboarding?providerSetup=1`（向导页自身除外）；</li>
 *   <li>未登录访问入口页 ⇒ 按 bootstrap 三态决定 onboarding / login；</li>
 *   <li>未登录访问受保护页 ⇒ onboarding 或 login（带 `redirect`）；</li>
 *   <li>已登录（token + 缓存 user 齐备）误访问入口页 ⇒ 回工作台。</li>
 * </ol>
 *
 * @returns 重定向目标；`null` 表示放行给后续工作区恢复逻辑。
 */
export async function resolveEntryGuardRedirect({
    to,
    token,
    requiresAuth,
}: EntryGuardInput): Promise<RouteLocationRaw | null> {
    if (
        pendingFirstRunProviderSetup(token) &&
        !(to.name === "onboarding" && to.query.providerSetup === "1")
    ) {
        return {
            name: "onboarding",
            query: { providerSetup: "1", redirect: loginRedirectTarget(to.fullPath) },
        };
    }

    if (!token && isEntryRouteName(to.name)) {
        const bootstrap = await resolveEntryBootstrap();
        if (to.name === "onboarding") {
            const decision = resolveOnboardingEntry(bootstrap, to.query);
            if (decision) return decision;
        } else if (bootstrap.firstRunPending) {
            return {
                name: "onboarding",
                query: { firstRun: "1", redirect: loginRedirectTarget(to.fullPath) },
            };
        }
        if (to.name === "login" && bootstrap.initialized === false) {
            return { name: "onboarding", query: { redirect: loginRedirectTarget(to.fullPath) } };
        }
    }

    if (requiresAuth && !token) {
        const bootstrap = await resolveEntryBootstrap();
        // PLAN-0612 T6.3：入口判定抽成纯函数（`lib/authEntry.ts`），才能对"仍跳 /login"这类回归
        // 做单测。PLAN-0758 后只剩 onboarding / login 两态。
        const entry = resolveUnauthenticatedEntry(bootstrap);
        if (entry === "onboarding") {
            return {
                name: "onboarding",
                query: bootstrap.firstRunPending
                    ? { firstRun: "1", redirect: loginRedirectTarget(to.fullPath) }
                    : { redirect: loginRedirectTarget(to.fullPath) },
            };
        }
        return { name: "login", query: { redirect: loginRedirectTarget(to.fullPath) } };
    }

    if (
        isEntryRouteName(to.name) &&
        shouldBounceEntryToWorkspace(Boolean(token), cachedUserPresent()) &&
        !(to.name === "onboarding" && to.query.providerSetup === "1")
    ) {
        // task-224 档 3（守卫语义，**行为变更**）：旧判据是"localStorage 里有 token 就弹走"，
        // 于是半个会话（token 残留、user 已没了，或 token 早已过期但没被校验）也会被当成
        // 已登录弹进 /workspace —— 那正是"12 个并发 401"的起点。新判据要求**会话材料齐备**
        // （token + 缓存 user 都在）才让路；不齐备就停在入口页。
        return { path: "/workbench" };
    }

    return null;
}
