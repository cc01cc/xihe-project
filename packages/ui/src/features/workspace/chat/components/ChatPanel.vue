<script setup lang="ts">
import { computed, inject, nextTick, onBeforeUnmount, ref, unref, watch } from "vue";
import { routeLocationKey } from "vue-router";
import { useI18n } from "vue-i18n";
import { useAgentStore } from "../../../../stores/agent";
import { useAuthStore } from "../../../../stores/auth";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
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
import { useSessionBranches } from "../composables/useSessionBranches";
import { revealPromptsForCollapsedRuns, useChatMessages } from "../composables/useChatMessages";
import { useChatDerivedState } from "../composables/useChatDerivedState";
import { useChatFollowUpQueue } from "../composables/useChatFollowUpQueue";
import { useChatApprovals } from "../composables/useChatApprovals";
import { useChatSteer } from "../composables/useChatSteer";
import { useChatSend } from "../composables/useChatSend";
import { useChatProviderBinding } from "../composables/useChatProviderBinding";
import { useChatTeamBoard } from "../composables/useChatTeamBoard";
import { useChatRunRecovery } from "../composables/useChatRunRecovery";
import { useChatRevert } from "../composables/useChatRevert";
import { useChatCompose } from "../composables/useChatCompose";

/**
 * ChatPanel 编排层（task-1098 tranche2）：逻辑按域拆到 `../composables/*`，
 * 运行期状态带拆到 `ChatRunStatusBanners` 等子组件；spec 的 emit 契约、testid 与 DOM 层级保持不变。
 */
const props = withDefaults(
    defineProps<{
        sessionId: string;
        toolMode?: "none" | "workspace";
        /** PLAN-0626 M2: mobile keeps the in-place settings expansion (no dock there). */
        isMobile?: boolean;
        /** Automatic members-panel focus is desktop-only; mobile keeps it as an explicit action. */
        autoFocusMembers?: boolean;
    }>(),
    {
        toolMode: "none",
        isMobile: false,
        autoFocusMembers: true,
    },
);

const emit = defineEmits<{
    /** D-1907 rev10（task-129）：the chat summary row opens the session-config container tab. */
    "open-context-panel": [];
    /** task-1528：no-agent empty state opens the members panel so an agent can be added. */
    "open-members-panel": [];
}>();

const { t } = useI18n();
const route = inject(routeLocationKey, null);
const chatStore = useChatStore();
const agentStore = useAgentStore();
const authStore = useAuthStore();
const participantsStore = useSessionParticipantsStore();

/**
 * task-1528 / task-1796：欢迎语与接收人提示共用「是否有可用 Agent」这一条判定；
 * 没有可用 Agent 时渲染「还没有智能体」空态，不再同时暗示会话可正常收发。
 * 名册尚未加载（或属于上一个会话）时保留既有欢迎语，避免正常会话首帧闪出「还没有智能体」。
 */
const hasAgentRecipient = computed(() =>
    participantsStore.sessionId === props.sessionId && participantsStore.participants !== null
        ? participantsStore.hasAgentRecipient
        : true,
);

/** Welcome copy may only promise replies when this session really has a PRIMARY agent. */
const hasDefaultTo = computed(() =>
    participantsStore.sessionId === props.sessionId && participantsStore.participants !== null
        ? participantsStore.hasDefaultToAgent
        : true,
);

/**
 * task-1687: a zero-agent session has exactly one useful first stop — the members panel.
 * Focus it once per session, after the roster has actually loaded (so the normal welcome
 * frame never flashes "no agent" while the request is still in flight). A config tab the
 * user already opened is left untouched; this signal only asks for `members`.
 */
const zeroAgentFocusHandled = new Set<string>();
watch(
    [
        () => props.sessionId,
        () => props.autoFocusMembers,
        () => participantsStore.sessionId,
        () => participantsStore.participants,
        hasAgentRecipient,
    ],
    ([sessionId, autoFocusMembers, rosterSessionId, participants, hasDefault]) => {
        if (!sessionId || rosterSessionId !== sessionId || participants === null) return;
        if (hasDefault || !autoFocusMembers || zeroAgentFocusHandled.has(sessionId)) return;
        zeroAgentFocusHandled.add(sessionId);
        // The parent workbench ref is only populated after mount; defer the signal so
        // the first-frame path can actually focus `members` instead of dropping it.
        void nextTick(() => emit("open-members-panel"));
    },
    { immediate: true, flush: "post" },
);

const suggestions = computed(() =>
    props.toolMode === "workspace"
        ? [
              t("chat.suggest.listFiles"),
              t("chat.suggest.openReadme"),
              t("chat.suggest.explainSelection"),
              t("chat.suggest.workspaceEnv"),
          ]
        : [
              t("chat.suggest.weather"),
              t("chat.suggest.writeEmail"),
              t("chat.suggest.explainConcept"),
              t("chat.suggest.summarizeCode"),
          ],
);

const isStreaming = computed(() => chatStore.isStreaming(props.sessionId));
const { selectedBranchId, branchOptions, branchLabels, mainBranchId } = useSessionBranches(
    () => props.sessionId,
);

