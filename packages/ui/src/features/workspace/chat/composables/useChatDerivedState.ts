import { computed, ref, type Ref } from "vue";
import { useI18n } from "vue-i18n";
import { useChatStore } from "../stores/chat.ts";
import { api } from "../../../../composables/api";
import { logger } from "../../../../lib/logger";
import type {
    DispatchQueueEntry,
    SessionDerivedStateResponse,
    SessionRunSummary,
    ToolCallWaitingOn,
} from "../../../../types";
import { isTerminalRunStatus } from "../runStateView";
import { useDerivedAnchors } from "./useDerivedAnchors";

const RUN_CATCHUP_INTERVAL_MS = 1000;
const RUN_CATCHUP_MAX_ATTEMPTS = 30;

/**
 * derived-state / run 摘要 / 投放队列 / 追平循环（task-1098 从 `ChatPanel.vue` 逐字外移）。
 *
 * <p>四个读面共用同一个 `sessionId` 失效闸（requestId + props 校验），所以留在一个
 * composable 内，避免「切会话后旧请求回填到新会话」在多处各修一遍。</p>
 */
export function useChatDerivedState(opts: {
    sessionId: () => string;
    loadSessionMessages: (sessionId: string, required?: ReadonlySet<string>) => Promise<void>;
    guidancePanelRef: Ref<{ refetch?: () => void } | null>;
}) {
    const { t } = useI18n();
    const chatStore = useChatStore();
    const derivedState = ref<SessionDerivedStateResponse | null>(null);
    const derivedStateLoading = ref(false);
    const derivedStateError = ref(false);
    const waitingOnByToolCallId = ref<Record<string, ToolCallWaitingOn>>({});
    let derivedStateRequestId = 0;
    let waitingOnRequestId = 0;

    /**
     * PLAN-0659 T1.1：run 分组的数据源（`GET /chat/sessions/{id}/runs` 摘要）。
     * 只在会话切换与 **run 终态** 各拉一次，不做轮询。
     */
    const sessionRuns = ref<SessionRunSummary[]>([]);

    /**
     * task-1 / D-1846：派生态 anchor（子会话状态卡）。投影只用既有读面，**不新增轮询**。
     */
    const { anchors: derivedAnchors, hiddenCount: derivedAnchorsHiddenCount } = useDerivedAnchors({
        sessionId: opts.sessionId,
        derivedState: () => derivedState.value,
    });

    /**
     * task-161 / D-1786 面 B：恢复投放队列的位置。`position` 是 CP 给的队头距离，本页不推算。
     */
    const dispatchQueue = ref<DispatchQueueEntry[]>([]);

    const currentRunId = computed(() => chatStore.getSessionRunId(opts.sessionId()));
    const currentRunStatus = computed(() => chatStore.getSessionRunState(opts.sessionId()).status);
    /** PLAN-0631 D31-04: CP parks a Run (`status:"queued"`) instead of dispatching it. */
    const runQueued = computed(() => chatStore.getRunQueued(opts.sessionId()));
    /** Only `agent_down` exists on the wire today; an unknown reason gets the generic hint. */
    const QUEUED_REASON_KEYS: Record<string, string> = {
        agent_down: "chat.runState.reasonAgentDown",
    };
    const runQueuedHint = computed(() => {
        const reason = runQueued.value?.reason;
        return t((reason ? QUEUED_REASON_KEYS[reason] : undefined) ?? "chat.runState.queuedHint");
    });

    async function refreshDispatchQueue(sessionId: string): Promise<void> {
        if (!sessionId) {
            dispatchQueue.value = [];
            return;
        }
        try {
            const response = await api.getSessionDispatchQueue(sessionId);
            if (opts.sessionId() !== sessionId) return;
            dispatchQueue.value = response.queue ?? [];
        } catch (cause) {
            // 位置是辅助事实：读不到就撤标记，绝不用旧位置继续显示。
            if (opts.sessionId() === sessionId) dispatchQueue.value = [];
            logger.warn("failed to load dispatch queue", cause);
        }
    }

    /** 跳到该排队 run 的消息/等待卡（消息列表的 run 头带 `data-run-id`）。 */
    function jumpToQueuedRun(runId: string): void {
        const target = document.querySelector(`[data-run-id="${runId}"]`);
        if (target instanceof HTMLElement) target.scrollIntoView({ block: "center" });
    }

    async function refreshSessionRuns(sessionId: string): Promise<void> {
        if (!sessionId) return;
        try {
            const response = await api.listSessionRuns(sessionId, { page: 0, size: 100 });
            if (opts.sessionId() !== sessionId) return;
            sessionRuns.value = response.runs;
        } catch (cause) {
            // 非关键展示数据：失败只记日志，run 头退回 message 自带的 runStatus。
            logger.warn("failed to load session runs", cause);
        }
    }

    const runCatchupTimers = new Map<string, ReturnType<typeof setInterval>>();

    function stopRunCatchup(sessionId: string): void {
        const timer = runCatchupTimers.get(sessionId);
        if (timer !== undefined) {
            clearInterval(timer);
            runCatchupTimers.delete(sessionId);
        }
    }

    function hasRunCatchup(sessionId: string): boolean {
        return runCatchupTimers.has(sessionId);
    }

    async function loadWaitingOnProjection(
        sessionId: string,
        activeChildren: SessionDerivedStateResponse["activeChildren"],
    ) {
        const requestId = ++waitingOnRequestId;
        const activeByRunId = new Map(activeChildren.map((child) => [child.runId, child]));
        if (activeByRunId.size === 0) {
            waitingOnByToolCallId.value = {};
            return;
        }

        try {
            const waitingOn: Record<string, ToolCallWaitingOn> = {};
            const childSessionIds = [
                ...new Set(activeChildren.map((child) => child.childSessionId)),
            ];
            for (const childSessionId of childSessionIds) {
                const runs = await api.listSessionRuns(childSessionId, { page: 0, size: 200 });
                for (const run of runs.runs) {
                    const child = activeByRunId.get(run.runId);
                    if (!child || !run.waitingToolCallId) continue;
                    waitingOn[run.waitingToolCallId] = {
                        childRunId: child.runId,
                        name: child.name,
                        status: child.status,
                    };
                }
            }

            if (opts.sessionId() === sessionId && requestId === waitingOnRequestId) {
                waitingOnByToolCallId.value = waitingOn;
            }
        } catch (cause) {
            if (opts.sessionId() === sessionId && requestId === waitingOnRequestId) {
                waitingOnByToolCallId.value = {};
            }
            logger.error("Failed to load durable child wait links", cause);
        }
    }

    async function refreshDerivedState(sessionId: string) {
        if (!sessionId) return;
        const requestId = ++derivedStateRequestId;
        derivedStateLoading.value = true;
        derivedStateError.value = false;
        try {
            const result = await api.getSessionDerivedState(sessionId);
            if (opts.sessionId() !== sessionId || requestId !== derivedStateRequestId) return;
            derivedState.value = result;
            const activeRunIds = new Set(result.activeChildren.map((child) => child.runId));
            waitingOnByToolCallId.value = Object.fromEntries(
                Object.entries(waitingOnByToolCallId.value).filter(([, child]) =>
                    activeRunIds.has(child.childRunId),
                ),
            );
            await loadWaitingOnProjection(sessionId, result.activeChildren);
        } catch (cause) {
            if (opts.sessionId() === sessionId && requestId === derivedStateRequestId) {
                derivedStateError.value = true;
                logger.error("Failed to load Session derived state", cause);
            }
        } finally {
            if (opts.sessionId() === sessionId && requestId === derivedStateRequestId) {
                derivedStateLoading.value = false;
            }
        }
    }

    function handleDerivedStateRefresh() {
        void refreshDerivedState(opts.sessionId());
        opts.guidancePanelRef.value?.refetch?.();
    }

    function catchUpInFlightRunProjection(sessionId: string): void {
        stopRunCatchup(sessionId);
        let attempts = 0;
        // 首次 tick 只见已终态的会话时不重拉（挂载那次 loadSessionMessages 已是新鲜投影）。
        let sawActiveRun = false;
        const tick = async (): Promise<void> => {
            attempts += 1;
            const exhausted = attempts >= RUN_CATCHUP_MAX_ATTEMPTS;
            try {
                const response = await api.listSessionRuns(sessionId, { page: 0, size: 50 });
                if (opts.sessionId() !== sessionId) {
                    stopRunCatchup(sessionId);
                    return;
                }
                const hasActiveRun = response.runs.some((run) => !isTerminalRunStatus(run.status));
                if (hasActiveRun) sawActiveRun = true;
                // PLAN-0659 T1.1：run 摘要由**这个**唯一的会话激活期消费者落盘。
                sessionRuns.value = response.runs;
                // task-161：还有 run 在排队（或本页已知队列非空）⇒ 同轮刷新队列位置。
                if (
                    dispatchQueue.value.length > 0 ||
                    response.runs.some((run) => run.status === "queued")
                ) {
                    void refreshDispatchQueue(sessionId);
                }
                if (sawActiveRun) await opts.loadSessionMessages(sessionId);
                if (!hasActiveRun || exhausted) stopRunCatchup(sessionId);
            } catch (cause) {
                logger.warn("run projection catch-up tick failed", cause);
                if (exhausted) stopRunCatchup(sessionId);
            }
        };
        void tick();
        runCatchupTimers.set(
            sessionId,
            setInterval(() => void tick(), RUN_CATCHUP_INTERVAL_MS),
        );
    }

    function resetDerivedState(): void {
        derivedStateRequestId += 1;
        waitingOnRequestId += 1;
        derivedState.value = null;
        derivedStateError.value = false;
        derivedStateLoading.value = Boolean(opts.sessionId());
        waitingOnByToolCallId.value = {};
        dispatchQueue.value = [];
    }

    function stopAllCatchups(): void {
        for (const id of runCatchupTimers.keys()) stopRunCatchup(id);
    }

    return {
        derivedState,
        derivedStateLoading,
        derivedStateError,
        waitingOnByToolCallId,
        derivedAnchors,
        derivedAnchorsHiddenCount,
        sessionRuns,
        dispatchQueue,
        currentRunId,
        currentRunStatus,
        runQueued,
        runQueuedHint,
        refreshDispatchQueue,
        jumpToQueuedRun,
        refreshSessionRuns,
        loadWaitingOnProjection,
        refreshDerivedState,
        handleDerivedStateRefresh,
        catchUpInFlightRunProjection,
        stopRunCatchup,
        hasRunCatchup,
        stopAllCatchups,
        resetDerivedState,
    };
}
