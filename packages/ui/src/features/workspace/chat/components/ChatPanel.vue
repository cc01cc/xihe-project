<script setup lang="ts">
import { computed, inject, ref, unref } from "vue";
import { routeLocationKey } from "vue-router";
import { useT, widenTranslate } from "@/i18n/useT";
import { useAgentStore } from "../../../../stores/agent";
import { useAuthStore } from "../../../../stores/auth";
import { useSessionStore } from "../../../../stores/session";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { participantDisplayName } from "../../components/participantInitials";
import { useChatStore } from "../stores/chat.ts";
import MessageList from "./MessageList.vue";
import InputArea from "./InputArea.vue";
import SSEStream from "./SSEStream.vue";
import SessionSettingsPanel from "./SessionSettingsPanel.vue";
import SessionDerivedStatePanel from "./SessionDerivedStatePanel.vue";
import FollowUpQueuePanel from "./FollowUpQueuePanel.vue";
import TeamBoardPanel from "./TeamBoardPanel.vue";
import GuidancePanel from "./GuidancePanel.vue";
import ChatPanelDialogs from "./ChatPanelDialogs.vue";
import ChatFailedSendNotice from "./ChatFailedSendNotice.vue";
import ChatRunStatusBanners from "./ChatRunStatusBanners.vue";
import ChatRunStateMarkers from "./ChatRunStateMarkers.vue";
import ChatSteerBanner from "./ChatSteerBanner.vue";
import ChatDispatchQueueNotice from "./ChatDispatchQueueNotice.vue";
import ChatEmptyState from "./ChatEmptyState.vue";
import ChatHistoryState from "./ChatHistoryState.vue";
import { useSessionBranches } from "../composables/useSessionBranches";
import { revealPromptsForCollapsedRuns, useChatMessages } from "../composables/useChatMessages";
import { useChatDerivedState } from "../composables/useChatDerivedState";
import { useChatFollowUpQueue } from "../composables/useChatFollowUpQueue";
import { useChatApprovals } from "../composables/useChatApprovals";
import { useChatSteer } from "../composables/useChatSteer";
import { useChatSend, type ChatSendPayload } from "../composables/useChatSend";
import { useChatProviderBinding } from "../composables/useChatProviderBinding";
import { useChatTeamBoard } from "../composables/useChatTeamBoard";
import { useChatRunRecovery } from "../composables/useChatRunRecovery";
import { useChatRevert } from "../composables/useChatRevert";
import { useChatCompose } from "../composables/useChatCompose";
import { useChatErrorRecovery } from "../composables/useChatErrorRecovery";
import { useChatPanelLifecycle } from "./useChatPanelLifecycle";
import { useChatPanelPrompts } from "./useChatPanelPrompts";

/** ChatPanel 编排层：逻辑按域拆到 composables，emit 契约与 testid 不变。 */
const props = withDefaults(
    defineProps<{
        sessionId: string;
        isMobile?: boolean;
        autoFocusMembers?: boolean;
    }>(),
    {
        isMobile: false,
        autoFocusMembers: true,
    },
);

const emit = defineEmits<{
    "open-context-panel": [];
    "open-members-panel": [];
}>();

const t = useT();
const route = inject(routeLocationKey, null);
const chatStore = useChatStore();
const agentStore = useAgentStore();
const authStore = useAuthStore();
const participantsStore = useSessionParticipantsStore();
const sessionStore = useSessionStore();

/** Empty-state prompts follow the session's workspace context, never a client tool flag. */
const workspaceScoped = computed(() =>
    Boolean(sessionStore.sessions.find((session) => session.id === props.sessionId)?.workspaceId),
);

/** 欢迎语与接收人提示共用「是否有可用 Agent」；名册未加载时保留欢迎语。 */
const hasAgentRecipient = computed(() =>
    participantsStore.sessionId === props.sessionId && participantsStore.participants !== null
        ? participantsStore.hasAgentRecipient
        : true,
);

/** Welcome copy may only promise replies when this session really has a default TO agent. */
const hasDefaultTo = computed(() =>
    participantsStore.sessionId === props.sessionId && participantsStore.participants !== null
        ? participantsStore.hasDefaultToAgent
        : true,
);

/**
 * A failed send names the Agent the user sent to, not just the connection it tried to use.
 * The failed message carries the durable participant id in `delivery.to`; resolve that id
 * against the same roster as the composer instead of guessing from the session default.
 */
