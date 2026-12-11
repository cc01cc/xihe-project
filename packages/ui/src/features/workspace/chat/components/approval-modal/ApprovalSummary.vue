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
import { Bot } from "@lucide/vue";
import { presentPolicyConclusion } from "./approvalPolicyConclusion";
import { presentApprovalDetails, presentApprovalTarget } from "./approvalDetailsPresentation";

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

/** CP 的合法值 `workspace-default` 不在 UI 的类型联合里，单独补一条层名。 */
const sourceLayerExtraLabels: Record<string, string> = {
    "workspace-default": "chat.approvalLayerWorkspaceDefault",
};

const sourceLayerName = computed(() => {
    const layer = props.approval.policy?.sourceLayer;
    if (!layer) return "";
    const key =
        sourceLayerLabels[layer as ApprovalPolicySourceLayer] ?? sourceLayerExtraLabels[layer];
    return key ? t(key) : layer;
});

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

const modeAtGrant = computed(() =>
    props.approval.modeAtGrant !== undefined
        ? props.approval.modeAtGrant
        : props.approval.policy?.modeAtGrant,
);

/** One exclusive verdict: explicit rule / default policy / built-in fallback. */
const policyConclusion = computed(() => {
    const policy = props.approval.policy;
    if (!policy) return null;
    const conclusion = presentPolicyConclusion(policy);
    const params = { ...conclusion.params, layer: sourceLayerName.value };
    return {
        kind: conclusion.kind,
        conclusion: t(conclusion.conclusionKey, params),
        basis: t(conclusion.basisKey, params),
    };
});

const detailsPresentation = computed(() => presentApprovalDetails(props.approval.details));

const applicantDisplayName = computed(() => {
    const name = props.approval.applicant?.displayName?.trim();
    return name || t("chat.approvalUnknownApplicant");
});

const applicantPrincipalId = computed(() => props.approval.applicant?.principalId ?? "");

const action = computed(() => {
    const raw = props.approval.action.trim();
    if (!/^execute\s+\S+$/i.test(raw)) return raw;
    if (props.approval.tool === "write_file")
        return t("resources.toolDescriptors.tools.write_file.name");
    return t("chat.approvalDescription");
});

const target = computed(
    () => presentApprovalTarget(props.approval.details, action.value) || action.value,
);

/**
 * When the request declares no separate target, the presentation falls back to the action
 * text. Repeating the same sentence under "影响目标" tells the user nothing and reads like a
 * rendering bug, so the duplicate row is omitted instead of shown twice.
 */
const showTarget = computed(() => target.value.trim() !== action.value.trim());

const displayState = computed(() => props.approval.state ?? "pending");

const stateLabel = computed(() => {
    switch (displayState.value) {
        case "approved":
            return `${t("chat.approvalStateDecided")} · ${t("chat.approvalStateApproved")}`;
        case "rejected":
            return `${t("chat.approvalStateDecided")} · ${t("chat.approvalStateRejected")}`;
        case "expired":
            return t("chat.approvalStateExpired");
        case "dispatching":
            return t("chat.approvalStateDispatching");
        case "dispatch_unknown":
            return t("chat.approvalStateDispatchUnknown");
        default:
            return t("chat.approvalStatePending");
    }
});
</script>

