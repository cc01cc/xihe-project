import { defineStore } from "pinia";
import { ref } from "vue";
import type {
    ChatRunUsage,
    ChatSessionRunState,
    Message,
    MessagePart,
    ToolCall,
} from "../../../../types";
import type { ApiSessionBranch } from "../../../../composables/api";
import { createChatStreamKeys } from "./chatStreamKeys";
import { createChatTruncations } from "./chatTruncation";
import { createChatSessionActions } from "./chatSessionActions";
import { createChatMemoryActions } from "./chatMessageMemoryActions";
import { createChatRecoveryActions } from "./chatRecoveryActions";

import type { RunQueuedInfo, RunRecovery } from "./chatStoreTypes";

export { XIHE_STORAGE_KEYS } from "./chatStoreTypes";
export type { RunRecovery, RunRecoveryState, RunQueuedInfo } from "./chatStoreTypes";

export const useChatStore = defineStore("chat", () => {
    // Messages are not business data we should resurrect from localStorage.
    // The server is the canonical source via /api/v1/sessions/{id}/messages,
    // and the session store + chat store are cleared on user switch / logout.
    const messages = ref<Record<string, Message[]>>({}),
        streamingMessageId = ref<Record<string, string | null>>({}),
        sessionRunStates = ref<Record<string, ChatSessionRunState>>({}),
        // Parked (queued) runs are a separate view: they are not "thinking" and they own no
        // streaming message. Cleared as soon as the run actually starts, terminates, or the
        // session is detached/reset.
        sessionRunQueued = ref<Record<string, RunQueuedInfo>>({});
    /**
     * Composer drafts survive route transitions. They are keyed by Session and live in memory
     * only: the server remains the source of truth for messages, and a draft is not a durable
     * message.
     */
    const sessionDrafts = ref<Record<string, string>>({});
    // Last run-terminal usage snapshot per session (CP relays the mapped usage event once per
    // run). Not persisted across reloads — the llm.usage ContextEvent is durable; the header
    // line is live-run visibility.
    const sessionLastUsage = ref<Record<string, ChatRunUsage>>({}),
        sessionBranches = ref<Record<string, ApiSessionBranch[]>>({}),
        selectedBranchIds = ref<Record<string, string>>({}),
        branchVersions = new Map<string, number>(),
        branchLoadPromises = new Map<string, Promise<ApiSessionBranch[]>>(),
        /** 未投影 run 与 client-owned 消息：历史读面落后时不丢已显示的消息。 */
        unprojectedRuns = new Map<string, Set<string>>(),
        clientOwnedMessageIds = new Map<string, Set<string>>();

    /**
     * The live assistant bubble is keyed by (sessionId, runId): up to `maxConcurrentRunsPerSession`
     * runs stream into one session at once and each owns its own bubble. The empty runId segment is
     * the fallback scope for events that carry no run id, and `resolveStreamKey` maps an unknown
     * runId onto the single live scope when exactly one exists — so a caller that omits the run id
     * still reaches the bubble that is actually streaming.
     */
    const { streamKey, liveStreamKeys, resolveStreamKey } =
        createChatStreamKeys(streamingMessageId);
    const {
        setRunContextTruncation,
        getRunContextTruncation,
        isRunContextTruncationDismissed,
        dismissRunContextTruncation,
    } = createChatTruncations();

    /**
     * Returns a shallow copy: callers (components, test fixtures) must not hold and mutate the
     * store's internal array. Elements stay the same reactive objects (in-place field updates still
     * trigger rendering), but the array itself does not escape — otherwise an array reference kept
     * outside the store and a later replacement silently diverge and pollute each other.
     */
    /**
     * 会话级动作工厂：**在 `defineStore` setup 体内构造一次**。
     * 同一批 ref/Map 以对象引用传入（不做 `.value` 快照），state 仍只在本 store 里有一份。
     */
    const sessionActions = createChatSessionActions({
        messages,
        streamingMessageId,
        sessionRunStates,
        sessionRunQueued,
        sessionDrafts,
        sessionLastUsage,
        sessionBranches,
        selectedBranchIds,
        branchVersions,
        branchLoadPromises,
        unprojectedRuns,
        clientOwnedMessageIds,
        streamKey,
        liveStreamKeys,
        resolveStreamKey,
    });

    /**
     * 消息内存动作工厂：在 `defineStore` setup 体内构造一次，ref/Map 以对象引用传入。
     */
    const memoryActions = createChatMemoryActions({
        messages,
        streamingMessageId,
        sessionRunStates,
        selectedBranchIds,
        unprojectedRuns,
        clientOwnedMessageIds,
        streamKey,
        liveStreamKeys,
        resolveStreamKey,
        sessionActions,
    });

    function createStreamingMessage(sessionId: string, runId?: string, branchId?: string): string {
        // The run actually started — the parked view must go.
        sessionActions.clearRunQueued(sessionId);
        memoryActions.trackUnprojectedRun(sessionId, runId);
        // Tool-first runs create the live assistant message from `upsertToolCall`
        // before any token arrives; reuse it instead of spawning a second bubble.
        const existing = memoryActions.findStreamingMessage(sessionId, runId);
        if (existing) {
            if (runId !== undefined) existing.runId = runId;
            if (branchId !== undefined) existing.branchId = branchId;
            return existing.id;
        }
        const id = crypto.randomUUID(),
            message: Message = {
                id,
                sessionId,
                role: "assistant",
                content: "",
                timestamp: new Date().toISOString(),
                isStreaming: true,
                runId,
                branchId,
                runStatus: "streaming",
            };
        memoryActions.markClientOwned(sessionId, id);
        memoryActions.addMessage(sessionId, message);
        streamingMessageId.value[streamKey(sessionId, runId)] = id;
        sessionActions.setSessionRunState(sessionId, "thinking", runId);
        return id;
    }

    type ToolCallUpsert = Partial<ToolCall> & Pick<ToolCall, "id">;

    /**
     * Merge SSE tool events into the live assistant message so MessageItem/ToolCallCard render the
     * real path. `tool_call` inserts `running`, `tool_result` moves it to `completed`/`failed` with
     * result/diagnostics. Tool-first runs have no token yet, so the live message is created on
     * demand.
     */
    function upsertToolCall(sessionId: string, call: ToolCallUpsert, scopeRunId?: string) {
        // Which bubble a tool event belongs to is decided by the CP runId (`scopeRunId` — the
        // ChatRun id CP stamps on every event), never by the Agent's snake_case `run_id` (a
        // LangChain callback id). `token`/`done`/`error` route by the former, so routing tools by
        // the latter leaves an orphan live scope that `done` cannot clear — `sessionActions.isStreaming()` stays
        // true and the composer keeps the stop button.
        // `call.runId` keeps its own meaning: the `tool_call`↔`tool_result` merge key.
        const keyRunId = scopeRunId ?? call.runId,
            messageId =
                streamingMessageId.value[resolveStreamKey(sessionId, keyRunId)] ??
                createStreamingMessage(sessionId, keyRunId),
            message = messages.value[sessionId]?.find((msg) => msg.id === messageId);
        if (!message) return;

        if (!message.toolCalls) {
            message.toolCalls = [];
        }
        const incomingIds = new Set(
            [call.id, call.runId].filter(
                (value): value is string => typeof value === "string" && value !== "",
            ),
        );
        // `tool_call` carries the tool-run id while `tool_result` carries the model's
        // tool_call_id; both share `run_id`, so merge on either key to avoid a ghost
        // "running" card.
        const existing = message.toolCalls.find(
            (tc) =>
                incomingIds.has(tc.id) ||
                (typeof tc.runId === "string" && incomingIds.has(tc.runId)),
        );
        if (existing) {
            // Keep the first-seen id stable so both wire ids keep merging into the
            // same card; only enrich with the result payload.
            const { id: _ignoredId, runId: _ignoredRunId, ...rest } = call;
            Object.assign(existing, rest);
            if (!existing.runId && call.runId) {
                existing.runId = call.runId;
            }
            return;
        }
        message.toolCalls.push({ name: "", arguments: "", status: "running", ...call });
    }

    function appendToParts(sessionId: string, part: MessagePart, runId?: string) {
        const messageId = streamingMessageId.value[resolveStreamKey(sessionId, runId)];
        if (!messageId) return;

        const msgs = messages.value[sessionId],
            message = msgs?.find((msg) => msg.id === messageId);
        if (!message) return;

        if (!message.parts) {
            message.parts = [];
        }

        if (part.type === "text") {
            const lastText =
                message.parts.length > 0 ? message.parts[message.parts.length - 1] : null;
            if (lastText?.type === "text") {
                lastText.content += part.content;
                return;
            }
        }

        if (part.type === "reasoning") {
            const lastReasoning =
                message.parts.length > 0 ? message.parts[message.parts.length - 1] : null;
            if (lastReasoning?.type === "reasoning") {
                lastReasoning.content += part.content;
                return;
            }
        }

        if (part.type === "artifact") {
            const lastArtifact =
                message.parts.length > 0 ? message.parts[message.parts.length - 1] : null;
            if (lastArtifact?.type === "artifact" && lastArtifact.identifier === part.identifier) {
                lastArtifact.content += part.content;
                return;
            }
        }

        message.parts.push(part);
    }

    function replaceStreamingParts(sessionId: string, nextParts: MessagePart[], runId?: string) {
        const messageId = streamingMessageId.value[resolveStreamKey(sessionId, runId)];
        if (!messageId) return;

        const message = messages.value[sessionId]?.find((msg) => msg.id === messageId);
        if (!message) return;

        message.parts = [...nextParts];
    }

    function finalizeStreaming(sessionId: string, runId?: string) {
        const streamKeyToClear = resolveStreamKey(sessionId, runId),
            messageId = streamingMessageId.value[streamKeyToClear];
        if (!messageId) {
            if (liveStreamKeys(sessionId).length === 0) {
                sessionActions.setSessionRunState(sessionId, "idle");
                sessionActions.clearRunQueued(sessionId);
                memoryActions.removeRunStatusMarker(sessionId);
            }
            return;
        }

        const message = messages.value[sessionId]?.find((msg) => msg.id === messageId);
        if (message) {
            message.isStreaming = false;
            message.runStatus = "succeeded";
            message.terminalOutcome = "success";
            if (message.parts) {
                message.content = message.parts
                    .filter((p) => p.type === "text")
                    .map((p) => p.content)
                    .join("");
            }
        }

        streamingMessageId.value[streamKeyToClear] = null;
        // A sibling run may still be streaming — only the last scope resets the session-level
        // state line and the live status marker.
        if (liveStreamKeys(sessionId).length === 0) {
            sessionActions.setSessionRunState(sessionId, "idle");
            // Terminal: no parked view, no live status line.
            sessionActions.clearRunQueued(sessionId);
            memoryActions.removeRunStatusMarker(sessionId);
        }
    }

    /**
     * Overflow retry keeps prior visible content but marks it interrupted so the retry's new reply
     * is the official answer. With no visible content the empty streaming bubble is dropped.
     */
    function interruptForOverflowRetry(sessionId: string, runId?: string) {
        const streamKeyToClear = resolveStreamKey(sessionId, runId),
            messageId = streamingMessageId.value[streamKeyToClear];
        if (!messageId) return;

        const message = messages.value[sessionId]?.find((msg) => msg.id === messageId);
        if (message) {
            const hasContent = memoryActions.messageHasRenderableContent(message);
            if (!hasContent) {
                messages.value[sessionId] = messages.value[sessionId].filter(
                    (msg) => msg.id !== messageId,
                );
            } else {
                message.isStreaming = false;
                message.runStatus = "interrupted";
                message.interrupted = true;
                message.terminalOutcome = "partial";
                if (message.parts) {
                    message.content = message.parts
                        .filter((p) => p.type === "text")
                        .map((p) => p.content)
                        .join("");
                }
                memoryActions.addMarker(sessionId, {
                    role: "system",
                    content: "interrupted",
                    timestamp: new Date().toISOString(),
                    marker: "status",
                    status: "interrupted",
                    // Attribute the marker to the folded run so it is retained with that
                    // run until the projection carries it (see `unprojectedRuns`), instead
                    // of being dropped by the very next history refresh.
                    ...(message.runId !== undefined ? { runId: message.runId } : {}),
                });
            }
        }
        streamingMessageId.value[streamKeyToClear] = null;
        // Only reset the session state when the folded run was the last live scope.
        if (liveStreamKeys(sessionId).length === 0) {
            sessionActions.setSessionRunState(sessionId, "idle");
        }
    }

    const runRecovery = ref<Record<string, RunRecovery | undefined>>({}),
        recoveryGenerations = new Map<string, number>(),
        recoveryRunIds = new Map<string, string>();

    /** 运行恢复动作工厂：在 `defineStore` setup 体内构造一次。 */
    const recoveryGenerationState = { value: 0 };
    const recoveryActions = createChatRecoveryActions({
        messages,
        streamingMessageId,
        sessionRunStates,
        sessionRunQueued,
        sessionDrafts,
        sessionLastUsage,
        sessionBranches,
        selectedBranchIds,
        branchVersions,
        branchLoadPromises,
        unprojectedRuns,
        clientOwnedMessageIds,
        runRecovery,
        recoveryGenerations,
        recoveryRunIds,
        generation: recoveryGenerationState,
        sessionActions,
        liveStreamKeys,
        streamKey,
        resolveStreamKey,
        memoryActions,
    });

    return {
        messages,
        streamingMessageId,
        sessionRunStates,
        sessionRunQueued,
        runRecovery,
        sessionDrafts,
        setRunContextTruncation,
        getRunContextTruncation,
        isRunContextTruncationDismissed,
        dismissRunContextTruncation,
        createStreamingMessage,
        upsertToolCall,
        appendToParts,
        replaceStreamingParts,
        finalizeStreaming,
        interruptForOverflowRetry,
        ...sessionActions,
        ...memoryActions,
        ...recoveryActions,
    };
});
