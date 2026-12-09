<script setup lang="ts">
import { computed, onUnmounted, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useSSE, type SSEErrorPayload } from "../composables/useSSE.ts";
import { useStreamParser } from "../composables/useStreamParser.ts";
import { useChatStore } from "../stores/chat.ts";
import { useAgentStore } from "../../../../stores/agent";
import { useConfigStore } from "../../../../stores/config";
import { useAuthStore } from "../../../../stores/auth";
import { useWorkspaceAgentSync } from "../../composables/useWorkspaceAgentSync";
import { toast } from "vue-sonner";
import { logger } from "../../../../lib/logger";
import { chatErrorToastText } from "../../../../lib/errorMessages";
import { shortId } from "../../../../lib/shortId";
import { chatErrorCopyKey } from "../chatErrorCopy";
import { resolveChatModelSource } from "../modelDisplay";
import { parseLlmProfileValue } from "../../../../services/llmProviderProfile";
import { api } from "../../../../composables/api";
import type { ChatRunResponse, ChatRunUsage } from "../../../../types";

const props = withDefaults(
    defineProps<{
        sessionId: string;
        active: boolean;
        toolMode?: "none" | "workspace";
    }>(),
    {
        toolMode: "none",
    },
);
const emit = defineEmits<{
    derivedStateRefresh: [];
}>();

const chatStore = useChatStore(),
    authStore = useAuthStore(),
    agentStore = useAgentStore(),
    configStore = useConfigStore();
const { t } = useI18n();
const { handleToolCall, handleToolResult } = useWorkspaceAgentSync();

const {
    isConnected,
    isStreaming,
    connectionState,
    error: connectionError,
    connect,
    reconnect,
    sendMessage,
    disconnect,
} = useSSE(computed(() => props.sessionId));
let activeRunId: string | undefined, activeBranchId: string | undefined;
const terminalReconcileTimers: ReturnType<typeof setTimeout>[] = [];

function scheduleTerminalReconcile(sessionId: string, runId: string): void {
    // The POST can return before the chat SSE connection is attached. A pre-dispatch
    // failure then emits its terminal event into that gap and the client would sit in
    // "thinking" forever. Ask the authoritative status endpoint twice; the first pass
    // covers an immediate failure, the second covers a started run that dies quickly.
    for (const delay of [750, 3000]) {
        terminalReconcileTimers.push(
            setTimeout(() => {
                if (activeRunId !== runId) return;
                void chatStore.refreshRunRecovery(sessionId, runId, { terminalOnly: true });
            }, delay),
        );
    }
}

onUnmounted(() => {
    for (const timer of terminalReconcileTimers) clearTimeout(timer);
    terminalReconcileTimers.length = 0;
});
/**
 * PLAN-0645 M2: per-run live view state. Up to `maxConcurrentRunsPerSession` runs stream on one
 * session connection at a time, so the stream parser and the run's surfaced terminal error are
 * keyed by runId (the empty key is the runId-less fallback scope). `activeRunId` only keeps
 * pointing at the newest run for composer/stop purposes.
 */
const parsers = new Map<string, ReturnType<typeof useStreamParser>>(),
    terminalErrors = new Map<string, SSEErrorPayload>(),
    responders = new Map<string, string | null>();
/**
 * PLAN-0631 D31-08: the run's responder as CP attributed it (SSE envelope `participantId`). The
 * envelope callback has no runId, so the value is parked here and consumed by the next run-scoped
 * callback (start/token) — that is the run whose bubble it belongs to.
 */
let pendingResponderId: string | null = null;

function runKey(runId?: string): string {
    return runId ?? "";
}

function parserFor(runId?: string) {
    const key = runKey(runId);
    let parser = parsers.get(key);
    if (!parser) {
        parser = useStreamParser();
        parsers.set(key, parser);
    }
    return parser;
}

/** Drop every piece of live state owned by one run (terminal / folded / retried). */
function forgetRun(runId?: string) {
    const key = runKey(runId);
    parsers.delete(key);
    terminalErrors.delete(key);
    responders.delete(key);
}
/**
 * Bumped on **every** run-terminal event. The `202 ChatRunResponse` is processed on a
 * different connection (the POST) than the run's events (the session SSE), and nothing
 * orders the two: a terminal event can reach this client before the POST body does. The
 * counter lets `handleSend` notice that the run it just submitted has already ended, so
 * the late bookkeeping cannot resurrect it (see `handleSend`).
 */
