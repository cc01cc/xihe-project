<script setup lang="ts">
import { ref, computed, inject, watch } from "vue";
import { useT } from "@/i18n/useT";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { useWorkspaceStore } from "../../stores/workspace";
import { useAuthStore } from "../../../../stores/auth";
import {
    readActiveWorkspaceId,
    readTabWorkspaceId,
    tabWorkspaceRevisionRef,
} from "../../../../lib/workspaceContext";
import { useAgentStore } from "../../../../stores/agent";
import { useConfigStore } from "../../../../stores/config";
import { routeLocationKey } from "vue-router";
import { isWorkspaceLessRoute } from "../workspaceLess";
import { useChatStore } from "../stores/chat";
import type { AttachmentFile } from "../../../../types";
import { toast } from "vue-sonner";
import { Info, Send } from "@lucide/vue";
import { Tooltip, TooltipContent, TooltipProvider, TooltipTrigger } from "@/components/ui/tooltip";
import MotionStateIcon from "@/components/MotionStateIcon.vue";
import InputToolbar from "./InputToolbar.vue";
import RecipientRow from "./input-area/RecipientRow.vue";
import RecipientHints from "./input-area/RecipientHints.vue";
import AttachmentPreviewStrip from "./input-area/AttachmentPreviewStrip.vue";
import TriggerMenu from "./input-area/TriggerMenu.vue";
import { uploadAttachments } from "../../../../services/attachmentService";
import DelegationDialog from "./DelegationDialog.vue";
import { useDelegationPermission } from "../composables/useDelegationPermission";
import { useRecipientTargets } from "./input-area/useRecipientTargets";
import { useComposerPrefill } from "./input-area/useComposerPrefill";
import { useComposerCommands } from "./input-area/useComposerCommands";
import { useComposerAttachments } from "./input-area/useComposerAttachments";
import { useDelegationSpawn } from "./input-area/useDelegationSpawn";
import { useComposerMeta } from "./input-area/useComposerMeta";
import { composerEventArgs } from "./input-area/inputAreaEventArgs";
import { useToolbarActions } from "./input-area/useToolbarActions";
import { useTriggerMenu } from "./input-area/useTriggerMenu";
import {
    composerTriggerFor,
    sendDisabledFor,
    triggerKeyActionFor,
} from "./input-area/inputAreaEditing";
import { submitComposer } from "./input-area/inputAreaSubmit";
import { composerEditor } from "./input-area/inputAreaEditor";
import { useComposerSessionSync, useComposerStatus } from "./input-area/useComposerStatus";

import type { InputAreaEmits, InputAreaProps } from "./input-area/inputAreaContract";

const props = defineProps<InputAreaProps>();

const emit = defineEmits<InputAreaEmits>();

const t = useT();

/**
 * composer 不提供「代发身份」入口：口径固定为「人在 composer 点 TO」—— TO 同时决定受众与 run
 * 归属（第一个能作答的 AGENT 目标拥有本次提交的 run），所以「谁作答」已由 TO 回答。
 *
 * wire 能力保留：`emit("send")` 的第 3 位与 ChatPanel → SSEStream → useSSE → POST body 的
 * `asParticipantId` 通路未动（本组件恒传 undefined ⇒ 字段省略）。CP 侧仍授权并生效，历史消息的
 * speakAs 归属展示（MessageItem）也不受影响。
 */
