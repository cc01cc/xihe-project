import { computed, nextTick, ref, watch, type Ref } from "vue";
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import { toast } from "vue-sonner";
import { useAgentStore } from "../../../../stores/agent";
import { useAuthStore } from "../../../../stores/auth";
import { useChatStore } from "../stores/chat.ts";
import { ApiError } from "../../../../composables/api";
import { logger } from "../../../../lib/logger";
import { presentCauseError } from "../../../../lib/errorMessages";
import { standaloneChatPath, workspaceSessionPath } from "../../../../lib/routes";
import type { ApprovalDecisionEnvelope, ApprovalRequest, Message } from "../../../../types";
import { presentApprovalTarget } from "../components/approval-modal/approvalDetailsPresentation";
import { encodeComposeDeeplink } from "./useComposeDeeplink";
import { isTerminalRunStatus, runStateLabelKey } from "../runStateView";

/**
 * 多路审批（串行弹卡 / 重开 pill / 决定提交）（task-1098 从 `ChatPanel.vue` 逐字外移）。
 */
export function useChatApprovals(opts: {
    sessionId: () => string;
    messages: Ref<Message[]>;
    refreshFollowUpQueue: (sessionId: string) => Promise<void>;
    refreshDispatchQueue: (sessionId: string) => Promise<void>;
    dispatchQueueLength: () => number;
}) {
    const { t } = useI18n();
    const agentStore = useAgentStore();
    const authStore = useAuthStore();
    const chatStore = useChatStore();
    const router = useRouter();

    /**
     * PLAN-0665 M2 D5：多路审批**串行**（按 run 创建序逐个弹；首卡显示「1/N 待批」）。
     * store 的 `pendingApprovals` 是 CP 按到达顺序推送的队列，所以这里保留其稳定顺序、只取队首。
     */
    const sessionPendingApprovals = computed(() =>
        agentStore.agentState.pendingApprovals.filter(
            (approval) =>
                approval.sessionId === opts.sessionId() &&
                (approval.state === undefined ||
                    approval.state === "pending" ||
                    approval.state === "dispatch_unknown"),
        ),
    );
    const pendingApproval = computed(() => sessionPendingApprovals.value[0] ?? null);
    const approvalSubmitting = ref(false);
    const approvalError = ref<string | null>(null);
    const dismissedRequestIds = ref(new Set<string>());
    const showApproval = computed(() => {
        const approval = pendingApproval.value;
        if (!approval) return false;
        if (approval.state === "dispatch_unknown") return true;
        return !dismissedRequestIds.value.has(approval.requestId);
    });

    /**
     * PLAN-0631 M1-C: a decision that can no longer be taken must not keep asking for one.
     *
     * The reopen pill is a shortcut back into the modal; once the approval's Run has reached a
     * terminal state the decision is moot, so the pill is retired. The check reads the Run's own
     * assistant message — the same local view the transcript renders — and never guesses.
     */
    const approvalRunIsTerminal = computed(() => {
        const approval = pendingApproval.value;
        if (!approval) return false;
        return opts.messages.value.some(
            (message) =>
                message.role === "assistant" &&
                message.runId === approval.runId &&
                (isTerminalRunStatus(message.runStatus) ||
                    isTerminalRunStatus(message.terminalOutcome)),
        );
    });
    const showReopenPill = computed(() => {
        const approval = pendingApproval.value;
        return (
            approval !== null &&
            !showApproval.value &&
            dismissedRequestIds.value.has(approval.requestId) &&
            !approvalRunIsTerminal.value
        );
    });

    /** BL-328：Escape/遮罩关闭审批卡后的焦点落点（触发控件）。 */
    const reopenPillRef = ref<HTMLButtonElement | null>(null);

    /**
     * BL-328：Escape/遮罩关闭审批卡后，焦点必须**回到触发控件**（重开 pill），而不是掉到 `<body>`。
     */
    function handleApprovalDismiss() {
        const approval = pendingApproval.value;
        if (!approval) return;
        dismissedRequestIds.value.add(approval.requestId);
        void nextTick(() => reopenPillRef.value?.focus());
    }

    function reopenApproval() {
        const approval = pendingApproval.value;
        if (!approval) return;
        dismissedRequestIds.value.delete(approval.requestId);
        // 卡片自身在 `show` 变 true 时把焦点放到主操作（ApprovalModal.focusMainAction），这里不抢。
    }

    // PLAN-0676 T3（BL-333）：另一页/另一个浏览器已经决定了这张审批 —— 本页刚把卡片撤掉，
    // 这里补一句可见的解释。否则卡片"凭空消失"会让用户以为是 bug。
    watch(
        () => agentStore.approvalResolvedElsewhere,
        (signal) => {
            if (!signal) return;
            toast.info(t("workspace.approvalResolvedElsewhere"));
            agentStore.approvalResolvedElsewhere = null;
        },
    );

    watch(pendingApproval, (approval, previous) => {
        if (previous && (!approval || approval.requestId !== previous.requestId)) {
            dismissedRequestIds.value.delete(previous.requestId);
        }
        if (approval) {
            void opts.refreshFollowUpQueue(opts.sessionId());
        }
    });

    /** Classification authority hint (server still enforces): workspace OWNER / instance ADMIN. */
    const canClassifyApproval = computed(() => authStore.canClassifyTools);

    /**
     * PLAN-0631 D31-03/D31-01: the waiting-for-approval wording comes from the single
     * `runStateView` resolver, so the in-stream status row and the composer pill can never
     * drift into two different sentences. Both surfaces read the same `pendingApproval`
     * computed; only the wording source is shared with the resolver.
     */
    const approvalWaitingLabel = computed(() => {
        const key = runStateLabelKey("awaiting_approval");
        return key ? t(key) : t("chat.runState.awaitingApproval");
    });

    function approveTool(toolId: string) {
        agentStore.approveTool(toolId);
    }

    function rejectTool(toolId: string) {
        agentStore.rejectTool(toolId);
    }

    /**
     * task-2283: an expired request can only be re-initiated by the user. Prefill the original
     * session composer through the existing `?compose=` deeplink; never auto-send.
     */
    function reopenExpiredApproval(approval: ApprovalRequest): void {
        const target =
            presentApprovalTarget(approval.details).trim() || t("chat.approvalTargetUnspecified");
        const workspaceId = approval.workspaceId ?? authStore.currentWorkspaceId ?? "";
        const path = workspaceId
            ? workspaceSessionPath(workspaceId, approval.sessionId)
            : standaloneChatPath(approval.sessionId);
        void router.push({
            path,
            query: {
                compose: encodeComposeDeeplink({
                    text: t("chat.approvalExpiredRecompose", { target }),
                    sessionId: approval.sessionId,
                }),
            },
        });
    }

    async function decideApproval(submission: ApprovalDecisionEnvelope) {
        const approval = pendingApproval.value;
        if (!approval || approvalSubmitting.value) return;
        // Drop a stale continuation: only the currently actionable request may be decided.
        if (submission.requestId !== approval.requestId) return;

        approvalSubmitting.value = true;
        approvalError.value = null;
        try {
            const { decision, feedback, layer, rule } = submission;
            const response = await agentStore.decideApproval(approval.requestId, {
                decision,
                ...(feedback === undefined ? {} : { feedback }),
                ...(layer === undefined ? {} : { layer }),
                ...(rule === undefined ? {} : { rule }),
            });
            if (response.status === "queued") {
                // task-161：决定已作出、等执行槽——不是 accepted。
                dismissedRequestIds.value.add(approval.requestId);
                await opts.refreshDispatchQueue(approval.sessionId);
            } else if (response.status === "accepted" || response.status === "already_decided") {
                chatStore.invalidateRunRecovery(approval.sessionId, approval.runId);
                if (opts.dispatchQueueLength() > 0) {
                    await opts.refreshDispatchQueue(approval.sessionId);
                }
            }
        } catch (err) {
            // task-45：兜底从英文硬编码改为本地化文案（这一处原本会漏出英文）。
            const message = presentCauseError(t, err, t("errors.requestFailed")).copy;
            if (err instanceof ApiError && err.problem.code === "APPROVAL_EXPIRED") {
                // PLAN-0663 M2/T2.1: the store already retired the expired request, so the modal
                // is gone — explain it with a NON-modal notice instead. task-2283 adds the
                // user-driven recovery path; the notice itself never resends the request.
                toast.error(t("chat.approvalExpiredNotice"), {
                    action: {
                        label: t("chat.approvalExpiredRecover"),
                        onClick: () => reopenExpiredApproval(approval),
                    },
                });
            } else {
                approvalError.value = message;
            }
            logger.error("Failed to submit chat approval decision", err);
        } finally {
            approvalSubmitting.value = false;
        }
    }

    function resetApprovals(): void {
        approvalSubmitting.value = false;
        approvalError.value = null;
        dismissedRequestIds.value = new Set<string>();
    }

    return {
        sessionPendingApprovals,
        pendingApproval,
        approvalSubmitting,
        approvalError,
        dismissedRequestIds,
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
        reopenExpiredApproval,
        resetApprovals,
    };
}
