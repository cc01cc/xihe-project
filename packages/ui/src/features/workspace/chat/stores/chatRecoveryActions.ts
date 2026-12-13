import type { Ref } from "vue";
import { ApiError, api } from "../../../../composables/api";
import { logger } from "../../../../lib/logger";
import { STREAM_KEY_SEP } from "./chatStreamKeys";
import { XIHE_STORAGE_KEYS } from "./chatStoreTypes";
import { useAgentStore } from "../../../../stores/agent";
import type { ChatRunUsage, Message } from "../../../../types";
import type { RunQueuedInfo, RunRecovery, RunRecoveryState } from "./chatStoreTypes";
import type { ChatSessionActions } from "./chatSessionActions";

/** 运行恢复动作的依赖：store 的同一批 ref / Map + 会话级动作。 */
interface ChatRecoveryActionsDeps {
    messages: Ref<Record<string, Message[]>>;
    streamingMessageId: Ref<Record<string, string | null>>;
    sessionRunStates: Ref<Record<string, unknown>>;
    sessionRunQueued: Ref<Record<string, RunQueuedInfo>>;
    sessionDrafts: Ref<Record<string, string>>;
    sessionLastUsage: Ref<Record<string, ChatRunUsage>>;
    sessionBranches: Ref<Record<string, unknown[]>>;
    selectedBranchIds: Ref<Record<string, string>>;
    branchVersions: Map<string, number>;
    branchLoadPromises: Map<string, Promise<unknown[]>>;
    unprojectedRuns: Map<string, Set<string>>;
    clientOwnedMessageIds: Map<string, Set<string>>;
    runRecovery: Ref<Record<string, RunRecovery | undefined>>;
    recoveryGenerations: Map<string, number>;
    recoveryRunIds: Map<string, string>;
    generation: { value: number };
    liveStreamKeys: (sessionId: string) => string[];
    streamKey: (sessionId: string, runId?: string) => string;
    resolveStreamKey: (sessionId: string, runId?: string) => string;
    memoryActions: {
        messageHasRenderableContent: (message: Message) => boolean;
        removeRunStatusMarker: (sessionId: string, runId?: string) => void;
        findStreamingMessage: (sessionId: string, runId?: string) => unknown;
        addMessage: (sessionId: string, message: Message) => void;
        markClientOwned: (sessionId: string, messageId: string | undefined) => void;
        hasTerminalErrorForRun: (sessionId: string, runId: string) => boolean;
    };
    sessionActions: ChatSessionActions;
}

/**
 * 运行恢复动作：从 CP 取 run 真相、banner 生命周期、会话/全会话清理。
 *
 * <p>`generation` 是 store 里那个 `let recoveryGeneration` 的**持有对象**（同一份计数，不是副本）。</p>
 */
