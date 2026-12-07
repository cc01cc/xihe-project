import { computed, ref } from "vue";
import { ApiError, request } from "../../composables/api";
import { useAuthStore } from "../../stores/auth";

/**
 * D-2005 用户分区访问通知的**用户级读模型**（task-2070）。
 *
 * <p>收件人由 CP 从 Bearer 派生：这里不收 recipient 参数、不传 `X-Workspace-Id`。
 * 通知正文只有访问元数据，页面行组件不得把 `reason` 当受保护内容展开。</p>
 *
 * <p>状态语义沿用用户待答投影：`items === null` = 还没加载；`forbidden` = 403，
 * 与真正的空列表分开。侧栏徽标与页面读同一份实例（模块级单例），不各拉一条。</p>
 */

/**
 * 分区通知文案 key（中英同批，见 `task-1999`）；`""` = 有行可渲染时显示分区说明。
 *
 * <p>放在读模型而非页面，是为了让 403（页面既有 `notifications-forbidden` 块）
 * 之外的三种状态在 `task-2070` 与 `task-1999` 之间只有一处定义。</p>
 */
/** 分区通知分区标题；未读时把服务端计数拼在标题后（中英同批，见 `task-1999`）。 */
export const SECURITY_NOTICE_TEXT_KEYS = {
    loading: "userQuestions.securityAccess.loading",
    error: "userQuestions.securityAccess.loadFailed",
    empty: "userQuestions.securityAccess.emptyTitle",
    "": "userQuestions.securityAccess.description",
} as const;

export interface SecurityAccessNotice {
    id: string;
    /**
     * 服务端字符串，**不闭合 union**：`task-2010` 会把 resourceType 从
     * `scratchpad_note` 切到 `scratchpad_notebook`，UI 必须能显示未知值。
     */
    notificationType: string;
    actorUserId: string;
    agentPrincipalId: string | null;
    resourceType: string;
    resourceId: string;
    reason: string;
    result: string;
    accessedAt: string;
    readAt: string | null;
}

export interface SecurityAccessNoticePage {
    items: SecurityAccessNotice[];
    unreadCount: number;
    nextCursor: string | null;
}

/**
 * 分区通知分区的单行状态；`""` 表示有行可渲染。
 *
 * <p>403 不在这里：它由页面既有的 `notifications-forbidden` 呈现，避免同一个
 * 「无权」语义在页面里出现两套。状态由读模型派生，页面只做文案与色调映射。</p>
 */
export type SecurityNoticeKind = "" | "loading" | "error" | "empty";

interface SecurityNoticesState {
    items: SecurityAccessNotice[] | null;
    unreadCount: number;
    loading: boolean;
    loadingMore: boolean;
    error: string;
    forbidden: boolean;
    nextCursor: string | null;
}

const DEFAULT_LIMIT = 20;
/** Hint 合并窗：同窗内的多个 `security_notice_created` 帧只换一次收件箱请求。 */
const HINT_COALESCE_MS = 300;

function initial(): SecurityNoticesState {
    return {
        items: null,
        unreadCount: 0,
        loading: false,
        loadingMore: false,
        error: "",
        forbidden: false,
        nextCursor: null,
    };
}

const state = ref<SecurityNoticesState>(initial());
let inflight: Promise<void> | null = null;
let generation = 0;
let ownerKey = "";
let hintTimer: ReturnType<typeof setTimeout> | null = null;
/**
 * 在途期间又有 hint 到达：`reload()` 复用 `inflight` 时只能拿到请求开始前的快照，
 * 不记脏就会永久丢掉这次失效。结算后最多补拉一次（不做 while 循环，避免事件流下请求风暴）。
 */
let dirty = false;

/**
 * 认证主体切换时丢弃旧投影：模块级单例会在「登出 → 换账号 → 再登录」间复用，
 * 只靠 generation 不足以阻止旧账号已结算的数据继续显示；必须在每次入口动作前认主。
 */
function adoptOwner(): void {
    const next = useAuthStore().user?.id ?? "";
    if (ownerKey === next) return;
    generation += 1;
    inflight = null;
    state.value = initial();
    ownerKey = next;
}

function queryPath(limit: number, cursor?: string | null): string {
    const query = new URLSearchParams();
    query.set("limit", String(limit));
    if (cursor) query.set("cursor", cursor);
    const suffix = query.toString();
    return `/user-notifications/security-access${suffix ? `?${suffix}` : ""}`;
}

/**
 * 严格信封：形状不符就抛错。
 *
 * <p>不把契约破损显示成「没有通知」；`unreadCount` 缺失也不得用本地重算冒充，
 * 否则徽标与列表会变成两套事实。</p>
 */
function assertPage(raw: unknown): SecurityAccessNoticePage {
    if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
        throw new Error(
            `listSecurityAccessNotifications: unexpected payload (received ${
                raw === null ? "null" : typeof raw
            }; expected an object with items/unreadCount/nextCursor)`,
        );
    }
    const record = raw as Record<string, unknown>;
    if (!Array.isArray(record.items)) {
        throw new Error(
            `listSecurityAccessNotifications: "items" is not an array (received ${
                record.items === null ? "null" : typeof record.items
            })`,
        );
    }
    if (typeof record.unreadCount !== "number") {
        throw new Error(
            `listSecurityAccessNotifications: "unreadCount" is not a number (received ${typeof record.unreadCount})`,
        );
    }
    return {
        items: record.items as SecurityAccessNotice[],
        unreadCount: record.unreadCount,
        nextCursor: typeof record.nextCursor === "string" ? record.nextCursor : null,
    };
}

