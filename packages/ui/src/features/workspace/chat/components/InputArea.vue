<script setup lang="ts">
import { ref, computed, inject, nextTick, watch } from "vue";
import { useI18n } from "vue-i18n";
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
import { useToolbarActions } from "./input-area/useToolbarActions";
import { useTriggerMenu } from "./input-area/useTriggerMenu";

const props = defineProps<{
    sessionId: string;
    isStreaming?: boolean;
    queueMode?: boolean;
    /** B1-04: why queue mode is on — a live turn, a paused queue, or only queued items. */
    queueNotice?: "running" | "paused" | "queued" | "full" | null;
    queueFull?: boolean;
    queuePaused?: boolean;
    queueSubmitting?: boolean;
    queueActionBusy?: boolean;
}>();

const emit = defineEmits<{
    send: [
        content: string,
        attachments?: AttachmentFile[],
        asParticipantId?: string,
        cc?: string[],
        toParticipantIds?: string[],
        /** task-129：草稿代次（内容一变就 +1，含清空）——幂等键槽据此判断「这是不是同一份稿」。 */
        draftRevision?: number,
    ];
    queue: [
        content: string,
        attachments?: AttachmentFile[],
        asParticipantId?: string,
        cc?: string[],
        toParticipantIds?: string[],
        /** task-129：草稿代次，见 send 的同名字段。 */
        draftRevision?: number,
    ];
    stop: [];
    /**
     * task-133（DSD-1507 ④）：模型 chip 成了可点入口 —— 未绑定去绑定连接、已绑定去核对当前路由。
     * 落点不由本组件拼路由：`settingsIa.settingsDomainPath("user", "model-config")` 是唯一稳妥的
     * 构造方式，宿主页（ChatPanel 的 openProviderSettings）已经用过它一次。
     */
    settings: [];
}>();

const { t } = useI18n();

/**
 * **task-55（D-1882③）：composer 的「代发身份」入口已移除 —— 本文件不再渲染它，也不再发
 * `asParticipantId`。** 口径固定为「人在 composer 点 TO」：TO 同时决定受众与 run 归属
 * （第一个 AGENT 目标拥有本提交 run，见 ChatController 的 TO 派生层），所以「谁作答」已由 TO 回答；
 * 「以别人的账号发言」是另一件事，产品上不再给 composer 控件。
 *
 * - **wire 能力保留**：`emit("send")` 的第 3 位与 ChatPanel → SSEStream → useSSE → POST body 的
 *   `asParticipantId` 通路一律未动（恒为 undefined ⇒ 字段省略）。CP 侧仍授权并生效，旧客户端照发
 *   不报错（BL-444 窗口），历史消息的 speakAs 归属展示（MessageItem）也照旧。
 * - **恢复成本 = 一个 v-if**：把下面被删的 `RecipientField` 区块与 `showSpeakAs` / `speakAsOptions`
 *   / `speakAsId` / `activeSpeakAsId` / `effectiveSpeakAsId` / `onSpeakAsFieldChange` / 默认值 watch
 *   一并恢复即可（原文在 task-55 的父提交上）；但那是**契约决定**，须先按 D-1882③ 重新裁定，
 *   不许当作排版修复顺手做。
 * - 曾经的语义（PLAN-0623 D23-27 → PLAN-0630 M5b D30-14 → 2026-11-04 改「输入 + 候选浮层」）：
 *   入口由 `capabilities.speakAs` 决定显不显示、候选 = `speakAsCandidates`、默认 = PRIMARY 行，
 *   选定值只随本条消息发出 —— 留在此处供审计追溯，不是待办。
 */
