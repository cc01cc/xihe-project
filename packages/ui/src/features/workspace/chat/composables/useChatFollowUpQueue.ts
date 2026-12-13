import { computed, ref, watch, type Ref } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import { toast } from "vue-sonner";
import { useAuthStore } from "../../../../stores/auth";
import { useConfigStore } from "../../../../stores/config";
import { parseLlmProfileValue } from "../../../../services/llmProviderProfile";
import { resolveChatModelSource } from "../modelDisplay";
import { useChatStore } from "../stores/chat.ts";
import { api, type ApiFollowUpQueueSnapshot } from "../../../../composables/api";
import { logger } from "../../../../lib/logger";
import { causeErrorToastText } from "../../../../lib/errorMessages";
import type { AttachmentFile, Message } from "../../../../types";

/** 一条入队载荷：composer 只交「稿 + 附件 + 稿代次」，其余位在历史上一直是占位。 */
export interface FollowUpQueuePayload {
    content: string;
    attachments?: AttachmentFile[];
    draftRevision?: number;
}

/**
 * Session Follow-up 队列。
 *
 * <p>幂等键槽、代次闸与开关队列三条写路径共用同一组 generation，必须同处一地。</p>
 */
export function useChatFollowUpQueue(opts: {
    sessionId: () => string;
    isStreaming: () => boolean;
    selectedBranchId: Ref<string | null>;
    guardProviderBinding: (sessionId: string) => Promise<boolean>;
    messages: Ref<Message[]>;
    loadSessionMessages: (sessionId: string, required?: ReadonlySet<string>) => Promise<void>;
    inputComponent: Ref<unknown>;
}) {
    const t = useT();
    const authStore = useAuthStore();
    const configStore = useConfigStore();
    const chatStore = useChatStore();
    const input = opts.inputComponent as Ref<{ clearDraft?: () => void } | null>;

    const followUpQueue = ref<ApiFollowUpQueueSnapshot | null>(null);
    const followUpQueueError = ref<string | null>(null);
    const followUpQueueSubmitting = ref(false);
    const followUpQueueContinuing = ref(false);
    const followUpQueueBusyItemId = ref<string | null>(null);

    /**
     * 每会话一个「上一次排队尝试」槽，不是「每个签名一个键」。
     *
     * <p>键的语义是「这次尝试可能已经到达 CP，重发必须复用它」—— 它只属于同一份未改动草稿的
     * 上一次尝试。按签名缓存会让「失败 → 用户放弃 → 之后又发同样内容」复用旧键，CP 按幂等键
     * 把新消息当重放（`FollowUpQueueService.enqueue`），而前端照常提示「已排队」并清稿
     * ⇒ 这条消息静默丢失。</p>
     */
    const pendingFollowUpKey = new Map<string, { signature: string; key: string; at: number }>();
    /** 键的保留窗口。超过窗口就按「新动作」处理。 */
    const FOLLOW_UP_KEY_TTL_MS = 60_000;
    // 切会话即清 —— 换回来时旧槽已无意义，也避免按会话累积。
    watch(
        () => opts.sessionId(),
        () => pendingFollowUpKey.clear(),
    );
    let followUpQueueRequestId = 0;
    let followUpQueueSubmitGeneration = 0;
    let followUpQueueActionGeneration = 0;

    const followUpQueueMode = computed(
        () =>
            opts.isStreaming() ||
            (followUpQueue.value?.outstandingCount ?? 0) > 0 ||
            followUpQueue.value?.queueState === "paused",
    );
    const followUpQueueFull = computed(() =>
        Boolean(
            followUpQueue.value &&
            followUpQueue.value.outstandingCount >= followUpQueue.value.capacityLimit,
        ),
    );
    /**
     * B1-04: "after the current turn" is only true while a run is actually live.
     * Queue mode can also mean "this session already has queued follow-ups" or
     * "the queue is paused", neither of which has a current turn to wait for.
     */
    const followUpQueueNotice = computed<"running" | "paused" | "queued" | "full" | null>(() => {
        if (followUpQueueFull.value) return "full";
        if (followUpQueue.value?.queueState === "paused") return "paused";
        if (opts.isStreaming()) return "running";
        if ((followUpQueue.value?.outstandingCount ?? 0) > 0) return "queued";
        return null;
    });

    async function refreshFollowUpQueue(sessionId: string) {
        const requestId = ++followUpQueueRequestId;
        try {
            const snapshot = await api.getFollowUpQueue(sessionId);
            if (opts.sessionId() !== sessionId || requestId !== followUpQueueRequestId) return;
            followUpQueue.value = snapshot;
            followUpQueueError.value = null;
            // Admission clears the queue's content copy; reload the owner Message so
            // the queue row can keep showing the prompt after it becomes a ChatRun.
            const missingAdmittedMessages = new Set(
                snapshot.items
                    .filter((item) => item.status === "admitted" && item.childMessageId)
                    .map((item) => item.childMessageId!)
                    .filter((messageId) => {
                        const message = opts.messages.value.find(
                            (current) => current.id === messageId,
                        );
                        return !message?.content.trim();
                    }),
            );
            if (missingAdmittedMessages.size > 0) {
                void opts.loadSessionMessages(sessionId, missingAdmittedMessages);
            }
        } catch (cause) {
            if (opts.sessionId() !== sessionId || requestId !== followUpQueueRequestId) return;
            // 瞬时面（错误条加 toast）= 本地化文案加稳定错误码。
            followUpQueueError.value = causeErrorToastText(
                widenTranslate(t),
                cause,
                t("chat.followUpQueueLoadFailed"),
            );
            logger.error("Failed to load Session Follow-up queue", cause);
        }
    }

    /**
     * `draftRevision` 由 composer 随 emit 上行，用来区分「同一份稿」与「改过又改回」。
     */
    async function handleFollowUpQueue(payload: FollowUpQueuePayload) {
        const { content, attachments, draftRevision } = payload;
        const sessionId = opts.sessionId();
        if (
            !sessionId ||
            followUpQueueSubmitting.value ||
            followUpQueueFull.value ||
            followUpQueueBusyItemId.value ||
            followUpQueueContinuing.value
        ) {
            return;
        }
        // 入队同样先补绑 —— 否则只是把 409 推迟到 run 派发时。
        if (!(await opts.guardProviderBinding(sessionId))) return;
        let branchId = opts.selectedBranchId.value;
        if (!branchId) {
            try {
                await chatStore.loadSessionBranches(sessionId);
                branchId = chatStore.getSelectedBranchId(sessionId) ?? "";
            } catch (cause) {
                logger.error("Failed to load branch selector before Follow-up enqueue", cause);
                toast.error(t("chat.branchLoadFailed"));
                return;
            }
        }
        if (opts.sessionId() !== sessionId) return;
        if (!branchId) {
            toast.error(t("chat.branchLoadFailed"));
            return;
        }

        const fileIds = (attachments ?? [])
            .map((attachment) => attachment.fileId)
            .filter((fileId): fileId is string => Boolean(fileId));
        // 幂等签名里的模型必须与 chip、发送侧读同一份来源判定。
        const modelSource = configStore.getChatModelSource(
            sessionId,
            authStore.currentWorkspaceId ?? null,
        );
        const fallbackModel = resolveChatModelSource({
            sessionBinding: configStore.getActiveModel(sessionId),
            profile: parseLlmProfileValue(configStore.mergedConfig["model-config"]?.profile),
        });
        const wireProvider =
            modelSource.status === "ready" ? modelSource.provider : fallbackModel.provider;
        const wireModel = modelSource.status === "ready" ? modelSource.model : fallbackModel.model;
        const signature = JSON.stringify([
            branchId,
            content,
            draftRevision ?? 0,
            fileIds,
            wireProvider ?? null,
            wireModel ?? null,
        ]);
        // 只有在「同一份草稿且在保留窗口内」时才复用键（= 真重试）。
        const previousAttempt = pendingFollowUpKey.get(sessionId);
        const reuseKey =
            previousAttempt !== undefined &&
            previousAttempt.signature === signature &&
            Date.now() - previousAttempt.at < FOLLOW_UP_KEY_TTL_MS;
        const idempotencyKey = reuseKey ? previousAttempt.key : crypto.randomUUID();
        pendingFollowUpKey.set(sessionId, { signature, key: idempotencyKey, at: Date.now() });
        const requestGeneration = ++followUpQueueSubmitGeneration;

        followUpQueueSubmitting.value = true;
        followUpQueueError.value = null;
        try {
            const { snapshot, replayed } = await api.enqueueFollowUpDetailed(
                sessionId,
                {
                    content,
                    ...(fileIds.length > 0 ? { attachments: fileIds } : {}),
                    branchId,
                    ...(wireProvider ? { provider: wireProvider } : {}),
                    ...(wireModel ? { model: wireModel } : {}),
                },
                idempotencyKey,
            );
            if (
                opts.sessionId() !== sessionId ||
                requestGeneration !== followUpQueueSubmitGeneration
            ) {
                return;
            }
            followUpQueue.value = snapshot;
            followUpQueueError.value = null;
            if (pendingFollowUpKey.get(sessionId)?.key === idempotencyKey) {
                pendingFollowUpKey.delete(sessionId);
            }
            if (replayed) {
                // CP 用 200 表示「命中既有幂等键」，这一条没有新建。
                toast.info(t("chat.followUpAlreadyQueued"));
            } else {
                input.value?.clearDraft?.();
                toast.success(t("chat.followUpQueued"));
            }
            void refreshFollowUpQueue(sessionId);
        } catch (cause) {
            if (
                opts.sessionId() !== sessionId ||
                requestGeneration !== followUpQueueSubmitGeneration
            ) {
                return;
            }
            const message = causeErrorToastText(
                widenTranslate(t),
                cause,
                t("chat.followUpQueueFailed"),
            );
            followUpQueueError.value = message;
            logger.error("Failed to enqueue Session Follow-up", cause);
            toast.error(message);
            void refreshFollowUpQueue(sessionId);
        } finally {
            if (requestGeneration === followUpQueueSubmitGeneration) {
                followUpQueueSubmitting.value = false;
            }
        }
    }

    async function withdrawFollowUp(queueItemId: string) {
        const sessionId = opts.sessionId();
        if (!sessionId || followUpQueueBusyItemId.value || followUpQueueContinuing.value) return;
        const requestGeneration = ++followUpQueueActionGeneration;
        followUpQueueBusyItemId.value = queueItemId;
        followUpQueueError.value = null;
        try {
            const snapshot = await api.withdrawFollowUp(sessionId, queueItemId);
            if (
                opts.sessionId() !== sessionId ||
                requestGeneration !== followUpQueueActionGeneration
            ) {
                return;
            }
            followUpQueue.value = snapshot;
            toast.success(t("chat.followUpWithdrawn"));
        } catch (cause) {
            if (
                opts.sessionId() !== sessionId ||
                requestGeneration !== followUpQueueActionGeneration
            ) {
                return;
            }
            const message = causeErrorToastText(
                widenTranslate(t),
                cause,
                t("chat.followUpQueueFailed"),
            );
            followUpQueueError.value = message;
            logger.error("Failed to withdraw Session Follow-up", cause);
            toast.error(message);
        } finally {
            if (requestGeneration === followUpQueueActionGeneration) {
                followUpQueueBusyItemId.value = null;
            }
        }
    }

    async function continueFollowUpQueue() {
        const sessionId = opts.sessionId();
        if (!sessionId || followUpQueueContinuing.value || followUpQueueBusyItemId.value) return;
        const requestGeneration = ++followUpQueueActionGeneration;
        followUpQueueContinuing.value = true;
        followUpQueueError.value = null;
        try {
            const snapshot = await api.continueFollowUpQueue(sessionId);
            if (
                opts.sessionId() !== sessionId ||
                requestGeneration !== followUpQueueActionGeneration
            ) {
                return;
            }
            followUpQueue.value = snapshot;
            toast.success(t("chat.followUpContinued"));
            void refreshFollowUpQueue(sessionId);
        } catch (cause) {
            if (
                opts.sessionId() !== sessionId ||
                requestGeneration !== followUpQueueActionGeneration
            ) {
                return;
            }
            const message = causeErrorToastText(
                widenTranslate(t),
                cause,
                t("chat.followUpQueueFailed"),
            );
            followUpQueueError.value = message;
            logger.error("Failed to continue Session Follow-up queue", cause);
            toast.error(message);
        } finally {
            if (requestGeneration === followUpQueueActionGeneration) {
                followUpQueueContinuing.value = false;
            }
        }
    }

    function resetFollowUpQueue(): void {
        followUpQueueRequestId += 1;
        followUpQueueSubmitGeneration += 1;
        followUpQueueActionGeneration += 1;
        followUpQueue.value = null;
        followUpQueueError.value = null;
        followUpQueueSubmitting.value = false;
        followUpQueueContinuing.value = false;
        followUpQueueBusyItemId.value = null;
    }

    return {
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
        resetFollowUpQueue,
    };
}
