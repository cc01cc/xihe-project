/**
 * 委派（delegation spawn）的表单状态、202 审批挂起与批准后重放。
 * 来源：InputArea.vue（task-1584 结构拆分，状态机与幂等键语义原样搬迁，无行为变更）。
 */
import { ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import type { DelegationBudgetView, DelegationPrincipal } from "../DelegationDialog.vue";
import { api } from "../../../../../composables/api";
import { logger } from "../../../../../lib/logger";

export function useDelegationSpawn(deps: {
    sessionId: () => string;
    workspaceId: () => string | undefined | null;
    resolvedApprovals: () => Record<string, { state?: string } | undefined>;
}) {
    const { t } = useI18n();

    const delegationOpen = ref(false);
    const delegationSubmitting = ref(false);
    const delegationPrincipals = ref<DelegationPrincipal[]>([]);
    const delegationBudget = ref<DelegationBudgetView | null>(null);
    /** Bound to one pending spawn attempt so the 202 replay reuses the SAME Idempotency-Key. */
    const delegationIdempotencyKey = ref<string | null>(null);
    const pendingApprovalRequestId = ref<string | null>(null);
    /** The payload waiting behind an approval (re-posted with its grant header when approved). */
    const delegationPending = ref<{ principalId: string; task: string } | null>(null);

    async function refreshDelegationBudget() {
        try {
            delegationBudget.value = await api.delegationUsage(deps.sessionId());
        } catch (error) {
            logger.warn("failed to read delegation usage", error);
            delegationBudget.value = null;
        }
    }

    async function openDelegation() {
        delegationOpen.value = true;
        delegationIdempotencyKey.value = null;
        pendingApprovalRequestId.value = null;
        delegationPending.value = null;
        void refreshDelegationBudget();
        // Principals for the picker (bound && enabled); the budget row reads GET /delegation-usage
        // above so the dialog opens with the real usage of this Session's delegation root.
        try {
            const workspaceId = deps.workspaceId();
            if (!workspaceId) return;
            const agents = await api.getWorkspaceAgents(workspaceId);
            delegationPrincipals.value = agents
                .filter((agent) => agent.bound && !agent.disabled)
                .map((agent) => ({ principalId: agent.principalId, name: agent.name }));
        } catch (error) {
            logger.warn("failed to load delegation principals", error);
            delegationPrincipals.value = [];
        }
    }

    /**
     * PLAN-0655 T1.4: POST /delegation-spawn with a stable Idempotency-Key per attempt. 201 finishes
     * the delegation; 202 parks it behind the existing approval flow (CP already emits the SSE
     * approval_request on this session, so the normal approval card renders it) and the watcher below
     * replays with the grant header once the card resolves it.
     */
    async function submitDelegation(
        payload: { principalId: string; task: string },
        approvalRequestId?: string,
    ) {
        delegationSubmitting.value = true;
        try {
            delegationIdempotencyKey.value ??= crypto.randomUUID();
            const answer = await api.delegationSpawn(
                deps.sessionId(),
                { agentPrincipalId: payload.principalId, task: payload.task },
                delegationIdempotencyKey.value,
                approvalRequestId,
            );
            if ("approvalRequestId" in answer) {
                pendingApprovalRequestId.value = answer.approvalRequestId;
                delegationPending.value = payload;
                toast.info(t("chat.delegation.approvalPending"));
                return;
            }
            toast.success(t("chat.delegation.created"));
            delegationIdempotencyKey.value = null;
            pendingApprovalRequestId.value = null;
            delegationPending.value = null;
            delegationOpen.value = false;
            void refreshDelegationBudget();
            // T1.5: answer.childSessionId / rootSessionId feed the session tree + badge surface.
        } catch (error) {
            logger.error("delegation spawn failed", error);
            toast.error(t("chat.delegation.submitFailed"));
        } finally {
            delegationSubmitting.value = false;
        }
    }

    function handleDelegationSubmit(payload: { principalId: string; task: string }) {
        void submitDelegation(payload);
    }

    // The approval card resolves decisions into the agent store; watch OUR pending id so the human
    // never repeats the form after granting (same Idempotency-Key => no second budget spend).
    watch(
        () =>
            pendingApprovalRequestId.value
                ? deps.resolvedApprovals()[pendingApprovalRequestId.value]?.state
                : undefined,
        (state) => {
            if (!pendingApprovalRequestId.value) return;
            if (state === "approved" && delegationPending.value) {
                void submitDelegation(delegationPending.value, pendingApprovalRequestId.value);
            } else if (state === "rejected" || state === "expired") {
                pendingApprovalRequestId.value = null;
                delegationPending.value = null;
                delegationIdempotencyKey.value = null;
                toast.error(t("chat.delegation.approvalRejected"));
            }
        },
    );

    return {
        delegationOpen,
        delegationSubmitting,
        delegationPrincipals,
        delegationBudget,
        pendingApprovalRequestId,
        openDelegation,
        handleDelegationSubmit,
    };
}
