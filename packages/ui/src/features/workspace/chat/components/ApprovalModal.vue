<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, useTemplateRef, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { getActivePinia } from "pinia";
import BaseModal from "../../../../components/shared/BaseModal.vue";
import { api } from "../../../../composables/api";
import { presentCauseError } from "../../../../lib/errorMessages";
import { bareAtom, useAuthStore } from "../../../../stores/auth";
import { logger } from "../../../../lib/logger";
import type {
    ApprovalDecisionEnvelope,
    ApprovalPolicyShape,
    ApprovalRequest,
} from "../../../../types";
import ApprovalSummary from "./approval-modal/ApprovalSummary.vue";
import ApprovalDecisionActions from "./approval-modal/ApprovalDecisionActions.vue";
import ApprovalClassifyForm from "./approval-modal/ApprovalClassifyForm.vue";
import ApprovalSaveRuleForm from "./approval-modal/ApprovalSaveRuleForm.vue";

const props = withDefaults(
    defineProps<{
        approval: ApprovalRequest | null;
        show: boolean;
        busy?: boolean;
        error?: string | null;
        /** Workspace OWNER / instance ADMIN only; the server still rejects unauthorized writes. */
        canClassify?: boolean;
        /**
         * 本会话可执行未决审批总数。串行模式显示「1/N 待批」；批量审批需要新的审计、
         * 策略与回滚设计，不在这里做。
         */
        queueTotal?: number;
        /**
         * 反馈草稿由父层（ChatPanel）经 store 持有：另一页已决定时既能留住用户已输入的内容，
         * 又能阻止继续提交。不用「让用户重填」掩盖「组件卸载把输入清空」这类产品病。
         */
        draft?: string;
        /** 另一窗口已经决定了这张审批：禁用提交并显示提示，但草稿仍可选中复制。 */
        resolvedElsewhere?: boolean;
    }>(),
    {
        busy: false,
        error: null,
        canClassify: false,
        queueTotal: 0,
        draft: "",
        resolvedElsewhere: false,
    },
);

const emit = defineEmits<{
    approve: [decision: ApprovalDecisionEnvelope];
    reject: [decision: ApprovalDecisionEnvelope];
    dismiss: [];
    "update:draft": [value: string];
}>();

const t = useT();
const runtimeT = useRuntimeT();
const authStore = getActivePinia() ? useAuthStore() : null;
const canWriteWorkspace = computed(() => authStore?.canWriteWorkspace ?? true);

const saveConfirming = ref(false),
    /** 高级选项（`approval-advanced-options`）的展开态；见 `cancelSaveConfirmation`。 */
    advancedOpen = ref(false),
    savedLayer = ref<"workspace" | "user">("workspace"),
    resource = ref("");
const wildcardConfirmed = ref(false),
    submitted = ref(false);
/**
 * 反馈草稿的唯一来源是父层 `props.draft`：本地不持有副本，因此「卡片被撤或重渲染」不会丢内容。
 * 写入走 `update:draft`，父层把它落到 store 的按 requestId 草稿表。
 */
const feedback = computed({
    get: () => props.draft ?? "",
    set: (value: string) => emit("update:draft", value),
});
const saveValidationError = ref<string | null>(null),
    approvalContent = ref<HTMLDivElement | null>(null);
let previouslyFocused: HTMLElement | null = null;
const maxDecisionTextLength = 512;

const decisionActions =
    useTemplateRef<InstanceType<typeof ApprovalDecisionActions>>("decisionActions");
const classifyForm = useTemplateRef<InstanceType<typeof ApprovalClassifyForm>>("classifyForm");
const saveRuleForm = useTemplateRef<InstanceType<typeof ApprovalSaveRuleForm>>("saveRuleForm");

// Classification workflow (`spec/ui/interaction-model.md`): an unclassified tool may only be
// allowed once, and only after an explicit classification. Never auto-approve.
const classifyConfirming = ref(false),
    classifyActionClass = ref("");
