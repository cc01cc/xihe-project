import { computed } from "vue";
import type { RouteLocationNormalizedLoaded } from "vue-router";

type PendingApprovalStore = {
    pendingApprovalSummaries: {
        sessionId: string;
        count: number;
    }[];
    abortPendingRefresh: () => void;
    clearPendingApprovals: () => void;
    refreshPendingApprovals: (force?: boolean, workspaceId?: string) => Promise<unknown>;
};

type AuthLike = {
    isAuthenticated: boolean;
    currentWorkspaceId: string | null | undefined;
};

/**
 * 壳级待审批轮询与「其他会话待审批」投影。
 *
 * task-601：轮询的生命周期跟随工作区上下文，而不是「壳挂载起、壳卸载停」。
 * 无上下文 ⇒ 停表 + 取消在途 + 清投影；有上下文 ⇒ 重新起表。
 */
export function usePendingApprovals(deps: {
    agentStore: PendingApprovalStore;
    auth: AuthLike;
    route: RouteLocationNormalizedLoaded;
    sessionStore: { currentSessionId: string | null | undefined };
}) {
    const pendingPollIntervalMs = 10_000;
    let pendingPollTimer: ReturnType<typeof setInterval> | null = null;

    const currentRouteSessionId = computed(() => {
        const sessionId = deps.route.params.sessionId;
        if (typeof sessionId === "string" && sessionId !== "default") return sessionId;
        if (deps.route.path === "/workbench" || deps.route.path.startsWith("/workbench/")) {
            return deps.sessionStore.currentSessionId;
        }
        return null;
    });

    const pendingForOtherSessions = computed(() =>
        deps.agentStore.pendingApprovalSummaries.filter(
            (summary) => summary.count > 0 && summary.sessionId !== currentRouteSessionId.value,
        ),
    );
    const pendingForOtherSessionCount = computed(() =>
        pendingForOtherSessions.value.reduce((total, summary) => total + summary.count, 0),
    );
    const totalPendingApprovalCount = computed(() =>
        deps.agentStore.pendingApprovalSummaries.reduce(
            (total, summary) => total + summary.count,
            0,
        ),
    );
    const firstPendingOtherSession = computed(() => pendingForOtherSessions.value[0] ?? null);

    function refreshPendingApprovals() {
        // task-601 残留口：路由切到 ws-less 页时，清上下文发生在新视图的 setup 里，比
        // `route.fullPath` 的 watch 更晚 ⇒ 这一拍 `auth.currentWorkspaceId` 仍是旧工作区，
        // 请求就会带着旧头出去。上下文类型以路由为准，所以独立会话路由上一律不轮询。
        if (deps.route.name === "standalone-chat") {
            stopPendingPolling();
            deps.agentStore.clearPendingApprovals();
            return;
        }
        if (!deps.auth.isAuthenticated || !deps.auth.currentWorkspaceId) {
            deps.agentStore.clearPendingApprovals();
            return;
        }
        void deps.agentStore.refreshPendingApprovals(
            false,
            deps.auth.currentWorkspaceId ?? undefined,
        );
    }

    function stopPendingPolling() {
        if (pendingPollTimer) {
            clearInterval(pendingPollTimer);
            pendingPollTimer = null;
        }
        deps.agentStore.abortPendingRefresh();
    }

    function startPendingPolling() {
        stopPendingPolling();
        refreshPendingApprovals();
        if (!deps.auth.isAuthenticated || !deps.auth.currentWorkspaceId) return;
        pendingPollTimer = setInterval(refreshPendingApprovals, pendingPollIntervalMs);
    }

    return {
        pendingForOtherSessions,
        pendingForOtherSessionCount,
        totalPendingApprovalCount,
        firstPendingOtherSession,
        refreshPendingApprovals,
        stopPendingPolling,
        startPendingPolling,
    };
}