const participantsStore = useSessionParticipantsStore();
/** PLAN-0635 M2: already-loaded workspace tree feeds `@文件/目录` candidates (no request here). */
const workspaceStore = useWorkspaceStore();
const authStore = useAuthStore();
const delegationAgentStore = useAgentStore();
// PLAN-0655 T1.2: capability-atom read (SPAWN_AGENT in this workspace) — grey vs. clickable only;
// the spawn POST re-evaluates the same atom server-side.
const delegationPermission = useDelegationPermission(() => authStore.currentWorkspaceId ?? "");
// task-1584：委派状态机搬到 `input-area/useDelegationSpawn.ts`（幂等键与 202 审批重放语义原样搬迁）。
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
/** PLAN-0635 M3: `/export` and `/compact` are branch-scoped — read the selected branch here. */
const chatStore = useChatStore();
/** task-135 / task-140：模型·路由 chip 的来源判定（`getChatModelSource`，与发送侧同一份）。 */
const configStore = useConfigStore();
/**
 * task-1812：主体默认模型必须用**已收口**的工作区身份读取。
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
 * task-547 F-A（D-1409 判据⑤）：独立会话下「发送」与「定向」**不渲染**。
 *
 * <p>理由不是"能力面该不该有"，而是**界面上存在一个选了之后必然 400 的控件** ——
 * CP 对 workspace-less Session 的 as/to/cc/附件一律 `WORKSPACE_LESS_FEATURE_FORBIDDEN`。
 * 修法是「别让用户走完三步再失败」，所以入口就不给；能说出原因的一句提示见下方
 * `composer-workspace-less-hint`（可见文案，不是只在控制台 warn）。</p>
 */
const workspaceLess = computed(() => isWorkspaceLessRoute(route));

// task-555：附件控件必须在**控件层**不可用（真栈实测「可见可选但必失败」）。修法选移除入口而非
// 保留禁用——ImageUpload/FileUpload 是多根组件，fallthrough 的 disabled 会被丢弃（假绿风险）；
// 原因由 composer 的 workspaceLessNoTargets 文案承载，读数见 drivers/p96-fa-555.mjs。
const attachmentLocked = computed(() => workspaceLess.value);

/**
 * PLAN-0665 M2（Q3，D4）+ task-88：**发送（多选收件人）**。与上面的「代发」是两件事：
 * - 候选 = 会话里未停用、有显示名的参与者，**不分 AGENT / HUMAN**。task-65 起 CP 接受人类目标：
 *   真人收到的就是「重要通知」本身、不会作答 ⇒ 结果落 202 的 `notifiedTargets[]`，
 *   run 归属仍是请求序里第一个能作答的智能体（task-87）；
 * - 选中 1..N 个 ⇒ 随消息以 `toParticipantIds` 发出；
 * - 默认不选 ⇒ 消息只保存到会话、不启动 Agent 回复；不写回 Session 绑定、不落 localStorage。
 * 纯真人会话里这一栏也必须出现（task-88 判据 1）——「只能发给智能体」是旧口径，已废弃。
 */
// task-1584：TO/CC 候选、三态载荷与普通消息提示搬到 `input-area/useRecipientTargets.ts`。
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
    onCcFieldChange,
    syncMentionsToCc,
    unsuppressCc,
} = useRecipientTargets({
    sessionId: () => props.sessionId,
    participants: () => participantsStore.participants,
    currentUserId,
});

// task-1528：名册恒含人类 owner，「有没有参与者」不再等价于「能不能发送」。
// 没有未停用的 AGENT 行 = 没有能作答的收件人；`participants === null` 是未加载，不当成空。
const noAgentRecipient = computed(
    () =>
        participantsStore.sessionId === props.sessionId &&
        participantsStore.participants !== null &&
        !participantsStore.hasAgentRecipient,
);

watch(
    () => props.sessionId,
    (id) => {
        // to/cc 是草稿级纯前端状态：换会话即重置，绝不跨会话残留。
        resetCc();
        // task-126 F3：深链「不可满足」提示同理 —— 它是给**这次**深链的读者看的，换会话即失效。
        unsatRecipients.value = [];
        void participantsStore.ensureLoaded(id ?? null);
        // task-140：来源判定要"名册 + 工作区主体默认"两块数据；名册上面已经在拉，
        // 这里幂等补齐后面那一块（失败只记日志 ⇒ 回落 profile，不阻塞输入）。
        if (id && settledChatWorkspaceId.value) {
            void configStore.ensureChatModelSource(id, settledChatWorkspaceId.value);
        }
    },
    { immediate: true },
);

// 工作区切换后主体默认模型会变；只有 auth、tab 与已提交路由收敛到同一个 id 才读取。
watch(settledChatWorkspaceId, (workspaceId) => {
    if (!workspaceId || !props.sessionId) return;
    void configStore.ensureChatModelSource(props.sessionId, workspaceId ?? null);
});