const classifyShape = ref<ApprovalPolicyShape>("opaque"),
    classifySubmitting = ref(false);
const classifyError = ref<string | null>(null);
// Monotonic token for the classify step: reset/cancel/request-change bumps it so a write that
// resolves later can never emit a decision for a request (or form state) that no longer applies.
let classifyGeneration = 0;

const canSubmit = computed(
    () =>
        Boolean(props.approval) &&
        !props.busy &&
        !submitted.value &&
        !props.resolvedElsewhere &&
        !isTerminalState.value &&
        !isDispatchingState.value &&
        canWriteWorkspace.value,
);
const isTerminalState = computed(
    () =>
        props.approval?.state === "approved" ||
        props.approval?.state === "rejected" ||
        props.approval?.state === "expired",
);
const isDispatchingState = computed(() => props.approval?.state === "dispatching");
const isStructuredPolicy = computed(() => props.approval?.policy?.shape === "structured");
/** O-face: the tool has no registered action class, so reuse rules cannot be granted. */
const isUnclassifiedPolicy = computed(() => props.approval?.policy?.actionClass === "unclassified");
const policyShape = computed(() => props.approval?.policy?.shape);
/** Delete action class is the one structured domain the server caps at `once`. */
const isDeleteActionClass = computed(
    () => bareAtom(props.approval?.policy?.actionClass) === "delete",
);

/**
 * Decision tiers the server accepts for this tool shape (CP ReusePolicy.allowedTiers):
 * structured → once/session/saved; structured+delete and opaque/unclassified → once only;
 * interpreter → once/session. Offering a tier outside the ceiling would only produce a
 * 400 REUSE_NOT_ALLOWED_FOR_SHAPE, so the buttons mirror the contract exactly. When the
 * `policy` projection is absent or carries a shape outside the contract,
 * there is no shape evidence to derive a ceiling from, so the UI fails closed to `once`
 * only and explains the missing evidence instead of offering a tier the server would reject.
 */
const hasKnownShape = computed(
    () =>
        policyShape.value === "structured" ||
        policyShape.value === "interpreter" ||
        policyShape.value === "opaque",
);
const canOfferSessionTier = computed(() => {
    if (!props.approval || !hasKnownShape.value || isUnclassifiedPolicy.value) return false;
    if (policyShape.value === "opaque") return false;
    if (policyShape.value === "structured") return !isDeleteActionClass.value;
    return true;
});
const canOfferSavedTier = computed(
    () =>
        policyShape.value === "structured" &&
        !isDeleteActionClass.value &&
        !isUnclassifiedPolicy.value,
);
/** Inline explanation shown when a tier is unavailable for the current shape. */
const tierGateReason = computed(() => {
    if (!props.approval || isUnclassifiedPolicy.value) return "";
    // No shape evidence: only the once tier is derivable, never a reuse or saved tier.
    if (!hasKnownShape.value) return t("chat.approvalTierGateShapeUnavailable");
    if (policyShape.value === "interpreter") return t("chat.approvalTierGateInterpreter");
    if (policyShape.value === "opaque") return t("chat.approvalTierGateOpaque");
    if (policyShape.value === "structured" && isDeleteActionClass.value)
        return t("chat.approvalTierGateDelete");
    return "";
});
const showClassifyEntry = computed(() => isUnclassifiedPolicy.value && props.canClassify);
const canSubmitClassify = computed(
    () =>
        Boolean(props.approval) &&
        !props.busy &&
        !submitted.value &&
        !classifySubmitting.value &&
        classifyActionClass.value.trim().length > 0,
);
const normalizedResource = computed(() => resource.value.trim());
const normalizedFeedback = computed(() => feedback.value.trim());
const feedbackTooLong = computed(() => normalizedFeedback.value.length > maxDecisionTextLength);
const resourceTooLong = computed(() => normalizedResource.value.length > maxDecisionTextLength);
const savedRuleValidationMessage = computed(() => {
    if (!normalizedResource.value) return t("chat.approvalRuleResourceRequired");
    if (resourceTooLong.value) return t("chat.approvalRuleResourceTooLong");
    if (normalizedResource.value === "*" && !wildcardConfirmed.value) {
        return t("chat.approvalRuleWildcardConfirmationRequired");
    }
    return "";
});
const canSubmitSaved = computed(
    () => canSubmit.value && isStructuredPolicy.value && !savedRuleValidationMessage.value,
);
const canSubmitReject = computed(() => canSubmit.value && !feedbackTooLong.value);