const participantsStore = useSessionParticipantsStore();
/** 已加载的工作区树供 `@文件/目录` 候选使用（这里不发请求）。 */
const workspaceStore = useWorkspaceStore();
const authStore = useAuthStore();
const delegationAgentStore = useAgentStore();
// Capability-atom 读取（本工作区的 `SPAWN_AGENT`）—— 只决定置灰还是可点；
// spawn POST 会在服务端对同一 atom 再判一次。
const delegationPermission = useDelegationPermission(() => authStore.currentWorkspaceId ?? "");
// 委派状态机（幂等键与 202 审批重放语义）在 `input-area/useDelegationSpawn.ts`。
const {
    delegationOpen,
    delegationSubmitting,
    delegationPrincipals,
    delegationBudget,
    pendingApprovalRequestId,
    openDelegation,
    handleDelegationSubmit,
} = useDelegationSpawn({
    sessionId: () => props.sessionId,
    workspaceId: () => authStore.currentWorkspaceId,
    resolvedApprovals: () => delegationAgentStore.resolvedApprovals,
});
/** `/export` 与 `/compact` 是分支级的 —— 这里读当前选中的 branch。 */
const chatStore = useChatStore();
/** 模型与路由 chip 的来源判定（`getChatModelSource`，与发送侧同一份）。 */
const configStore = useConfigStore();
/**
 * 主体默认模型必须用已收敛的工作区身份读取。
 *
 * auth 要等 `/auth/me` 回来才切到 B；tab 与已提交路由在导航时更早写入 B。
 * 三者不一致的窗口里，拿 auth=A 做路径、请求层再按 tab/路由补 B 头，会形成
 * `GET /workspaces/A/agents` + `X-Workspace-Id: B`。这里不改请求头，而是等身份
 * 收敛后才给 config 一个值；三处读取仍复用 `lib/workspaceContext` 的唯一来源。
 */
const settledChatWorkspaceId = computed(() => {
    void tabWorkspaceRevisionRef().value;
    const authWorkspaceId = authStore.currentWorkspaceId;
    if (!authWorkspaceId) return null;
    if (authWorkspaceId !== readTabWorkspaceId()) return null;
    return authWorkspaceId === readActiveWorkspaceId() ? authWorkspaceId : null;
});
/** 无 router 的组件单测里注入结果为空 ⇒ 判定为「非独立会话」（见 workspaceLess.ts 注释）。 */
const route = inject(routeLocationKey, null);
/**
 * 独立会话下「发送」与「定向」不渲染。
 *
 * <p>理由不是能力面该不该有，而是界面上存在一个选了之后必然 400 的控件 ——
 * CP 对 workspace-less Session 的 as/to/cc/附件一律 `WORKSPACE_LESS_FEATURE_FORBIDDEN`。
 * 修法是别让用户走完三步再失败，所以入口就不给；原因由下方 `composer-workspace-less-hint`
 * 承载（可见文案，不是只在控制台 warn）。</p>
 */
const workspaceLess = computed(() => isWorkspaceLessRoute(route));

// 附件控件必须在控件层不可用：真栈上「可见但选了必失败」比不显示更糟。修法选移除入口而非
// 保留禁用 —— ImageUpload/FileUpload 是多根组件，fallthrough 的 disabled 会被丢弃（假绿风险）；
// 原因由 composer 的 workspaceLessNoTargets 文案承载。
const attachmentLocked = computed(() => workspaceLess.value);

/**
 * 发送（多选收件人）。与上面的「代发」是两件事：
 * - 候选 = 会话里未停用、有显示名的参与者，不分 AGENT / HUMAN。CP 接受人类目标：
 *   真人收到的就是「重要通知」本身、不会作答 ⇒ 结果落 202 的 `notifiedTargets[]`，
 *   run 归属仍是请求序里第一个能作答的智能体；
 * - 选中 1..N 个 ⇒ 随消息以 `toParticipantIds` 发出；
 * - 默认不选 ⇒ 消息只保存到会话、不启动 Agent 回复；不写回 Session 绑定、不落 localStorage。
 * 纯真人会话里这一栏也必须出现 —— 「只能发给智能体」不成立。
 */
// TO/CC 候选、三态载荷与普通消息提示在 `input-area/useRecipientTargets.ts`。
const currentUserId = computed(() => authStore.user?.id ?? "");
const {
    toTargetIds,
    toTargetCandidates,
    showToTargets,
    activeToTargetIds,
    activeToTargetNames,
    unsatRecipients,
    toTargetsPayload,
    onToTargetsFieldChange,
    hasMentionRecipient,
    ccIds,
    ccCandidates,
    showCcSection,
    ccBarVisible,
    expandCc,
    collapseCc,
    resetCc,
    resetTo,
    onCcFieldChange,
    syncMentionsToTargets,
    unsuppressCc,
} = useRecipientTargets({
    sessionId: () => props.sessionId,
    participants: () => participantsStore.participants,
    currentUserId,
});

