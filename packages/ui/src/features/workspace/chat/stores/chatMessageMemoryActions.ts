import type { Ref } from "vue";
import type { ChatSessionRunState, Message } from "../../../../types";
import type { ChatSessionActions } from "./chatSessionActions";
import { findLastMatch } from "../../../../lib/arrayOrder";

/** 消息内存动作的依赖：store 的同一批 ref / Map，外加会话级动作。 */
interface ChatMemoryActionsDeps {
    messages: Ref<Record<string, Message[]>>;
    streamingMessageId: Ref<Record<string, string | null>>;
    sessionRunStates: Ref<Record<string, ChatSessionRunState>>;
    selectedBranchIds: Ref<Record<string, string>>;
    unprojectedRuns: Map<string, Set<string>>;
    clientOwnedMessageIds: Map<string, Set<string>>;
    streamKey: (sessionId: string, runId?: string) => string;
    liveStreamKeys: (sessionId: string) => string[];
    resolveStreamKey: (sessionId: string, runId?: string) => string;
    sessionActions: ChatSessionActions;
}

/**
 * 消息内存动作：增删改查、client-owned 消息登记、marker 与流式气泡查找。
 *
 * <p>状态全部来自 `deps`（`defineStore` setup 体内的同一批对象），本模块不建第二份 state。</p>
 */
