<script setup lang="ts">
import { computed, onUnmounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import type { AttachmentFile, Message, MessagePart } from "../../../../types";
import type { SessionParticipantRole, SessionParticipantView } from "../../../../types/participant";
import { participantDisplayName, participantInitials } from "../../components/participantInitials";
import { formatTime } from "../../../../lib/dateFormat";
import { formatFileSize } from "../../../../lib/fileSize";
import { mappedErrorCopy } from "../../../../lib/errorMessages";
import {
    errorRecoveryActionsForCode,
    errorRecoveryForCode,
    type ErrorRecoveryActionId,
} from "../../../../lib/errorRecovery";
import TextPart from "./parts/TextPart.vue";
import ArtifactPart from "./parts/ArtifactPart.vue";
import CitationPart from "./parts/CitationPart.vue";
import MessageProcessTimeline from "./MessageProcessTimeline.vue";
import ErrorRecoveryNotice from "./ErrorRecoveryNotice.vue";
import ShortIdText from "../../../../components/ShortIdText.vue";
import VoiceOutput from "../../../../components/multimodal/VoiceOutput.vue";
import {
    Attachment,
    AttachmentActions,
    AttachmentAction,
    AttachmentContent,
    AttachmentDescription,
    AttachmentGroup,
    AttachmentMedia,
    AttachmentTitle,
    AttachmentTrigger,
} from "@/components/ui/attachment";
import { Bubble, BubbleContent } from "@/components/ui/bubble";
import {
    Download,
    Trash2,
    GitBranch,
    Shield,
    ChevronDown,
    Settings,
    Plus,
    ClipboardList,
} from "@lucide/vue";
import router from "../../../../router";
import { settingsDomainPath } from "../../../../lib/settingsIa";
import { workspaceTasksPath } from "../../../../lib/routes";
import { Message as MessageRoot, MessageContent, MessageHeader } from "@/components/ui/message";
import ProcessRow from "./ProcessRow.vue";
import AttachmentPreviewDialog from "./AttachmentPreviewDialog.vue";
import { actorOf } from "../actorView";
import type { ResolvedDelivery } from "../deliveryView";
import {
    MESSAGE_ONLY_NO_RECIPIENT_RECEIPT,
    type MessageWithSendReceipt,
} from "../composables/useChatSend";

const props = withDefaults(
    defineProps<{
        message: Message;
        isStreaming?: boolean;
        branchBusy?: boolean;
        /** PLAN-0631 D31-09: roster attribution; `undefined` renders no identity row. */
        responder?: SessionParticipantView;
        /**
         * PLAN-0659 T1.2：给**过程行**挂 actor 徽标。只在混主体线程为 true（单主体线程重复
         * 标注同一个人是噪音）；消息身份行不受此开关影响（它一直按服务端归因渲染）。
         */
        showActor?: boolean;
        /** PLAN-0659 T1.3：消息头投递语义，由列表解析成显示名后传入；`undefined` = 不渲染。 */
        delivery?: ResolvedDelivery;
        /** Run 级重试只由 MessageList 选中的一条消息承载，避免同一 run 多次出现。 */
        showRetry?: boolean;
    }>(),
    {
        showRetry: true,
    },
);
const { t } = useI18n();

/**
 * PLAN-0659 T1.2：该消息的产出主体。只从服务端归因派生（`responder`），没有归因就没有
 * actor —— 与身份行同一口径，不猜默认回答者。颜色中立，靠首字母 + 名字。
 */
const actorOfMessage = computed(() =>
    actorOf(props.responder, t("workspace.participantUnknownName")),
);
const actorForRows = computed(() => (props.showActor ? actorOfMessage.value : undefined));

/**
 * PLAN-0659 T1.3：抄送名单按 locale 连接（视图里不硬编码 "、" / ", "）。@ 已单独高亮，
 * 所以这里只承载「其余旁听者」，同一个人不会出现两次。
 */
const deliveryCcNames = computed(() =>
    (props.delivery?.cc ?? []).join(t("chat.delivery.listSeparator")),
);
/**
 * task-66①（D-1884-B）：花名册没解析掉的原文 @token。名单按 locale 连接，渲染走纯文本——
 * 它不是名字、不是 id，不参与花名册匹配（契约与 deliveryView 同口径）。
 *
 * <p>task-66① 追加（Lead 2026-11-19 批准「chip 显示截断 + title 全文」）：token 可能很长——
 * {@code MentionParser} 的边界是空白/标点，模型没打空格时整串中文就是一个 token（真栈实测
 * {@code @ewLeadXYZ我已经把下一步交给你}）。**截断只在显示层**，数据仍逐字 verbatim：
 * 可见文本超长截到 {@link UNRESOLVED_DISPLAY_MAX} 个字符加省略号，{@code title} 始终给全文
 * （外加那句人话解释）。不猜边界、不改解析、不动 wire —— 加规则才是引入第二套解析器。</p>
 */
const UNRESOLVED_DISPLAY_MAX = 28;
/** title 用的全文（未截断），与可见文本分离。 */
const deliveryUnresolvedFull = computed(() =>
    (props.delivery?.unresolved ?? []).join(t("chat.delivery.listSeparator")),
);
const deliveryUnresolvedTitle = computed(() =>
    [t("chat.delivery.unresolvedHint"), deliveryUnresolvedFull.value].filter(Boolean).join("\n"),
);
const deliveryUnresolvedNames = computed(() =>
    (props.delivery?.unresolved ?? [])
        .map((token) =>
            token.length <= UNRESOLVED_DISPLAY_MAX
                ? token
                : `${token.slice(0, UNRESOLVED_DISPLAY_MAX)}…`,
        )
        .join(t("chat.delivery.listSeparator")),
);

/** PLAN-0665 M2：TO 变集合（一条消息可定向多个 agent），消息头显示 `发送→A · B`。 */
const deliveryToNames = computed(() =>
    (props.delivery?.to ?? []).join(t("chat.delivery.listSeparator")),
);

/**
 * PLAN-0572 / BL-555 G3：持久化快照被 CP 截断（ToolCallSnapshotService.MAX_CALLS）。
 * 只有显式 true 才算截断；缺失 = 未截断（或旧 CP 未投影），不渲染提示。
 */
const toolCallsTruncated = computed(() => props.message.toolCallsTruncated === true);

const emit = defineEmits<{
    approve: [id: string];
    reject: [id: string];
    delete: [id: string];
    retry: [id: string];
    branch: [id: string];
    recoverRecipients: [content: string];
    recoverError: [payload: { code: string; messageId: string; action: ErrorRecoveryActionId }];
}>();

const hasNoRecipientReceipt = computed(
    () =>
        isUser.value &&
        (props.message as MessageWithSendReceipt).sendReceipt?.kind ===
            MESSAGE_ONLY_NO_RECIPIENT_RECEIPT,
);

function recoverRecipients(): void {
    emit("recoverRecipients", props.message.content);
}

function handleErrorRecovery(action: ErrorRecoveryActionId): void {
    emit("recoverError", {
        code: props.message.errorCode ?? "",
        messageId: props.message.id,
        action,
    });
}

function handleToolRecovery(action: ErrorRecoveryActionId): void {
    emit("recoverError", {
        code: "TOOL_GRANT_DENIED",
        messageId: props.message.id,
        action,
    });
}

/**
 * PLAN-0572 / BL-555 G3：截断提示的展开态。
 *
 * 持久化快照最多 200 条（`ToolCallSnapshotService.MAX_CALLS`），更早的调用**不在**快照里，
 * 因此没有卡片可展开。展开体的作用是说明这一点并指向唯一可读的完整清单 —— run trace
 * （`GET /chat/runs/{runId}/trace`）；不把未持久化的调用伪装成卡片。
 */
const toolCallsExpanded = ref(false);

const isUser = computed(() => props.message.role === "user");
const isSystem = computed(() => props.message.role === "system");
const isMarker = computed(() => props.message.marker !== undefined);

/**
 * PLAN-0631 D31-09: alignment follows **ownership**, not `role`.
 *
 * A `speakAs` message is `role=user` but was not written by the caller, so it must not sit
 * on the right pretending to be "me". Ownership comes from the roster: a HUMAN row with
 * `selfOwned` is the caller (`types/participant.ts:44-49`); every other responder — other
 * humans and all agents — renders on the left with an identity row.
 */
const isOwnMessage = computed(() => {
    const responder = props.responder;
    if (responder) return responder.principalKind === "HUMAN" && responder.selfOwned === true;
    return isUser.value;
});
const showResponder = computed(() => Boolean(props.responder) && !isOwnMessage.value);
const responderName = computed(() =>
    props.responder
        ? participantDisplayName(props.responder.displayName, t("workspace.participantUnknownName"))
        : "",
);
const responderInitials = computed(() =>
    props.responder
        ? participantInitials(props.responder.displayName, t("workspace.participantUnknownName"))
        : "",
);

const ROLE_KEYS: Record<SessionParticipantRole, string> = {
    OWNER: "workspace.participantRoleOwner",
    MEMBER: "workspace.participantRoleMember",
    GUARD: "workspace.participantRoleGuardBuiltin",
};
const responderRoleLabel = computed(() =>
    props.responder ? t(ROLE_KEYS[props.responder.role]) : "",
);

const timestamp = computed(() => {
    // 聊天气泡时钟是「用户本地墙上时间」（不要改成 UTC，见 lib/dateFormat.ts 顶部说明）。
    return formatTime(props.message.timestamp);
});

const bubbleVariant = computed(() => {
    if (isOwnMessage.value) {
        return "default";
    }
    if (isSystem.value) {
        return "outline";
    }
    return "muted";
});

function getTextContent(): string {
    if (!props.message.parts || props.message.parts.length === 0) {
        return props.message.content;
    }
    const textParts = props.message.parts.filter((p) => p.type === "text");
    return textParts.map((p) => p.content).join("");
}

const statusMotion = computed<"thinking" | "running" | "pending">(() => {
    switch (props.message.status) {
        case "thinking":
            return "thinking";
        case "executing":
            return "running";
        default:
            return "pending";
    }
});

/**
 * PLAN-0631 D31-07: the live status line is user-visible copy, so it must come from
 * i18n. It was hardcoded English ("Thinking..."/"Executing task...") while
 * `chat.thinking` already existed in both locales; `executing` reuses the existing
 * `chat.toolStatus.running` wording instead of inventing a fourth synonym.
 */
const markerLabel = computed(() =>
    props.message.status === "executing" ? t("chat.toolStatus.running") : t("chat.thinking"),
);

/**
 * PLAN-0631 D31-12: `isStreaming` alone must not create a Bubble.
 *
 * A tool-first run receives `tool_call` before any token, so the live assistant
 * message had no content yet and rendered an **empty bubble** above the tool card.
 * The live status line already covers the "nothing yet" window.
 */
const reasoningParts = computed(
    () =>
        props.message.parts?.filter(
            (part): part is Extract<MessagePart, { type: "reasoning" }> =>
                part.type === "reasoning",
        ) ?? [],
);
const answerParts = computed(
    () => props.message.parts?.filter((part) => part.type !== "reasoning") ?? [],
);
const hasBubbleContent = computed(
    () => Boolean(props.message.content) || answerParts.value.length > 0,
);

function isImage(type: string) {
    return type.startsWith("image/");
}

function downloadAttachment(url: string, name: string) {
    const a = document.createElement("a");
    a.href = url;
    a.download = name;
    a.click();
}

function attachmentUrl(attachment: AttachmentFile): string {
    if (attachment.url) return attachment.url;
    if (attachment.fileId) return `/api/v1/files/${attachment.fileId}`;
    return "";
}

/**
 * PLAN-0683 (BL-381) T2.2: the attachment card opens the budgeted preview overlay.
 * Clicking the card is the only preview entry; it never loads the file eagerly.
 */
const previewAttachment = ref<AttachmentFile | null>(null);
const previewOpen = ref(false);

function openAttachmentPreview(attachment: AttachmentFile) {
    if (!attachmentUrl(attachment)) return;
    previewAttachment.value = attachment;
    previewOpen.value = true;
}

function handleImageError(event: Event) {
    const img = event.target as HTMLImageElement;
    img.style.display = "none";
}

function handleDelete() {
    emit("delete", props.message.id);
}

const canDelete = computed(() => !isMarker.value && props.message.role !== "system");
/**
 * PLAN-0631 D31-05: an `ambiguous` terminal must never offer a direct retry — the provider
 * may have applied the work, so re-running would duplicate side effects
 * (`spec/ui/interaction-model.md:57`). The guard is unconditional on purpose: a future wire
 * that sets `retryable:true` on an ambiguous outcome must not re-open the button.
 */
const canRetry = computed(() => {
    if (!props.showRetry) return false;
    if (props.message.terminalOutcome === "ambiguous") return false;
    return Boolean(props.message.error && props.message.retryable);
});
const canRetryProcess = computed(
    () =>
        props.showRetry &&
        props.message.terminalOutcome !== "ambiguous" &&
        Boolean(props.message.retryable),
);
/**
 * B2-01: an ambiguous run may already have applied external work, so a direct retry is
 * deliberately unsafe. The same error box must say that out loud and offer recovery
 * actions that cannot duplicate the run: inspect the transcript, check the model
 * connection, or start a fresh session and decide explicitly what to do next.
 */
const ambiguousTerminal = computed(() => props.message.terminalOutcome === "ambiguous");
function openProviderSettings(): void {
    void router.push(settingsDomainPath("user", "model-config"));
}
function startNewSession(): void {
    const workspaceId = router.currentRoute.value.params.workspaceId;
    if (typeof workspaceId === "string" && workspaceId) {
        void router.push({ path: `/workbench/${workspaceId}`, query: { newChat: "1" } });
        return;
    }
    void router.push("/workbench");
}
function openWorkspaceTasks(): void {
    const workspaceId = router.currentRoute.value.params.workspaceId;
    if (typeof workspaceId === "string" && workspaceId) {
        void router.push(workspaceTasksPath(workspaceId));
        return;
    }
    void router.push("/workbench");
}
const canCreateBranch = computed(
    () =>
        (props.message.role === "user" || props.message.role === "assistant") &&
        Boolean(props.message.runId) &&
        ["succeeded", "failed", "partial", "ambiguous", "cancelled"].includes(
            props.message.runStatus ?? "",
        ),
);

// PLAN-0492 T3.1: a budget-exhausted run carries RUN_BUDGET_EXHAUSTED with the
// exhausted dimension in errorDetail (`budgetDimension=<dim>`); surface a
// localized reason plus the takeover hint (resume by sending in the input).
const budgetExhaustedDimension = computed(() => {
    if (props.message.errorCode !== "RUN_BUDGET_EXHAUSTED") return null;
    return /(?:^|\s)budgetDimension=(\S+)/.exec(props.message.error ?? "")?.[1] ?? "";
});
const budgetExhaustedReason = computed(() => {
    if (budgetExhaustedDimension.value === null) return null;
    if (budgetExhaustedDimension.value === "turns") return t("chat.budgetExhaustedTurns");
    if (budgetExhaustedDimension.value === "elapsed") return t("chat.budgetExhaustedElapsed");
    if (budgetExhaustedDimension.value === "tokens") return t("chat.budgetExhaustedTokens");
    return t("chat.budgetExhaustedTurns");
});

// PLAN-0493 T3.1: a no-progress run carries RUN_NO_PROGRESS (tier-2 terminal,
// trigger fact = the code itself); surface a localized reason plus the same
// takeover hint (resume by sending in the input / Follow-up Queue).
const noProgressReason = computed(() =>
    props.message.errorCode === "RUN_NO_PROGRESS" ? t("chat.noProgressReason") : null,
);

/**
 * The visible headline of a failure that has no dedicated branch above.
 *
 * CP's `detail` is English operator text ("Provider temporarily unavailable"); it must not
 * be the user-facing sentence (DEV-011「不得直显 CP 英文 detail」). The stable code stays
 * visible so the user can quote it to support, the mapped/localized copy carries the
 * meaning, and the raw detail survives only as the hover title for diagnostics.
 */
const streamErrorCopy = computed(() => {
    const code = props.message.errorCode?.trim() ?? "";
    const copy = mappedErrorCopy(code) ?? t("chat.streamErrorGeneric");
    return code ? `${copy}（${code}）` : copy;
});

/**
 * A target-scoped admission failure belongs to the Agent this round was sent to, not to
 * the Session. The durable delivery row already names that target; the failure headline
 * keeps it visible so a multi-target round cannot be read as a Session-wide failure.
 */
const failureTargetPrefix = computed(() => {
    if (props.message.role !== "assistant" || !props.message.errorCode) return null;
    const target = props.delivery?.to?.[0];
    return target ? t("chat.delivery.failureTarget", { name: target }) : null;
});

// Wave 4 / task-2284: the four recoverable codes share one first-screen action contract.
// The code and raw detail move into Technical details instead of being prefixed to the copy.
const recoverableError = computed(() => errorRecoveryForCode(props.message.errorCode));
const recoveryActions = computed(() => errorRecoveryActionsForCode(props.message.errorCode, t));
const recoveryAlternative = computed(() =>
    recoverableError.value ? t(recoverableError.value.alternativeKey) : null,
);

// task-1512: these two business refusals get their own actionable branch — the generic branch
// prefixes the CP code, which the user explicitly asked us to stop doing.
const noRecipientRefusal = computed(() => props.message.errorCode?.trim() === "NO_RECIPIENT");
const rebindRequiredRefusal = computed(
    () => props.message.errorCode?.trim() === "API_TYPE_REBIND_REQUIRED",
);

/**
 * PLAN-0622 Resource Governor：`429 RESOURCE_EXHAUSTED` 不显示 CP 英文 detail，
 * 而是按 `resourceKind` + `retryAfterSeconds` 给本地化、可操作的说明。
 */
const resourceExhausted = computed(() => props.message.errorCode === "RESOURCE_EXHAUSTED");
const resourceKindLabel = computed(() => {
    const kind = props.message.resourceKind;
    if (!kind) return t("chat.resourceKindUnknown");
    // CP 的 resourceKind 是 SNAKE_CASE（FILE_WRITE），映射到 `chat.resourceKindFileWrite`。
    const pascal = kind
        .split("_")
        .map((part) => part.charAt(0) + part.slice(1).toLowerCase())
        .join("");
    const key = `chat.resourceKind${pascal}`;
    const label = t(key);
    return label === key ? t("chat.resourceKindUnknown") : label;
});
const resourceExhaustedText = computed(() => {
    const seconds = props.message.retryAfterSeconds;
    if (typeof seconds === "number" && seconds > 0) {
        return t("chat.resourceExhausted", {
            kind: resourceKindLabel.value,
            seconds,
        });
    }
    return t("chat.resourceExhaustedNoWait", { kind: resourceKindLabel.value });
});

onUnmounted(() => {
    props.message.attachments?.forEach((attachment) => {
        if (attachment.url.startsWith("blob:")) {
            URL.revokeObjectURL(attachment.url);
        }
    });
});
</script>

<template>
    <!-- 2026-11-04：思考/执行状态与工具调用同一条单行过程行语言（无展开体）。 -->
    <ProcessRow
        v-if="isMarker"
        kind="thinking"
        :motion-state="statusMotion"
        :label="markerLabel"
        :class="message.status === 'executing' ? 'shimmer' : ''"
        testid="process-thinking"
        :actor="actorForRows"
        :expandable="false"
    />

    <MessageRoot
        v-else
        :align="isOwnMessage ? 'end' : 'start'"
        class="px-3 py-1"
        data-testid="message-item"
        :data-message-role="message.role"
    >
        <!--
            task-936（R73）：气泡允许占会话宽 80%+，「左右对半分」不再成立。
            原先 md 档 75% / lg 档 44em 会把 Agent 气泡压窄（用户截图）。统一为 85%，
            不再随断点收窄；列本身仍由 `--chat-column-max` 限宽（MessageList/InputArea 共用）。
        -->
        <MessageContent class="max-w-[85%] min-w-0">
            <!--
                PLAN-0659 T1.3：消息头投递语义 —— `发送→(A) · @被@者 · 抄送→(B,C)`。
                三态来源不同：TO/CC 读 durable `messages.delivery`（V120 / PLAN-0665 D3，
                跨刷新仍在，BL-239 已关账）；@ 从正文 + 花名册重建（不入库）。@ 是**高亮 chip**，
                不再重复出现在抄送名单里；只染色到 muted/foreground 层级（注意力预算：投递信息
                不是危险/主 CTA）。
            -->
            <div
                v-if="delivery"
                class="mb-0.5 flex flex-wrap items-center gap-1 px-0.5 text-xs text-muted-foreground"
                :class="isOwnMessage ? 'justify-end' : 'justify-start'"
                data-testid="message-delivery"
            >
                <span v-if="deliveryToNames" data-testid="message-delivery-to">{{
                    t("chat.delivery.to", { name: deliveryToNames })
                }}</span>
                <template v-if="delivery.mentions.length">
                    <span v-if="deliveryToNames" class="text-muted-foreground/60" aria-hidden="true"
                        >·</span
                    >
                    <span
                        v-for="name in delivery.mentions"
                        :key="`mention-${name}`"
                        class="rounded border border-border bg-muted/60 px-1 text-foreground"
                        data-testid="message-delivery-mention"
                        :title="t('chat.delivery.mentioned', { name })"
                        >@{{ name }}</span
                    >
                </template>
                <span
                    v-if="deliveryUnresolvedNames"
                    class="rounded border border-destructive/40 bg-destructive/10 px-1 text-destructive"
                    data-testid="message-delivery-unresolved"
                    :title="deliveryUnresolvedTitle"
                    >{{ t("chat.delivery.unresolved", { names: deliveryUnresolvedNames }) }}</span
                >
                <template v-if="delivery.cc.length">
                    <span
                        v-if="deliveryToNames || delivery.mentions.length"
                        class="text-muted-foreground/60"
                        aria-hidden="true"
                        >·</span
                    >
                    <span data-testid="message-delivery-cc">{{
                        t("chat.delivery.cc", { names: deliveryCcNames })
                    }}</span>
                </template>
                <span
                    v-else
                    class="text-muted-foreground/70"
                    data-testid="message-delivery-cc-none"
                    >{{ t("chat.delivery.ccNone") }}</span
                >
            </div>
            <!--
                PLAN-0631 D31-09: identity row, reusing the shipped-but-unused MessageHeader.
                Only rendered for a **server-attributed** responder that is not the caller;
                no attribution ⇒ nothing (never guess a default responder).
            -->
            <MessageHeader
                v-if="showResponder"
                class="mb-0.5 gap-1 px-0.5"
                data-testid="message-responder"
                :data-participant-id="responder?.participantId"
            >
                <!--
                    2026-11-04 用户裁定（DSH 密度）：不再有独立头像列 —— 消息身份 = 16px 首字母
                    圆点 + 名称（多主体下靠圆点+名区分），中心线程保持无头像观感。
                -->
                <span
                    class="flex size-4 shrink-0 items-center justify-center rounded-full border bg-muted text-xs leading-none font-medium text-foreground"
                    data-testid="message-responder-initials"
                    :data-actor-principal-id="responder?.participantId"
                    :data-actor-kind="responder?.principalKind"
                    aria-hidden="true"
                    >{{ responderInitials }}</span
                >
                <span class="truncate text-foreground">{{ responderName }}</span>
                <span
                    class="flex shrink-0 items-center gap-1 rounded border border-border px-1.5 py-0.5 text-xs font-normal text-muted-foreground"
                    data-testid="message-responder-role"
                    :data-session-role="responder?.role"
                >
                    <!-- Same discipline as ParticipantRow (D25): GUARD differs by icon, not color. -->
                    <Shield v-if="responder?.role === 'GUARD'" class="size-3" aria-hidden="true" />
                    {{ responderRoleLabel }}
                </span>
            </MessageHeader>
            <AttachmentGroup v-if="message.attachments?.length">
                <Attachment
                    v-for="attachment in message.attachments"
                    :key="attachment.fileId ?? attachment.id"
                    data-testid="message-attachment"
                    :class="isImage(attachment.type) ? 'w-32' : 'w-48'"
                >
                    <AttachmentMedia v-if="isImage(attachment.type)">
                        <img
                            :src="attachmentUrl(attachment)"
                            :alt="attachment.name"
                            loading="lazy"
                            decoding="async"
                            class="size-full object-cover"
                            @error="handleImageError"
                        />
                    </AttachmentMedia>
                    <AttachmentContent>
                        <AttachmentTitle>{{ attachment.name }}</AttachmentTitle>
                        <AttachmentDescription>{{
                            formatFileSize(attachment.size)
                        }}</AttachmentDescription>
                    </AttachmentContent>
                    <AttachmentActions>
                        <AttachmentAction
                            data-testid="message-attachment-download"
                            :aria-label="t('files.downloadNamed', { name: attachment.name })"
                            :title="t('files.downloadNamed', { name: attachment.name })"
                            @click="downloadAttachment(attachmentUrl(attachment), attachment.name)"
                        >
                            <Download class="size-4" aria-hidden="true" />
                        </AttachmentAction>
                    </AttachmentActions>
                    <!-- PLAN-0683 T2.2: whole card opens the budgeted preview; the download
                         action above stays on top (`z-20`) and never opens the overlay. -->
                    <AttachmentTrigger
                        v-if="attachmentUrl(attachment)"
                        :aria-label="t('files.previewOpen', { name: attachment.name })"
                        data-testid="message-attachment-preview-trigger"
                        @click="openAttachmentPreview(attachment)"
                    />
                </Attachment>
            </AttachmentGroup>

            <MessageProcessTimeline
                :reasoning-parts="reasoningParts"
                :tool-calls="message.toolCalls"
                :actor="actorForRows"
                :session-id="message.sessionId"
                :run-id="message.runId"
                :can-retry="canRetryProcess"
                @approve="emit('approve', $event)"
                @reject="emit('reject', $event)"
                @retry="emit('retry', message.id)"
                @recover="handleToolRecovery"
            />

            <Bubble v-if="hasBubbleContent" :variant="bubbleVariant">
                <BubbleContent>
                    <template v-if="message.parts && message.parts.length > 0">
                        <template v-for="(part, idx) in answerParts" :key="idx">
                            <TextPart
                                v-if="part.type === 'text'"
                                :content="part.content"
                                :is-streaming="isStreaming && idx === answerParts.length - 1"
                            />
                            <ArtifactPart v-if="part.type === 'artifact'" :part="part" />
                            <CitationPart v-if="part.type === 'citation'" :index="part.index" />
                        </template>
                    </template>
                    <p v-else-if="isUser" class="whitespace-pre-wrap text-sm">
                        {{ props.message.content }}
                    </p>
                    <p v-else class="text-sm">{{ props.message.content }}</p>
                </BubbleContent>
            </Bubble>

            <div
                v-if="hasNoRecipientReceipt"
                class="mt-1.5 flex flex-wrap items-center gap-x-3 gap-y-1 rounded-md border border-border/70 bg-muted/25 px-2.5 py-2 text-xs text-muted-foreground"
                role="status"
                data-testid="message-send-receipt"
            >
                <span>{{ t("chat.input.noRecipientReceipt") }}</span>
                <button
                    type="button"
                    class="font-medium text-primary underline-offset-2 hover:underline"
                    data-testid="message-send-receipt-recover"
                    @click="recoverRecipients"
                >
                    {{ t("chat.input.noRecipientReceiptAction") }}
                </button>
            </div>

            <div
                v-if="message.error && message.role === 'assistant'"
                class="mt-1.5 flex flex-wrap items-center gap-2 rounded-md border border-destructive/30 bg-background px-2.5 py-2 text-xs text-destructive"
                data-testid="message-error"
            >
                <template v-if="budgetExhaustedReason">
                    <span
                        >{{ message.errorCode
                        }}<span v-if="budgetExhaustedDimension">
                            (budgetDimension={{ budgetExhaustedDimension }})</span
                        >: {{ budgetExhaustedReason }}</span
                    >
                    <span data-testid="message-budget-exhausted-hint" class="text-muted-foreground">
                        {{ t("chat.budgetExhaustedHint") }}
                    </span>
                </template>
                <template v-else-if="resourceExhausted">
                    <span data-testid="message-resource-exhausted">{{
                        resourceExhaustedText
                    }}</span>
                    <span
                        data-testid="message-resource-exhausted-hint"
                        class="text-muted-foreground"
                    >
                        {{ t("chat.resourceExhaustedHint") }}
                    </span>
                </template>
                <template v-else-if="noProgressReason">
                    <span>{{ message.errorCode }}: {{ noProgressReason }}</span>
                    <span data-testid="message-no-progress-hint" class="text-muted-foreground">
                        {{ t("chat.budgetExhaustedHint") }}
                    </span>
                </template>
                <template v-else-if="recoverableError">
                    <ErrorRecoveryNotice
                        class="w-full border-0 bg-transparent p-0"
                        testid="message-error-recovery"
                        title-testid="message-error-recovery-target"
                        :title="failureTargetPrefix"
                        :code="message.errorCode ?? ''"
                        :copy="t(recoverableError.copyKey)"
                        :actions="recoveryActions"
                        :alternative="recoveryAlternative"
                        :detail="message.error"
                        @action="handleErrorRecovery"
                    />
                </template>
                <template v-else-if="noRecipientRefusal">
                    <span data-testid="message-no-recipient">{{ t("chat.noRecipient") }}</span>
                    <span data-testid="message-no-recipient-hint" class="text-muted-foreground">
                        {{ t("chat.noRecipientHint") }}
                    </span>
                </template>
                <template v-else-if="rebindRequiredRefusal">
                    <span data-testid="message-rebind-required">{{
                        t("chat.rebindRequired")
                    }}</span>
                    <span data-testid="message-rebind-required-hint" class="text-muted-foreground">
                        {{ t("chat.rebindRequiredHint") }}
                    </span>
                </template>
                <template v-else-if="ambiguousTerminal">
                    <div class="min-w-0 space-y-1" data-testid="message-ambiguous-terminal">
                        <p>{{ streamErrorCopy }}</p>
                        <p class="text-muted-foreground">
                            {{ t("chat.ambiguousNoRetry") }}
                        </p>
                        <div class="flex flex-wrap items-center gap-x-3 gap-y-1">
                            <button
                                type="button"
                                class="inline-flex items-center gap-1 font-medium text-primary underline-offset-2 hover:underline"
                                data-testid="message-ambiguous-settings"
                                @click="openProviderSettings"
                            >
                                <Settings class="size-3" aria-hidden="true" />
                                {{ t("chat.ambiguousOpenSettings") }}
                            </button>
                            <button
                                type="button"
                                class="inline-flex items-center gap-1 font-medium text-primary underline-offset-2 hover:underline"
                                data-testid="message-ambiguous-new-session"
                                @click="startNewSession"
                            >
                                <Plus class="size-3" aria-hidden="true" />
                                {{ t("chat.ambiguousNewSession") }}
                            </button>
                            <button
                                type="button"
                                class="inline-flex items-center gap-1 font-medium text-primary underline-offset-2 hover:underline"
                                data-testid="message-ambiguous-tasks"
                                @click="openWorkspaceTasks"
                            >
                                <ClipboardList class="size-3" aria-hidden="true" />
                                {{ t("chat.ambiguousOpenTasks") }}
                            </button>
                        </div>
                    </div>
                </template>
                <template v-else>
                    <span :title="message.error" data-testid="message-stream-error">
                        <span
                            v-if="failureTargetPrefix"
                            class="mr-1 font-medium"
                            data-testid="message-stream-error-target"
                            >{{ failureTargetPrefix }}</span
                        >{{ streamErrorCopy }}</span
                    >
                </template>
                <button
                    v-if="canRetry && !recoverableError"
                    type="button"
                    class="font-medium underline underline-offset-2 hover:no-underline"
                    data-testid="message-retry-button"
                    @click="emit('retry', message.id)"
                >
                    {{ t("common.retry") }}
                </button>
            </div>

            <!--
                PLAN-0572 / BL-555 G3：持久化快照被 CP 截断时（ToolCallSnapshotService.MAX_CALLS）
                明示「可见 N / 共 M」，避免用户把截断列表当成全部调用。
                `toolCallsTotal` 缺失时回落到当前数组长度（不显示 0/0 这类假数字）。
            -->
            <div
                v-if="toolCallsTruncated"
                class="mt-1.5 rounded-md border border-border/60 bg-muted/20"
                data-testid="tool-calls-truncation-notice"
            >
                <button
                    type="button"
                    class="flex w-full items-center gap-1.5 px-2 py-1 text-left text-xs text-muted-foreground transition-colors hover:bg-accent/40"
                    :aria-expanded="toolCallsExpanded"
                    data-testid="tool-calls-truncation-toggle"
                    @click="toolCallsExpanded = !toolCallsExpanded"
                >
                    <span class="shrink-0 font-medium text-foreground">
                        {{ t("chat.toolCallsTruncationTitle") }}
                    </span>
                    <span class="min-w-0 flex-1 truncate">
                        {{
                            t("chat.toolCallsTruncationNotice", {
                                visible: message.toolCalls?.length ?? 0,
                                total: message.toolCallsTotal ?? message.toolCalls?.length ?? 0,
                            })
                        }}
                    </span>
                    <ChevronDown
                        class="size-3.5 shrink-0 transition-transform"
                        :class="toolCallsExpanded ? 'rotate-180' : ''"
                        aria-hidden="true"
                    />
                </button>
                <!--
                    展开体：说明「更早的调用未持久化、界面无法还原」，并指向 run trace
                    （唯一可读的完整清单）。不伪造卡片 —— 未持久化的调用没有可读数据。
                -->
                <div
                    v-if="toolCallsExpanded"
                    class="border-t border-border/60 px-2 py-1.5 text-xs text-muted-foreground"
                    data-testid="tool-calls-truncation-body"
                >
                    <p>{{ t("chat.toolCallsTruncationDetail") }}</p>
                    <p v-if="message.runId" class="mt-1">
                        {{ t("chat.toolCallsTruncationTraceHint") }}
                        <ShortIdText :uuid="message.runId" />
                    </p>
                </div>
            </div>

            <div
                class="invisible mt-0.5 flex items-center gap-2 opacity-0 transition-opacity group-hover/message:visible group-hover/message:opacity-100 group-focus-within/message:visible group-focus-within/message:opacity-100"
                :class="isUser ? 'justify-end' : 'justify-start'"
            >
                <span class="px-1 text-xs text-muted-foreground">{{ timestamp }}</span>
                <button
                    v-if="canDelete"
                    type="button"
                    data-testid="message-delete-button"
                    class="p-1 rounded text-xs text-muted-foreground hover:text-destructive transition-colors"
                    :aria-label="t('chat.deleteMessage')"
                    @click="handleDelete"
                >
                    <Trash2 class="size-3" aria-hidden="true" />
                </button>
                <button
                    v-if="canCreateBranch"
                    type="button"
                    data-testid="message-branch-button"
                    class="p-1 rounded text-xs text-muted-foreground hover:text-primary transition-colors"
                    :aria-label="t('chat.branchFromMessage')"
                    :disabled="branchBusy || isStreaming"
                    :aria-busy="branchBusy"
                    @click="emit('branch', message.id)"
                >
                    <GitBranch class="size-3" />
                </button>
                <VoiceOutput
                    v-if="!isUser && !isSystem"
                    :text="message.parts ? getTextContent() : message.content"
                />
            </div>
        </MessageContent>
        <AttachmentPreviewDialog
            v-if="previewAttachment"
            :open="previewOpen"
            :attachment="previewAttachment"
            :url="attachmentUrl(previewAttachment)"
            @update:open="previewOpen = $event"
        />
    </MessageRoot>
</template>