const input = ref(""),
    isComposing = ref(false);

/**
 * A message with no TO/CC/mention is a valid plain conversation message. Explain the
 * consequence while a draft exists, and keep a recoverable receipt after sending. It must not
 * sit permanently under an empty composer: that read as a warning and pushed the actual input
 * down before the user had done anything.
 */
const hasDraft = computed(
    () => input.value.trim().length > 0 || Boolean(attachments.value?.length),
);
const hasNoRecipientTarget = computed(
    () =>
        activeToTargetIds.value.length === 0 &&
        ccIds.value.length === 0 &&
        !hasMentionRecipient(input.value),
);
const showNoRecipientHint = computed(
    () =>
        participantsStore.sessionId === props.sessionId &&
        participantsStore.participants !== null &&
        !noAgentRecipient.value &&
        hasNoRecipientTarget.value &&
        hasDraft.value,
);
/**
 * B1-04: the follow-up explanation describes what will happen to the **draft in this
 * composer**. After a successful send `clearDraft()` empties both text and attachments,
 * so the old unconditional `queueMode` banner made the just-sent message look queued.
 * Queue controls stay available; only the explanatory sentence waits for real draft text.
 */
const showQueueNotice = computed(
    () => Boolean(props.queueMode) && (input.value.trim() !== "" || attachments.value.length > 0),
);

// task-1584：附件草稿状态与 preview URL 生命周期搬到 input-area/useComposerAttachments.ts。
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
 * task-129：**草稿代次**。
 *
 * <p>幂等键的语义是「同一份未改动草稿的上一次尝试」；只比内容不够 —— 用户「改稿 → 再改回原样」
 * 后内容与旧稿相同，但那已经是**新动作**（若首请求其实已落地，复用键会被 CP 判成重放，
 * 这条新消息就静默消失了）。代次只增不减，任何内容变化（含清空、程序化预填）都会 +1，
 * 所以「改回原样」也会得到新代次。</p>
 */
const draftRevision = ref(0);
watch(input, () => {
    draftRevision.value += 1;
});

// T5b.2「@ 自动入抄送」：草稿变化时把 @命中 的参与者放进抄送 chips。
watch(input, syncMentionsToCc);
let uploadedByFile = new WeakMap<File, Map<string, AttachmentFile>>();

/**
 * PLAN-0635 M1（D35-01）：`/` 命令与 `@` 提及共用**一个**输入触发器模型 —— 同一份候选渲染、
 * 同一套键盘（↑↓ / Enter / Tab / Esc）、同一套 aria。两套实现必然漂移，故不各写一份。
 */
// task-1584：触发器菜单（/ 命令与 @ 提及）搬到 input-area/useTriggerMenu.ts，状态与派生原样搬迁。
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

const sendDisabled = computed(() => {
    // task-1512：没有参与者 = 没有收件人。发送键保持禁用，草稿留在输入框；不向 CP 发请求。
    // `participants === null` 仍是「名册未加载」，不当成空，避免打开会话瞬间误禁用。
    if (noAgentRecipient.value) return true;
    if (props.queueMode) {
        return (
            !input.value.trim() ||
            Boolean(props.queueFull) ||
            Boolean(props.queueSubmitting) ||
            Boolean(props.queueActionBusy)
        );
    }
    return !input.value.trim() && attachments.value.length === 0;
});

/**
 * task-1161 / F23：模型 chip 与会话级来源说明外移到 `ComposerModelChip.vue`。
 */

/** 图内跳转交给宿主页：路径构造在 `settingsIa.settingsDomainPath`，composer 不自己拼路由。 */
function openModelSettings(): void {
    emit("settings");
}

// task-1584：元信息行的派生数据搬到 `input-area/useComposerMeta.ts`（结构拆分，行为零变更）。
const { composerMetaItems, hasComposerMeta } = useComposerMeta(chatStore, () => props.sessionId);

