import { ref, onUnmounted, getCurrentInstance, toValue, type MaybeRefOrGetter } from "vue";
import { getActivePinia } from "pinia";
import { i18n } from "../../../../i18n";
import { useAgentStore } from "../../../../stores/agent";
import { useCheckpointStore } from "../../../../stores/checkpoint";
import { useChatStore } from "../stores/chat.ts";
import { logger } from "../../../../lib/logger";
import { normalizeRefusalCode, presentError } from "../../../../lib/errorMessages";
import { normalizeToolEntityRefs } from "../../../../lib/toolEntityRefs";
import { chatTransport } from "../../../../services/chatTransport";
import { notifySessionConnection, notifySessionEvent } from "../sessionEvents";
import { applyTransportAttempt, applyTransportProgress } from "../transportLive";
import { EventKeys } from "../eventKeys.ts";
import {
    ApiError,
    apiAuthHeaders,
    apiRaw,
    normalizeApprovalRequest,
    normalizeWorkspaceCheckpointEvent,
} from "../../../../composables/api";
import type { EventSourceMessage } from "@microsoft/fetch-event-source";
import type { ChatRunResponse, ToolCall } from "../../../../types";
import {
    SSE_CONNECTION_ID,
    STREAM_TIMEOUT_MS,
    normalizeDiagnostics,
    normalizeTokenContent,
    parseAgentContextTruncation,
    parseParticipantEnvelope,
    toolResultStatus,
} from "./sse/envelope";
import type { SSECallbacks, SSEErrorPayload, SendMessageOptions } from "./sse/types";

// 兼容既有引用路径：spec 与组件一直从 "../composables/useSSE" 取这两个解析函数与类型。
export { parseAgentContextTruncation, parseParticipantEnvelope } from "./sse/envelope";
export type {
    AgentContextTruncation,
    SSECallbacks,
    SSEErrorPayload,
    SendMessageOptions,
} from "./sse/types";

/**
 * task-1954：会话实时流的三态。
 *
 * <p>状态 owner 是 `useSSE`，不是全局横幅或 footer。`reconnecting` 表示客户端仍会
 * 自动重试（网络错误、普通 close、非终态 429）；`disconnected` 表示终态失败或调用方
 * 显式停止。UI 只能在读取这一条状态后展示文案，不能再用“实时更新”把文件事件或 CP
 * 健康混进同一个判断。</p>
 */
export type SessionStreamState = "connected" | "reconnecting" | "disconnected";

function getAgentStoreOrNull() {
    const pinia = getActivePinia();
    return pinia ? useAgentStore(pinia) : null;
}

function getCheckpointStoreOrNull() {
    const pinia = getActivePinia();
    return pinia ? useCheckpointStore(pinia) : null;
}

function getChatStoreOrNull() {
    const pinia = getActivePinia();
    return pinia ? useChatStore(pinia) : null;
}

