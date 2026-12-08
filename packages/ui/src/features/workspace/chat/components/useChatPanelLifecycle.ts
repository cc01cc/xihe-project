import { onBeforeUnmount, watch, type Ref } from "vue";
import type { SessionRunSummary } from "../../../../types";

type MessagesApi = {
    resetPaging: () => void;
    isBranchesResolving: (sessionId: string) => boolean;
    isMessageLoadInFlight: (sessionId: string, branchId: string) => boolean;
    isMessageHistoryCurrent: (sessionId: string, branchId: string) => boolean;
};
type DerivedApi = {
    resetDerivedState: () => void;
    refreshDerivedState: (sessionId: string) => Promise<unknown> | void;
    hasRunCatchup: (sessionId: string) => boolean;
};
type FollowUpApi = {
    resetFollowUpQueue: () => void;
    refreshFollowUpQueue: (sessionId: string) => Promise<unknown> | void;
};
type ApprovalsApi = { resetApprovals: () => void };
type SendApi = { resetSend: () => void };

/**
 * ChatPanel 的会话/分支/流状态生命周期：会话切换时重置各域并加载首屏，
 * 分支与流结束只触发必要的读面刷新。
 */
export function useChatPanelLifecycle(deps: {
    sessionId: () => string;
    currentRunId: Ref<string | undefined>;
    selectedBranchId: Ref<string | null>;
    isStreaming: Ref<boolean>;
    messagesApi: MessagesApi;
    derivedApi: DerivedApi;
    followUpApi: FollowUpApi;
    approvalsApi: ApprovalsApi;
    sendApi: () => SendApi | null;
    chatStore: { detachLiveSession: (sessionId: string) => void };
    sessionRuns: Ref<SessionRunSummary[]>;
    guidancePanelRef: Ref<{ refetch: () => void } | null>;
    lastRunId: Ref<string | undefined>;
    loadSessionMessages: (sessionId: string) => Promise<unknown> | void;
    refreshSessionRuns: (sessionId: string) => Promise<unknown> | void;
    refreshFollowUpQueue: (sessionId: string) => Promise<unknown> | void;
    stopRunCatchup: (sessionId: string) => void;
    stopAllCatchups: () => void;
    catchUpInFlightRunProjection: (sessionId: string) => void;
}) {
    const lastRunId = deps.lastRunId;
    watch(
        [deps.currentRunId, deps.sessionId],
        ([runId]) => {
            if (runId) lastRunId.value = runId;
        },
        { immediate: true },
    );

    let previousSessionId: string | null = null;
    watch(
        deps.sessionId,
        (sessionId) => {
            deps.messagesApi.resetPaging();
            deps.derivedApi.resetDerivedState();
            deps.followUpApi.resetFollowUpQueue();
            deps.approvalsApi.resetApprovals();
            deps.sendApi()?.resetSend();
            if (previousSessionId && previousSessionId !== sessionId) {
                deps.stopRunCatchup(previousSessionId);
                deps.sessionRuns.value = [];
                deps.chatStore.detachLiveSession(previousSessionId);
                lastRunId.value = undefined;
            }
            previousSessionId = sessionId;
            if (sessionId) {
                void deps.loadSessionMessages(sessionId);
                void deps.derivedApi.refreshDerivedState(sessionId);
                void deps.refreshFollowUpQueue(sessionId);
                deps.catchUpInFlightRunProjection(sessionId);
            }
        },
        { immediate: true },
    );

    onBeforeUnmount(deps.stopAllCatchups);

    watch(deps.selectedBranchId, (branchId, previousBranchId) => {
        const sessionId = deps.sessionId();
        if (branchId && branchId !== previousBranchId && sessionId) {
            if (deps.messagesApi.isBranchesResolving(sessionId)) return;
            if (deps.messagesApi.isMessageLoadInFlight(sessionId, branchId)) return;
            if (deps.messagesApi.isMessageHistoryCurrent(sessionId, branchId)) return;
            void deps.loadSessionMessages(sessionId);
        }
    });

    watch(deps.isStreaming, (streaming, previous) => {
        const sessionId = deps.sessionId();
        if (streaming !== previous && sessionId) {
            if (previous && !streaming) {
                void deps.loadSessionMessages(sessionId);
                if (!deps.derivedApi.hasRunCatchup(sessionId)) {
                    void deps.refreshSessionRuns(sessionId);
                }
                deps.guidancePanelRef.value?.refetch();
            }
            void deps.refreshFollowUpQueue(sessionId);
        }
    });
}