const failedSendAgentName = computed(() => {
    const participantId = failedSendNotice.value?.delivery?.to?.[0];
    if (!participantId) return null;
    const row = participantsStore.participants?.find(
        (item) => item.participantId === participantId,
    );
    return row
        ? participantDisplayName(row.displayName, t("workspace.participantUnknownName"))
        : null;
});

const { suggestions } = useChatPanelPrompts({
    sessionId: () => props.sessionId,
    autoFocusMembers: () => props.autoFocusMembers,
    rosterSessionId: () => participantsStore.sessionId,
    participants: () => participantsStore.participants,
    hasAgentRecipient,
    openMembersPanel: () => emit("open-members-panel"),
    hasDefaultTo,
    workspaceScoped: () => workspaceScoped.value,
    t: widenTranslate(t),
});

const isStreaming = computed(() => chatStore.isStreaming(props.sessionId));
const { selectedBranchId, branchOptions, branchLabels, mainBranchId } = useSessionBranches(
    () => props.sessionId,
);

const guidancePanelRef = ref<InstanceType<typeof GuidancePanel> | null>(null);
const streamComponent = ref<InstanceType<typeof SSEStream> | null>(null);
const inputComponent = ref<InstanceType<typeof InputArea> | null>(null);
/**
 * The session stream state is exposed by the single `SSEStream` instance. Before that child
 * mounts there is no banner; never create a second SSE owner here.
 */
const sessionStreamState = computed(() =>
    unref(streamComponent.value?.connectionState ?? "connected"),
);
const sessionStreamDetail = computed(() => unref(streamComponent.value?.connectionError ?? null));

let sendApi: ReturnType<typeof useChatSend> | null = null;
const providerBinding = useChatProviderBinding({
    sessionId: () => props.sessionId,
    inputComponent,
    send: (payload) => sendApi?.handleSend(payload) ?? Promise.resolve(),
});
const { providerBindingGuide, openProviderSettings, repairProviderForRequest } = providerBinding;

let derivedApi: ReturnType<typeof useChatDerivedState>;
const messagesApi = useChatMessages({
    sessionId: () => props.sessionId,
    waitingOnByToolCallId: () => derivedApi.waitingOnByToolCallId.value,
    getDerivedState: () => derivedApi.derivedState.value,
    loadWaitingOnProjection: (id, children) => derivedApi.loadWaitingOnProjection(id, children),
});

derivedApi = useChatDerivedState({
    sessionId: () => props.sessionId,
    loadSessionMessages: (id, required) => messagesApi.loadSessionMessages(id, required),
    guidancePanelRef,
});

const followUpApi = useChatFollowUpQueue({
    sessionId: () => props.sessionId,
    isStreaming: () => isStreaming.value,
    selectedBranchId,
    guardProviderBinding: providerBinding.guardProviderBinding,
    messages: messagesApi.messages,
    loadSessionMessages: messagesApi.loadSessionMessages,
    inputComponent,
});

const approvalsApi = useChatApprovals({
    sessionId: () => props.sessionId,
    messages: messagesApi.messages,
    refreshFollowUpQueue: followUpApi.refreshFollowUpQueue,
    refreshDispatchQueue: derivedApi.refreshDispatchQueue,
    dispatchQueueLength: () => derivedApi.dispatchQueue.value.length,
});

const steerApi = useChatSteer({
    sessionId: () => props.sessionId,
    derivedState: derivedApi.derivedState,
    followUpQueueMode: followUpApi.followUpQueueMode,
});

sendApi = useChatSend({
    sessionId: () => props.sessionId,
    isStreaming: () => isStreaming.value,
    selectedBranchId,
    messages: messagesApi.messages,
    route,
    inputComponent,
    streamComponent,
    pendingProviderBindingSend: providerBinding.pendingProviderBindingSend,
    guardProviderBinding: providerBinding.guardProviderBinding,
    isSteerMode: () => steerApi.steerMode.value,
    steer: steerApi.handleSteer,
});

