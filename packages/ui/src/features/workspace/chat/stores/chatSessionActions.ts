import type { Ref } from "vue";
import type { ChatRunUsage, ChatSessionRunState, Message } from "../../../../types";
import { api, type ApiSessionBranch } from "../../../../composables/api";
import type { RunQueuedInfo } from "./chatStoreTypes";

/** 会话级动作的依赖：`defineStore` 里的同一批 ref / Map（同一对象，不做快照）。 */
interface ChatSessionActionsDeps {
    messages: Ref<Record<string, Message[]>>;
    streamingMessageId: Ref<Record<string, string | null>>;
    sessionRunStates: Ref<Record<string, ChatSessionRunState>>;
    sessionRunQueued: Ref<Record<string, RunQueuedInfo>>;
    sessionDrafts: Ref<Record<string, string>>;
    sessionLastUsage: Ref<Record<string, ChatRunUsage>>;
    sessionBranches: Ref<Record<string, ApiSessionBranch[]>>;
    selectedBranchIds: Ref<Record<string, string>>;
    branchVersions: Map<string, number>;
    branchLoadPromises: Map<string, Promise<ApiSessionBranch[]>>;
    unprojectedRuns: Map<string, Set<string>>;
    clientOwnedMessageIds: Map<string, Set<string>>;
    streamKey: (sessionId: string, runId?: string) => string;
    liveStreamKeys: (sessionId: string) => string[];
    resolveStreamKey: (sessionId: string, runId?: string) => string;
}

/**
 * 会话级动作：消息读取、草稿、分支、run 状态。
 *
 * <p>本模块不持有状态：所有 ref / Map 由 `defineStore` setup 体传入，因此 store 仍是唯一实例，
 * 组件与 spec 看到的仍是同一批响应式对象。</p>
 */
export type ChatSessionActions = ReturnType<typeof createChatSessionActions>;

export function createChatSessionActions(deps: ChatSessionActionsDeps) {
    function getMessages(sessionId: string): Message[] {
        return [...(deps.messages.value[sessionId] ?? [])];
    }

    function getDraft(sessionId: string): string {
        return deps.sessionDrafts.value[sessionId] ?? "";
    }

    function setDraft(sessionId: string, text: string) {
        if (text === "") {
            if (!(sessionId in deps.sessionDrafts.value)) return;
            const next = { ...deps.sessionDrafts.value };
            delete next[sessionId];
            deps.sessionDrafts.value = next;
            return;
        }
        if (deps.sessionDrafts.value[sessionId] === text) return;
        deps.sessionDrafts.value = { ...deps.sessionDrafts.value, [sessionId]: text };
    }

    function clearDraft(sessionId: string) {
        setDraft(sessionId, "");
    }

    function getSessionBranches(sessionId: string): ApiSessionBranch[] {
        return deps.sessionBranches.value[sessionId] ?? [];
    }

    function getSelectedBranchId(sessionId: string): string | undefined {
        return deps.selectedBranchIds.value[sessionId];
    }

    function setSessionBranches(sessionId: string, branches: ApiSessionBranch[]) {
        deps.sessionBranches.value[sessionId] = branches;
        const selected = deps.selectedBranchIds.value[sessionId];
        if (selected && branches.some((branch) => branch.branchId === selected)) return;
        const root = branches.find((branch) => branch.parentBranchId === null),
            fallback = root ?? branches[0];
        if (fallback) deps.selectedBranchIds.value[sessionId] = fallback.branchId;
        else delete deps.selectedBranchIds.value[sessionId];
    }

    function selectBranch(sessionId: string, branchId: string): boolean {
        if (!deps.sessionBranches.value[sessionId]?.some((branch) => branch.branchId === branchId))
            return false;
        deps.selectedBranchIds.value[sessionId] = branchId;
        return true;
    }

    async function loadSessionBranches(sessionId: string): Promise<ApiSessionBranch[]> {
        const pending = deps.branchLoadPromises.get(sessionId);
        if (pending) return pending;
        const version = deps.branchVersions.get(sessionId) ?? 0;
        const promise = api
            .getSessionBranches(sessionId)
            .then(({ items }) => {
                if ((deps.branchVersions.get(sessionId) ?? 0) === version)
                    setSessionBranches(sessionId, items);
                return items;
            })
            .finally(() => {
                if (deps.branchLoadPromises.get(sessionId) === promise)
                    deps.branchLoadPromises.delete(sessionId);
            });
        deps.branchLoadPromises.set(sessionId, promise);
        return promise;
    }

    function clearSessionBranches(sessionId: string) {
        deps.branchVersions.set(sessionId, (deps.branchVersions.get(sessionId) ?? 0) + 1);
        deps.branchLoadPromises.delete(sessionId);
        delete deps.sessionBranches.value[sessionId];
        delete deps.selectedBranchIds.value[sessionId];
    }

    function getStreamingMessageId(sessionId: string, runId?: string): string | null {
        return deps.streamingMessageId.value[deps.resolveStreamKey(sessionId, runId)] ?? null;
    }

    function getSessionRunState(sessionId: string): ChatSessionRunState {
        return deps.sessionRunStates.value[sessionId] ?? { status: "idle" };
    }

    /**
     * The parked-run view. `null` = CP never told us this run is queued (also the state after the
     * run starts or ends) — never inferred.
     */
    function getRunQueued(sessionId: string): RunQueuedInfo | null {
        return deps.sessionRunQueued.value[sessionId] ?? null;
    }

    function setRunQueued(sessionId: string, info: RunQueuedInfo) {
        deps.sessionRunQueued.value[sessionId] = { ...info };
    }

    function clearRunQueued(sessionId: string) {
        delete deps.sessionRunQueued.value[sessionId];
    }

    function getSessionLastUsage(sessionId: string): ChatRunUsage | null {
        return deps.sessionLastUsage.value[sessionId] ?? null;
    }

    function setSessionLastUsage(sessionId: string, usage: ChatRunUsage) {
        deps.sessionLastUsage.value[sessionId] = usage;
    }

    function getSessionRunId(sessionId: string): string | undefined {
        return deps.sessionRunStates.value[sessionId]?.runId;
    }

    function setSessionRunState(
        sessionId: string,
        status: ChatSessionRunState["status"],
        runId?: string,
    ) {
        if (status === "idle" && runId === undefined) {
            delete deps.sessionRunStates.value[sessionId];
            return;
        }
        deps.sessionRunStates.value[sessionId] = {
            status,
            ...(runId !== undefined ? { runId } : {}),
        };
    }

    function isStreaming(sessionId: string): boolean {
        const status = deps.sessionRunStates.value[sessionId]?.status;
        return (
            deps.liveStreamKeys(sessionId).length > 0 ||
            status === "thinking" ||
            status === "executing" ||
            status === "awaiting_approval"
        );
    }

    return {
        getMessages,
        getDraft,
        setDraft,
        clearDraft,
        getSessionBranches,
        getSelectedBranchId,
        setSessionBranches,
        selectBranch,
        loadSessionBranches,
        clearSessionBranches,
        getStreamingMessageId,
        getSessionRunState,
        getRunQueued,
        setRunQueued,
        clearRunQueued,
        getSessionLastUsage,
        setSessionLastUsage,
        getSessionRunId,
        setSessionRunState,
        isStreaming,
    };
}