export function useSSE(sessionId: MaybeRefOrGetter<string>) {
    const agentStore = getAgentStoreOrNull(),
        isConnected = ref(false),
        connectionState = ref<SessionStreamState>("disconnected"),
        isStreaming = ref(false),
        error = ref<string | null>(null);
    /**
     * PLAN-0645 M2: per-run scopes — which runs' assistant bubbles this connection is
     * currently feeding. Up to `maxConcurrentRunsPerSession` (default 2) run scopes can be
     * live at once; a token for run B arriving while run A is mid-stream opens B's bubble
     * instead of flipping A's scope. The empty-string key is the fallback scope for
     * runId-less tokens (pre-T2.1 agents or producer-less helpers); it never steals a
     * runId-carrying token.
     */
    const runScopes = new Map<string, { contentStarted: boolean }>();
    let currentCallbacks: SSECallbacks = {},
        streamTimeout: ReturnType<typeof setTimeout> | null = null,
        connectionErrorReported = false,
        terminalConnectionFailure = false,
        activeSessionId: string | null = null,
        connectionGeneration = 0,
        activeApprovalEpoch: string | null = null;

    const scopeKey = (runId: string | undefined) => runId ?? "";

    function anyContentStarted() {
        for (const scope of runScopes.values()) {
            if (scope.contentStarted) return true;
        }
        return false;
    }

    function syncStreamingState() {
        isStreaming.value = runScopes.size > 0;
    }

    function asErrorPayload(cause: unknown, fallbackCode = "AGENT_STREAM_FAILED"): SSEErrorPayload {
        if (cause instanceof ApiError) {
            return {
                code: cause.problem.code,
                detail: cause.problem.detail ?? cause.message,
                requestId: cause.problem.requestId,
                runId: cause.problem.runId,
                provider: cause.problem.provider,
                model: cause.problem.model,
                retryable: cause.problem.retryable,
                outcome: cause.problem.outcome,
                retryAfterSeconds:
                    cause.problem.retryAfterSeconds ?? cause.retryAfterSeconds ?? undefined,
                resourceKind: cause.problem.resourceKind,
            };
        }
        return {
            code: fallbackCode,
            detail: cause instanceof Error ? cause.message : String(cause),
            retryable: true,
            outcome: "error",
        };
    }

    /**
     * 与 `chatTransport.isFatalError` 保持同一条行为边界：4xx（429 除外）是终态。
     * 这里不重试、不猜测；429 仍由 transport 的退避重试处理，归入 `reconnecting`。
     */
    function isTerminalConnectionFailure(cause: unknown): boolean {
        if (!(cause instanceof ApiError)) return false;
        const status = cause.problem.status;
        return status >= 400 && status < 500 && status !== 429;
    }

    function markDisconnected(): void {
        isConnected.value = false;
        connectionState.value = "disconnected";
    }

    function markReconnecting(): void {
        isConnected.value = false;
        connectionState.value = "reconnecting";
    }

    /**
     * D23-27：代发被拒的两个业务码必须给**本地化**提示（不直显 CP 英文 detail），
     * 且因为发送已失败，不会留下乐观消息（`sendMessage` 返回 null，调用方不写 user 消息）。
     */
    function sendErrorMessage(payload: SSEErrorPayload): string {
        if (payload.code === "PARTICIPANT_CAP_DENIED") {
            return i18n.global.t("workspace.speakAsCapDenied");
        }
        if (payload.code === "PARTICIPANT_DISABLED") {
            return i18n.global.t("workspace.speakAsDisabled");
        }
        // task-1512: no-recipient and binding refusals are actionable business states; the
        // composer must not show the CP code (the failed run bar uses the same pair).
        if (payload.code === "NO_RECIPIENT") {
            return i18n.global.t("chat.noRecipient");
        }
        if (payload.code === "API_TYPE_REBIND_REQUIRED") {
            return i18n.global.t("chat.rebindRequired");
        }
        return errorText(payload);
    }

    /**
     * task-45：SSE 错误帧走**统一入口** —— 主文案只给可读句子（聊天气泡里不塞折叠控件），
     * `code` 与 CP 原始 detail 由调用点的 `logger` 留痕（改前直接渲染 `CODE: english detail`）。
     */
    function errorText(failure: SSEErrorPayload): string {
        return presentError(i18n.global.t, { code: failure.code, detail: failure.detail }).copy;
    }

    function resetStreamTimeout() {
        if (!isStreaming.value) return;
        if (streamTimeout) clearTimeout(streamTimeout);
        const approvalEpoch = activeApprovalEpoch;
        streamTimeout = setTimeout(() => {
            if (
                isStreaming.value &&
                approvalEpoch !== null &&
                activeSessionId !== null &&
                agentStore?.isApprovalEpochCurrent(activeSessionId, approvalEpoch)
            ) {
                // PLAN-0645 M2: the watchdog is session-level — a timeout ends every live scope,
                // the outcome reports whether ANY run had produced content (computed before the
                // scopes are cleared).
                const timeoutOutcome = anyContentStarted() ? "ambiguous" : "error";
                endRunScope();
                const timeoutError: SSEErrorPayload = {
                    code: "AGENT_TIMEOUT",
                    detail: "Agent stream timed out",
                    retryable: true,
                    outcome: timeoutOutcome,
                };
                error.value = errorText(timeoutError);
                currentCallbacks.onError?.(timeoutError);
                currentCallbacks.onDone?.(timeoutError.outcome);
            }
        }, STREAM_TIMEOUT_MS);
    }

    function clearStreamTimeout() {
        if (streamTimeout) {
            clearTimeout(streamTimeout);
            streamTimeout = null;
        }
    }

    /**
     * Run scope: which runs' assistant bubbles this *connection* is currently feeding.
     *
     * The session SSE is persistent — `done` terminates a **run**, not the stream, and the same
     * connection can carry up to `maxConcurrentRunsPerSession` runs at once (PLAN-0645 M0/M1).
     * Scopes are keyed by runId so run B's tokens open B's bubble instead of flipping the scope
     * A is feeding; the empty-string key is the fallback for runId-less tokens and never takes a
     * runId-carrying token away from its own scope.
     */
    function openRunScope(runId: string | undefined) {
        const key = scopeKey(runId);
        if (runScopes.has(key)) {
            runScopes.get(key)!.contentStarted = true;
        } else {
            runScopes.set(key, { contentStarted: true });
            currentCallbacks.onStart?.(runId);
        }
        isStreaming.value = true;
    }

    /**
     * Close one run scope (or every scope when the event does not say which run it belongs to —
     * the legacy whole-connection fallback). A terminal event for run B must never clear run A's
     * live bubble, and closing the last scope flips the session-level streaming flag.
     */
    function endRunScope(runId?: string) {
        if (runId !== undefined) {
            runScopes.delete(scopeKey(runId));
        } else {
            runScopes.clear();
        }
        syncStreamingState();
    }

    /** task-21 / F2：连接身份过期（见 handleMessage）时重建连接，同一 tick 只排一次。 */
    let staleEpochReconnectScheduled = false;

    function reconnectForStaleEpoch(): void {
        if (staleEpochReconnectScheduled) return;
        staleEpochReconnectScheduled = true;
        queueMicrotask(() => {
            staleEpochReconnectScheduled = false;
            connect(currentCallbacks);
        });
    }

    function handleMessage(msg: EventSourceMessage) {
        if (
            activeSessionId !== null &&
            activeApprovalEpoch !== null &&
            !agentStore?.isApprovalEpochCurrent(activeSessionId, activeApprovalEpoch)
        ) {
            // task-21 / F2：epoch 是**连接身份**的一部分（agent store 的上下文代次）。上下文被重置后
            // （`agentStore.reset()` / `clearPendingApprovals()`）旧连接捕获的 epoch 就过期，此后
            // 每一帧都该丢——但**只丢不重连，整条 SSE 会永久失聪**。2026-11-18 真栈实测：会话深链
            // 首屏 SSE 先连上（捕获 `0:0`），随后 AppLayout 的 hydration watch 调
            // `agentStore.reset()`（epoch 变 `1:0`）⇒ heartbeat / approval / `derived_state_changed`
            // 全部静默丢弃，父会话页 25s 内 0 次 derived-state 重读，anchor 状态停在 running。
            // 丢这一帧是对的（它属于旧上下文），**不重建连接是错的**：重建后 `onOpen` 会发一次
            // refresh 信号，视图自己追平（Inbox/derived-state 是 durable 读面，SSE 只是提示）。
            logger.warn("SSE approval epoch changed; reconnecting session stream", {
                sessionId: activeSessionId,
                captured: activeApprovalEpoch,
                current: agentStore?.getApprovalEpoch(activeSessionId),
            });
            reconnectForStaleEpoch();
            return;
        }
        // PLAN-0631 D31-08: CP stamps **every** event envelope with the producing
        // participant (`openapi.yaml:1374`; a producer-less event carries an explicit
        // null). Parse it once here — before the switch — so consumers get the run's
        // responder without each case re-deriving it. Absent key ⇒ unknown, untouched.
        const envelope = parseParticipantEnvelope(msg.data);
        if (envelope !== undefined) currentCallbacks.onParticipant?.(envelope);
        switch (msg.event) {
            case EventKeys.TOKEN.key:
                try {
                    const data = JSON.parse(msg.data) as {
                            content?: unknown;
                            hint?: string;
                            runId?: string;
                        },
                        content = normalizeTokenContent(data.content),
                        hint =
                            data.hint === "reasoning" || data.hint === "text"
                                ? data.hint
                                : undefined,
                        tokenRunId =
                            typeof data.runId === "string" && data.runId !== ""
                                ? data.runId
                                : undefined;
                    // A token whose run has no live scope on this connection is the start of that
                    // run's bubble (persistent SSE, up to `maxConcurrentRunsPerSession` at once —
                    // see `openRunScope`). The empty key is the fallback scope for runId-less tokens.
                    if (content) {
                        if (!runScopes.has(scopeKey(tokenRunId))) openRunScope(tokenRunId);
                        resetStreamTimeout();
                        currentCallbacks.onToken?.(content, hint, tokenRunId);
                    }
                } catch {
                    logger.warn("Failed to parse SSE token event");
                }
                break;

            case EventKeys.HEARTBEAT.key:
                resetStreamTimeout();
                break;

            case EventKeys.DERIVED_STATE_CHANGED.key:
                // PLAN-0408: the Inbox/API is durable; this event only asks the view to refresh.
                currentCallbacks.onDerivedStateChanged?.();
                notifySessionEvent(activeSessionId ?? toValue(sessionId));
                break;

            case EventKeys.TOOL_CALL.key:
                resetStreamTimeout();
                try {
                    const data = JSON.parse(msg.data) as Record<string, unknown>;
                    // Agent payload uses `tool`/`toolCallId`; `name`/`id` remain as fallback.
                    const name =
                            typeof data.tool === "string"
                                ? data.tool
                                : typeof data.name === "string"
                                  ? data.name
                                  : null,
                        rawId = data.toolCallId ?? data.id,
                        runId = typeof data.run_id === "string" ? data.run_id : undefined,
                        // BL-229: the live bubble is scoped by **CP's camelCase `runId`** (the
                        // ChatRun id `token`/`done`/`error` also use); the Agent's snake_case
                        // `run_id` above only joins a `tool_call` with its `tool_result`.
                        scopeRunId =
                            typeof data.runId === "string" && data.runId !== ""
                                ? data.runId
                                : undefined;
                    if (name) {
                        const id =
                                rawId !== undefined && rawId !== null && rawId !== ""
                                    ? String(rawId)
                                    : crypto.randomUUID(),
                            args =
                                typeof data.arguments === "string"
                                    ? data.arguments
                                    : JSON.stringify(data.arguments ?? {}),
                            entityRefs = normalizeToolEntityRefs(data.entityRefs);
                        agentStore?.addToolCall({
                            id,
                            name,
                            arguments: args,
                            status: "running",
                        });
                        getChatStoreOrNull()?.upsertToolCall(
                            activeSessionId ?? toValue(sessionId),
                            {
                                id,
                                name,
                                arguments: args,
                                status: "running",
                                startedAt: new Date().toISOString(),
                                ...(runId ? { runId } : {}),
                                ...(entityRefs.length ? { entityRefs } : {}),
                            },
                            scopeRunId,
                        );
                    }
                    currentCallbacks.onToolCall?.(
                        name ?? "",
                        (data.arguments ?? {}) as Record<string, unknown>,
                    );
                } catch {
                    logger.warn("Failed to parse SSE tool_call event");
                }
                break;

            case EventKeys.TOOL_RESULT.key:
                resetStreamTimeout();
                try {
                    const data = JSON.parse(msg.data) as Record<string, unknown>,
                        rawId = data.toolCallId ?? data.id;
                    if (rawId !== undefined && rawId !== null && rawId !== "") {
                        const id = String(rawId),
                            result =
                                typeof data.result === "string"
                                    ? data.result
                                    : JSON.stringify(data.result),
                            status = toolResultStatus(data.result, data.status),
                            // PLAN-0649 M3: a refusal is carried as a bare enum token
                            // (spec §1); re-validate here so a malformed value can
                            // never render as "the reason".
                            refusalCode = normalizeRefusalCode(data.refusalCode),
                            diagnostics = normalizeDiagnostics(data.diagnostics),
                            entityRefs = normalizeToolEntityRefs(data.entityRefs),
                            // BL-229: same rule as `tool_call` — the bubble scope is CP's camel
                            // `runId`, while the snake `run_id` stays the merge key.
                            scopeRunId =
                                typeof data.runId === "string" && data.runId !== ""
                                    ? data.runId
                                    : undefined,
                            updates: Partial<ToolCall> = {
                                status,
                                completedAt: new Date().toISOString(),
                                ...(typeof result === "string" ? { result } : {}),
                                ...(data.resultTruncated === true
                                    ? {
                                          resultTruncated: true,
                                          ...(typeof data.resultBytes === "number"
                                              ? { resultBytes: data.resultBytes }
                                              : {}),
                                      }
                                    : {}),
                                ...(diagnostics ? { diagnostics } : {}),
                                ...(refusalCode ? { refusalCode } : {}),
                                ...(entityRefs.length ? { entityRefs } : {}),
                                ...(typeof data.tool === "string" ? { name: data.tool } : {}),
                                ...(typeof data.run_id === "string" ? { runId: data.run_id } : {}),
                            };
                        agentStore?.updateToolCall(id, { result, status });
                        getChatStoreOrNull()?.upsertToolCall(
                            activeSessionId ?? toValue(sessionId),
                            { id, ...updates },
                            scopeRunId,
                        );
                    }
                    currentCallbacks.onToolResult?.(data);
                } catch {
                    logger.warn("Failed to parse SSE tool_result event");
                }
                break;

            // PLAN-0676 T3（BL-333）：同一会话的其它标签页/浏览器已做出决定 —— 撤掉本页的卡，
            // 而不是让它继续可点（继续点只会拿到幂等 200 或 409，用户无法理解）。
            case EventKeys.APPROVAL_DECIDED.key:
                resetStreamTimeout();
                try {
                    const resolved = JSON.parse(msg.data) as Record<string, unknown>,
                        handled = agentStore?.applyApprovalResolved({
                            approvalId:
                                typeof resolved.approvalId === "string"
                                    ? resolved.approvalId
                                    : undefined,
                            decision:
                                typeof resolved.decision === "string"
                                    ? resolved.decision
                                    : undefined,
                            approved:
                                typeof resolved.approved === "boolean"
                                    ? resolved.approved
                                    : undefined,
                        });
                    if (handled) {
                        currentCallbacks.onApprovalResolved?.(resolved);
                        if (agentStore) void agentStore.refreshPendingApprovals(true);
                    }
                } catch {
                    logger.warn("Failed to parse SSE approval_decided event");
                }
                break;

            case EventKeys.APPROVAL_REQUEST.key:
                resetStreamTimeout();
                try {
                    const data = JSON.parse(msg.data) as Record<string, unknown>,
                        approval = normalizeApprovalRequest(data, activeSessionId ?? "");
                    if (approval) {
                        agentStore?.addApprovalRequest(approval);
                        if (agentStore) void agentStore.refreshPendingApprovals();
                    }
                    currentCallbacks.onApprovalRequest?.(data);
                } catch {
                    logger.warn("Failed to parse SSE approval_request event");
                }
                break;

            case EventKeys.STATUS.key:
                resetStreamTimeout();
                try {
                    const data = JSON.parse(msg.data) as { status?: string };
                    if (data.status) {
                        currentCallbacks.onStatus?.(data.status);
                    }
                } catch {
                    logger.warn("Failed to parse SSE status event");
                }
                notifySessionEvent(activeSessionId ?? toValue(sessionId));
                break;

            // The workspace checkpoint list is durable; this event only refreshes the local slice marker.
            case EventKeys.RUN_CHECKPOINT.key:
                resetStreamTimeout();
                try {
                    const data = JSON.parse(msg.data) as Record<string, unknown>,
                        event = normalizeWorkspaceCheckpointEvent(data, activeSessionId ?? "");
                    if (event) getCheckpointStoreOrNull()?.mergeEvent(event);
                } catch {
                    logger.warn("Failed to parse SSE run_checkpoint event");
                }
                break;

            // PLAN-0508: bounded provider-attempt telemetry. The live mirror is
            // diagnostic side-channel state; only attempt boundaries invalidate
            // the Monitor aggregate (no second SSE connection, no stream-timeout
            // reset — a slow provider must still trip the watchdog).
            case EventKeys.TRANSPORT_PROGRESS.key:
                try {
                    const data = JSON.parse(msg.data) as Record<string, unknown>;
                    applyTransportProgress(activeSessionId ?? toValue(sessionId), data);
                    if (data.stage === "attempt_started") {
                        notifySessionEvent(activeSessionId ?? toValue(sessionId));
                    }
                } catch {
                    logger.warn("Failed to parse SSE transport_progress event");
                }
                break;

            case EventKeys.TRANSPORT_ATTEMPT.key:
                try {
                    const data = JSON.parse(msg.data) as Record<string, unknown>;
                    applyTransportAttempt(activeSessionId ?? toValue(sessionId), data);
                    notifySessionEvent(activeSessionId ?? toValue(sessionId));
                } catch {
                    logger.warn("Failed to parse SSE transport_attempt event");
                }
                break;

            case EventKeys.ERROR.key:
                clearStreamTimeout();
                try {
                    const data = JSON.parse(msg.data) as {
                            error?: string;
                            details?: string;
                            detail?: string;
                            code?: string;
                            requestId?: string;
                            runId?: string;
                            provider?: string;
                            model?: string;
                            retryable?: boolean;
                            outcome?: string;
                        },
                        payload: SSEErrorPayload = {
                            code: data.code ?? "AGENT_STREAM_FAILED",
                            detail: data.detail ?? data.error ?? data.details ?? "Unknown error",
                            requestId: data.requestId,
                            runId: data.runId,
                            provider: data.provider,
                            model: data.model,
                            retryable: data.retryable,
                            outcome:
                                data.outcome ??
                                (runScopes.get(scopeKey(data.runId))?.contentStarted
                                    ? "partial"
                                    : "error"),
                        };
                    // PLAN-0645 M2: close only the failing run's scope; a sibling run that is
                    // still streaming keeps its bubble and the session keeps streaming.
                    endRunScope(payload.runId);
                    logger.warn("SSE error event", payload);
                    error.value = errorText(payload);
                    currentCallbacks.onError?.(payload);
                } catch {
                    logger.warn("Failed to parse SSE error event payload");
                    const payload: SSEErrorPayload = {
                        code: "AGENT_STREAM_FAILED",
                        detail: "Unknown error",
                        retryable: true,
                        outcome: anyContentStarted() ? "partial" : "error",
                    };
                    endRunScope();
                    error.value = errorText(payload);
                    currentCallbacks.onError?.(payload);
                }
                notifySessionEvent(activeSessionId ?? toValue(sessionId));
                break;

            case EventKeys.DONE.key:
                clearStreamTimeout();
                try {
                    const data = msg.data
                        ? (JSON.parse(msg.data) as {
                              outcome?: string;
                              runId?: string;
                              agentContextTruncation?: unknown;
                          })
                        : {};
                    // PLAN-0645 M2: finalize only this run; a concurrent run keeps streaming.
                    endRunScope(data.runId);
                    currentCallbacks.onDone?.(
                        data.outcome,
                        data.runId,
                        parseAgentContextTruncation(data.agentContextTruncation),
                    );
                } catch {
                    logger.warn("Failed to parse SSE done event payload");
                    endRunScope();
                    currentCallbacks.onDone?.();
                }
                notifySessionEvent(activeSessionId ?? toValue(sessionId));
                break;

            case EventKeys.CONTEXT_SOURCES_CHANGED.key:
                // PLAN-0340 U2: AGENTS.md chain updated (env changes are silent).
                try {
                    const data = JSON.parse(msg.data) as {
                        sourceKey?: string;
                        status?: string;
                    };
                    currentCallbacks.onContextSourcesChanged?.(data);
                } catch {
                    logger.warn("Failed to parse context_sources_changed payload");
                }
                break;

            case EventKeys.USAGE.key:
                // PLAN-0343: CP relays the cost-mapped usage snapshot once per
                // run, before done; the chat store keeps the latest per session.
                try {
                    const data = JSON.parse(msg.data) as { usage?: Record<string, unknown> },
                        usage = data.usage ?? data;
                    currentCallbacks.onUsage?.(usage);
                } catch {
                    logger.warn("Failed to parse usage event payload");
                }
                notifySessionEvent(activeSessionId ?? toValue(sessionId));
                break;

            case EventKeys.CONTEXT_OVERFLOW_RETRY.key:
                // PLAN-0341 U3: context overflow → compact → one retry.
                try {
                    const data = JSON.parse(msg.data) as {
                        runId?: string;
                        requestId?: string;
                        message?: string;
                    };
                    // The retry is a **new attempt** of the same run: the folded attempt's
                    // bubble is finalized by the callback below, so the retry's first token
                    // must open a fresh bubble instead of appending to the folded one.
                    // PLAN-0645 M2: fold only the retried run's scope; a concurrent run's bubble
                    // must keep streaming. When the retried run has no runId-carrying scope (its
                    // tokens were runId-less and landed in the fallback scope), the fold falls
                    // back to the legacy whole-connection reset so the retry still gets a fresh
                    // bubble.
                    if (data.runId !== undefined && runScopes.has(scopeKey(data.runId))) {
                        endRunScope(data.runId);
                    } else {
                        endRunScope();
                    }
                    currentCallbacks.onContextOverflowRetry?.(data);
                } catch {
                    logger.warn("Failed to parse context_overflow_retry payload");
                }
                break;

            case EventKeys.CONTEXT_COMPACTION_CIRCUIT.key:
                // PLAN-0341 U4: recovery-band circuit open/close.
                try {
                    const data = JSON.parse(msg.data) as {
                        state?: string;
                        reason?: string;
                    };
                    currentCallbacks.onContextCompactionCircuit?.(data);
                } catch {
                    logger.warn("Failed to parse context_compaction_circuit payload");
                }
                break;

            default:
                break;
        }
    }

    function connect(callbacks: SSECallbacks = {}) {
        disconnect();
        const generation = ++connectionGeneration;
        currentCallbacks = callbacks;
        terminalConnectionFailure = false;
        connectionState.value = "reconnecting";
        runScopes.clear();
        syncStreamingState();

        const currentSessionId = toValue(sessionId);
        activeSessionId = currentSessionId;
        activeApprovalEpoch = agentStore?.getApprovalEpoch(currentSessionId) ?? null;

        const url = `/api/v1/events?sessionId=${encodeURIComponent(currentSessionId)}`;
        const headers = {
            ...apiAuthHeaders(undefined, false),
            "X-XH-SSE-Connection-Id": SSE_CONNECTION_ID,
        };

        chatTransport
            .sendMessages(currentSessionId, {
                url,
                headers,
                onopen: () => {
                    if (generation !== connectionGeneration) return;
                    isConnected.value = true;
                    connectionState.value = "connected";
                    terminalConnectionFailure = false;
                    error.value = null;
                    connectionErrorReported = false;
                    currentCallbacks.onOpen?.();
                    notifySessionConnection(currentSessionId, "live");
                },
                onmessage: (message) => {
                    if (generation === connectionGeneration) handleMessage(message);
                },
                onerror: (err) => {
                    if (generation !== connectionGeneration) return;
                    logger.warn("useSSE connection error", err);
                    terminalConnectionFailure = isTerminalConnectionFailure(err);
                    if (terminalConnectionFailure) markDisconnected();
                    else markReconnecting();
                    // task-846：连接错误也只保留本地化文案（原始错误进 logger），不把
                    // `err.message`（可能是英文/浏览器厂商串）当作用户可见文本。
                    error.value = i18n.global.t("chat.sseNotConnected");
                    notifySessionConnection(currentSessionId, "offline");
                },
                onclose: () => {
                    if (generation !== connectionGeneration) return;
                    if (terminalConnectionFailure) markDisconnected();
                    else markReconnecting();
                },
            })
            .catch((err: Error) => {
                if (generation !== connectionGeneration) return;
                if (err.name === "AbortError") return;
                logger.warn("useSSE connect failed", err);
                terminalConnectionFailure = isTerminalConnectionFailure(err);
                if (terminalConnectionFailure) markDisconnected();
                else markReconnecting();
                const payload = asErrorPayload(err, "SSE_CONNECTION_FAILED");
                error.value = errorText(payload);
                notifySessionConnection(currentSessionId, "offline");
                if (!connectionErrorReported) {
                    connectionErrorReported = true;
                    currentCallbacks.onError?.(payload);
                }
            });
    }

    function disconnect() {
        connectionGeneration += 1;
        const sessionToStop = activeSessionId ?? toValue(sessionId);
        chatTransport.stop(sessionToStop);
        activeSessionId = null;
        activeApprovalEpoch = null;
        terminalConnectionFailure = false;
        markDisconnected();
        runScopes.clear();
        syncStreamingState();
        clearStreamTimeout();
    }

    /**
     * task-1954：唯一的手动重连入口，只重建本会话的 SSE。
     *
     * <p>不触碰 `workspaceConnection`（文件事件）、`cpConnection`（CP 探针）或全局横幅。
     * 先推进连接代号，把旧连接作废，再停 transport；这里**不调用 `disconnect()`**，
     * 因为那条路径会发 `offline` 通知并短暂落成 `disconnected`，用户点重连时反而会先看到
     * 一次“断开”。旧连接的回调随后都会被代号拦掉。新连接在 `onopen` 前保持
     * `reconnecting`，成功后由同一状态机恢复为 `connected`。</p>
     */
    function reconnect(): void {
        connectionGeneration += 1;
        const sessionToRetry = activeSessionId ?? toValue(sessionId);
        chatTransport.stop(sessionToRetry);
        terminalConnectionFailure = false;
        markReconnecting();
        error.value = null;
        connect(currentCallbacks);
    }

    async function sendMessage({
        content,
        branchId,
        attachments,
        model,
        provider,
        toolMode,
        idempotencyKey,
        sessionId: overrideSid,
        asParticipantId,
        cc,
        toParticipantIds,
    }: SendMessageOptions): Promise<ChatRunResponse | null> {
        const generation = connectionGeneration;
        error.value = null;
        // No scope reset here: PLAN-0645 M2 allows another run to still be streaming on this
        // connection. A new run's first token simply opens its own scope (see `openRunScope`),
        // and a run that already finished had its scope closed by its `done`/`error`.
        const sid = overrideSid ?? toValue(sessionId),
            approvalEpoch = agentStore?.getApprovalEpoch(sid) ?? null;

        try {
            const body: Record<string, unknown> = {
                content,
                sessionId: sid,
                branchId,
                stream: true,
            };
            // D23-27：代发。服务端再校验（owner + 自己/自己拥有的 AGENT + 未停用），UI 只做入口门禁。
            if (asParticipantId) body.asParticipantId = asParticipantId;
            // PLAN-0630 M5b (D30-14)：cc 旁听名单；服务端对非 UUID 条目 400，非本会话参与者 fail-closed 忽略。
            if (cc && cc.length > 0) body.cc = cc;
            // PLAN-0665 M1：显式 TO 集合 ⇒ 每个被选 AGENT 各自起 run（排序由 CP 负责）。
            // task-450（F-12 / D-1273）：**空数组也要发**。CP 区分「省略」与「显式 []」
            // （ChatToTargets.isExplicitEmpty）：前者走旧单响应者路径，后者抑制并释放 admission。
            // 旧写法 `length > 0` 把用户「清空收件人」的意图吞成了「没提收件人」。
            if (toParticipantIds) {
                body.toParticipantIds = toParticipantIds;
            }
            if (model) {
                body.model = model;
            }
            if (provider) {
                body.provider = provider;
            }
            body.toolMode = toolMode ?? "none";
            if (attachments && attachments.length > 0) {
                body.attachments = attachments;
            }

            const response = await apiRaw("/chat", {
                    method: "POST",
                    headers: idempotencyKey ? { "Idempotency-Key": idempotencyKey } : undefined,
                    body: JSON.stringify(body),
                }),
                result = (await response.json()) as ChatRunResponse;
            if (
                generation !== connectionGeneration ||
                (approvalEpoch !== null && !agentStore?.isApprovalEpochCurrent(sid, approvalEpoch))
            )
                return null;
            isStreaming.value = true;
            resetStreamTimeout();
            return result;
        } catch (err) {
            if (
                generation !== connectionGeneration ||
                (approvalEpoch !== null && !agentStore?.isApprovalEpochCurrent(sid, approvalEpoch))
            )
                return null;
            const payload = asErrorPayload(err);
            logger.error("Failed to send message via SSE", payload);
            error.value = sendErrorMessage(payload);
            isStreaming.value = false;
            currentCallbacks.onError?.(payload);
            return null;
        }
    }

    if (getCurrentInstance()) {
        onUnmounted(() => {
            disconnect();
        });
    }

    return {
        isConnected,
        connectionState,
        isStreaming,
        error,
        connect,
        reconnect,
        disconnect,
        sendMessage,
    };
}