useComposerSessionSync({
    sessionId: () => props.sessionId,
    settledWorkspaceId: () => settledChatWorkspaceId.value,
    resetRecipients: () => {
        resetCc();
        resetTo();
    },
    clearUnsatRecipients: () => {
        unsatRecipients.value = [];
    },
    ensureParticipants: (id) => {
        void participantsStore.ensureLoaded(id);
    },
    ensureModelSource: (sessionId, workspaceId) => {
        void configStore.ensureChatModelSource(sessionId, workspaceId);
    },
});

/**
 * The composer text belongs to the Session, not this component instance. A route transition to
 * settings unmounts InputArea; keeping the draft in ChatStore makes the return trip lossless
 * without auto-sending anything.
 */
const input = computed({
        get: () => chatStore.getDraft(props.sessionId),
        set: (value: string) => chatStore.setDraft(props.sessionId, value),
    }),
    isComposing = ref(false),
    recipientMenuOpen = ref(false);

const { noAgentRecipient, showNoRecipientHint, showQueueNotice } = useComposerStatus({
    sessionId: () => props.sessionId,
    participantsSessionId: () => participantsStore.sessionId,
    participantsLoaded: () => participantsStore.participants !== null,
    hasAgentRecipient: () => participantsStore.hasAgentRecipient,
    text: () => input.value,
    attachmentCount: () => attachments.value?.length ?? 0,
    toTargetIds: () => activeToTargetIds.value,
    ccIds: () => ccIds.value,
    hasMentionRecipient,
    queueMode: () => Boolean(props.queueMode),
});

// 附件草稿状态与 preview URL 生命周期在 `input-area/useComposerAttachments.ts`。
const {
    attachments,
    attachmentErrors,
    addAttachment,
    addAttachmentBlob,
    removeAttachment,
    handleTranscript,
    attachmentObjectUrl,
    revokeAllAttachmentUrls,
} = useComposerAttachments({ input });

/**
 * 草稿代次。
 *
 * <p>幂等键的语义是「同一份未改动草稿的上一次尝试」；只比内容不够 —— 用户「改稿 → 改回原样」
 * 后内容与旧稿相同，但那已经是新动作（若首请求其实已落地，复用键会被 CP 判成重放，
 * 这条新消息就静默消失了）。代次只增不减，任何内容变化（含清空、程序化预填）都会 +1，
 * 所以「改回原样」也会得到新代次。</p>
 */
const draftRevision = ref(0);
watch(input, () => {
    draftRevision.value += 1;
});

// @Agent 草稿变化时进入 TO；人类 @ 仍进 CC。
watch(input, syncMentionsToTargets);
let uploadedByFile = new WeakMap<File, Map<string, AttachmentFile>>();

/**
 * `/` 命令与 `@` 提及共用同一个输入触发器模型 —— 同一份候选渲染、
 * 同一套键盘（↑↓ / Enter / Tab / Esc）、同一套 aria。两套实现必然漂移，故不各写一份。
 */
// 触发器菜单（/ 命令与 @ 提及）的状态与派生在 `input-area/useTriggerMenu.ts`。
const {
    TRIGGER_MENU_ID,
    triggerKind,
    triggerFilter,
    triggerIndex,
    mentionAnchor,
    showHelpPanel,
    textareaRef,
    isUploading,
    slashCommands,
    menuGroups,
    menuOpen,
    activeItemId,
    activeItems,
    findMentionAnchor,
} = useTriggerMenu({
    sessionId: () => props.sessionId,
    participants: computed(() => participantsStore.participants),
    fileTree: computed(() => workspaceStore.fileTree),
});

const sendDisabled = computed(() =>
    // `participants === null` 仍是「名册未加载」，不当成空，避免打开会话瞬间误禁用。
    sendDisabledFor({
        noAgentRecipient: noAgentRecipient.value,
        queueMode: Boolean(props.queueMode),
        text: input.value,
        attachmentCount: attachments.value.length,
        queueFull: Boolean(props.queueFull),
        queueSubmitting: Boolean(props.queueSubmitting),
        queueActionBusy: Boolean(props.queueActionBusy),
    }),
);

/**
 * 模型 chip 与会话级来源说明在 `ComposerModelChip.vue`。
 */

/** 图内跳转交给宿主页：路径构造在 `settingsIa.settingsDomainPath`，composer 不自己拼路由。 */
function openModelSettings(): void {
    emit("settings");
}

