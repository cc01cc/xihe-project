/** SSE 单帧分派：`handleMessage` 的整段 switch 搬到模块，连接生命周期仍留在 `useSSE`。 */
import type { EventSourceMessage } from "@microsoft/fetch-event-source";
import type { ToolCall } from "../../../../../types";
import { normalizeToolEntityRefs } from "../../../../../lib/toolEntityRefs";
import {
    normalizeApprovalRequest,
    normalizeWorkspaceCheckpointEvent,
} from "../../../../../composables/api";
import { EventKeys } from "../../eventKeys.ts";
import {
    normalizeDiagnostics,
    normalizeTokenContent,
    parseAgentContextTruncation,
    parseParticipantEnvelope,
    toolResultStatus,
} from "./envelope";
import { normalizeToolError, toolErrorFromResult } from "./toolErrors";
import { normalizeRefusalCode } from "../../../../../lib/errorMessages";
import { applyTransportAttempt, applyTransportProgress } from "../../transportLive";
import { localizedErrorText as errorText } from "./errorText";
import type { useAgentStore } from "../../../../../stores/agent";
import type { useChatStore } from "../../stores/chat.ts";
import type { useCheckpointStore } from "../../../../../stores/checkpoint";
import type { Ref } from "vue";
import type { SSEErrorPayload, SSECallbacks } from "./types";

export interface SseHandlerContext {
    callbacks: () => SSECallbacks;
    error: Ref<string | null>;
    clearStreamTimeout: () => void;
    anyContentStarted: () => boolean;
    checkpointStore: () => ReturnType<typeof useCheckpointStore> | null;
    agentStore: ReturnType<typeof useAgentStore> | null;
    chatStore: () => ReturnType<typeof useChatStore> | null;
    runScopes: Map<string, { contentStarted: boolean }>;
    scopeKey: (runId: string | undefined) => string;
    openRunScope: (runId: string | undefined) => void;
    endRunScope: (runId?: string) => void;
    resetStreamTimeout: () => void;
    reconnectForStaleEpoch: () => void;
    notifySessionEvent: (sessionId: string) => void;
    approvalEpoch: () => string | null;
    activeSessionId: () => string | null;
    sessionIdValue: () => string;
    logger: { warn: (message: string, meta?: unknown) => void };
}