let terminalEpoch = 0;

watch(
    () => props.sessionId,
    (id) => {
        activeRunId = undefined;
        activeBranchId = undefined;
        pendingResponderId = null;
        parsers.clear();
        terminalErrors.clear();
        responders.clear();
        if (id) {
            connectSession(id);
        }
    },
    { immediate: true },
);

function connectSession(id: string) {
    const isCurrentSession = () => props.sessionId === id;
    connect({
        onOpen: () => {
            if (!isCurrentSession()) return;
            emit("derivedStateRefresh");
            // task-1719：SSE 无 replay（openapi `/api/v1/events` 明写）。epoch 换代（首屏 hydration
            // 的 reset）会把重建前那一帧 `approval_request` 整帧丢弃；服务端权威读面是 run 读面的
            // `pendingApprovals`（openapi `getChatRunStatus` 为此专门提供），重连后必须按它补读，
            // 否则界面显示「有 1 待审批」却永远不会弹卡。
            void agentStore.refreshPendingApprovals(true);
            void chatStore.recoverPendingApprovals(id);
        },
        onDerivedStateChanged: () => {
            if (isCurrentSession()) emit("derivedStateRefresh");
        },
        onParticipant: (participantId: string | null) => {
            if (!isCurrentSession() || participantId === null) return;
            // No runId on this envelope: park it and let the next run-scoped callback consume it.
            pendingResponderId = participantId;
            chatStore.setStreamingMessageResponder(id, participantId, activeRunId);
        },
        onStart: (runId?: string) => {
            if (!isCurrentSession()) return;
            // PLAN-0645 M2: a run owns its own parser and terminal surface; a sibling run's error
            // must never be replayed onto this one, and vice versa.
            forgetRun(runId);
            activeRunId = runId ?? activeRunId;
            chatStore.createStreamingMessage(id, runId, activeBranchId);
            const responder = pendingResponderId ?? responders.get(runKey(runId)) ?? null;
            if (responder !== null) {
                responders.set(runKey(runId), responder);
                chatStore.setStreamingMessageResponder(id, responder, runId);
                pendingResponderId = null;
            }
        },
        onToken: (token: string, hint?: "reasoning" | "text", runId?: string) => {
            if (!isCurrentSession()) return;
            activeRunId = runId ?? activeRunId;
            if (pendingResponderId !== null && !responders.has(runKey(runId))) {
                responders.set(runKey(runId), pendingResponderId);
                chatStore.setStreamingMessageResponder(id, pendingResponderId, runId);
                pendingResponderId = null;
            }
            if (hint === "reasoning") {
                chatStore.appendToParts(id, { type: "reasoning", content: token }, runId);
                return;
            }
            if (hint === "text") {
                chatStore.appendToParts(id, { type: "text", content: token }, runId);
                return;
            }
            const parser = parserFor(runId);
            parser.handleToken(token, hint);
            chatStore.replaceStreamingParts(id, parser.parts.value, runId);
        },
        onStatus: (status: string) => {
            if (!isCurrentSession()) return;
            const nextStatus =
                status === "thinking" ||
                status === "executing" ||
                status === "awaiting_approval" ||
                status === "error"
                    ? status
                    : "idle";
            chatStore.setSessionRunState(id, nextStatus, activeRunId);
            agentStore.setStatus(nextStatus);
            if (status === "thinking" || status === "executing") {
                // PLAN-0631 D31-07: one live status line per run, updated in place —
                // a status event per transition used to append a permanent marker each
                // time (a long run left a dozen "Thinking/Executing" rows behind).
                chatStore.upsertRunStatusMarker(id, status, activeRunId);
            }
        },
        onDone: (
            outcome?: string,
            runId?: string,
            truncation?: import("../composables/useSSE").AgentContextTruncation,
        ) => {
            if (!isCurrentSession()) return;
            // PLAN-0670 M2c / BL-292：run 级截断标记落 store（按 runId，多 run 同屏不串）。
            if (runId && truncation) chatStore.setRunContextTruncation(id, runId, truncation);
            const key = runKey(runId),
                parser = parserFor(runId),
                terminalError = terminalErrors.get(key) ?? null;
            parser.finalize();
            if (parser.parts.value.length > 0) {
                chatStore.replaceStreamingParts(id, parser.parts.value, runId);
            }
            const terminal =
                outcome === "error" || outcome === "partial" || outcome === "ambiguous";
            if (terminalError) {
                // The `error` event already produced this run's terminal surface (error box,
                // partial content, retry affordance). Applying it a second time at `done`
                // only spawns a second, contentless error bubble — and calling
                // `finalizeStreaming` here would flip the failed run to `succeeded`.
                terminalErrors.delete(key);
            } else if (terminal) {
                chatStore.markStreamingError(id, {
                    code:
                        outcome === "ambiguous" ? "AGENT_STREAM_AMBIGUOUS" : "AGENT_STREAM_FAILED",
                    detail:
                        outcome === "ambiguous"
                            ? "The provider result is uncertain; retry requires confirmation"
                            : "Agent stream failed",
                    runId,
                    retryable: outcome !== "ambiguous",
                    outcome,
                });
            } else {
                chatStore.finalizeStreaming(id, runId);
            }
            forgetRun(runId);
            // PLAN-0645 M2: composer/session surfaces stay live while a sibling run streams.
            if (!chatStore.isStreaming(id)) {
                agentStore.setStatus("idle");
                chatStore.setSessionRunState(id, "idle");
                activeRunId = undefined;
                activeBranchId = undefined;
            } else if (activeRunId === runId) {
                activeRunId = undefined;
            }
            terminalEpoch += 1;
        },
        onError: (payload: SSEErrorPayload) => {
            if (!isCurrentSession()) return;
            terminalErrors.set(runKey(payload.runId), payload);
            chatStore.markStreamingError(id, payload);
            forgetRun(payload.runId);
            if (!chatStore.isStreaming(id)) {
                agentStore.setStatus("error");
                chatStore.setSessionRunState(id, "error", payload.runId ?? activeRunId);
                activeRunId = undefined;
            } else if (activeRunId === payload.runId) {
                activeRunId = undefined;
            }
            terminalEpoch += 1;
            // PLAN-0750 V10 (A1-lite): a submission-time refusal (a 403 such as
            // AGENT_PRINCIPAL_MISSING) arrives here through useSSE.sendMessage's catch — it never
            // becomes a persisted message, so this toast IS the user-visible refusal. Resolve the
            // principal codes through i18n so an English locale does not get Chinese copy.
            const copyKey = chatErrorCopyKey(payload.code);
            toast.error(copyKey ? t(copyKey) : chatErrorToastText(payload.code, payload.detail));
        },
        onApprovalRequest: (data) => {
            if (!isCurrentSession()) return;
            if (data.state !== undefined && data.state !== "pending") return;
            chatStore.setSessionRunState(id, "awaiting_approval", activeRunId);
            agentStore.setStatus("awaiting_approval");
        },
        onToolResult: (data) => {
            if (!isCurrentSession()) return;
            const toolName = typeof data.tool === "string" ? data.tool : data.name;
            if (toolName === "spawn_agent") emit("derivedStateRefresh");
            if (typeof toolName === "string") handleToolResult(toolName);
        },
        onContextSourcesChanged: (data) => {
            if (!isCurrentSession()) return;
            // PLAN-0340 U2: low-disturbance toast; env date/HEAD changes never land here.
            toast.info(`${t("chat.contextSourcesTitle")}: ${t("chat.contextSourcesUpdated")}`, {
                description: data.sourceKey ?? "AGENTS.md",
            });
        },
        onContextOverflowRetry: (data) => {
            if (!isCurrentSession()) return;
            // PLAN-0341 U3 case B: fold prior visible content as interrupted so the
            // retry reply is the official answer (decision #2 ③). PLAN-0645 M2: only the
            // retried run's, so a concurrent run's bubble is untouched.
            chatStore.interruptForOverflowRetry(id, data.runId);
            forgetRun(data.runId);
            toast.info(t("chat.contextOverflowRetry"), {
                description: data.runId ? `run ${shortId(data.runId)}` : undefined,
            });
        },
        onContextCompactionCircuit: (data) => {
            if (!isCurrentSession()) return;
            // PLAN-0341 U4: circuit open pauses auto-compaction; close restores it.
            if (data.state === "open") {
                toast.warning(t("chat.contextCompactionCircuitOpen"));
            } else if (data.state === "closed") {
                toast.info(t("chat.contextCompactionCircuitClosed"));
            }
        },
        onUsage: (data) => {
            if (!isCurrentSession()) return;
            // PLAN-0343: keep the latest run-terminal usage snapshot for the
            // session-header usage line.
            chatStore.setSessionLastUsage(id, data as ChatRunUsage);
        },
        onToolCall: (name: string, args: Record<string, unknown>) => {
            if (!isCurrentSession()) return;
            chatStore.setSessionRunState(id, "executing", activeRunId);
            handleToolCall(name, args);
        },
    });
}