export function createChatRecoveryActions(deps: ChatRecoveryActionsDeps) {
    /**
     * 这些 code 是"流本身断了"的内部哨兵：没有可渲染内容时删掉空气泡是正确清理。
     * 其它 code 都是**可展示的业务错误**（含 429 准入拒绝），必须保留气泡。
     */
    const INTERNAL_STREAM_ERROR_CODES = new Set([
        "AGENT_STREAM_FAILED",
        "AGENT_STREAM_AMBIGUOUS",
        "AGENT_STREAM_TIMEOUT",
        "SSE_CONNECTION_FAILED",
    ]);

    function markStreamingError(
        sessionId: string,
        error: {
            code: string;
            detail: string;
            runId?: string;
            retryable?: boolean;
            outcome?: string;
            /** 429 RESOURCE_EXHAUSTED 的等待秒数与资源种类。 */
            retryAfterSeconds?: number;
            resourceKind?: string;
        },
    ) {
        // The failing run (when named) owns the bubble this error is written to.
        const streamKeyToClear = deps.resolveStreamKey(sessionId, error.runId),
            messageId = deps.streamingMessageId.value[streamKeyToClear];
        if (!messageId) {
            // 真实链路：占位气泡只在 SSE `onStart` 里创建（SSEStream.vue），而准入阶段的 429
            // （202 之前）不会产生任何 SSE 事件 ⇒ 直接 `return` 会把整条错误静默丢掉，
            // 用户点发送后界面什么都不显示。业务错误必须有自己的气泡。
            if (!INTERNAL_STREAM_ERROR_CODES.has(error.code)) {
                const errorMessageId = crypto.randomUUID();
                deps.memoryActions.markClientOwned(sessionId, errorMessageId);
                deps.memoryActions.addMessage(sessionId, {
                    id: errorMessageId,
                    sessionId,
                    role: "assistant",
                    content: "",
                    timestamp: new Date().toISOString(),
                    errorCode: error.code,
                    error: error.detail,
                    retryable: error.retryable ?? true,
                    retryAfterSeconds: error.retryAfterSeconds,
                    resourceKind: error.resourceKind,
                    runId: error.runId,
                    runStatus: "failed",
                    terminalOutcome: "error",
                });
                deps.sessionActions.setSessionRunState(sessionId, "error", error.runId);
            }
            // The run is over; drop the parked view and the live status line (the error box is the
            // terminal surface).
            deps.sessionActions.clearRunQueued(sessionId);
            deps.memoryActions.removeRunStatusMarker(sessionId);
            // With no bubble to carry the terminal surface, the run state must still leave the live
            // set. Otherwise the next send sees `thinking` and is offered as a follow-up to a turn
            // that has already ended.
            if (deps.liveStreamKeys(sessionId).length === 0)
                deps.sessionActions.setSessionRunState(sessionId, "idle");
            return;
        }

        const message = deps.messages.value[sessionId]?.find((msg) => msg.id === messageId);
        if (message) {
            // Tool cards are renderable content: keep a tool-only bubble (with its
            // diagnostics) alive, but only assistant text counts as "partial".
            const hasTextContent = Boolean(
                    message.content ||
                    message.parts?.some(
                        (part) => part.type !== "citation" && Boolean(part.content),
                    ),
                ),
                hasRenderableContent = hasTextContent || Boolean(message.toolCalls?.length);
            // 429 可能发生在准入（202 之前），此时气泡没有任何内容。「无内容就删气泡」假设错误
            // 总在内容之后到达，会把业务错误一起删掉，用户点发送后界面什么都不显示。
            // 所以只有内部流错误才走清理：业务错误（RESOURCE_EXHAUSTED /
            // AGENT_PRINCIPAL_DISABLED / 凭证类 4xx …）一律保留气泡并把错误字段写进去，
            // 交给 MessageItem 出本地化话术。
            if (!hasRenderableContent && INTERNAL_STREAM_ERROR_CODES.has(error.code)) {
                deps.messages.value[sessionId] = deps.messages.value[sessionId].filter(
                    (msg) => msg.id !== messageId,
                );
                deps.streamingMessageId.value[streamKeyToClear] = null;
                if (deps.liveStreamKeys(sessionId).length === 0) {
                    deps.sessionActions.setSessionRunState(sessionId, "idle");
                    deps.sessionActions.clearRunQueued(sessionId);
                    deps.memoryActions.removeRunStatusMarker(sessionId);
                }
                if (error.runId) void refreshRunRecovery(sessionId, error.runId);
                return;
            }
            message.isStreaming = false;
            message.errorCode = error.code;
            message.error = error.detail;
            message.retryable = error.retryable ?? true;
            // 429 配额或并发耗尽的等待秒数与资源种类，供 MessageItem 出本地化话术。
            message.retryAfterSeconds = error.retryAfterSeconds;
            message.resourceKind = error.resourceKind;
            message.runId = error.runId ?? message.runId;
            const ambiguous = error.outcome === "ambiguous",
                partial = !ambiguous && (hasTextContent || error.outcome === "partial");
            message.runStatus = ambiguous ? "ambiguous" : partial ? "partial" : "failed";
            message.terminalOutcome = ambiguous ? "ambiguous" : partial ? "partial" : "error";
            if (message.parts) {
                message.content = message.parts
                    .filter((part) => part.type === "text")
                    .map((part) => part.content)
                    .join("");
            }
        }

        deps.streamingMessageId.value[streamKeyToClear] = null;
        if (deps.liveStreamKeys(sessionId).length === 0) {
            deps.sessionActions.setSessionRunState(sessionId, "idle");
            deps.sessionActions.clearRunQueued(sessionId);
            deps.memoryActions.removeRunStatusMarker(sessionId);
        }
        if (error.runId) void refreshRunRecovery(sessionId, error.runId);
    }

    // Ask the CP what actually happened to the run behind a dead SSE stream. Server truth decides
    // the banner; a state is never fabricated.
    async function refreshRunRecovery(
        sessionId: string,
        runId: string,
        options: { terminalOnly?: boolean } = {},
    ): Promise<void> {
        const requestGeneration = ++deps.generation.value;
        deps.recoveryGenerations.set(sessionId, requestGeneration);
        deps.recoveryRunIds.set(sessionId, runId);
        const isCurrent = () => deps.recoveryGenerations.get(sessionId) === requestGeneration;
        try {
            const res = await api.getChatRunStatus(runId);
            if (!isCurrent() || res.sessionId !== sessionId || res.runId !== runId) return;
            // A run can fail before SSE creates its assistant bubble (for example the
            // CP RAG pre-dispatch check). The status response is then the only place
            // that knows the business error code, so materialize the same terminal
            // error bubble here instead of leaving the user with only a generic banner.
            if (
                options.terminalOnly &&
                res.status !== "failed" &&
                res.status !== "ambiguous" &&
                res.status !== "cancelled" &&
                res.status !== "succeeded" &&
                res.status !== "partial"
            ) {
                return;
            }
            if (
                res.status === "failed" &&
                res.errorCode &&
                !deps.memoryActions.hasTerminalErrorForRun(sessionId, runId)
            ) {
                markStreamingError(sessionId, {
                    code: res.errorCode,
                    detail: "",
                    runId,
                    retryable: false,
                });
            }
            // CP status is authoritative. The local parked view only survives while CP still says
            // `queued`; any other reading clears it.
            if (res.status !== "queued") deps.sessionActions.clearRunQueued(sessionId);
            const agentStore = useAgentStore();
            if (
                res.status === "awaiting_approval" ||
                (res.status === "running" && !res.leaseExpired)
            ) {
                deps.sessionActions.setSessionRunState(
                    sessionId,
                    res.status === "awaiting_approval" ? "awaiting_approval" : "thinking",
                    runId,
                );
                deps.runRecovery.value[sessionId] = {
                    state: "resumed",
                    runId,
                    message: "会话已恢复，任务仍在执行，待审批操作可继续处理",
                };
                for (const approval of res.pendingApprovals ?? []) {
                    agentStore.addApprovalRequest(approval);
                }
                void agentStore.refreshPendingApprovals();
            } else if (res.status === "failed" && res.terminalOutcome === "ambiguous") {
                // The relay stream broke while an approval was in flight — the run is
                // failed/ambiguous but the pending decision is still replayable from the server.
                deps.sessionActions.setSessionRunState(sessionId, "awaiting_approval", runId);
                deps.runRecovery.value[sessionId] = {
                    state: "resumed",
                    runId,
                    message: "连接中断，待审批操作仍可继续处理",
                };
                for (const approval of res.pendingApprovals ?? []) {
                    agentStore.addApprovalRequest(approval);
                }
                void agentStore.refreshPendingApprovals();
            } else if (
                ["cancelling", "cancelled", "failed", "ambiguous", "completed"].includes(res.status)
            ) {
                if (res.status === "cancelling" || res.status === "cancelled") {
                    cancelStreaming(sessionId, runId);
                }
                agentStore.resolveApprovalsForRun(
                    sessionId,
                    runId,
                    res.status === "cancelling" || res.status === "cancelled"
                        ? "expired"
                        : "dispatch_unknown",
                );
                if (res.status === "cancelling" || res.status === "cancelled") {
                    await agentStore.refreshPendingApprovals();
                }
                deps.sessionActions.setSessionRunState(sessionId, "idle");
                // A failed run caused by a run guard presents the reason plus the takeover hint in
                // the recovery banner — a zero-content stop (tool-only loops) leaves no assistant
                // message to carry the error box; other terminal states keep the generic copy.
                let recoveryMessage = "任务已取消或结束，未完成的执行不会继续";
                let recoveryState: RunRecoveryState = "cancelled";
                if (res.status === "failed" && res.errorCode === "RUN_NO_PROGRESS") {
                    recoveryMessage =
                        "检测到重复或无进展动作，运行已停止；可在下方输入框继续发送，接续本次会话";
                    recoveryState = "failed";
                } else if (res.status === "failed" && res.errorCode === "RUN_BUDGET_EXHAUSTED") {
                    recoveryMessage =
                        "本次运行已达到累计预算上限；可在下方输入框继续发送，接续本次会话";
                    recoveryState = "failed";
                }
                deps.runRecovery.value[sessionId] = {
                    state: recoveryState,
                    runId,
                    message: recoveryMessage,
                };
            } else if (res.status === "running" && res.leaseExpired) {
                agentStore.resolveApprovalsForRun(sessionId, runId);
                deps.sessionActions.setSessionRunState(sessionId, "idle");
                deps.runRecovery.value[sessionId] = {
                    state: "retry",
                    runId,
                    message: "任务执行租约已过期，请重试",
                };
            } else {
                // succeeded — history already shows the final message, no banner.
                agentStore.resolveApprovalsForRun(sessionId, runId);
                deps.sessionActions.setSessionRunState(sessionId, "idle");
                delete deps.runRecovery.value[sessionId];
            }
        } catch (cause) {
            if (!isCurrent()) return;
            if (
                cause instanceof ApiError &&
                (cause.problem.status === 401 || cause.problem.status === 403)
            ) {
                logger.warn("Chat run recovery authorization failed", cause);
                useAgentStore().reset();
                delete deps.runRecovery.value[sessionId];
                return;
            }
            logger.warn("Failed to refresh chat run recovery", cause);
            deps.runRecovery.value[sessionId] = {
                state: "retry",
                runId,
                message: "无法确认任务状态，请重试",
            };
        }
    }

    /** SSE 不 replay；恢复时从 run 状态补读 durable pendingApprovals。 */
    async function recoverPendingApprovals(sessionId: string): Promise<void> {
        const agentStore = useAgentStore();
        let runs: Awaited<ReturnType<typeof api.listSessionRuns>>["runs"];
        try {
            runs = (await api.listSessionRuns(sessionId, { page: 0, size: 50 })).runs;
        } catch (cause) {
            logger.warn("failed to list session runs for approval recovery", cause);
            return;
        }
        if (!Array.isArray(runs)) {
            logger.warn("session run recovery returned no run list");
            return;
        }
        for (const run of runs) {
            if (run.status !== "running" && run.status !== "awaiting_approval") continue;
            try {
                const status = await api.getChatRunStatus(run.runId);
                if (status.sessionId !== sessionId) continue;
                for (const approval of status.pendingApprovals ?? []) {
                    agentStore.addApprovalRequest(approval);
                }
                if ((status.pendingApprovals ?? []).length > 0) {
                    deps.sessionActions.setSessionRunState(
                        sessionId,
                        "awaiting_approval",
                        run.runId,
                    );
                }
            } catch (cause) {
                logger.warn("failed to read pending approvals for run recovery", cause);
            }
        }
    }

    function dismissRunRecovery(sessionId: string) {
        if (deps.recoveryRunIds.has(sessionId) || deps.runRecovery.value[sessionId]) {
            deps.generation.value += 1;
            deps.recoveryGenerations.set(sessionId, deps.generation.value);
            deps.recoveryRunIds.delete(sessionId);
        }
        delete deps.runRecovery.value[sessionId];
    }

    function invalidateRunRecovery(sessionId: string, runId: string) {
        const activeRunId =
            deps.recoveryRunIds.get(sessionId) ?? deps.runRecovery.value[sessionId]?.runId;
        if (activeRunId !== runId) return;
        deps.generation.value += 1;
        deps.recoveryGenerations.set(sessionId, deps.generation.value);
        deps.recoveryRunIds.delete(sessionId);
        delete deps.runRecovery.value[sessionId];
        deps.sessionActions.setSessionRunState(sessionId, "idle");
    }

    function clearSession(sessionId: string) {
        delete deps.messages.value[sessionId];
        deps.sessionActions.clearDraft(sessionId);
        deps.sessionActions.clearSessionBranches(sessionId);
        // The live-bubble map is keyed by (sessionId, runId) — drop every run scope.
        const streamPrefix = `${sessionId}${STREAM_KEY_SEP}`;
        for (const key of Object.keys(deps.streamingMessageId.value)) {
            if (key.startsWith(streamPrefix)) delete deps.streamingMessageId.value[key];
        }
        delete deps.sessionRunStates.value[sessionId];
        delete deps.sessionRunQueued.value[sessionId];
        delete deps.runRecovery.value[sessionId];
        deps.unprojectedRuns.delete(sessionId);
        deps.clientOwnedMessageIds.delete(sessionId);
        deps.recoveryGenerations.delete(sessionId);
        deps.recoveryRunIds.delete(sessionId);
    }

    function deleteSession(sessionId: string) {
        clearSession(sessionId);
    }

    function clearAllData() {
        for (const key of XIHE_STORAGE_KEYS) {
            try {
                localStorage.removeItem(key);
            } catch {
                // ignore
            }
        }
        deps.messages.value = {};
        deps.sessionDrafts.value = {};
        deps.sessionBranches.value = {};
        deps.selectedBranchIds.value = {};
        for (const sessionId of new Set([
            ...deps.branchVersions.keys(),
            ...deps.branchLoadPromises.keys(),
        ])) {
            deps.branchVersions.set(sessionId, (deps.branchVersions.get(sessionId) ?? 0) + 1);
        }
        deps.branchLoadPromises.clear();
        deps.streamingMessageId.value = {};
        deps.sessionRunStates.value = {};
        deps.sessionRunQueued.value = {};
        deps.sessionLastUsage.value = {};
        deps.runRecovery.value = {};
        deps.unprojectedRuns.clear();
        deps.clientOwnedMessageIds.clear();
        deps.generation.value += 1;
        deps.recoveryGenerations.clear();
        deps.recoveryRunIds.clear();
    }

    function clearForUserSwitch() {
        deps.messages.value = {};
        deps.sessionDrafts.value = {};
        deps.sessionBranches.value = {};
        deps.selectedBranchIds.value = {};
        for (const sessionId of new Set([
            ...deps.branchVersions.keys(),
            ...deps.branchLoadPromises.keys(),
        ])) {
            deps.branchVersions.set(sessionId, (deps.branchVersions.get(sessionId) ?? 0) + 1);
        }
        deps.branchLoadPromises.clear();
        deps.streamingMessageId.value = {};
        deps.sessionRunStates.value = {};
        deps.sessionRunQueued.value = {};
        deps.sessionLastUsage.value = {};
        deps.runRecovery.value = {};
        deps.unprojectedRuns.clear();
        deps.clientOwnedMessageIds.clear();
        deps.generation.value += 1;
        deps.recoveryGenerations.clear();
        deps.recoveryRunIds.clear();
    }

    function cancelStreaming(sessionId: string, runId: string) {
        const streamKeyToClear = deps.streamKey(sessionId, runId),
            messageId = deps.streamingMessageId.value[streamKeyToClear];
        const message = deps.messages.value[sessionId]?.find((msg) => msg.id === messageId);
        if (message && message.runId && message.runId !== runId) return;
        if (message) {
            if (!deps.memoryActions.messageHasRenderableContent(message)) {
                deps.messages.value[sessionId] = deps.messages.value[sessionId].filter(
                    (msg) => msg.id !== messageId,
                );
            } else {
                message.isStreaming = false;
                message.runStatus = "cancelled";
                message.terminalOutcome = "cancelled";
                message.toolCalls = message.toolCalls?.map((toolCall) =>
                    toolCall.status === "running" || toolCall.status === "pending"
                        ? { ...toolCall, status: "cancelled" }
                        : toolCall,
                );
                if (message.parts) {
                    message.content = message.parts
                        .filter((part) => part.type === "text")
                        .map((part) => part.content)
                        .join("");
                }
            }
        }
        deps.streamingMessageId.value[streamKeyToClear] = null;
        // Keep the session state live while a sibling run is still streaming.
        if (deps.liveStreamKeys(sessionId).length === 0) {
            deps.sessionActions.setSessionRunState(sessionId, "idle");
            // The run is no longer active from the view's side.
            deps.sessionActions.clearRunQueued(sessionId);
            // The `interrupted` marker added just above is semantic history and survives
            // `removeRunStatusMarker` (it only removes live "…is running" lines).
            deps.memoryActions.removeRunStatusMarker(sessionId);
        }
    }

    return {
        cancelStreaming,
        markStreamingError,
        refreshRunRecovery,
        recoverPendingApprovals,
        dismissRunRecovery,
        invalidateRunRecovery,
        clearSession,
        deleteSession,
        clearAllData,
        clearForUserSwitch,
    };
}