// task-1584：工具条动作表搬到 `input-area/useToolbarActions.ts`（结构拆分，动作定义原样搬迁）。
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
    const text = input.value.trim();
    // A registered command submitted as text (menu already closed, e.g. a trailing space) must
    // still run through the command path — otherwise the literal "/help" would be emitted as the
    // user's message.
    const command = slashCommands.value.find((cmd) => cmd.key === text);
    if (command) {
        await executeSlash(command);
        return;
    }
    if (sendDisabled.value || isUploading.value || props.queueSubmitting || props.queueActionBusy)
        return;
    const uploadSessionId = props.sessionId;
    let uploadedForSubmit: AttachmentFile[] = [],
        uploadFailed = false;

    if (attachments.value.length > 0) {
        const filesToUpload = props.queueMode
            ? attachments.value.filter((file) => !uploadedByFile.get(file)?.has(uploadSessionId))
            : attachments.value;
        if (filesToUpload.length > 0) {
            isUploading.value = true;
            attachmentErrors.value = {};
            try {
                const { success, failed } = await uploadAttachments(uploadSessionId, filesToUpload);
                if (props.sessionId !== uploadSessionId) return;
                uploadedForSubmit = success;
                uploadFailed = failed.length > 0;
                for (const item of failed) {
                    attachmentErrors.value[item.name] = item.reason;
                    toast.error(`${item.name}: ${item.reason}`);
                }
                if (props.queueMode) {
                    const matchedFiles = new Set<File>();
                    for (const uploaded of success) {
                        const file =
                            filesToUpload.find(
                                (candidate) =>
                                    !matchedFiles.has(candidate) &&
                                    candidate.name === uploaded.name &&
                                    candidate.size === uploaded.size &&
                                    candidate.type === uploaded.type,
                            ) ??
                            filesToUpload.find(
                                (candidate) =>
                                    !matchedFiles.has(candidate) &&
                                    candidate.name === uploaded.name,
                            );
                        if (file) {
                            const bySession =
                                uploadedByFile.get(file) ?? new Map<string, AttachmentFile>();
                            bySession.set(uploadSessionId, uploaded);
                            uploadedByFile.set(file, bySession);
                            matchedFiles.add(file);
                        }
                    }
                }
            } finally {
                isUploading.value = false;
            }
        }
        if (props.queueMode) {
            uploadedForSubmit = attachments.value
                .map((file) => uploadedByFile.get(file)?.get(uploadSessionId))
                .filter((attachment): attachment is AttachmentFile => attachment !== undefined);
        }
    }

    if (props.queueMode && uploadFailed) return;
    if (attachments.value.length > 0 && uploadedForSubmit.length === 0) return;
    if (props.queueMode)
        emit(
            "queue",
            text,
            uploadedForSubmit.length > 0 ? uploadedForSubmit : undefined,
            // task-55（D-1882③）：代发入口已移除 ⇒ 第 3 位恒 undefined（wire 上省略该字段）；
            // 参数位与下游通路一律保留，恢复成本 = 一个 v-if。
            undefined,
            ccIds.value.length > 0 ? [...ccIds.value] : undefined,
            toTargetsPayload.value,
            draftRevision.value,
        );
    else
        emit(
            "send",
            text,
            uploadedForSubmit.length > 0 ? uploadedForSubmit : undefined,
            // task-55（D-1882③）：代发入口已移除 ⇒ 第 3 位恒 undefined（wire 上省略该字段）；
            // 参数位与下游通路一律保留，恢复成本 = 一个 v-if。
            undefined,
            ccIds.value.length > 0 ? [...ccIds.value] : undefined,
            toTargetsPayload.value,
            draftRevision.value,
        );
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