const teamBoardApi = useChatTeamBoard({ sessionId: () => props.sessionId });
const recoveryApi = useChatRunRecovery({ sessionId: () => props.sessionId, guidancePanelRef });
const revertApi = useChatRevert({ sessionId: () => props.sessionId });
const { insertMention } = useChatCompose({
    sessionId: () => props.sessionId,
    inputComponent,
});
defineExpose({ insertMention });
const {
    messages,
    renderedMessages,
    historyPhase,
    historyError,
    failedSendNotice,
    failedSendPresentation,
    failedSendTarget,
    hasOlderMessages,
    loadingOlder,
    expandedMessageCount,
    foldedMessageCount,
    MAX_EXPANDED_MESSAGES,
    loadSessionMessages,
    loadOlderMessages,
} = messagesApi;
function retryHistory(): void {
    void loadSessionMessages(props.sessionId);
}
const {
    derivedState,
    derivedStateLoading,
    derivedStateError,
    derivedAnchors,
    derivedAnchorsHiddenCount,
    sessionRuns,
    dispatchQueue,
    currentRunId,
    currentRunStatus,
    runQueued,
    runQueuedHint,
    jumpToQueuedRun,
    refreshSessionRuns,
    handleDerivedStateRefresh,
    catchUpInFlightRunProjection,
    stopRunCatchup,
    stopAllCatchups,
} = derivedApi;
/**
 * Keep the prompt visible when its run collapses to the header. The projection reads the same
 * run summaries that drive MessageList's default collapse.
 */
const messageListMessages = computed(() =>
    revealPromptsForCollapsedRuns(renderedMessages.value, sessionRuns.value),
);
const {
    followUpQueue,
    followUpQueueError,
    followUpQueueSubmitting,
    followUpQueueContinuing,
    followUpQueueBusyItemId,
    followUpQueueMode,
    followUpQueueNotice,
    followUpQueueFull,
    refreshFollowUpQueue,
    handleFollowUpQueue,
    withdrawFollowUp,
    continueFollowUpQueue,
} = followUpApi;
const {
    sessionPendingApprovals,
    pendingApproval,
    approvalSubmitting,
    approvalError,
    showApproval,
    showReopenPill,
    reopenPillRef,
    handleApprovalDismiss,
    reopenApproval,
    canClassifyApproval,
    approvalWaitingLabel,
    approveTool,
    rejectTool,
    decideApproval,
} = approvalsApi;
void reopenPillRef; // 模板 `ref="reopenPillRef"`：vue-tsc 的 noUnusedLocals 不计字符串 ref
const {
    steerMode,
    steerTargetId,
    steerError,
    steerTargets,
    steerEntryVisible,
    enterSteerMode,
    exitSteerMode,
} = steerApi;
const {
    creatingBranchForMessageId,
    handleSend,
    handleRetry,
    retryFailedSend,
    handleCreateBranch,
    handleDeleteMessage,
    onInputSend,
    stopStreaming,
} = sendApi;

/**
 * InputArea 的 `send`/`queue` 事件仍按位置参数上行（模板 emit 语义），
 * 这里收口成对象再交给 composable —— composable 侧不再保留位置参数位。
 */
function onInputSendEvent(
    ...args: [
        content: string,
        attachments: ChatSendPayload["attachments"],
        asParticipantId: string | undefined,
        cc: string[] | undefined,
        to: string[] | undefined,
    ]
): Promise<void> {
    return onInputSend({
        content: args[0],
        attachments: args[1],
        speakAsParticipantId: args[2],
        cc: args[3],
        toParticipantIds: args[4],
    });
}

/** ChatEmptyState 的推荐位只发一句稿，走 composer 同一条 send 通路。 */
function handleSuggestionSend(text: string): Promise<void> {
    return handleSend({ content: text });
}

function onInputQueueEvent(
    ...args: [
        content: string,
        attachments: ChatSendPayload["attachments"],
        asParticipantId: string | undefined,
        cc: string[] | undefined,
        to: string[] | undefined,
        draftRevision: number | undefined,
    ]
): Promise<void> {
    return handleFollowUpQueue({
        content: args[0],
        attachments: args[1],
        draftRevision: args[5],
    });
}

function recoverRecipients(content: string): void {
    inputComponent.value?.recoverForRecipients(content);
}

const { handleErrorRecovery, handleFailedSendRecovery } = useChatErrorRecovery({
    sessionId: () => props.sessionId,
    messages,
    failedSendNotice: () => failedSendNotice.value,
    retryFailedSend,
    handleRetry,
    repairProviderForRequest,
});

function handleMessageRetry(messageId: string): void {
    void handleErrorRecovery({ code: "", messageId, action: "retry" });
}

const { teamTasksStore, boardHighlightTaskId, onBoardNavigate, onBoardRetry, onFollowUpNavigate } =
    teamBoardApi;