// 元信息行的派生数据在 `input-area/useComposerMeta.ts`。
const { composerMetaItems, hasComposerMeta } = useComposerMeta(chatStore, () => props.sessionId);

// 工具条动作表在 `input-area/useToolbarActions.ts`。
const toolbarActions = useToolbarActions({
    sessionId: props.sessionId,
    isStreaming: () => props.isStreaming,
    queueMode: () => props.queueMode,
    attachmentLocked,
    sendDisabled,
    noAgentRecipient,
    activeToTargetNames,
    activeToTargetIds,
    delegationCanDelegate: delegationPermission.canDelegate,
    delegationReason: delegationPermission.reason,
    openDelegation: () => void openDelegation(),
    openModelSettings,
    stopInput,
    handleSend: () => void handleSend(),
    addAttachment,
    addAttachmentBlob,
    handleTranscript,
    t,
});

async function handleSend() {
    await submitComposer({
        text: input.value,
        sessionId: props.sessionId,
        queueMode: Boolean(props.queueMode),
        queueSubmitting: Boolean(props.queueSubmitting),
        queueActionBusy: Boolean(props.queueActionBusy),
        slashCommands: slashCommands.value,
        executeSlash: (command) => executeSlash(command),
        sendDisabled: sendDisabled.value,
        isUploading: isUploading.value,
        setUploading: (value) => {
            isUploading.value = value;
        },
        attachments: attachments.value,
        uploadedByFile,
        resetAttachmentErrors: () => {
            attachmentErrors.value = {};
            return attachmentErrors.value;
        },
        uploadAttachments,
        notifyError: (message) => toast.error(message),
        ccIds: ccIds.value,
        toTargets: toTargetsPayload.value,
        draftRevision: draftRevision.value,
        emitSend: (payload) => emit("send", ...composerEventArgs(payload)),
        emitQueue: (payload) => emit("queue", ...composerEventArgs(payload)),
    });
}

function stopInput() {
    emit("stop");
}

function closeTriggerMenu(): void {
    triggerKind.value = null;
    triggerFilter.value = "";
    triggerIndex.value = 0;
    mentionAnchor.value = -1;
}

const { clearDraft, insertMention, setDraft, recoverForRecipients, insertMentionToken } =
    composerEditor({
        input,
        textarea: textareaRef,
        mentionAnchor,
        closeTriggerMenu,
        revokeAllAttachmentUrls,
        clearAttachments: () => {
            attachments.value = [];
        },
        resetUploadedByFile: () => {
            uploadedByFile = new WeakMap<File, Map<string, AttachmentFile>>();
        },
        resetAttachmentErrors: () => {
            attachmentErrors.value = {};
        },
        resetCc,
    });

// 斜杠命令分派与 `/export` / `/compact` 在 `input-area/useComposerCommands.ts`。
const { executeSlash } = useComposerCommands({
    sessionId: () => props.sessionId,
    input,
    showHelpPanel,
    closeTriggerMenu,
    clearDraft,
});

/**
 * Insert `@displayName ` at the trigger anchor.
 *
 * The trailing space is a **wire contract**, not cosmetics: `MentionParser` requires a whitespace
 * (or end-of-text) boundary after the name, otherwise the token stays literal and the participant
 * is never woken. Same format as the members-panel `insertMention` click path.
 */
function selectActiveItem(): void {
    const item = activeItems.value[triggerIndex.value];
    if (!item) return;
    if (triggerKind.value === "slash") {
        const command = slashCommands.value.find((cmd) => cmd.key === item.label);
        if (command) void executeSlash(command);
        return;
    }
    insertMentionToken(item.label.slice(1));
}

function pickItem(index: number): void {
    triggerIndex.value = index;
    selectActiveItem();
}

function handleKeydown(e: KeyboardEvent) {
    // IME composition owns Enter/arrow keys — never steal them or an IME confirm fires a command.
    if (isComposing.value) return;

    if (menuOpen.value) {
        const action = triggerKeyActionFor({
            key: e.key,
            count: activeItems.value.length,
            index: triggerIndex.value,
        });
        if (action.type === "index") {
            e.preventDefault();
            triggerIndex.value = action.index;
            return;
        }
        if (action.type === "select") {
            e.preventDefault();
            selectActiveItem();
            return;
        }
        if (action.type === "close") {
            e.preventDefault();
            closeTriggerMenu();
            return;
        }
    }

    if (e.key === "Escape" && showHelpPanel.value) {
        e.preventDefault();
        showHelpPanel.value = false;
        return;
    }

    if (e.key === "Enter" && !e.shiftKey && !isComposing.value) {
        e.preventDefault();
        if (props.queueMode) {
            handleSend();
        } else if (props.isStreaming) {
            stopInput();
        } else {
            handleSend();
        }
    }
}