// task-1584：斜杠命令分派与 `/export` / `/compact` 搬到 input-area/useComposerCommands.ts。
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
function insertMentionToken(name: string): void {
    const element = textareaRef.value,
        caret = element?.selectionStart ?? input.value.length,
        anchor = mentionAnchor.value >= 0 ? mentionAnchor.value : caret,
        before = input.value.slice(0, anchor),
        after = input.value.slice(caret),
        inserted = `@${name} `;
    input.value = `${before}${inserted}${after}`;
    closeTriggerMenu();
    void nextTick(() => {
        const position = before.length + inserted.length;
        element?.setSelectionRange(position, position);
        element?.focus();
    });
}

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
        const count = activeItems.value.length;
        if (e.key === "ArrowDown") {
            e.preventDefault();
            triggerIndex.value = (triggerIndex.value + 1) % count;
            return;
        }
        if (e.key === "ArrowUp") {
            e.preventDefault();
            triggerIndex.value = triggerIndex.value > 0 ? triggerIndex.value - 1 : count - 1;
            return;
        }
        if (e.key === "Enter" || e.key === "Tab") {
            e.preventDefault();
            selectActiveItem();
            return;
        }
        if (e.key === "Escape") {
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
    const element = textareaRef.value,
        caret = element?.selectionStart ?? input.value.length,
        value = input.value;

    const at = findMentionAnchor(value, caret);
    if (at >= 0) {
        triggerKind.value = "mention";
        mentionAnchor.value = at;
        triggerFilter.value = value.slice(at + 1, caret);
        triggerIndex.value = 0;
        return;
    }

    if (value === "/" || (value.startsWith("/") && !value.includes(" "))) {
        triggerKind.value = "slash";
        triggerFilter.value = value.slice(1);
        mentionAnchor.value = -1;
        triggerIndex.value = 0;
        return;
    }

    closeTriggerMenu();
}

function focusInput(): void {
    const element = document.querySelector<HTMLTextAreaElement>('[data-testid="chat-input"]');
    element?.focus();
}

function clearDraft() {
    input.value = "";
    revokeAllAttachmentUrls();
    attachments.value = [];
    uploadedByFile = new WeakMap<File, Map<string, AttachmentFile>>();
    attachmentErrors.value = {};
    // cc 随本条消息发出后即清空，不带到下一条。
    resetCc();
}

/**
 * PLAN-0623：把 `@displayName` 插入草稿（参与者面板的"提及"）。
 * 只改本地草稿，不发消息 —— 发送仍走用户自己的发送动作。
 */
function insertMention(name: string): void {
    const mention = `@${name}`;
    const current = input.value;
    if (!current.trim()) {
        input.value = `${mention} `;
    } else if (current.endsWith(" ") || current.endsWith("\n")) {
        input.value = `${current}${mention} `;
    } else {
        input.value = `${current} ${mention} `;
    }
    focusInput();
}

/** C1：守卫把发送拦下时，ChatPanel 用它把草稿还给用户（不丢消息）。 */
function setDraft(text: string) {
    input.value = text;
}

function recoverForRecipients(content: string): void {
    input.value = content;
    void nextTick(() => {
        const target =
            document.querySelector<HTMLInputElement>(
                '[data-testid="chat-composer"] [data-testid="to-targets-input"]',
            ) ?? document.querySelector<HTMLTextAreaElement>('[data-testid="chat-input"]');
        target?.focus();
    });
}

// task-1584：深链预填（四态 + 全有或全无）搬到 input-area/useComposerPrefill.ts。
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

/* task-23：task-442 的 composer 高度发布（`--xh-composer-h`）已删除 —— 它是**唯一消费方**
 * 浮动态 dock 的底边让位用的，而浮动 dock 随 `D-1754 ④` 退场（task-94 S1 / task-162）。
 * 判据：全仓 grep `xh-composer-h` 只剩历史注释与本章节说明，无 CSS/TS 读取方；据此按
 * 「无消费方即删」处置，而不是给它补一个假消费方。composer 自身高度由模板内边距决定，
 * 不再向外发布实测值（测量链随之一起删除：`useElementSize` 仅此处使用）。 */