<template>
    <div data-testid="approval-first-screen">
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
            data-testid="approval-state"
            :data-state="displayState"
            class="mb-4 inline-flex rounded-full border px-2.5 py-1 text-xs font-medium text-muted-foreground"
            role="status"
        >
            {{ stateLabel }}
        </p>

        <section class="mb-4 space-y-3">
            <div>
                <p class="mb-1 text-xs font-medium tracking-wide text-muted-foreground">
                    {{ t("chat.approvalApplicant") }}
                </p>
                <p data-testid="approval-applicant" class="text-sm font-medium">
                    {{ applicantDisplayName }}
                </p>
            </div>
            <div>
                <p class="mb-1 text-xs font-medium tracking-wide text-muted-foreground">
                    {{ t("chat.approvalAction") }}
                </p>
                <p data-testid="approval-action" class="text-sm whitespace-pre-wrap">
                    {{ action }}
                </p>
            </div>
            <div v-if="showTarget">
                <p class="mb-1 text-xs font-medium tracking-wide text-muted-foreground">
                    {{ t("chat.approvalTarget") }}
                </p>
                <p data-testid="approval-target" class="break-all text-sm whitespace-pre-wrap">
                    {{ target }}
                </p>
            </div>
        </section>

        <p
            v-if="approval.state === 'dispatch_unknown'"
            data-testid="approval-retry-warning"
            class="mb-4 rounded-lg border border-amber-500/40 bg-amber-500/10 p-3 text-sm"
            role="alert"
        >
            {{ t("chat.approvalDispatchUnknown") }}
        </p>
    </div>

    <details
        data-testid="approval-technical-details"
        class="mb-4 rounded-lg border bg-muted/20 p-3"
    >
        <summary class="cursor-pointer text-sm font-medium">
            {{ t("chat.approvalTechnicalDetails") }}
        </summary>
        <div class="mt-3 space-y-4">
            <p data-testid="approval-raw-action" class="text-sm">{{ approval.action }}</p>
            <div class="flex flex-wrap items-center gap-2 text-sm">
                <Bot class="size-4 shrink-0 text-muted-foreground" aria-hidden="true" />
                <span data-testid="approval-tool" class="font-medium">{{ approval.tool }}</span>
                <span
                    v-if="originLabel"
                    data-testid="approval-origin"
                    class="inline-flex shrink-0 items-center rounded-full border px-2 py-0.5 text-xs text-muted-foreground"
                    >{{ originLabel }}</span
                >
            </div>
            <div v-if="applicantPrincipalId">
                <p class="mb-1 text-xs font-medium tracking-wide text-muted-foreground">
                    {{ t("chat.approvalApplicantId") }}
                </p>
                <p data-testid="approval-applicant-id" class="break-all font-mono text-xs">
                    {{ applicantPrincipalId }}
                </p>
            </div>
            <div>
                <p class="mb-1 text-xs font-medium tracking-wide text-muted-foreground">
                    {{ t("chat.approvalDetails") }}
                </p>
                <dl
                    v-if="detailsPresentation.rows.length > 0"
                    data-testid="approval-details-readable"
                    class="space-y-1 rounded-lg border bg-muted/50 p-3 text-xs"
                >
                    <div
                        v-for="row in detailsPresentation.rows"
                        :key="row.key"
                        class="grid grid-cols-[minmax(0,auto)_minmax(0,1fr)] gap-x-3"
                    >
                        <dt class="text-muted-foreground font-mono">{{ row.key }}</dt>
                        <dd class="break-all font-mono" :data-kind="row.kind">
                            {{
                                row.kind === "unspecified"
                                    ? t("chat.approvalDetailUnspecified")
                                    : row.kind === "workspaceRoot"
                                      ? t("chat.approvalDetailWorkspaceRoot")
                                      : row.value
                            }}
                        </dd>
                    </div>
                </dl>
                <details
                    v-if="detailsPresentation.rows.length > 0"
                    data-testid="approval-details-raw"
                    class="mt-2"
                >
                    <summary class="cursor-pointer text-xs text-muted-foreground">
                        {{ t("chat.approvalDetailsRaw") }}
                    </summary>
                    <pre
                        class="mt-1 max-h-48 overflow-y-auto whitespace-pre-wrap break-all rounded-lg border bg-muted/50 p-3 text-xs font-mono"
                        >{{ detailsPresentation.raw }}</pre>
                </details>
                <pre
                    v-else
                    data-testid="approval-details"
                    class="max-h-48 overflow-y-auto whitespace-pre-wrap break-all rounded-lg border bg-muted/50 p-3 text-xs font-mono"
                    >{{ approval.details }}</pre>
            </div>

            <section
                data-testid="approval-evidence-section"
                class="rounded-lg border bg-muted/20 p-3"
            >
                <h3 class="mb-2 text-sm font-semibold">{{ t("chat.approvalEvidence") }}</h3>
                <div
                    v-if="policyConclusion"
                    data-testid="approval-policy-conclusion"
                    :data-conclusion-kind="policyConclusion.kind"
                    class="mb-3 rounded border border-border/70 bg-background/60 px-3 py-2"
                >
                    <p
                        data-testid="approval-policy-conclusion-sentence"
                        class="text-sm font-medium"
                    >
                        {{ policyConclusion.conclusion }}
                    </p>
                    <p
                        data-testid="approval-policy-conclusion-basis"
                        class="mt-1 text-xs text-muted-foreground"
                    >
                        {{ policyConclusion.basis }}
                    </p>
                </div>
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
                            <dd
                                data-testid="approval-evidence-action-class"
                                class="break-all font-mono"
                            >
                                {{ approval.policy.actionClass }}
                            </dd>
                            <dt class="text-muted-foreground">
                                {{ t("chat.approvalEvidenceShape") }}
                            </dt>
                            <dd data-testid="approval-evidence-shape">{{ shapeLabel }}</dd>
                            <template v-if="approval.policy.matchedRule">
                                <dt class="text-muted-foreground">
                                    {{ t("chat.approvalEvidenceMatchedRule") }}
                                </dt>
                                <dd
                                    data-testid="approval-evidence-matched-rule"
                                    class="break-all font-mono"
                                >
                                    {{ approval.policy.matchedRule }}
                                </dd>
                                <dt class="text-muted-foreground">
                                    {{ t("chat.approvalEvidenceSourceLayer") }}
                                </dt>
                                <dd data-testid="approval-evidence-source-layer">
                                    {{ sourceLayerName }}
                                </dd>
                            </template>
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
                <p
                    v-else
                    data-testid="approval-evidence-unavailable"
                    class="text-sm text-muted-foreground"
                >
                    {{ t("chat.approvalEvidenceUnavailable") }}
                </p>
            </section>
        </div>
    </details>
</template>
