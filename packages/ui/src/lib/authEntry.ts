import type { LocationQueryRaw } from "vue-router";

/**
 * 入口 bootstrap 的三态读数。
 *
 * <p>`initialized === null` 表示状态不可读（401、网络失败或 malformed response）。它不能
 * 被折叠成 `false`：那会把 CP 故障伪造成“新实例”，把已初始化实例送进建号页。只有 CP
 * 明确回答 `false` 才允许显示普通 onboarding。</p>
 *
 * <p>`firstRunPending` 是独立事实：launcher 已生成待披露管理员，即使 bootstrap 状态暂时
 * 不可读，也应走一次性首启账号页；但状态接口失败时它默认 false，不能伪造 pending。</p>
 */
export interface EntryBootstrap {
    initialized: boolean | null;
    firstRunPending: boolean;
}

export interface EntryBootstrapProbe {
    initialized: boolean | null;
    firstRunPending: boolean;
}

export interface EntryBootstrapReaders {
    initialized: () => Promise<{ initialized: boolean | null }>;
    firstRunPending: () => Promise<{ pending: boolean }>;
    firstRunConfirmed?: () => boolean;
}

/**
 * 部署级首装确认完成态。
 *
 * <p>`/bootstrap/first-run-account/status` 只在 pending 窗口开放；确认完成后 prod 本地门会
 * 拒绝该端点。这个浏览器标记只回答“是否还需要探测”，不是登录或入口授权事实。</p>
 */
export const FIRST_RUN_ACCOUNT_CONFIRMED_STORAGE_KEY = "xihe:first-run-account-confirmed";

export function isFirstRunAccountConfirmed(): boolean {
    try {
        return globalThis.localStorage?.getItem(FIRST_RUN_ACCOUNT_CONFIRMED_STORAGE_KEY) === "1";
    } catch {
        return false;
    }
}

export function markFirstRunAccountConfirmed(): void {
    try {
        globalThis.localStorage?.setItem(FIRST_RUN_ACCOUNT_CONFIRMED_STORAGE_KEY, "1");
    } catch {
        // localStorage 不可写不应让已成功的 ACK / rewrite 在 UI 上变成失败。
    }
}

/**
 * 读取入口状态，并把“不可读”保留为 `null`。
 *
 * <p>两个请求彼此独立：account status 失败不应抹掉已经读到的 initialized，initialized
 * 失败也不应伪造 `pending=false` 之外的结论。失败通过回调上报，调用方负责结构化日志。</p>
 *
 * <p>一旦部署组件已确认首装完成，status 端点本身在 prod 会关闭；此时直接得到
 * `firstRunPending=false`，不再发注定 403 的探测。</p>
 */
export async function readEntryBootstrap(
    readers: EntryBootstrapReaders,
    onFailure?: (probe: "initialized" | "firstRunPending", error: unknown) => void,
): Promise<EntryBootstrap> {
    let initialized: boolean | null = null;
    try {
        const result = await readers.initialized();
        initialized = typeof result.initialized === "boolean" ? result.initialized : null;
    } catch (error) {
        onFailure?.("initialized", error);
    }

    let firstRunPending = false;
    let firstRunConfirmed = false;
    try {
        firstRunConfirmed = readers.firstRunConfirmed?.() === true;
    } catch {
        firstRunConfirmed = false;
    }
    if (!firstRunConfirmed) {
        try {
            const result = await readers.firstRunPending();
            firstRunPending = result.pending === true;
        } catch (error) {
            onFailure?.("firstRunPending", error);
        }
    }

    return { initialized, firstRunPending };
}

export type UnauthenticatedEntry = "onboarding" | "login";

/**
 * 未登录访问受保护路由时的入口决策。只有明确 `initialized === false` 才进 onboarding；
 * 未知状态一律 fail closed 到 login。
 */
export function resolveUnauthenticatedEntry(
    bootstrap: Pick<EntryBootstrapProbe, "initialized">,
): UnauthenticatedEntry {
    return bootstrap.initialized === false ? "onboarding" : "login";
}

export interface OnboardingEntryDecision {
    name: "onboarding" | "login";
    query?: LocationQueryRaw | undefined;
}

/**
 * 守卫重定向时保留调用方参数，只移除已经失效的 `firstRun`。
 *
 * <p>`redirect` 是登录后的回跳目标；其余查询参数（语言、调试标记、将来新增的入口参数）
 * 不应因为一次守卫判定被静默吞掉。这里按 vue-router 的 `LocationQueryValue` 类型保留合法的
 * 标量与数组，丢弃无法序列化的对象/布尔值；入口守卫不负责清洗任意 query。</p>
 */
function retainOnboardingQuery(query: Record<string, unknown>): LocationQueryRaw {
    const retained: LocationQueryRaw = {};
    for (const [key, value] of Object.entries(query)) {
        if (key === "firstRun") continue;
        if (
            typeof value === "string" ||
            typeof value === "number" ||
            value === null ||
            value === undefined
        ) {
            retained[key] = value;
        } else if (
            Array.isArray(value) &&
            value.every((item) => typeof item === "string" || typeof item === "number")
        ) {
            retained[key] = value as (string | number)[];
        }
    }
    return retained;
}

/**
 * `/onboarding` 的守卫决策。
 *
 * <ul>
 *   <li>显式 pending 且未带 `firstRun=1` ⇒ 同一页补上 `firstRun=1`；</li>
 *   <li>没有 pending：只有明确 `initialized === false` 才允许普通建号页；</li>
 *   <li>已初始化或状态未知 ⇒ 去 login；</li>
 *   <li>陈旧 `?firstRun=1` 一律移除，不能凭 query 参数进入首启账号组件。</li>
 * </ul>
 */
export function resolveOnboardingEntry(
    bootstrap: EntryBootstrap,
    query: Record<string, unknown>,
): OnboardingEntryDecision | null {
    const asksForFirstRun = query.firstRun === "1";
    const retained = retainOnboardingQuery(query);

    if (bootstrap.firstRunPending) {
        if (asksForFirstRun) return null;
        return {
            name: "onboarding",
            query: { ...retained, firstRun: "1" },
        };
    }

    if (bootstrap.initialized === false) {
        if (!asksForFirstRun) return null;
        return {
            name: "onboarding",
            query: Object.keys(retained).length > 0 ? retained : undefined,
        };
    }

    return {
        name: "login",
        query: Object.keys(retained).length > 0 ? retained : undefined,
    };
}
