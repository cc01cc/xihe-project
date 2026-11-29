<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import type {
    ApprovalPolicyMode,
    ApprovalPolicyShape,
    ApprovalPolicySourceLayer,
    ApprovalRequest,
    ApprovalRequestOrigin,
} from "../../../../../types";
import { Bot, ShieldAlert } from "@lucide/vue";

const props = defineProps<{
    approval: ApprovalRequest;
    queueTotal: number;
}>();

const { t } = useI18n();

const sourceLayerLabels: Record<ApprovalPolicySourceLayer, string> = {
    builtin: "chat.approvalLayerBuiltin",
    instance: "chat.approvalLayerInstance",
    user: "chat.approvalLayerUser",
    workspace: "chat.approvalLayerWorkspace",
    session: "chat.approvalLayerSession",
    per_call: "chat.approvalLayerPerCall",
};

const modeLabels: Record<Exclude<ApprovalPolicyMode, null>, string> = {
    manual: "chat.approvalModeManual",
    auto: "chat.approvalModeAuto",
};

const originLabels: Record<ApprovalRequestOrigin, string> = {
    cp_gate: "chat.approvalOriginCpGate",
    agent_relay: "chat.approvalOriginAgentRelay",
};

/** Durable provenance badge (PLAN-0371); unknown/missing/null values render nothing. */
const originLabel = computed(() => {
    const origin = props.approval.origin;
    if (!origin) return "";
    const labelKey = (originLabels as Record<string, string | undefined>)[origin];
    return labelKey ? t(labelKey) : "";
});

const shapeLabels: Record<ApprovalPolicyShape, string> = {
    structured: "chat.approvalShapeStructured",
    interpreter: "chat.approvalShapeInterpreter",
    opaque: "chat.approvalShapeOpaque",
};

/** Shape label that tolerates values outside the contract instead of failing the i18n lookup. */
const shapeLabel = computed(() => {
    const shape = props.approval.policy?.shape;
    if (!shape) return "";
    const labelKey = (shapeLabels as Record<string, string | undefined>)[shape];
    return labelKey ? t(labelKey) : shape;
});

const shapeWarning = computed(() => {
    const shape = props.approval.policy?.shape;
    if (shape === "interpreter") return t("chat.approvalShapeInterpreterWarning");
    if (shape === "opaque") return t("chat.approvalShapeOpaqueWarning");
    return "";
});

const guardAdvisors = computed(() => props.approval.policy?.hooks?.advisors ?? []);

const modeAtGrant = computed(() =>
    props.approval.modeAtGrant !== undefined
        ? props.approval.modeAtGrant
        : props.approval.policy?.modeAtGrant,
);
</script>