function resetForm() {
    classifyGeneration += 1;
    saveConfirming.value = false;
    // 新审批/换 requestId 一律回到默认折叠态（单测「默认折叠」那条锁）。
    advancedOpen.value = false;
    savedLayer.value = "workspace";
    resource.value = "";
    wildcardConfirmed.value = false;
    feedback.value = "";
    submitted.value = false;
    saveValidationError.value = null;
    classifyConfirming.value = false;
    classifyActionClass.value = "";
    classifyShape.value = "opaque";
    classifySubmitting.value = false;
    classifyError.value = null;
}

function focusMainAction() {
    void nextTick(() => {
        const actions = decisionActions.value;
        if (!actions) return;
        if (actions.onceButton) {
            actions.onceButton.focus();
        } else if (actions.sessionButton) {
            actions.sessionButton.focus();
        } else {
            actions.saveButton?.focus();
        }
    });
}

function restoreFocus() {
    const target = previouslyFocused;
    previouslyFocused = null;
    if (target && document.body.contains(target) && !target.hasAttribute("disabled")) {
        target.focus();
    }
}

watch(
    () => props.show,
    async (show, wasShown) => {
        if (show) {
            previouslyFocused =
                document.activeElement instanceof HTMLElement ? document.activeElement : null;
            resetForm();
            await nextTick();
            focusMainAction();
        } else if (wasShown) {
            await nextTick();
            restoreFocus();
        }
    },
    { immediate: true },
);

watch(
    () => props.approval?.requestId,
    (requestId, previousRequestId) => {
        if (props.show && requestId && requestId !== previousRequestId) {
            resetForm();
            focusMainAction();
        }
    },
);

watch(
    () => props.error,
    (error) => {
        if (error) submitted.value = false;
    },
);

watch([resource, wildcardConfirmed], () => {
    saveValidationError.value = null;
});

function submitAllow(decision: "once" | "session") {
    const approval = props.approval;
    if (!approval || !canSubmit.value) return;
    submitted.value = true;
    emit("approve", { decision, requestId: approval.requestId });
}

function openSaveConfirmation() {
    if (!canSubmit.value || !isStructuredPolicy.value) return;
    saveConfirming.value = true;
    void nextTick(() => saveRuleForm.value?.confirmButton?.focus());
}

function cancelSaveConfirmation() {
    saveConfirming.value = false;
    saveValidationError.value = null;
    // 取消回到操作区：`ApprovalDecisionActions` 是重挂的新实例，折叠区展开态只有父层能恢复。
    // 不恢复的话「保存为规则」落在收起的 `<details>` 里，`focus()` 对不可见元素静默无效 ⇒
    // 焦点掉到弹层容器（键盘/读屏用户等于回到页面开头）。
    advancedOpen.value = true;
    void nextTick(() => decisionActions.value?.saveButton?.focus());
}

function submitSaved() {
    const approval = props.approval;
    if (!approval || !canSubmitSaved.value) {
        saveValidationError.value = savedRuleValidationMessage.value || null;
        return;
    }
    submitted.value = true;
    emit("approve", {
        decision: "saved",
        layer: savedLayer.value,
        // The server derives actionClass from the tool registry. The UI only
        // narrows the resource selected by the user.
        rule: { resource: normalizedResource.value },
        requestId: approval.requestId,
    });
}