export function createChatMemoryActions(deps: ChatMemoryActionsDeps) {
    function addMessage(sessionId: string, message: Message) {
        if (!deps.messages.value[sessionId]) {
            deps.messages.value[sessionId] = [];
        }
        deps.messages.value[sessionId].push(message);
    }

    /**
     * 向上分页取到的更旧消息前插（保持时间序），按 id 去重。
     * 与 `loadMessages` 的替换语义分开：分页加载绝不能覆盖当前窗口或在途流。
     */
    function prependMessages(sessionId: string, olderMessages: Message[]): number {
        if (olderMessages.length === 0) return 0;
        const current = deps.messages.value[sessionId] ?? [],
            existing = new Set(current.map((message) => message.id)),
            unique = olderMessages.filter((message) => !existing.has(message.id));
        if (unique.length === 0) return 0;
        deps.messages.value[sessionId] = [...unique, ...current];
        return unique.length;
    }

    /**
     * 内存内消息上限（默认 500）。
     * 从最旧端丢弃并返回丢弃条数 —— 调用方必须把丢掉的条数显式呈现为「已折叠」，
     * 不允许静默丢（静默丢会让用户以为消息丢了）。丢弃造成的 scrollHeight 变化由
     * MessageList 的 `captureAnchor/restoreAnchor` 补偿（与 prepend 同一套）。
     */
    function trimMessages(sessionId: string, maxCount: number): number {
        const current = deps.messages.value[sessionId];
        if (!current || current.length <= maxCount) return 0;
        const dropCount = current.length - maxCount;
        deps.messages.value[sessionId] = current.slice(dropCount);
        return dropCount;
    }

    function loadMessages(sessionId: string, sessionMessages: Message[]) {
        // An in-flight response is owned by the live SSE stream. Do not let a
        // slower history request replace its optimistic user/assistant deps.messages.
        if (deps.sessionActions.isStreaming(sessionId)) return;
        const owned = deps.clientOwnedMessageIds.get(sessionId);
        if (!owned || owned.size === 0) {
            deps.messages.value[sessionId] = sessionMessages;
            return;
        }
        const pending = deps.unprojectedRuns.get(sessionId),
            projectedIds = new Set(sessionMessages.map((message) => message.id)),
            projectedRuns = new Set(
                sessionMessages
                    .map((message) => message.runId)
                    .filter((runId): runId is string => Boolean(runId)),
            );
        // The projection is authoritative for everything it carries now; drop those deps.messages
        // (and their runs) from the client-owned set so they can never be resurrected later.
        for (const id of projectedIds) owned.delete(id);
        // Deleting the current entry during Set iteration is safe.
        for (const runId of pending ?? []) {
            if (projectedRuns.has(runId)) pending?.delete(runId);
        }
        const previous = deps.messages.value[sessionId] ?? [],
            selectedBranch = deps.selectedBranchIds.value[sessionId];
        for (const message of previous) {
            if (message.runId !== undefined && projectedRuns.has(message.runId)) {
                owned.delete(message.id);
            }
        }
        // Keep what this view recorded and the projection does not carry yet — the run's
        // prompt, its live/terminal reply, the error box, its status markers. Ownership comes
        // from creation (see `markClientOwned`), never from a positional guess: a token can
        // beat the `202` body, so a live reply may still carry no `runId` here.
        // Scoped to the selected branch so switching branches cannot resurrect the other
        // branch's live deps.messages.
        const retained = previous.filter(
            (message) =>
                owned.has(message.id) &&
                !projectedIds.has(message.id) &&
                (message.branchId === undefined ||
                    selectedBranch === undefined ||
                    message.branchId === selectedBranch),
        );
        deps.messages.value[sessionId] =
            retained.length > 0 ? [...sessionMessages, ...retained] : sessionMessages;
    }

    /** Mark a message as created by this view (never observed in a projection snapshot). */
    function markClientOwned(sessionId: string, messageId: string | undefined) {
        if (!messageId) return;
        const ids = deps.clientOwnedMessageIds.get(sessionId) ?? new Set<string>();
        ids.add(messageId);
        deps.clientOwnedMessageIds.set(sessionId, ids);
    }

    /**
     * Bind a run id to the client-owned deps.messages this view recorded before the `202` body
     * reached it (a stream token can win that race). Without the id the live reply can
     * neither be reconciled with the projection once it lands nor be told apart from an
     * unrelated transcript entry.
     */
    function adoptRunId(sessionId: string, runId: string | undefined) {
        if (!runId) return;
        trackUnprojectedRun(sessionId, runId);
        const owned = deps.clientOwnedMessageIds.get(sessionId);
        if (!owned) return;
        for (const message of deps.messages.value[sessionId] ?? []) {
            if (owned.has(message.id) && message.runId === undefined) message.runId = runId;
        }
        // A bubble created before the `202` body lives in the fallback scope. Once the run id is
        // known, move the scope so the per-run callbacks (token/done/error) address the bubble we
        // already have instead of opening a second one for the same run.
        const fallbackKey = deps.streamKey(sessionId),
            liveId = deps.streamingMessageId.value[fallbackKey];
        if (liveId) {
            const live = (deps.messages.value[sessionId] ?? []).find((msg) => msg.id === liveId);
            if (live && live.runId === runId) {
                deps.streamingMessageId.value[deps.streamKey(sessionId, runId)] = liveId;
                deps.streamingMessageId.value[fallbackKey] = null;
            }
        }
    }

    /**
     * Remember that this view started `runId`; its deps.messages stay visible across history
     * refreshes until the durable projection contains the run (see `deps.unprojectedRuns`).
     */
    function trackUnprojectedRun(sessionId: string, runId: string | undefined) {
        if (!runId) return;
        const runs = deps.unprojectedRuns.get(sessionId) ?? new Set<string>();
        runs.add(runId);
        deps.unprojectedRuns.set(sessionId, runs);
    }

    function detachLiveSession(sessionId: string) {
        for (const key of deps.liveStreamKeys(sessionId)) {
            const messageId = deps.streamingMessageId.value[key];
            if (messageId) {
                deps.messages.value[sessionId] = (deps.messages.value[sessionId] ?? []).filter(
                    (message) => message.id !== messageId,
                );
                deps.clientOwnedMessageIds.get(sessionId)?.delete(messageId);
            }
            deps.streamingMessageId.value[key] = null;
        }
        delete deps.sessionRunStates.value[sessionId];
        deps.sessionActions.clearRunQueued(sessionId);
        removeRunStatusMarker(sessionId);
    }

    function deleteMessage(sessionId: string, messageId: string) {
        const sessionMessages = deps.messages.value[sessionId];
        if (!sessionMessages) return;
        deps.messages.value[sessionId] = sessionMessages.filter((msg) => msg.id !== messageId);
    }

    function addMarker(sessionId: string, marker: Omit<Message, "id" | "sessionId">) {
        const id = crypto.randomUUID();
        markClientOwned(sessionId, id);
        addMessage(sessionId, { id, sessionId, ...marker });
    }

    /** A status marker is the client-only "…is running" line; `interrupted` is a semantic entry. */
    function isStatusMarker(message: Message): boolean {
        return message.marker === "status" && message.status !== "interrupted";
    }

    /** 每个 run 只保留一条 live status marker，就地更新。 */
    function upsertRunStatusMarker(sessionId: string, status: string, runId?: string) {
        const list = deps.messages.value[sessionId] ?? [];
        const existing = findLastMatch(
            list,
            (message) =>
                isStatusMarker(message) &&
                (runId === undefined || message.runId === undefined || message.runId === runId),
        );
        if (existing) {
            existing.status = status;
            if (existing.runId === undefined && runId !== undefined) existing.runId = runId;
            return;
        }
        addMarker(sessionId, {
            role: "system",
            content: status,
            timestamp: new Date().toISOString(),
            marker: "status",
            status,
            ...(runId !== undefined ? { runId } : {}),
        });
    }

    function removeRunStatusMarker(sessionId: string, runId?: string) {
        const list = deps.messages.value[sessionId];
        if (!list) return;
        const kept = list.filter(
            (message) =>
                !(
                    isStatusMarker(message) &&
                    (runId === undefined || message.runId === undefined || message.runId === runId)
                ),
        );
        if (kept.length !== list.length) deps.messages.value[sessionId] = kept;
    }

    function findStreamingMessage(sessionId: string, runId?: string): Message | undefined {
        const messageId = deps.streamingMessageId.value[deps.resolveStreamKey(sessionId, runId)];
        if (!messageId) return undefined;
        return deps.messages.value[sessionId]?.find((msg) => msg.id === messageId);
    }

    /**
     * Stamp the **live** assistant message with the responder CP attributed through the SSE
     * envelope (`participantId`). The value is constant per run, so the first known one wins; a
     * null or absent attribution is left alone — no default-responder back-fill (`DEV-032`) and no
     * client-side guessing.
     */
    function setStreamingMessageResponder(
        sessionId: string,
        participantId: string | null,
        runId?: string,
    ) {
        if (participantId === null) return;
        const message = findStreamingMessage(sessionId, runId);
        if (message && message.participantId === undefined) message.participantId = participantId;
    }

    function messageHasRenderableContent(message: Message): boolean {
        return Boolean(
            message.content ||
            message.toolCalls?.length ||
            message.parts?.some((part) => part.type !== "citation" && Boolean(part.content)),
        );
    }

    function hasTerminalErrorForRun(sessionId: string, runId: string): boolean {
        return (deps.messages.value[sessionId] ?? []).some(
            (message) => message.runId === runId && Boolean(message.errorCode),
        );
    }

    return {
        hasTerminalErrorForRun,
        addMessage,
        prependMessages,
        trimMessages,
        loadMessages,
        markClientOwned,
        adoptRunId,
        trackUnprojectedRun,
        detachLiveSession,
        deleteMessage,
        addMarker,
        isStatusMarker,
        upsertRunStatusMarker,
        removeRunStatusMarker,
        findStreamingMessage,
        setStreamingMessageResponder,
        messageHasRenderableContent,
    };
}