/**
 * task-113 A 步：名册「已加载 / 还没加载」—— 深链用它当**重试信号**。
 *
 * <p>为什么不由 ChatPanel 自己读 store，或把 ready 改成 Boolean(participants)：名册可能
 * **永远不回来**（无会话 / 403 / 请求失败）⇒ 那样的 ready 会让深链连正文都不预填
 * （task-111 已把这列为「首个错误改法」）。这里只提供信号，何时重试由 composable 决定。</p>
 */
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
    <!-- BL-328：给 composer 一个稳定锚点，供焦点/Tab 顺序判据使用（原来只能靠 class 猜）。 -->
    <!--
        task-1890：composer 是常驻底栏，**不得参与 flex 收缩**。它是 `ChatPanel` 列里的
        flex item，默认 `flex-shrink:1`：当消息列内容很长时，收缩按 basis 比例分摊，composer
        会被压到内容高度以下，工具栏/发送区溢出后被 ChatPanel 的 overflow 裁掉（真实栈 390×844
        y≈765 起、底部整行不可见）。`shrink-0` 让收缩只落在带 `min-h-0` 的消息滚动区。
        safe-area 变量一律带 `0px` 兜底：变量未定义时 calc 非法会让整条 padding 失效。
    -->
    <div
        class="relative z-10 flex min-w-0 shrink-0 flex-col border-t bg-background pt-1.5 pb-[calc(var(--mobile-safe-area-inset-bottom,0px)+0.375rem)]"
        data-testid="chat-composer"
    >
        <!-- task-130：列宽 token 挂在**带内边距的这一层**上（px-4 从 root 移到这里）。
             这样它的 offsetWidth 与消息列 / 面板同为 min(父宽, --chat-column-max)，
             四处差 ≤1px；内容净宽仍是列宽减 32。
            task-9：行间距 6 → 2（space-y-1.5 → space-y-0.5）+ 根上下内距 8 → 6：composer 是
            常驻占位块，每 1px 都直接从消息视口里扣，而列间距只承担「两栏不要粘成一块」这一件事。 -->
        <div
            class="mx-auto max-h-[min(18rem,50vh)] w-full max-w-(--chat-column-max) space-y-0.5 overscroll-contain px-4"
            :class="menuOpen ? 'overflow-visible' : 'overflow-y-auto'"
            data-testid="chat-composer-controls"
        >
            <!--
                task-55（D-1882③）：这里原本渲染「代发身份」RecipientField（testid="speak-as" /
                data-testid="speak-as-bar"；PLAN-0623 D23-27 → PLAN-0630 M5b D30-14 → 2026-11-04 改为
                「输入 + 候选浮层」），**入口已整块移除**：谁作答由下面的「发送（TO）」决定，
                「以别人的账号发言」不再给 composer 控件。wire 字段与 CP 授权一律未动。
            -->
            <!--
                task-547 F-A：独立会话下这里**没有**「发送」「抄送」两栏（见 showToTargets/showCcSection），
                但必须**说出来为什么** —— 用户看到少了控件而没有任何解释，等于把失败换成了困惑。
            -->
            <p
                v-if="workspaceLess"
                class="px-2 text-xs text-muted-foreground"
                data-testid="composer-workspace-less-hint"
            >
                {{ t("chat.input.workspaceLessNoTargets") }}
            </p>
            <!--
                task-55（D-1882③）：上面的 RecipientField（代发身份入口）已删除 —— 见文件头文档块。
            -->
            <!--
                task-55（D-1882③）：这里原有 task-114 栏外说明、task-38 C2 的 tooltip 说明与 task-453 的
                「代发被定向让位」提示 <p>（data-testid 为 speak-as-overridden-hint，文案是 chat.input
                段的 speakAsOverriddenByTo「已指定发送对象（优先），本条不代发」）。
                它们描述的都是已经不存在的控件 —— 留着就是「判据先行、产品缺失」的同型问题，整块移除。
                chat.input 段的 toLabel / toLabelHint / speakAsOverriddenByTo 三个键本卡不动：写面在
                src/i18n（并行卡持有），且删键会把「恢复入口」的成本从「一个 v-if」抬成「改两个文件」，
                与 D-1882③ 相悖。
            -->
            <!--
                PLAN-0665 M2（Q3/D4）+ task-88：发送多选（1..N 个参与者，真人也在内）——与上面的
                「代发」栏分开，因为一个消息只能有一个发言身份，但可以有多个响应者。真人目标只收
                「重要通知」、不作答。默认空集 = 旧单响应者路径。
            -->
            <!--
                task-9（DSD-1458 实施 / D-1904 F-2）：收件人（发送）栏与抄送栏**合并为同一行**。
                原来两栏各占一行：实测 30.19（to-targets-bar）+ 6（列间距）+ 23.19（抄送行）+ 6
                ⇒ 合并后行高只取较高的那一栏，直接省 29.2px；功能一个不丢 —— TO 多选 chips 在左
                （flex-1 吃掉剩余宽度），抄送入口 / 展开态在右。允许合并的理由：两者都是「本条消息的
                投递对象」，同一语义族、同一视线高度；分两行的唯一后果是 composer 多啃一截消息视口，
                而 DSD-1465 的门量的就是这个（composer 块高 ≤15% 视口高）。
            -->
            <!-- task-1584：发送/抄送合并行搬到 input-area/RecipientRow.vue（模板与 testid 原样搬迁）。 -->
            <RecipientRow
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
            />
            <!-- task-1476：移除行内重复空态 + 「添加成员」入口；加人改走右侧参与者面板。 -->
            <!--
                task-50（用户裁定 P-6）：「发送」= @ 重要通知，「抄送」= 普通通知。
                说明文案必须**贴着各自的栏**，不然用户只看到两个词、不知道差别在哪。
                形态照抄同区 composer-send-hint（px-2 text-xs text-muted-foreground），不另造样式。

                testid 用 composer- 前缀：`RecipientField` 自己会渲染 `${testid}-hint`
                （键盘提示），叫 `cc-hint` 会与它**撞名** —— 实测撞名时断言拿到的是
                「↑↓ 选择 · Enter 确认…」那一段，错的不是产品是选择器。
            -->
            <!--
                task-38 C2（DEV-011 §13.4）：「发送 = @ 重要通知」这条说明收进「发送」栏标签后的
                tooltip。task-50 的判据不变 —— 说明必须**贴着各自的栏**（tooltip 锚在栏标签上，
                比原来另起一行更贴），文案仍是同一个 i18n 键（toHint），不硬编码、不自造浮层。
            -->
            <!-- task-1584：接收人提示搬到 input-area/RecipientHints.vue。 -->
            <RecipientHints
                :show-no-recipient-hint="showNoRecipientHint"
                :unsat-recipients="unsatRecipients"
                @dismiss-unsat="unsatRecipients = []"
            />
            <!-- task-38 C2（DEV-011 §13.4）：抄送说明同样收进 cc 栏标签后的 tooltip。 -->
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
            <!-- task-1584：附件预览条搬到 input-area/AttachmentPreviewStrip.vue。 -->
            <AttachmentPreviewStrip
                :attachments="attachments"
                :attachment-errors="attachmentErrors"
                :object-url="attachmentObjectUrl"
                @retry="handleSend"
                @remove="removeAttachment"
            />

            <!-- task-1584：help panel + 统一 listbox 搬到 input-area/TriggerMenu.vue。 -->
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

            <!--
                task-30 ①（用户报障「输入框有一圈黑框」）：焦点环形态修的是**宽度与透明度**，不是删掉可见性
                （DEV-011 §10：focus 必须环形轮廓且与 hover 可区分）。

                为什么黑：`--ring: var(--primary)`（`themes/color-shadcn-*.css:40`，近黑），旧值
                `ring-1 + ring-ring/60` ⇒ 1px、60% 的近黑硬框；本仓**控件族**的标准是
                `ring-3 + ring-ring/50`（Button / Tabs / Switch / Checkbox / Select / Slider / Accordion /
                RadioGroup / Badge / Toggle / ScrollArea 共 13 个文件，实测 `git grep "focus-visible:ring-3"`），
                这里原来是孤例。3px / 50% 在同一 token 下是柔和光圈，不再是硬边。

                为什么不直接换 vendor `Textarea`（本仓规矩：能由库满足的交互不得自研）：实测
                `components/ui/textarea/Textarea.vue:28` 的基类自带 `border`、`rounded-lg`、`px-2.5 py-2`、
                `min-h-16`、`text-base`，且**没有 focus 环**（只有 `aria-invalid:ring-3`）⇒ 换过去要覆盖
                6 条基类才能贴合 composer 的「容器即字段」形态（容器已有 border + rounded-lg），
                并且会**丢掉焦点可见性**。所以这里保留原生 textarea，只把环的形态对齐控件族标准。

                双框处置：**保留外层容器 border，环画在 textarea 自己身上**。容器 12px 内距 > 3px 环宽
                ⇒ 环住在内距里、不压容器边框；换成「把环画到容器上」会让点工具栏按钮时整块输入区发光，
                去掉容器 border 则失焦后没有字段边界 —— 两者都比现状差。

                补充（task-39）：本行 `focus:outline-none` 一度是**哑弹** —— 全局 `*:focus-visible` 当时
                写在 `@layer` 之外，压过所有 utility，于是焦点态是「2px 纯黑 outline + 自己的环」。
                task-39 已把那条全局规则搬进 `@layer base`，utility 恢复生效，这里不再需要 `!`。
                （`!` 版本在 task-30 提交里用过；根因修掉后留在代码里会让下一个读注释的人以为还得加 `!`。）
            -->
            <!--
                task-38 C4（DEV-011 §13.3）+ C5（§13.2 一级 · 全包）：焦点指示**只由这一层容器画** ——
                用 has-[textarea:focus-visible] 而不是 focus-within，点工具栏按钮时整块输入区不会发光
                （task-30 当年因此拒绝过容器环）。内层 textarea 不再自绘 3px 环（实测：内层
                `oklab(0.205 0 0 / 0.5) 0 0 0 3px` 与外层 1px `oklch(0.922 0 0)` 边框是两套框）。
                宽度取 §10 状态矩阵的 2px 档，与同屏其它控件的焦点语言一致。
                task-67 B1（D-1907 E 项「环与常驻 border 不得同画」）：常驻 1px 描边**不再用 border**，
                改用 `ring-1 ring-border` —— ring 画在同一位置（offset 0），几何等价，但聚焦时不会
                再出现「浅灰 border + 2px 焦点环」两层边；`border-0` 是**显式**声明（不是省掉），
                让静态门与读代码的人都能看出这层确实没有 border。
                判据出处：真机 1920 展开态 focus 后该层 `borderWidth` 必须为 0
                （`e2e/real/ui-baseline.spec.ts` ④ 的 ringer.borderWidthPx）。
            -->
            <div
                class="rounded-xl border-0 bg-muted/30 px-3 py-1.5 ring-1 ring-border transition-[box-shadow,border-color] has-[textarea:focus-visible]:ring-2 has-[textarea:focus-visible]:ring-ring/50"
            >
                <textarea
                    ref="textareaRef"
                    v-model="input"
                    data-testid="chat-input"
                    :aria-label="queueMode ? t('chat.followUpPlaceholder') : t('chat.placeholder')"
                    :aria-describedby="noAgentRecipient ? 'composer-no-agent' : undefined"
                    class="block w-full min-h-[40px] max-h-[240px] rounded-none bg-transparent px-1 py-0.5 text-sm leading-relaxed field-sizing-content resize-none placeholder:text-xs placeholder:text-muted-foreground/70 focus:outline-none focus-visible:outline-none"
                    :placeholder="queueMode ? t('chat.followUpPlaceholder') : t('chat.placeholder')"
                    rows="1"
                    :style="{ fieldSizing: 'content' }"
                    :aria-expanded="menuOpen"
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
                            <TooltipContent side="top">{{ t("chat.keyboardHelp") }}</TooltipContent>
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
                        task-135 第 3 层（task-9 挪位；task-133 改渲染判据）：元信息行
                        （轮·步·tok/s ｜ token 用量 ｜ 缓存命中）。
                        原来它独占一行（20 + 6 列间距 = 26px）；task-9 收进工具条这一行**右端** ——
                        工具条只放按钮，右端本来就空着，元信息与按钮同处一水平线不额外抢注意力。

                        task-133：**有值才渲染**。四项全空时整行不出现（第一版四项恒显 "—"，
                        用户 22:57 截图把它当成了假读数）。今天有源的只有 token 用量，所以
                        没有 usage 的会话根本看不到这一行；轮/步/tok-s/缓存命中的格式化路径与
                        i18n key 都留着，接上数据源即显示（见脚本里 composerMetaItems 上方注释）。

                        抗抖动：min-h-4 + leading-4 + tabular-nums —— 数字变化只改字形不改行高，
                        判据是「连续三次 token 变化 composer 高度差 0」。注意 ComposerMeta.spec.ts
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
</template>