async function handleSend(
    content: string,
    options: {
        branchId: string;
        attachments?: string[];
        toolMode?: "none" | "workspace";
        /**
         * D23-27："代发" —— 以该参与者身份发言（`speakAs` 能力 + 契约字段 `asParticipantId`）。
         * task-55（D-1882③）：composer 入口已移除 ⇒ 本 UI 路径恒不传；字段与 useSSE 的
         * `if (asParticipantId)` 写入保留（wire 能力仍在，旧客户端与恢复入口都靠它）。
         */
        asParticipantId?: string;
        /** PLAN-0630 M5b (D30-14)：旁听名单（participantId 数组），契约字段 `cc`。 */
        cc?: string[];
        /** PLAN-0665 M1：TO 目标集合（AGENT participantId），契约字段 `toParticipantIds`。 */
        toParticipantIds?: string[];
    },
): Promise<ChatRunResponse | null> {
    const sessionId = props.sessionId;
    if (!sessionId) return null;
    activeBranchId = options.branchId;

    if (!isConnected.value) {
        connectSession(sessionId);
        const ready = await waitForConnection(5000);
        if (!ready) {
            // task-63: the refusal must be user-visible AND localized — before this the toast
            // carried the raw English literal, so a zh-Hans user got an untranslated dead end
            // with no cue about what to do next. The log keeps the English form on purpose
            // (logs are for operators, the toast is for the user).
            logger.warn("SSE connection not established");
            agentStore.setStatus("idle");
            chatStore.setSessionRunState(sessionId, "idle");
            toast.error(t("chat.sseNotConnected"), {
                description: t("chat.sseNotConnectedHint"),
            });
            return null;
        }
    }

    // task-140（J4）：**发送口径与 composer chip 读同一份来源判定**。
    //
    // 先幂等补齐数据（名册 + 工作区主体默认；都已加载时是一次内存检查），再取解析结果：
    // 返回 `ready` 就用它的 (provider, model) —— 这正是 CP `ChatModelResolutionService` 会选的；
    // 只有还在判定中（loading）才回落到会话/Profile 层，避免为了"等判定"把一次发送卡住。
    //
    // 注意：wire 上的 provider/model 在本 MVP 被 CP 忽略（B-3 未裁），所以这里的价值是
    // 「UI 说的和 CP 做的一致」，而不是"靠这个字段挑模型"。
    //
    // 也**不能 await**：名册/主体默认是网络读，等它就把一次发送挂在"读元数据"上 ——
    // 名册慢或失败时会直接把消息卡住（单测里 fetch 被挂住即复现）。发送只读"此刻已知"的结果。
    void configStore.ensureChatModelSource(sessionId, authStore.currentWorkspaceId ?? null);
    const chatModelSource = configStore.getChatModelSource(
        sessionId,
        authStore.currentWorkspaceId ?? null,
    );
    const fallbackBinding = resolveChatModelSource({
        sessionBinding: configStore.getActiveModel(sessionId),
        profile: parseLlmProfileValue(configStore.mergedConfig["model-config"]?.profile),
    });
    const model =
        (chatModelSource.status === "ready" ? chatModelSource.model : fallbackBinding.model) ?? "";
    const provider =
        chatModelSource.status === "ready" ? chatModelSource.provider : fallbackBinding.provider;
    const epochBeforeSend = terminalEpoch;
    const result = await sendMessage({
        content,
        branchId: options.branchId,
        model,
        provider: provider ?? undefined,
        toolMode: options?.toolMode ?? props.toolMode,
        idempotencyKey: crypto.randomUUID(),
        sessionId,
        attachments: options?.attachments,
        asParticipantId: options?.asParticipantId,
        cc: options?.cc,
        toParticipantIds: options?.toParticipantIds,
    });
    if (props.sessionId !== sessionId) return null;
    if (result) {
        const runId = result.runId;
        if (!runId) {
            activeBranchId = undefined;
            activeRunId = undefined;
            chatStore.setSessionRunState(sessionId, "idle");
            if ((result as { status?: string }).status === "message_only") {
                // CP's explicit no-Run contract: persist the message, then refresh the
                // stream so the durable projection can replace the optimistic row.
                agentStore.setStatus("idle");
                disconnect();
                connectSession(sessionId);
                return {
                    ...result,
                    status: "succeeded",
                    runId: undefined,
                } as unknown as ChatRunResponse;
            }
            // Every other 202 status must carry runId. Do not invent a run or request
            // `/chat/runs/undefined`; surface the contract failure instead of swallowing it.
            logger.error("Chat submission returned a run status without runId", {
                sessionId,
                status: result.status,
            });
            return null;
        }
        if (terminalEpoch !== epochBeforeSend) {
            // This run's terminal event (success, error, timeout) already reached the client
            // while the `202` body was still in flight. Recording the run now would flip the
            // composer back to "thinking" after the run had finished — a phantom active run
            // that never ends (no further events for it), which made `ChatPanel.handleSend`
            // swallow the user's next message. The caller still needs the response: it carries
            // the persisted user `messageId`/`runId`.
            activeBranchId = undefined;
            return result;
        }
        activeRunId = runId;
        // The run exists and keeps the composer in stop/queue mode — that part is true.
        chatStore.setSessionRunState(sessionId, "thinking", runId);
        agentStore.setStatus("thinking");
        scheduleTerminalReconcile(sessionId, runId);
        // PLAN-0631 D31-04 (P0): CP parks the Run instead of dispatching it when the
        // Agent is down but the LLM is ready — `202 {status:"queued", reason:"agent_down"}`
        // (ChatController persistRunStatus("queued")). Nothing executes and no SSE will
        // arrive until recovery, so the user used to sit in "stop/queue mode" forever
        // with no explanation. Record the parked view so the chat explains itself;
        // `createStreamingMessage` clears it the moment real work starts.
        if (result.status === "queued") {
            chatStore.setRunQueued(sessionId, { runId, reason: result.reason });
        } else {
            chatStore.clearRunQueued(sessionId);
        }
    } else {
        activeBranchId = undefined;
    }
    return result;
}

function waitForConnection(timeoutMs: number): Promise<boolean> {
    if (isConnected.value) return Promise.resolve(true);
    return new Promise((resolve) => {
        const start = Date.now();
        const check = () => {
            if (isConnected.value) return resolve(true);
            if (Date.now() - start > timeoutMs) return resolve(false);
            setTimeout(check, 100);
        };
        check();
    });
}

function stopStreaming() {
    const sessionId = props.sessionId,
        runId = activeRunId ?? chatStore.getSessionRunId(sessionId);
    activeRunId = undefined;
    if (runId && sessionId === props.sessionId) {
        void api
            .cancelChatRun(runId)
            .catch((error) => logger.warn("Failed to cancel chat run:", error))
            .then(() => chatStore.refreshRunRecovery(sessionId, runId))
            .catch((error) => logger.warn("Failed to reconcile cancelled chat run:", error));
    }
    disconnect();
    chatStore.setSessionRunState(sessionId, "idle");
    agentStore.setStatus("idle");
}

defineExpose({
    sendMessage: handleSend,
    stopStreaming,
    isConnected,
    isStreaming,
    connectionState,
    connectionError,
    reconnect,
});
</script>

<template></template>