function submitReject() {
    const approval = props.approval;
    if (!approval || !canSubmitReject.value) return;
    submitted.value = true;
    const trimmedFeedback = normalizedFeedback.value;
    emit(
        "reject",
        trimmedFeedback
            ? {
                  decision: "reject",
                  feedback: trimmedFeedback.slice(0, maxDecisionTextLength),
                  requestId: approval.requestId,
              }
            : { decision: "reject", requestId: approval.requestId },
    );
}

function openClassifyConfirmation() {
    if (!canSubmit.value || !showClassifyEntry.value) return;
    classifyConfirming.value = true;
    classifyError.value = null;
    classifyActionClass.value = "";
    classifyShape.value = "opaque";
    void nextTick(() => classifyForm.value?.input?.focus());
}

function cancelClassifyConfirmation() {
    // Escape/back invalidates any in-flight write and releases the submit guard so a cancelled
    // classification can never leave the step (or the next request) stuck busy.
    classifyGeneration += 1;
    classifyConfirming.value = false;
    classifySubmitting.value = false;
    classifyError.value = null;
    void nextTick(() => decisionActions.value?.classifyEntryButton?.focus());
}

async function submitClassification() {
    const approval = props.approval;
    if (!approval || !canSubmitClassify.value) return;
    const requestId = approval.requestId,
        generation = ++classifyGeneration;
    classifySubmitting.value = true;
    classifyError.value = null;
    try {
        // Explicit classification is persisted first; only then the original decision is emitted,
        // and it is always a one-shot `once`. The server enforces OWNER/ADMIN and may return 403.
        await api.upsertPolicyToolFace({
            scope: "workspace",
            tool: approval.tool,
            actionClass: classifyActionClass.value.trim(),
            shape: classifyShape.value,
        });
        // The write may resolve after the request changed, the modal was reset, or Escape cancelled
        // the step: abort the continuation instead of emitting a decision for a different request.
        if (classifyGeneration !== generation || props.approval?.requestId !== requestId) return;
        submitted.value = true;
        emit("approve", { decision: "once", requestId });
    } catch (cause) {
        if (classifyGeneration !== generation) {
            logger.warn("Discarded a stale failed tool classification", cause);
            return;
        }
        classifyError.value = presentCauseError(
            runtimeT,
            cause,
            t("chat.approvalClassifyFailed"),
        ).copy;
        logger.warn("Failed to classify tool before approval", cause);
    } finally {
        if (classifyGeneration === generation) classifySubmitting.value = false;
    }
}

function handleClose() {
    if (saveConfirming.value && !canSubmit.value) return;
    emit("dismiss");
}

function handleContentKeydown(event: KeyboardEvent) {
    if (event.key === "Escape" && saveConfirming.value) {
        event.preventDefault();
        event.stopPropagation();
        cancelSaveConfirmation();
        return;
    }
    if (event.key === "Escape" && classifyConfirming.value) {
        event.preventDefault();
        event.stopPropagation();
        cancelClassifyConfirmation();
        return;
    }
    // The once button is the default focus. This also supports keyboard users
    // whose focus is on the modal surface rather than on a control.
    if (
        event.key === "Enter" &&
        event.target === event.currentTarget &&
        !saveConfirming.value &&
        !classifyConfirming.value
    ) {
        event.preventDefault();
        submitAllow("once");
    }
}

function getFocusableElements(container: HTMLElement): HTMLElement[] {
    return Array.from(
        container.querySelectorAll<HTMLElement>(
            'button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), a[href], [tabindex]:not([tabindex="-1"])',
        ),
    );
}