const guidancePanelRef = ref<InstanceType<typeof GuidancePanel> | null>(null);
const streamComponent = ref<InstanceType<typeof SSEStream> | null>(null);
const inputComponent = ref<InstanceType<typeof InputArea> | null>(null);
/**
 * task-1956: the session stream state is exposed by the single `SSEStream` instance.
 * Before that child mounts there is no banner; never create a second SSE owner here.
 */
const sessionStreamState = computed(() =>
    unref(streamComponent.value?.connectionState ?? "connected"),
);
const sessionStreamDetail = computed(() => unref(streamComponent.value?.connectionError ?? null));

let sendApi: ReturnType<typeof useChatSend> | null = null;
const providerBinding = useChatProviderBinding({
    sessionId: () => props.sessionId,
    inputComponent,
    send: (...args) => sendApi?.handleSend(...args) ?? Promise.resolve(),
});
const { providerBindingGuide, openProviderSettings } = providerBinding;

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
    toolMode: () => props.toolMode,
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
    toolMode: () => props.toolMode,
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
 * task-1813: keep the prompt visible when its run collapses to the header. The
 * projection reads the same run summaries that drive MessageList's default collapse.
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

function recoverRecipients(content: string): void {
    inputComponent.value?.recoverForRecipients(content);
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
watch(
    [currentRunId, () => props.sessionId],
    ([runId]) => {
        if (runId) lastRunId.value = runId;
    },
    { immediate: true },
);

let previousSessionId: string | null = null;
watch(
    () => props.sessionId,
    (sessionId) => {
        messagesApi.resetPaging();
        derivedApi.resetDerivedState();
        followUpApi.resetFollowUpQueue();
        approvalsApi.resetApprovals();
        sendApi?.resetSend();
        if (previousSessionId && previousSessionId !== sessionId) {
            stopRunCatchup(previousSessionId);
            sessionRuns.value = [];
            chatStore.detachLiveSession(previousSessionId);
            lastRunId.value = undefined;
        }
        previousSessionId = sessionId;
        if (sessionId) {
            void loadSessionMessages(sessionId);
            void derivedApi.refreshDerivedState(sessionId);
            void refreshFollowUpQueue(sessionId);
            catchUpInFlightRunProjection(sessionId);
        }
    },
    { immediate: true },
);

onBeforeUnmount(() => stopAllCatchups());

watch(selectedBranchId, (branchId, previousBranchId) => {
    if (branchId && branchId !== previousBranchId && props.sessionId) {
        // task-158：首屏自己解析出来的分支变化交给那次请求，不再发第二条同参数请求。
        if (messagesApi.isBranchesResolving(props.sessionId)) return;
        if (messagesApi.isMessageLoadInFlight(props.sessionId, branchId)) return;
        if (messagesApi.isMessageHistoryCurrent(props.sessionId, branchId)) return;
        void loadSessionMessages(props.sessionId);
    }
});

watch(isStreaming, (streaming, previous) => {
    if (streaming !== previous && props.sessionId) {
        if (previous && !streaming) {
            void loadSessionMessages(props.sessionId);
            if (!derivedApi.hasRunCatchup(props.sessionId)) {
                void refreshSessionRuns(props.sessionId);
            }
            guidancePanelRef.value?.refetch();
        }
        void refreshFollowUpQueue(props.sessionId);
    }
});
</script>

<template>
    <!--
        task-1890：列高只由父级决定（`h-full` + `max-h-full`），消息区是唯一可收缩项
        （MessageList/ChatEmptyState 自带 `flex-1 min-h-0`），composer 用 `shrink-0` 自保。
    -->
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
            :target="failedSendTarget"
            @retry="retryFailedSend"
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
            @retry="handleRetry"
            @branch="handleCreateBranch"
            @revert="openRevertPreview"
            @open-session="onFollowUpNavigate"
            @recover-recipients="recoverRecipients"
        />
        <ChatEmptyState
            v-else
            :suggestions="suggestions"
            :has-agent-recipient="hasAgentRecipient"
            :has-default-to="hasDefaultTo"
            @send="handleSend"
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
            @send="onInputSend"
            @queue="handleFollowUpQueue"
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
            :tool-mode="toolMode"
            :active="true"
            ref="streamComponent"
            @derived-state-refresh="handleDerivedStateRefresh"
        />
    </div>
</template>

<style scoped>
/*
 * task-1796: the composer's attachment and recipient surfaces are dense at narrow widths.
 * Keep the visual primitives untouched (they are owned by other components) and constrain
 * the slots from the composition root: filenames truncate instead of widening the strip,
 * and the TO/CC row lets the left field absorb pressure first.
 *
 * DOM seams are the stable testids already used by the composer specs. This is a layout
 * repair only; no new state or second styling system.
 *
 * task-1814: the attachment slot owns its own truncation and the recipient row stacks
 * below `sm`. Composition-level `overflow-x: clip` / `45%` caps were the cause of the
 * clipped CC column, not a protection; only the desktop row keeps a width cap.
 */
:deep([data-testid="composer-recipient-row"] > [data-testid="to-targets-bar"]) {
    flex: 1 1 0;
}
</style>
