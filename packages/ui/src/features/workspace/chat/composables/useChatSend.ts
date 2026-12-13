import { ref, type Ref } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import { toast } from "vue-sonner";
import { useAuthStore } from "../../../../stores/auth";
import { useChatStore } from "../stores/chat.ts";
import { useSessionStore } from "../../../../stores/session";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { api } from "../../../../composables/api";
import { logger } from "../../../../lib/logger";
import { presentCauseError } from "../../../../lib/errorMessages";
import { isWorkspaceLessRoute } from "../workspaceLess";
import type { AttachmentFile, Message } from "../../../../types";

export const MESSAGE_ONLY_NO_RECIPIENT_RECEIPT = "message-only-no-recipient" as const;

export interface MessageOnlyNoRecipientReceipt {
    kind: typeof MESSAGE_ONLY_NO_RECIPIENT_RECEIPT;
}

export type MessageWithSendReceipt = Message & {
    sendReceipt?: MessageOnlyNoRecipientReceipt;
};

/** 一次 send 的完整载荷：位置参数到 6 个后收成对象，分支/代发/CC/TO 不再靠位置记忆。 */
export interface ChatSendPayload {
    content: string;
    attachments?: AttachmentFile[];
    branchIdOverride?: string;
    speakAsParticipantId?: string;
    cc?: string[];
    toParticipantIds?: string[];
}

interface SendTargetResult {
    participantId?: string;
}

/**
 * 发送闭环、分支与删除。
 *
 * <p>参数位与显式转接是防线（代发 id 被当成 branchId 的静默错位），
 * 所以 `handleSend` / `onInputSend` / `submitMessage` 必须留在同一个文件里。</p>
 */