<template>
    <p class="mb-4 text-sm text-muted-foreground">
        {{ t("chat.approvalDescription") }}
    </p>
    <p
        v-if="queueTotal > 1"
        data-testid="approval-queue-progress"
        class="mb-4 text-xs text-muted-foreground"
    >
        {{ t("chat.approvalQueueProgress", { position: 1, total: queueTotal }) }}
    </p>
    <p
        v-if="approval.state === 'dispatch_unknown'"
        data-testid="approval-retry-warning"
        class="mb-4 rounded-lg border border-amber-500/40 bg-amber-500/10 p-3 text-sm"
        role="alert"
    >
        {{ t("chat.approvalDispatchUnknown") }}
    </p>

    <section class="mb-4 space-y-3" :aria-labelledby="`approval-tool-${approval.requestId}`">
        <div class="flex flex-wrap items-center gap-2 text-sm">
            <Bot class="size-4 shrink-0 text-muted-foreground" aria-hidden="true" />
            <span
                :id="`approval-tool-${approval.requestId}`"
                data-testid="approval-tool"
                class="font-medium"
                >{{ approval.tool }}</span
            >
            <span
                v-if="originLabel"
                data-testid="approval-origin"
                class="inline-flex shrink-0 items-center rounded-full border px-2 py-0.5 text-xs text-muted-foreground"
                >{{ originLabel }}</span
            >
        </div>
        <div>
            <p class="mb-1 text-xs font-medium tracking-wide text-muted-foreground">
                {{ t("chat.approvalAction") }}
            </p>
            <p data-testid="approval-action" class="text-sm whitespace-pre-wrap">
                {{ approval.action }}
            </p>
        </div>
        <div>
            <p class="mb-1 text-xs font-medium tracking-wide text-muted-foreground">
                {{ t("chat.approvalDetails") }}
            </p>
            <pre
                data-testid="approval-details"
                class="max-h-48 overflow-y-auto whitespace-pre-wrap break-all rounded-lg border bg-muted/50 p-3 text-xs font-mono"
                >{{ approval.details }}</pre>
        </div>
    </section>

    <!--
        PLAN-0625 G：守卫建议区块。琥珀色 = "建议拒绝"（D25-04：守卫不执行，
        建议不是拒绝 —— 红色在本卡是"已拒绝"的语义，不能给建议用）。
    -->
    <section
        v-if="guardAdvisors.length > 0"
        data-testid="approval-guard-advice"
        class="mb-4 rounded-lg border border-amber-500/40 bg-amber-500/10 p-3"
    >
        <h3 class="mb-2 flex items-center gap-1.5 text-sm font-semibold">
            <ShieldAlert class="size-4 text-amber-600 dark:text-amber-400" />
            {{ t("chat.approvalGuardAdvice") }}
        </h3>
        <ul class="space-y-2 text-xs">
            <li
                v-for="advisor in guardAdvisors"
                :key="`${advisor.kind}-${advisor.at}`"
                class="rounded border border-amber-500/30 bg-background/60 p-2"
                :data-guard-kind="advisor.kind"
                :data-guard-verdict="advisor.verdict"
            >
                <p class="flex items-center gap-1.5">
                    <span
                        class="rounded border border-amber-500/40 px-1.5 py-0.5 text-xs font-medium text-amber-600 dark:text-amber-400"
                        data-testid="approval-guard-verdict"
                    >
                        {{
                            advisor.verdict === "deny"
                                ? t("chat.approvalGuardVerdictDeny")
                                : t("chat.approvalGuardVerdictApprove")
                        }}
                    </span>
                    <span class="text-muted-foreground">{{ advisor.at }}</span>
                </p>
                <p
                    v-if="advisor.reason"
                    class="mt-1 whitespace-pre-wrap"
                    data-testid="approval-guard-reason"
                >
                    {{ advisor.reason }}
                </p>
            </li>
        </ul>
    </section>
    <section data-testid="approval-evidence-section" class="mb-4 rounded-lg border bg-muted/20 p-3">
        <h3 class="mb-2 text-sm font-semibold">{{ t("chat.approvalEvidence") }}</h3>
        <div
            v-if="approval.policy || modeAtGrant !== undefined"
            data-testid="approval-evidence"
            class="space-y-2 text-xs"
        >
            <dl class="grid grid-cols-[minmax(0,auto)_minmax(0,1fr)] gap-x-3 gap-y-2">
                <template v-if="approval.policy">
                    <dt class="text-muted-foreground">
                        {{ t("chat.approvalEvidenceActionClass") }}
                    </dt>
                    <dd data-testid="approval-evidence-action-class" class="break-all font-mono">
                        {{ approval.policy.actionClass }}
                    </dd>
                    <dt class="text-muted-foreground">
                        {{ t("chat.approvalEvidenceShape") }}
                    </dt>
                    <dd data-testid="approval-evidence-shape">{{ shapeLabel }}</dd>
                    <dt class="text-muted-foreground">
                        {{ t("chat.approvalEvidenceMatchedRule") }}
                    </dt>
                    <dd data-testid="approval-evidence-matched-rule" class="break-all font-mono">
                        {{ approval.policy.matchedRule ?? t("chat.approvalNoMatchedRule") }}
                    </dd>
                    <dt class="text-muted-foreground">
                        {{ t("chat.approvalEvidenceSourceLayer") }}
                    </dt>
                    <dd data-testid="approval-evidence-source-layer">
                        {{ t(sourceLayerLabels[approval.policy.sourceLayer]) }}
                    </dd>
                    <dt class="text-muted-foreground">
                        {{ t("chat.approvalEvidenceReason") }}
                    </dt>
                    <dd data-testid="approval-evidence-reason" class="whitespace-pre-wrap">
                        {{ approval.policy.reason }}
                    </dd>
                    <dt class="text-muted-foreground">
                        {{ t("chat.approvalEvidenceMode") }}
                    </dt>
                    <dd data-testid="approval-evidence-mode">
                        {{
                            approval.policy.mode === null
                                ? t("chat.approvalModeUnavailable")
                                : t(modeLabels[approval.policy.mode])
                        }}
                    </dd>
                </template>
                <template v-if="modeAtGrant !== undefined">
                    <dt class="text-muted-foreground">
                        {{ t("chat.approvalEvidenceModeAtGrant") }}
                    </dt>
                    <dd data-testid="approval-evidence-mode-at-grant">
                        {{
                            modeAtGrant === null
                                ? t("chat.approvalModeUnavailable")
                                : t(modeLabels[modeAtGrant])
                        }}
                    </dd>
                </template>
            </dl>
            <p
                v-if="shapeWarning"
                data-testid="approval-shape-warning"
                class="border-t border-border/70 pt-2 text-muted-foreground"
            >
                {{ shapeWarning }}
            </p>
        </div>
        <p v-else data-testid="approval-evidence-unavailable" class="text-sm text-muted-foreground">
            {{ t("chat.approvalEvidenceUnavailable") }}
        </p>
    </section>
</template>