function handleInput() {
    if (isComposing.value) return;
    showHelpPanel.value = false;
    const element = textareaRef.value;
    const caret = element?.selectionStart ?? input.value.length;
    const trigger = composerTriggerFor({
        value: input.value,
        caret,
        findAnchor: findMentionAnchor,
    });
    if (trigger.kind === "mention") {
        triggerKind.value = "mention";
        mentionAnchor.value = trigger.anchor;
        triggerFilter.value = trigger.filter;
        triggerIndex.value = 0;
        return;
    }
    if (trigger.kind === "slash") {
        triggerKind.value = "slash";
        triggerFilter.value = trigger.filter;
        mentionAnchor.value = -1;
        triggerIndex.value = 0;
        return;
    }
    closeTriggerMenu();
}

// 深链预填（四态 + 全有或全无）在 `input-area/useComposerPrefill.ts`。
const { prefillDraft } = useComposerPrefill({
    input,
    toTargetIds,
    toTargetCandidates,
    ccIds,
    ccCandidates,
    unsatRecipients,
    participants: () => participantsStore.participants,
    unsuppressCc,
});

/** 名册是否已加载，作为深链重试信号；不用 `Boolean(participants)` 代替 ready。 */
const recipientsReady = computed(() => participantsStore.participants !== null);

defineExpose({
    clearDraft,
    insertMention,
    setDraft,
    prefillDraft,
    recipientsReady,
    recoverForRecipients,
});
</script>