function handleDocumentKeydown(event: KeyboardEvent) {
    if (!props.show || event.key !== "Tab") return;
    const owner = approvalContent.value,
        active = document.activeElement;
    const content = owner?.closest<HTMLElement>('[data-testid="modal-content"]');
    if (!content || !(active instanceof HTMLElement) || !content.contains(active)) return;
    const focusable = getFocusableElements(content);
    if (focusable.length === 0) return;
    const first = focusable[0],
        last = focusable[focusable.length - 1];
    if (event.shiftKey && document.activeElement === first) {
        event.preventDefault();
        last?.focus();
    } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault();
        first?.focus();
    }
}

onMounted(() => document.addEventListener("keydown", handleDocumentKeydown, true));
onBeforeUnmount(() => {
    document.removeEventListener("keydown", handleDocumentKeydown, true);
    restoreFocus();
});
</script>

<template>
    <BaseModal
        width="config"
        :show="show"
        :title="t('chat.approvalRequired')"
        trap-focus
        @close="handleClose"
    >
        <div
            ref="approvalContent"
            class="approval-content"
            data-testid="approval-modal-content"
            @keydown="handleContentKeydown"
        >
            <template v-if="approval">
                <ApprovalSummary :approval="approval" :queue-total="queueTotal" />

                <template v-if="!saveConfirming && !classifyConfirming">
                    <ApprovalDecisionActions
                        ref="decisionActions"
                        :advanced-open="advancedOpen"
                        @update:advanced-open="advancedOpen = $event"
                        v-model:draft="feedback"
                        :approval="approval"
                        :busy="busy"
                        :submitted="submitted"
                        :error="error"
                        :resolved-elsewhere="resolvedElsewhere"
                        :is-unclassified-policy="isUnclassifiedPolicy"
                        :can-submit="canSubmit"
                        :can-submit-reject="canSubmitReject"
                        :feedback-too-long="feedbackTooLong"
                        :can-offer-session-tier="canOfferSessionTier"
                        :can-offer-saved-tier="canOfferSavedTier"
                        :show-classify-entry="showClassifyEntry"
                        :tier-gate-reason="tierGateReason"
                        @submit-allow="submitAllow"
                        @open-save="openSaveConfirmation"
                        @open-classify="openClassifyConfirmation"
                        @submit-reject="submitReject"
                    />
                </template>

                <template v-else-if="classifyConfirming">
                    <ApprovalClassifyForm
                        ref="classifyForm"
                        v-model:action-class="classifyActionClass"
                        v-model:shape="classifyShape"
                        v-model:submitting="classifySubmitting"
                        v-model:classification-error="classifyError"
                        :busy="busy"
                        :submitted="submitted"
                        :error="error"
                        :can-submit="canSubmitClassify"
                        @cancel="cancelClassifyConfirmation"
                        @submit="submitClassification"
                    />
                </template>

                <template v-else>
                    <ApprovalSaveRuleForm
                        ref="saveRuleForm"
                        v-model:layer="savedLayer"
                        v-model:resource="resource"
                        v-model:wildcard-confirmed="wildcardConfirmed"
                        v-model:validation-error="saveValidationError"
                        :approval="approval"
                        :busy="busy"
                        :submitted="submitted"
                        :error="error"
                        :can-submit="canSubmitSaved"
                        :validation-message="savedRuleValidationMessage"
                        @cancel="cancelSaveConfirmation"
                        @submit="submitSaved"
                    />
                </template>
            </template>
        </div>
    </BaseModal>
</template>

<style scoped>
@media (max-width: 640px) {
    .approval-content {
        flex: 1 1 auto;
        min-height: 0;
        overflow-y: auto;
        overscroll-behavior: contain;
    }

    :deep([data-testid="modal-backdrop"]) {
        align-items: flex-end;
    }

    :deep([data-testid="modal-content"]) {
        display: flex;
        flex-direction: column;
        height: 92vh;
        height: 92dvh;
        max-height: 92dvh;
        max-width: none;
        overflow: hidden;
        border-radius: 1rem 1rem 0 0;
        padding: 1rem;
    }
}
</style>