async function loadFirstPage(): Promise<void> {
    const issuedAt = generation;
    state.value = { ...state.value, loading: true, error: "", forbidden: false };
    try {
        const page = assertPage(await request<unknown>(queryPath(DEFAULT_LIMIT)));
        if (issuedAt !== generation) return;
        state.value = {
            ...state.value,
            items: page.items,
            unreadCount: page.unreadCount,
            nextCursor: page.nextCursor,
        };
    } catch (cause) {
        if (issuedAt !== generation) return;
        const isForbidden = cause instanceof ApiError && cause.problem.status === 403;
        state.value = {
            ...state.value,
            items: null,
            unreadCount: 0,
            nextCursor: null,
            forbidden: isForbidden,
            error: isForbidden ? "" : cause instanceof ApiError ? cause.message : String(cause),
        };
    } finally {
        if (issuedAt === generation) state.value = { ...state.value, loading: false };
    }
}

/**
 * 首拉 / 重拉。在途复用同一个 promise：页面与壳可能同时触发，不能各发一条。
 */
function reload(): Promise<void> {
    adoptOwner();
    if (inflight) return inflight;
    const issuedAt = generation;
    const shared = (async () => {
        try {
            await loadFirstPage();
            if (dirty && issuedAt === generation) {
                dirty = false;
                await loadFirstPage();
            }
        } finally {
            if (issuedAt === generation) {
                dirty = false;
                inflight = null;
            }
        }
    })();
    inflight = shared;
    return shared;
}

/** 幂等：已加载且无错时复用；用于 rail 徽标首帧与页面挂载的合流。 */
function ensureLoaded(): Promise<void> {
    adoptOwner();
    if (state.value.items !== null && !state.value.error) return Promise.resolve();
    return reload();
}

/**
 * 追加下一页。`unreadCount` 仍取本次响应的服务端值，不把两页的未读数相加。
 */
async function loadMore(): Promise<void> {
    adoptOwner();
    if (inflight || state.value.loadingMore || !state.value.nextCursor) return;
    const issuedAt = generation;
    const cursor = state.value.nextCursor;
    state.value = { ...state.value, loadingMore: true, error: "" };
    try {
        const page = assertPage(await request<unknown>(queryPath(DEFAULT_LIMIT, cursor)));
        if (issuedAt !== generation) return;
        state.value = {
            ...state.value,
            items: [...(state.value.items ?? []), ...page.items],
            unreadCount: page.unreadCount,
            nextCursor: page.nextCursor,
        };
    } catch (cause) {
        if (issuedAt !== generation) return;
        state.value = {
            ...state.value,
            error: cause instanceof ApiError ? cause.message : String(cause),
        };
    } finally {
        if (issuedAt === generation) {
            state.value = { ...state.value, loadingMore: false };
            if (dirty) {
                dirty = false;
                void reload();
            }
        }
    }
}

/**
 * 标记单条已读：PUT 返回 204 或 404（不存在 / 非本人，不泄漏存在性）。
 *
 * <p>best-effort：失败不回滚列表、不阻塞其它行；成功只按服务端语义把该行
 * `readAt` 置为当前时间并让 `unreadCount - 1`（这是本地显示的乐观值，
 * 下一次 reload 以服务端计数覆盖）。</p>
 */
async function markRead(id: string): Promise<void> {
    adoptOwner();
    const current = state.value.items?.find((item) => item.id === id);
    if (!current || current.readAt) return;
    try {
        await request<void>(`/user-notifications/security-access/${encodeURIComponent(id)}/read`, {
            method: "PUT",
        });
        const items = state.value.items?.map((item) =>
            item.id === id ? { ...item, readAt: item.readAt ?? new Date().toISOString() } : item,
        );
        state.value = {
            ...state.value,
            items: items ?? state.value.items,
            unreadCount: Math.max(0, state.value.unreadCount - 1),
        };
    } catch {
        // 读回执是尽力而为：行仍然可读，下一次打开页面再由 durable API 校正。
    }
}

/**
 * 登出 / 换账号 / 壳卸载：作废在途响应，清空投影与计数。
 *
 * <p>单例跨账号复用：不清世代的话，旧账号的迟到响应会写进新账号的列表。</p>
 */
function dispose(): void {
    generation += 1;
    inflight = null;
    dirty = false;
    if (hintTimer !== null) {
        clearTimeout(hintTimer);
        hintTimer = null;
    }
    state.value = initial();
}

/**
 * 一个 `security_notice_created` hint 到达（`{notificationId}` only）。
 *
 * <p>hint 只标记收件箱投影失效，不追加本地行、不猜正文；同一 notificationId 或同窗重复帧
 * 只合并成一次重拉。`notificationId` 由调用方校验非空，本函数不把它写进任何本地状态。</p>
 */
function onUserChannelHint(_notificationId: string): boolean {
    if (hintTimer !== null) return true;
    hintTimer = setTimeout(() => {
        hintTimer = null;
        if (inflight || state.value.loadingMore) {
            dirty = true;
        } else {
            void reload();
        }
    }, HINT_COALESCE_MS);
    return true;
}

export function useSecurityNotices() {
    return {
        items: computed(() => state.value.items),
        unreadCount: computed(() => state.value.unreadCount),
        loading: computed(() => state.value.loading),
        loadingMore: computed(() => state.value.loadingMore),
        error: computed(() => state.value.error),
        forbidden: computed(() => state.value.forbidden),
        nextCursor: computed(() => state.value.nextCursor),
        hasUnread: computed(() => state.value.unreadCount > 0),
        kind: computed<SecurityNoticeKind>(() => {
            if (state.value.loading && state.value.items === null) return "loading";
            if (state.value.error) return "error";
            if (state.value.items?.length === 0) return "empty";
            return "";
        }),
        reload,
        ensureLoaded,
        loadMore,
        markRead,
        onUserChannelHint,
        dispose,
    };
}