const { runRecovery, recoveryBannerRole, recoveryBannerClass } = recoveryApi;
const {
    revertPreviewSliceRef,
    revertBusy,
    revertError,
    revertResult,
    openRevertPreview,
    closeRevertPreview,
    confirmRevert,
    retryRevert,
    closeRevertResult,
} = revertApi;
const lastRunId = ref<string | undefined>(undefined);
useChatPanelLifecycle({
    sessionId: () => props.sessionId,
    currentRunId,
    selectedBranchId,
    isStreaming,
    messagesApi,
    derivedApi,
    followUpApi,
    approvalsApi,
    sendApi: () => sendApi,
    chatStore,
    sessionRuns,
    guidancePanelRef,
    lastRunId,
    loadSessionMessages,
    refreshSessionRuns,
    refreshFollowUpQueue,
    stopRunCatchup,
    stopAllCatchups,
    catchUpInFlightRunProjection,
});
</script>

<template>
    <!-- 列高由父级决定：消息区是唯一可收缩项，composer 用 shrink-0。 -->
    <div class="flex flex-col h-full max-h-full min-h-0 flex-1 overflow-hidden">
        <SessionSettingsPanel
            :session-id="sessionId"
            :is-mobile="isMobile"
            :branch-options="branchOptions"
            :selected-branch-id="selectedBranchId"
            :main-branch-id="mainBranchId"
            @open-context-panel="emit('open-context-panel')"
        />

        <ChatRunStatusBanners
            :recovery="runRecovery"
            :recovery-class="recoveryBannerClass"
            :recovery-role="recoveryBannerRole"
            :session-stream-state="sessionStreamState"
            :session-stream-detail="sessionStreamDetail"
            @dismiss-recovery="chatStore.dismissRunRecovery(sessionId)"
            @reconnect-session-stream="streamComponent?.reconnect()"
        />

        <SessionDerivedStatePanel
            :active-children="derivedState?.activeChildren ?? []"
            :terminal-notices="derivedState?.terminalNotices ?? []"
            :loading="derivedStateLoading"
            :error="derivedStateError"
            @retry="handleDerivedStateRefresh"
        />

        <ChatFailedSendNotice
            v-if="failedSendNotice && failedSendPresentation"
            :notice="failedSendNotice!"
            :presentation="failedSendPresentation!"
            :agent-name="failedSendAgentName"
            :target="failedSendTarget"
            @recover="handleFailedSendRecovery"
        />
        <ChatRunStateMarkers
            :run-queued="runQueued"
            :queued-hint="runQueuedHint"
            :approval="pendingApproval"
            :approval-label="approvalWaitingLabel"
        />
        <MessageList
            v-if="messages.length > 0"
            :messages="messageListMessages"
            :runs="sessionRuns"
            :anchors="derivedAnchors"
            :anchors-hidden-count="derivedAnchorsHiddenCount"
            :branch-busy="creatingBranchForMessageId !== null"
            :has-older="hasOlderMessages"
            :loading-older="loadingOlder"
            :folded-count="foldedMessageCount"
            :expanded-reached-limit="expandedMessageCount >= MAX_EXPANDED_MESSAGES"
            @load-older="loadOlderMessages"
            @approve="approveTool"
            @reject="rejectTool"
            @delete="handleDeleteMessage"
            @retry="handleMessageRetry"
            @branch="handleCreateBranch"
            @revert="openRevertPreview"
            @open-session="onFollowUpNavigate"
            @recover-recipients="recoverRecipients"
            @recover-error="handleErrorRecovery"
        />
        <ChatHistoryState
            v-else-if="historyPhase === 'error' || historyPhase === 'loading'"
            :phase="historyPhase"
            :error="historyError"
            @retry="retryHistory"
        />
        <ChatEmptyState
            v-else
            :suggestions="suggestions"
            :has-agent-recipient="hasAgentRecipient"
            :has-default-to="hasDefaultTo"
            @send="handleSuggestionSend"
            @add-agent="emit('open-members-panel')"
        />

        <GuidancePanel
            v-if="lastRunId"
            ref="guidancePanelRef"
            :run-id="lastRunId"
            :run-status="currentRunStatus"
        />

        <TeamBoardPanel
            v-if="teamTasksStore.hasContent"
            :tasks="teamTasksStore.rows"
            :task-no-by-id="teamTasksStore.taskNoById"
            :dropped="teamTasksStore.dropped"
            :loading="teamTasksStore.loading"
            :error="teamTasksStore.error"
            :highlighted-task-id="boardHighlightTaskId"
            @retry="onBoardRetry"
            @navigate="onBoardNavigate"
        />

        <FollowUpQueuePanel
            v-if="followUpQueue && followUpQueue.outstandingCount > 0"
            :snapshot="followUpQueue"
            :messages="messages"
            :branch-labels="branchLabels"
            :busy-item-id="followUpQueueBusyItemId"
            :continuing="followUpQueueContinuing"
            :error="followUpQueueError"
            @withdraw="withdrawFollowUp"
            @continue="continueFollowUpQueue"
            @navigate="onFollowUpNavigate"
        />

        <button
            v-if="showReopenPill"
            ref="reopenPillRef"
            type="button"
            data-testid="pending-approval-reopen-pill"
            class="mx-4 mb-2 flex items-center justify-between gap-3 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-sm transition hover:bg-amber-500/20 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            @click="reopenApproval"
        >
            <span class="flex min-w-0 items-center gap-2">
                <span class="shrink-0 font-medium">{{ approvalWaitingLabel }}</span>
                <span class="truncate text-muted-foreground">{{ pendingApproval?.tool }}</span>
            </span>
            <span class="shrink-0 font-medium text-primary">{{
                t("chat.pendingApprovalReopenAction")
            }}</span>
        </button>

        <ChatDispatchQueueNotice :entries="dispatchQueue" @jump="jumpToQueuedRun" />

        <ChatSteerBanner
            :mode="steerMode"
            :entry-visible="steerEntryVisible"
            :targets="steerTargets"
            :target-id="steerTargetId"
            :error="steerError"
            @update:target-id="steerTargetId = $event"
            @enter="enterSteerMode"
            @exit="exitSteerMode"
        />

        <InputArea
            ref="inputComponent"
            :session-id="sessionId"
            :is-streaming="isStreaming"
            :queue-mode="followUpQueueMode"
            :queue-notice="followUpQueueNotice"
            :queue-full="followUpQueueFull"
            :queue-paused="followUpQueue?.queueState === 'paused'"
            :queue-submitting="followUpQueueSubmitting"
            :queue-action-busy="followUpQueueBusyItemId !== null || followUpQueueContinuing"
            @send="onInputSendEvent"
            @queue="onInputQueueEvent"
            @stop="stopStreaming"
            @settings="openProviderSettings"
        />

        <ChatPanelDialogs
            :approval="pendingApproval"
            :show-approval="showApproval"
            :approval-busy="approvalSubmitting"
            :approval-error="approvalError"
            :can-classify="canClassifyApproval"
            :queue-total="sessionPendingApprovals.length"
            :draft="agentStore.approvalDrafts[pendingApproval?.requestId ?? ''] ?? ''"
            :resolved-elsewhere="
                agentStore.resolvedElsewhereRequests[pendingApproval?.requestId ?? ''] === true
            "
            :revert-show="revertPreviewSliceRef !== null"
            :revert-workspace-id="authStore.currentWorkspaceId ?? ''"
            :revert-slice-ref="revertPreviewSliceRef ?? ''"
            :revert-busy="revertBusy"
            :revert-error="revertError"
            :revert-result="revertResult"
            :provider-show="providerBindingGuide !== null"
            :provider-agent-name="providerBindingGuide?.agentName ?? null"
            :provider-detail="providerBindingGuide?.detail ?? null"
            :provider-can-auto-bind="providerBindingGuide?.canAutoBind ?? false"
            @update:draft="agentStore.setApprovalDraft(pendingApproval?.requestId ?? '', $event)"
            @approve="decideApproval"
            @reject="decideApproval"
            @dismiss="handleApprovalDismiss"
            @revert-confirm="confirmRevert"
            @revert-close="closeRevertPreview"
            @revert-retry="retryRevert"
            @revert-result-close="closeRevertResult"
            @provider-retry="providerBinding.retryProviderBindingGuide"
            @provider-close="providerBinding.closeProviderBindingGuide"
            @provider-settings="openProviderSettings"
        />
        <SSEStream
            :session-id="sessionId"
            :active="true"
            ref="streamComponent"
            @derived-state-refresh="handleDerivedStateRefresh"
        />
    </div>
</template>

<style scoped>
/* 只改 composer 槽位布局：截图与收件人组件自身不动。 */
:deep([data-testid="composer-recipient-row"] > [data-testid="to-targets-bar"]) {
    flex: 1 1 0;
}
</style>