/** 处理一条 SSE 帧。`msg` 是 fetch-event-source 的原始帧，`ctx` 全是 `useSSE` 的闭包引用。 */
export function handleSseMessage(msg: EventSourceMessage, ctx: SseHandlerContext): void {
    const activeSessionId = ctx.activeSessionId();
    const sessionIdNow = ctx.sessionIdValue();
    const agentStore = ctx.agentStore;
    const approvalEpoch = ctx.approvalEpoch();
    if (
        activeSessionId !== null &&
        approvalEpoch !== null &&
        !agentStore?.isApprovalEpochCurrent(activeSessionId, approvalEpoch)
    ) {
        // epoch 过期时丢帧并重建连接；只丢不重连会让整条 SSE 永久失聪。
        ctx.logger.warn("SSE approval epoch changed; reconnecting session stream", {
            sessionId: activeSessionId,
            captured: approvalEpoch,
            current: agentStore?.getApprovalEpoch(activeSessionId),
        });
        ctx.reconnectForStaleEpoch();
        return;
    }
    // CP stamps every event envelope with the producing participant (`spec/protocol/http`);
    // a producer-less event carries an explicit null. Parse it once here — before the switch —
    // so consumers get the run's responder without each case re-deriving it. An absent key
    // means unknown and is left untouched.
    const envelope = parseParticipantEnvelope(msg.data);
    if (envelope !== undefined) ctx.callbacks().onParticipant?.(envelope);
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
                        data.hint === "reasoning" || data.hint === "text" ? data.hint : undefined,
                    tokenRunId =
                        typeof data.runId === "string" && data.runId !== ""
                            ? data.runId
                            : undefined;
                // A token whose run has no live scope on this connection is the start of that
                // run's bubble (persistent SSE, up to `maxConcurrentRunsPerSession` at once —
                // see `ctx.openRunScope`). The empty key is the fallback scope for runId-less tokens.
                if (content) {
                    if (!ctx.runScopes.has(ctx.scopeKey(tokenRunId))) ctx.openRunScope(tokenRunId);
                    ctx.resetStreamTimeout();
                    ctx.callbacks().onToken?.(content, hint, tokenRunId);
                }
            } catch {
                ctx.logger.warn("Failed to parse SSE token event");
            }
            break;

        case EventKeys.HEARTBEAT.key:
            ctx.resetStreamTimeout();
            break;

        case EventKeys.DERIVED_STATE_CHANGED.key:
            // The Inbox/API is durable; this event only asks the view to refresh.
            ctx.callbacks().onDerivedStateChanged?.();
            ctx.notifySessionEvent(activeSessionId ?? sessionIdNow);
            break;

        case EventKeys.TOOL_CALL.key:
            ctx.resetStreamTimeout();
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
                    // The live bubble is scoped by CP's camelCase `runId` (the ChatRun id
                    // `token`/`done`/`error` also use); the Agent's snake_case `run_id` above
                    // only joins a `tool_call` with its `tool_result`.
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
                    ctx.chatStore()?.upsertToolCall(
                        activeSessionId ?? sessionIdNow,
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
                ctx.callbacks().onToolCall?.(
                    name ?? "",
                    (data.arguments ?? {}) as Record<string, unknown>,
                );
            } catch {
                ctx.logger.warn("Failed to parse SSE tool_call event");
            }
            break;

        case EventKeys.TOOL_RESULT.key:
            ctx.resetStreamTimeout();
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
                        rawFailure = normalizeToolError(data.error),
                        failure =
                            rawFailure.error || rawFailure.errorCode
                                ? rawFailure
                                : status === "failed"
                                  ? toolErrorFromResult(result)
                                  : {},
                        topLevelErrorCode =
                            typeof data.errorCode === "string"
                                ? data.errorCode.trim()
                                : typeof data.code === "string"
                                  ? data.code.trim()
                                  : "",
                        // A refusal is carried as a bare enum token; re-validate here so a
                        // malformed value can never render as "the reason".
                        refusalCode = normalizeRefusalCode(data.refusalCode),
                        diagnostics = normalizeDiagnostics(data.diagnostics),
                        entityRefs = normalizeToolEntityRefs(data.entityRefs),
                        // Same rule as `tool_call` — the bubble scope is CP's camel `runId`,
                        // while the snake `run_id` stays the merge key.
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
                            ...failure,
                            ...(topLevelErrorCode ? { errorCode: topLevelErrorCode } : {}),
                            ...(typeof data.retryable === "boolean"
                                ? { retryable: data.retryable }
                                : {}),
                            ...(data.pendingState === "queued" ||
                            data.pendingState === "awaiting_approval" ||
                            data.pendingState === "unknown"
                                ? { pendingState: data.pendingState }
                                : {}),
                        };
                    agentStore?.updateToolCall(id, { result, status });
                    ctx.chatStore()?.upsertToolCall(
                        activeSessionId ?? sessionIdNow,
                        { id, ...updates },
                        scopeRunId,
                    );
                }
                ctx.callbacks().onToolResult?.(data);
            } catch {
                ctx.logger.warn("Failed to parse SSE tool_result event");
            }
            break;

        // 同一会话的其它标签页或浏览器已做出决定：撤掉本页的卡，而不是让它继续可点
        //（继续点只会拿到幂等 200 或 409，用户无法理解）。
        case EventKeys.APPROVAL_DECIDED.key:
            ctx.resetStreamTimeout();
            try {
                const resolved = JSON.parse(msg.data) as Record<string, unknown>,
                    handled = agentStore?.applyApprovalResolved({
                        approvalId:
                            typeof resolved.approvalId === "string"
                                ? resolved.approvalId
                                : undefined,
                        decision:
                            typeof resolved.decision === "string" ? resolved.decision : undefined,
                        approved:
                            typeof resolved.approved === "boolean" ? resolved.approved : undefined,
                    });
                if (handled) {
                    ctx.callbacks().onApprovalResolved?.(resolved);
                    if (agentStore) void agentStore.refreshPendingApprovals(true);
                }
            } catch {
                ctx.logger.warn("Failed to parse SSE approval_decided event");
            }
            break;

        case EventKeys.APPROVAL_REQUEST.key:
            ctx.resetStreamTimeout();
            try {
                const data = JSON.parse(msg.data) as Record<string, unknown>,
                    approval = normalizeApprovalRequest(data, activeSessionId ?? "");
                if (approval) {
                    agentStore?.addApprovalRequest(approval);
                    // Force: a route-change refresh may hold a pre-approval snapshot, and
                    // reusing it lets reconcile remove the approval we just added.
                    if (agentStore) void agentStore.refreshPendingApprovals(true);
                }
                ctx.callbacks().onApprovalRequest?.(data);
            } catch {
                ctx.logger.warn("Failed to parse SSE approval_request event");
            }
            break;

        case EventKeys.STATUS.key:
            ctx.resetStreamTimeout();
            try {
                const data = JSON.parse(msg.data) as { status?: string };
                if (data.status) {
                    ctx.callbacks().onStatus?.(data.status);
                }
            } catch {
                ctx.logger.warn("Failed to parse SSE status event");
            }
            ctx.notifySessionEvent(activeSessionId ?? sessionIdNow);
            break;

        // The workspace checkpoint list is durable; this event only refreshes the local slice marker.
        case EventKeys.RUN_CHECKPOINT.key:
            ctx.resetStreamTimeout();
            try {
                const data = JSON.parse(msg.data) as Record<string, unknown>,
                    event = normalizeWorkspaceCheckpointEvent(data, activeSessionId ?? "");
                if (event) ctx.checkpointStore()?.mergeEvent(event);
            } catch {
                ctx.logger.warn("Failed to parse SSE run_checkpoint event");
            }
            break;

        // Bounded provider-attempt telemetry. The live mirror is diagnostic side-channel state;
        // only attempt boundaries invalidate the Monitor aggregate (no second SSE connection,
        // no stream-timeout reset — a slow provider must still trip the watchdog).
        case EventKeys.TRANSPORT_PROGRESS.key:
            try {
                const data = JSON.parse(msg.data) as Record<string, unknown>;
                applyTransportProgress(activeSessionId ?? sessionIdNow, data);
                if (data.stage === "attempt_started") {
                    ctx.notifySessionEvent(activeSessionId ?? sessionIdNow);
                }
            } catch {
                ctx.logger.warn("Failed to parse SSE transport_progress event");
            }
            break;

        case EventKeys.TRANSPORT_ATTEMPT.key:
            try {
                const data = JSON.parse(msg.data) as Record<string, unknown>;
                applyTransportAttempt(activeSessionId ?? sessionIdNow, data);
                ctx.notifySessionEvent(activeSessionId ?? sessionIdNow);
            } catch {
                ctx.logger.warn("Failed to parse SSE transport_attempt event");
            }
            break;

        case EventKeys.ERROR.key:
            ctx.clearStreamTimeout();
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
                            (ctx.runScopes.get(ctx.scopeKey(data.runId))?.contentStarted
                                ? "partial"
                                : "error"),
                    };
                // Close only the failing run's scope; a sibling run that is still streaming
                // keeps its bubble and the session keeps streaming.
                ctx.endRunScope(payload.runId);
                ctx.logger.warn("SSE error event", payload);
                ctx.error.value = errorText(payload);
                ctx.callbacks().onError?.(payload);
            } catch {
                ctx.logger.warn("Failed to parse SSE error event payload");
                const payload: SSEErrorPayload = {
                    code: "AGENT_STREAM_FAILED",
                    detail: "Unknown error",
                    retryable: true,
                    outcome: ctx.anyContentStarted() ? "partial" : "error",
                };
                ctx.endRunScope();
                ctx.error.value = errorText(payload);
                ctx.callbacks().onError?.(payload);
            }
            ctx.notifySessionEvent(activeSessionId ?? sessionIdNow);
            break;

        case EventKeys.DONE.key:
            ctx.clearStreamTimeout();
            try {
                const data = msg.data
                    ? (JSON.parse(msg.data) as {
                          outcome?: string;
                          runId?: string;
                          agentContextTruncation?: unknown;
                      })
                    : {};
                // Finalize only this run; a concurrent run keeps streaming.
                ctx.endRunScope(data.runId);
                ctx.callbacks().onDone?.(
                    data.outcome,
                    data.runId,
                    parseAgentContextTruncation(data.agentContextTruncation),
                );
            } catch {
                ctx.logger.warn("Failed to parse SSE done event payload");
                ctx.endRunScope();
                ctx.callbacks().onDone?.();
            }
            ctx.notifySessionEvent(activeSessionId ?? sessionIdNow);
            break;

        case EventKeys.CONTEXT_SOURCES_CHANGED.key:
            // The AGENTS.md chain changed (env changes are silent).
            try {
                const data = JSON.parse(msg.data) as {
                    sourceKey?: string;
                    status?: string;
                };
                ctx.callbacks().onContextSourcesChanged?.(data);
            } catch {
                ctx.logger.warn("Failed to parse context_sources_changed payload");
            }
            break;

        case EventKeys.USAGE.key:
            // CP relays the cost-mapped usage snapshot once per run, before done;
            // the chat store keeps the latest per session.
            try {
                const data = JSON.parse(msg.data) as { usage?: Record<string, unknown> },
                    usage = data.usage ?? data;
                ctx.callbacks().onUsage?.(usage);
            } catch {
                ctx.logger.warn("Failed to parse usage event payload");
            }
            ctx.notifySessionEvent(activeSessionId ?? sessionIdNow);
            break;

        case EventKeys.CONTEXT_OVERFLOW_RETRY.key:
            // Context overflow → compact → one retry.
            try {
                const data = JSON.parse(msg.data) as {
                    runId?: string;
                    requestId?: string;
                    message?: string;
                };
                // The retry is a new attempt of the same run: the folded attempt's bubble is
                // finalized by the callback below, so the retry's first token must open a fresh
                // bubble instead of appending to the folded one.
                // Fold only the retried run's scope; a concurrent run's bubble must keep
                // streaming. When the retried run has no runId-carrying scope (its tokens were
                // runId-less and landed in the fallback scope), the fold falls back to resetting
                // every scope so the retry still gets a fresh bubble.
                if (data.runId !== undefined && ctx.runScopes.has(ctx.scopeKey(data.runId))) {
                    ctx.endRunScope(data.runId);
                } else {
                    ctx.endRunScope();
                }
                ctx.callbacks().onContextOverflowRetry?.(data);
            } catch {
                ctx.logger.warn("Failed to parse context_overflow_retry payload");
            }
            break;

        case EventKeys.CONTEXT_COMPACTION_CIRCUIT.key:
            // Recovery-band circuit opened or closed.
            try {
                const data = JSON.parse(msg.data) as {
                    state?: string;
                    reason?: string;
                };
                ctx.callbacks().onContextCompactionCircuit?.(data);
            } catch {
                ctx.logger.warn("Failed to parse context_compaction_circuit payload");
            }
            break;

        default:
            break;
    }
}