export function useChatSend(opts: {
    sessionId: () => string;
    isStreaming: () => boolean;
    selectedBranchId: Ref<string | null>;
    messages: Ref<Message[]>;
    route: unknown;
    inputComponent: Ref<unknown>;
    streamComponent: Ref<unknown>;
    pendingProviderBindingSend: Ref<ChatSendPayload | null>;
    guardProviderBinding: (
        sessionId: string,
        toParticipantIds?: string[],
        speakAsParticipantId?: string,
    ) => Promise<boolean>;
    isSteerMode: () => boolean;
    steer: (content: string, attachments?: AttachmentFile[]) => Promise<void>;
}) {
    const t = useT();
    const chatStore = useChatStore();
    const authStore = useAuthStore();
    const sessionStore = useSessionStore();
    const participantsStore = useSessionParticipantsStore();
    const inputRef = opts.inputComponent as Ref<{ clearDraft?: () => void } | null>;
    const stream = opts.streamComponent as Ref<{
        sendMessage?: (
            content: string,
            options: Record<string, unknown>,
        ) => Promise<{
            runId?: string;
            runIds?: string[];
            messageId?: string;
            status: Message["runStatus"];
            notifiedTargets?: SendTargetResult[];
            failedTargets?: SendTargetResult[];
            deferredTargets?: SendTargetResult[];
            suppressedTargets?: SendTargetResult[];
        } | null>;
        stopStreaming?: () => void;
    } | null>;

    const creatingBranchForMessageId = ref<string | null>(null);
    const pendingBranchKeys = new Map<string, string>();

    /**
     * 首条消息发出后把该会话重读一次。
     *
     * <p>CP 在首条消息落库的同一事务、同一 Session 行锁内把默认标题改成规则派生标题 ⇒
     * `POST /chat` 返回 202 时新标题已经 durable，但仓库里没有 session-updated SSE 事件 ⇒
     * 侧栏要刷新页面或切会话才看到新名字。标题是已 durable 的事实，UI 只欠一次重读。</p>
     *
     * <p>失败只留痕、不弹错：标题在 durable 侧已经改好，一次 cosmetic 重读失败不值得打断用户。</p>
     */
    const sessionRereadsAfterFirstMessage = new Set<string>();

    /**
     * Only an explicit Agent recipient (through TO or speak-as) can create a Run. TO/CC absent means
     * a plain conversation message, and a human-only TO is notification only, so neither may be
     * blocked by the provider-binding guard.
     */
    function targetsAgentRun(
        sessionId: string,
        toParticipantIds?: string[],
        speakAsParticipantId?: string,
    ): boolean {
        const roster =
            participantsStore.sessionId === sessionId ? participantsStore.participants : null;
        const isActiveAgent = (participantId: string) =>
            roster?.some(
                (participant) =>
                    participant.participantId === participantId &&
                    participant.principalKind === "AGENT" &&
                    !participant.disabledAt,
            ) ?? true;
        if (toParticipantIds?.length) return toParticipantIds.some(isActiveAgent);
        if (!speakAsParticipantId) return false;
        return isActiveAgent(speakAsParticipantId);
    }

    function rereadSessionAfterFirstMessage(sessionId: string, hadNoMessages: boolean): void {
        if (!hadNoMessages || sessionRereadsAfterFirstMessage.has(sessionId)) return;
        sessionRereadsAfterFirstMessage.add(sessionId);
        void sessionStore.loadSession(sessionId).catch((cause: unknown) => {
            logger.warn("Re-reading the session after its first message failed", {
                sessionId,
                cause,
            });
        });
    }

    async function handleSend(payload: ChatSendPayload) {
        const {
            content,
            attachments,
            branchIdOverride,
            speakAsParticipantId,
            cc,
            toParticipantIds,
        } = payload;
        const id = opts.sessionId();
        if (!id) return;
        if (opts.isStreaming()) return;
        // The provider guard belongs to the Agent-Run path only. A message with no TO/CC
        // (or a human-only TO) must land as a message and never open a model-binding dialog.
        if (
            targetsAgentRun(id, toParticipantIds, speakAsParticipantId) &&
            !(await opts.guardProviderBinding(id, toParticipantIds, speakAsParticipantId))
        ) {
            opts.pendingProviderBindingSend.value = {
                content,
                attachments,
                branchIdOverride,
                speakAsParticipantId,
                cc,
                toParticipantIds,
            };
            return;
        }
        let branchId: string | undefined =
            branchIdOverride ?? opts.selectedBranchId.value ?? undefined;
        if (!branchId) {
            try {
                await chatStore.loadSessionBranches(id);
                branchId = branchIdOverride ?? chatStore.getSelectedBranchId(id) ?? undefined;
            } catch (cause) {
                logger.error("Failed to load branch selector before Chat submission", cause);
                toast.error(t("chat.branchLoadFailed"));
                return;
            }
        }
        if (!branchId) {
            toast.error(t("chat.branchLoadFailed"));
            return;
        }

        await submitMessage({
            content,
            attachments,
            branchId,
            // 代发通路保持原样：composer 不提供入口，但显式传入的 `asParticipantId` 仍按契约下发。
            asParticipantId: speakAsParticipantId,
            cc,
            toParticipantIds,
        });
    }

    async function submitMessage(input: {
        content: string;
        attachments?: AttachmentFile[];
        branchId: string;
        asParticipantId?: string;
        cc?: string[];
        toParticipantIds?: string[];
    }) {
        const { content, branchId, asParticipantId, cc, toParticipantIds } = input;
        let { attachments } = input;
        const hadExplicitRecipient = Boolean(
            toParticipantIds?.length ||
            cc?.length ||
            asParticipantId ||
            /(?:^|\s)@all(?=\s|$)/i.test(content),
        );
        if (!authStore.canWriteWorkspace) {
            toast.error(t("workspace.viewerReadOnly"));
            return;
        }
        /*
         * 独立会话（无工作区）发送前的兜底剥离：TO/CC 与代发已放开，附件仍然剥，
         * 且剥掉要明确告诉用户。
         */
        if (isWorkspaceLessRoute(opts.route as never)) {
            const dropped = { attachments: (attachments ?? []).length };
            if (dropped.attachments > 0) {
                logger.warn("[task-49] workspace-less Session 不支持附件，已丢弃", dropped);
                toast.warning(t("chat.input.workspaceLessDropped"));
                attachments = undefined;
            }
        }
        const id = opts.sessionId();
        // 首条消息的判据必须在发送之前取（发送后乐观消息已入表）。
        const hadNoMessages = opts.messages.value.length === 0;

        const fileIds = attachments
            ?.map((a) => a.fileId)
            .filter((fileId): fileId is string => fileId !== undefined);
        const result = await stream.value?.sendMessage?.(content, {
            branchId,
            attachments: fileIds,
            asParticipantId,
            cc,
            toParticipantIds,
        });
        if (!result) return;

        // Prefer CP's target buckets when present; fall back to the explicit request set and
        // whether a run was actually admitted. The UI must not infer "no recipient" from copy
        // or from an empty composer alone.
        const hadServerRecipient = Boolean(
            result.runIds?.length ||
            result.notifiedTargets?.length ||
            result.failedTargets?.length ||
            result.deferredTargets?.length ||
            result.suppressedTargets?.length,
        );
        const hadRecipient = hadExplicitRecipient || hadServerRecipient;
        // `runId` absent is CP's message-only response (202 { status:"message_only", runId:null }).
        // Keep that message durable-looking without inventing a run or a streaming bubble.
        const messageOnly = !result.runId && !result.runIds?.length;
        if (!messageOnly) {
            // Keep this run's client-side transcript through the post-terminal history refresh.
            chatStore.adoptRunId(id, result.runId);
        }

        const userMessageId = result.messageId ?? crypto.randomUUID();
        const existingUserMessage = chatStore
            .getMessages(id)
            .find((message) => message.id === userMessageId);
        if (existingUserMessage) {
            // A retry reuses the durable failed Message row.
            existingUserMessage.runId = result.runId;
            existingUserMessage.runStatus = messageOnly ? undefined : result.status;
        } else {
            chatStore.markClientOwned(id, userMessageId);
            chatStore.addMessage(id, {
                id: userMessageId,
                sessionId: id,
                role: "user",
                content,
                timestamp: new Date().toISOString(),
                branchId,
                attachments,
                runId: result.runId,
                runStatus: messageOnly ? undefined : result.status,
                // A `speakAs` message is attributed to the chosen identity.
                ...(asParticipantId ? { participantId: asParticipantId } : {}),
                // 乐观消息直接写 durable 形状（`{to[], cc[]}`）。
                ...(toParticipantIds?.length || (cc?.length ?? 0) > 0
                    ? { delivery: { to: toParticipantIds ?? [], cc: cc ?? [] } }
                    : {}),
            });
        }
        if (messageOnly) {
            await refreshMessageOnly(id, branchId, userMessageId);
        }
        const currentUserMessage = chatStore
            .getMessages(id)
            .find((message) => message.id === userMessageId);
        if (currentUserMessage) {
            if (messageOnly && !hadRecipient) {
                (currentUserMessage as MessageWithSendReceipt).sendReceipt = {
                    kind: MESSAGE_ONLY_NO_RECIPIENT_RECEIPT,
                };
            } else {
                delete (currentUserMessage as MessageWithSendReceipt).sendReceipt;
            }
        }
        inputRef.value?.clearDraft?.();
        // 首条消息落库即命名 ⇒ 这一次重读把新标题带回侧栏。
        rereadSessionAfterFirstMessage(id, hadNoMessages);
    }

    /**
     * A message-only send returns before any Run exists, so no terminal SSE event will refresh the
     * transcript. Re-read this one durable message and merge the server projection; failure is
     * cosmetic because the 202 already proved the row committed.
     */
    async function refreshMessageOnly(sessionId: string, branchId: string, messageId: string) {
        try {
            const page = await api.getMessages(sessionId, branchId, { limit: 50 });
            const rows = Array.isArray(page) ? page : (page.messages ?? page.items ?? []);
            const persisted = rows.find((message) => message.id === messageId);
            const current = chatStore
                .getMessages(sessionId)
                .find((message) => message.id === messageId);
            if (!persisted || !current) return;
            current.content = persisted.content;
            current.timestamp = persisted.createdAt;
            current.runId = persisted.runId;
            current.runStatus = persisted.runStatus as Message["runStatus"];
            current.delivery = persisted.delivery ?? undefined;
            current.participantId = persisted.participantId ?? undefined;
        } catch (cause) {
            logger.warn("Re-reading the message-only send failed", { sessionId, messageId, cause });
        }
    }

    async function handleRetry(messageId: string) {
        const index = opts.messages.value.findIndex((message) => message.id === messageId);
        if (index < 0) return;
        let userMessage: Message | undefined;
        for (let cursor = index - 1; cursor >= 0; cursor -= 1) {
            if (opts.messages.value[cursor]?.role === "user") {
                userMessage = opts.messages.value[cursor];
                break;
            }
        }
        if (!userMessage) return;
        await retryOriginalMessage(userMessage);
    }

    /**
     * Retry the failed send itself. The CP reuses the already-durable user Message when
     * content / branch / attachments / delivery match the newest failed trace.
     */
    async function retryFailedSend(messageId: string) {
        const userMessage = opts.messages.value.find((message) => message.id === messageId);
        if (!userMessage) return;
        await retryOriginalMessage(userMessage);
    }

    /**
     * Retry is the same delivery, not a fresh plain message. Losing TO/CC here would silently
     * downgrade an Agent run into message-only and skip the addressed-Agent model guard.
     */
    async function retryOriginalMessage(userMessage: Message) {
        const delivery = userMessage.delivery;
        await handleSend({
            content: userMessage.content,
            attachments: userMessage.attachments,
            branchIdOverride: userMessage.branchId,
            speakAsParticipantId: userMessage.participantId ?? undefined,
            cc: delivery?.cc,
            toParticipantIds: delivery?.to,
        });
    }

    async function handleCreateBranch(anchorMessageId: string) {
        const sessionId = opts.sessionId(),
            sourceBranchId = opts.selectedBranchId.value;
        if (
            !sessionId ||
            !sourceBranchId ||
            opts.isStreaming() ||
            creatingBranchForMessageId.value
        ) {
            return;
        }

        const keyScope = `${sessionId}:${sourceBranchId}:${anchorMessageId}`;
        const idempotencyKey = pendingBranchKeys.get(keyScope) ?? crypto.randomUUID();
        pendingBranchKeys.set(keyScope, idempotencyKey);
        creatingBranchForMessageId.value = anchorMessageId;
        try {
            const created = await api.createSessionBranch(
                sessionId,
                { sourceBranchId, anchorMessageId },
                idempotencyKey,
            );
            if (opts.sessionId() !== sessionId) return;
            await chatStore.loadSessionBranches(sessionId);
            chatStore.selectBranch(sessionId, created.branchId);
            pendingBranchKeys.delete(keyScope);
            toast.success(t("chat.branchCreated"));
        } catch (cause) {
            const message = presentCauseError(
                widenTranslate(t),
                cause,
                t("chat.branchCreateFailed"),
            ).copy;
            logger.error("Failed to create Session branch", cause);
            toast.error(message);
        } finally {
            if (opts.sessionId() === sessionId) creatingBranchForMessageId.value = null;
        }
    }

    async function handleDeleteMessage(messageId: string) {
        try {
            await api.deleteMessage(opts.sessionId(), messageId);
            chatStore.deleteMessage(opts.sessionId(), messageId);
        } catch (err) {
            logger.error("Failed to delete message", err);
        }
    }

    /**
     * 输入框的 `send` 事件带第三/第四参数（代发 / to）；`handleSend` 的第三个位置是
     * `branchIdOverride`，所以这里显式转接，避免静默错位。参数位必须留着。
     */
    function onInputSend(payload: ChatSendPayload): Promise<void> {
        // steer 模式下 composer 的 send 改道插话。
        if (opts.isSteerMode()) return opts.steer(payload.content, payload.attachments);
        return handleSend(payload);
    }

    function stopStreaming() {
        stream.value?.stopStreaming?.();
    }

    function resetSend(): void {
        creatingBranchForMessageId.value = null;
    }

    return {
        creatingBranchForMessageId,
        handleSend,
        submitMessage,
        handleRetry,
        retryFailedSend,
        handleCreateBranch,
        handleDeleteMessage,
        onInputSend,
        stopStreaming,
        resetSend,
    };
}