<template>
    <!-- 给 composer 一个稳定锚点，供焦点与 Tab 顺序判据使用（不靠 class 猜）。 -->
    <!--
        composer 是常驻底栏，不得参与 flex 收缩。它是 `ChatPanel` 列里的 flex item，默认
        `flex-shrink:1`：消息列内容很长时收缩按 basis 比例分摊，composer 会被压到内容高度以下，
        工具栏与发送区溢出后被 ChatPanel 的 overflow 裁掉。`shrink-0` 让收缩只落在带
        `min-h-0` 的消息滚动区。safe-area 变量一律带 `0px` 兜底：变量未定义时 calc 非法会让
        整条 padding 失效。
    -->
    <div
        class="relative z-10 flex min-w-0 shrink-0 flex-col border-t bg-background pt-1.5 pb-[calc(var(--mobile-safe-area-inset-bottom,0px)+0.375rem)]"
        data-testid="chat-composer"
    >
        <!-- 列宽 token 挂在带内边距的这一层上（px-4 从 root 移到这里）。
             这样它的 offsetWidth 与消息列、面板同为 min(父宽, --chat-column-max)，四处差 ≤1px；
             内容净宽仍是列宽减 32。
             行间距取 2px、根上下内距取 6px：composer 是常驻占位块，每 1px 都直接从消息视口里扣，
             而列间距只承担「两栏不要粘成一块」这一件事。 -->
        <div
            class="mx-auto max-h-[min(18rem,50vh)] w-full max-w-(--chat-column-max) space-y-0.5 overscroll-contain px-4"
            :class="menuOpen || recipientMenuOpen ? 'overflow-visible' : 'overflow-y-auto'"
            data-testid="chat-composer-controls"
        >
            <!-- 独立会话没有发送与抄送栏，需在此给出原因。 -->
            <p
                v-if="workspaceLess"
                class="px-2 text-xs text-muted-foreground"
                data-testid="composer-workspace-less-hint"
            >
                {{ t("chat.input.workspaceLessNoTargets") }}
            </p>
            <div
                class="composer-surface relative rounded-xl border border-border bg-muted/30 transition-[box-shadow,border-color] has-[:is(input,textarea):focus-visible]:ring-2 has-[:is(input,textarea):focus-visible]:ring-ring/50 has-[:is(input,textarea):focus-visible]:border-ring"
                data-testid="composer-surface"
            >
                <RecipientRow
                    class="px-3 pt-2 pb-1"
                    :no-agent-recipient="noAgentRecipient"
                    :show-to-targets="showToTargets"
                    :to-target-ids="toTargetIds"
                    :to-target-candidates="toTargetCandidates"
                    :show-cc-section="showCcSection"
                    :cc-bar-visible="ccBarVisible"
                    :cc-ids="ccIds"
                    :cc-candidates="ccCandidates"
                    @to-change="onToTargetsFieldChange"
                    @cc-change="onCcFieldChange"
                    @expand-cc="expandCc"
                    @collapse-cc="collapseCc"
                    @menu-open-change="recipientMenuOpen = $event"
                />
                <!--
                「发送」= @ 重要通知，「抄送」= 普通通知；两条说明锚在各自栏标签的 tooltip 上，
                不另起说明行。testid 用 composer- 前缀，避开 RecipientField 的 `${testid}-hint`。
            -->
                <!-- 接收人提示在 `input-area/RecipientHints.vue`。 -->
                <RecipientHints
                    :show-no-recipient-hint="showNoRecipientHint"
                    :unsat-recipients="unsatRecipients"
                    @dismiss-unsat="unsatRecipients = []"
                />
                <!-- 抄送说明同样收进 cc 栏标签后的 tooltip。 -->
                <p
                    v-if="showQueueNotice"
                    class="px-2 text-xs text-muted-foreground"
                    role="status"
                    data-testid="follow-up-composer-notice"
                >
                    {{
                        props.queueNotice === "full" || queueFull
                            ? t("chat.followUpFullNotice")
                            : props.queueNotice === "paused" || queuePaused
                              ? t("chat.followUpPausedNotice")
                              : props.queueNotice === "queued"
                                ? t("chat.followUpQueuedNotice")
                                : t("chat.followUpComposerNotice")
                    }}
                </p>
                <!-- 附件预览条在 `input-area/AttachmentPreviewStrip.vue`。 -->
                <AttachmentPreviewStrip
                    :attachments="attachments"
                    :attachment-errors="attachmentErrors"
                    :object-url="attachmentObjectUrl"
                    @retry="handleSend"
                    @remove="removeAttachment"
                />

                <!-- help panel 与统一 listbox 在 `input-area/TriggerMenu.vue`。 -->
                <TriggerMenu
                    :menu-id="TRIGGER_MENU_ID"
                    :menu-open="menuOpen"
                    :menu-groups="menuGroups"
                    :trigger-kind="triggerKind"
                    :trigger-index="triggerIndex"
                    :show-help-panel="showHelpPanel"
                    :slash-commands="slashCommands"
                    @pick="pickItem"
                >
                    <DelegationDialog
                        v-model:open="delegationOpen"
                        :session-id="sessionId"
                        :principals="delegationPrincipals"
                        :budget="delegationBudget"
                        :submitting="delegationSubmitting"
                        :approval-pending="pendingApprovalRequestId !== null"
                        @submit="handleDelegationSubmit"
                    />
                </TriggerMenu>

                <!-- 正文区不再单独包边框；它与 TO/CC 共用外层 composer-surface 的唯一焦点环。 -->
                <div class="px-3 pt-0.5 pb-1.5">
                    <!--
                        不在 textarea 上声明 `aria-expanded`：它不在 textbox 的受支持状态里
                        （axe `aria-allowed-attr` / WCAG 4.1.2 红）。候选面打开由
                        aria-autocomplete + aria-activedescendant 指向 listbox 选项表达，
                        aria-controls 只在候选面存在时给出。
                    -->
                    <textarea
                        ref="textareaRef"
                        v-model="input"
                        data-testid="chat-input"
                        :aria-label="
                            queueMode ? t('chat.followUpPlaceholder') : t('chat.placeholder')
                        "
                        :aria-describedby="noAgentRecipient ? 'composer-no-agent' : undefined"
                        class="block w-full min-h-[40px] max-h-[240px] rounded-none bg-transparent px-1 py-0.5 text-sm leading-relaxed field-sizing-content resize-none placeholder:text-xs placeholder:text-muted-foreground/70 focus:outline-none focus-visible:outline-none"
                        :placeholder="
                            queueMode ? t('chat.followUpPlaceholder') : t('chat.placeholder')
                        "
                        rows="1"
                        :style="{ fieldSizing: 'content' }"
                        :aria-controls="menuOpen ? TRIGGER_MENU_ID : undefined"
                        :aria-activedescendant="menuOpen && activeItemId ? activeItemId : undefined"
                        :aria-autocomplete="menuOpen ? 'list' : undefined"
                        @compositionstart="isComposing = true"
                        @compositionend="isComposing = false"
                        @keydown="handleKeydown"
                        @input="handleInput"
                    />
                    <div class="flex min-w-0 items-center gap-2">
                        <InputToolbar :actions="toolbarActions" />
                        <TooltipProvider>
                            <Tooltip>
                                <TooltipTrigger as-child>
                                    <button
                                        type="button"
                                        data-testid="composer-keyboard-help-trigger"
                                        :aria-label="t('chat.keyboardHelp')"
                                        class="hidden size-6 shrink-0 items-center justify-center rounded-sm text-muted-foreground/70 transition-colors hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring/50 focus-visible:outline-none sm:inline-flex"
                                    >
                                        <Info class="size-3" aria-hidden="true" />
                                    </button>
                                </TooltipTrigger>
                                <TooltipContent side="top">{{
                                    t("chat.keyboardHelp")
                                }}</TooltipContent>
                            </Tooltip>
                        </TooltipProvider>
                        <MotionStateIcon
                            v-if="isUploading"
                            data-testid="attachment-uploading-indicator"
                            state="running"
                            size="size-4"
                            class="shrink-0 text-muted-foreground"
                        />
                        <button
                            v-if="queueMode"
                            type="button"
                            data-testid="chat-queue-button"
                            :aria-label="t('chat.followUpEnqueue')"
                            :aria-describedby="noAgentRecipient ? 'composer-no-agent' : undefined"
                            :title="noAgentRecipient ? t('chat.input.noAgentSendHint') : undefined"
                            :disabled="
                                sendDisabled || isUploading || queueSubmitting || queueActionBusy
                            "
                            class="inline-flex min-h-11 shrink-0 items-center justify-center gap-2 rounded-lg px-3 text-xs font-medium transition-colors disabled:cursor-not-allowed disabled:opacity-50"
                            :class="
                                queuePaused
                                    ? 'border border-border bg-background text-foreground hover:bg-accent'
                                    : 'bg-primary text-primary-foreground hover:opacity-90'
                            "
                            @click="handleSend"
                        >
                            <MotionStateIcon v-if="queueSubmitting" state="running" />
                            <Send v-else class="size-3.5" />
                            <span>{{
                                queueSubmitting
                                    ? t("chat.followUpEnqueuing")
                                    : t("chat.followUpEnqueue")
                            }}</span>
                        </button>
                        <!--
                        元信息行（轮·步·tok/s ｜ token 用量 ｜ 缓存命中）收在工具条这一行右端：
                        工具条只放按钮，右端本来就空着，元信息与按钮同处一水平线不额外抢注意力。

                        有值才渲染：四项全空时整行不出现（恒显「—」会被读成假读数）。今天有源的
                        只有 token 用量，所以没有 usage 的会话根本看不到这一行；轮/步/tok-s/缓存
                        命中的格式化路径与 i18n key 都留着，接上数据源即显示。

                        抗抖动：min-h-4 + leading-4 + tabular-nums —— 数字变化只改字形不改行高，
                        判据是「连续三次 token 变化 composer 高度差 0」。注意 `ComposerMeta.spec.ts`
                        钉着 min-h-4 / flex / flex-wrap / leading-4 / tabular-nums 五条 class，别顺手删。
                    -->
                        <div
                            v-if="hasComposerMeta"
                            class="ml-auto flex min-h-4 min-w-0 flex-wrap items-center justify-end gap-x-3 px-1 text-[11px] leading-4 tabular-nums text-muted-foreground/80"
                            data-testid="composer-meta"
                        >
                            <span
                                v-for="item in composerMetaItems"
                                :key="item.key"
                                :data-testid="item.testid"
                                >{{ item.text }}</span
                            >
                        </div>
                    </div>
                </div>
            </div>
        </div>
    </div>
</template>
