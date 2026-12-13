<script setup lang="ts">
import { ref, computed, watch } from "vue";
import { useRuntimeT, useT, widenTranslate } from "@/i18n/useT";
import type { Diagnostic, ToolCall } from "../../../../types";
import { ApiError, api } from "../../../../composables/api";
import {
    causeErrorToastText,
    toolRefusalCopyKey,
    toolRefusalHintKey,
} from "../../../../lib/errorMessages";
import {
    errorRecoveryActionsForCode,
    errorRecoveryForCode,
    type ErrorRecoveryActionId,
} from "../../../../lib/errorRecovery";
import { ChevronDown } from "@lucide/vue";
import ProcessRow from "./ProcessRow.vue";
import type { ProcessRowActor } from "./ProcessRow.vue";
import ErrorRecoveryNotice from "./ErrorRecoveryNotice.vue";
import ToolApprovalActions from "./ToolApprovalActions.vue";
import ToolFailureLine from "./ToolFailureLine.vue";
import ToolOutputBlock from "./ToolOutputBlock.vue";
import { toolStatusMotion, toolStatusTone, useToolElapsed } from "./toolCallStatus";
import ShortIdText from "../../../../components/ShortIdText.vue";
import EntityPeekTrigger from "../../../../components/EntityPeekTrigger.vue";
import { toolCallEntityRefViews } from "../../../../lib/toolEntityRefs";
import {
    diagnosticRowKey,
    diagnosticSeverityClass,
    formatDiagnosticLocation,
    toolArgumentsSummary,
} from "./toolCallDisplay";

const props = defineProps<{
    toolCall: ToolCall;
    /** 产出主体徽标；由消息按「线程是否混主体」决定传不传。 */
    actor?: ProcessRowActor;
    /** Parent session context; used only to address a run entity. */
    sessionId?: string;
    runId?: string;
    step?: number;
    totalSteps?: number;
    parallel?: boolean;
    canRetry?: boolean;
}>();

const emit = defineEmits<{
    approve: [id: string];
    reject: [id: string];
    retry: [id: string];
    recover: [action: ErrorRecoveryActionId];
}>();

const t = useT();
const runtimeT = useRuntimeT();

const VISIBLE_DIAGNOSTICS = 3;

const diagnostics = computed<Diagnostic[]>(() => props.toolCall.diagnostics?.items ?? []);
const hasDiagnostics = computed(() => diagnostics.value.length > 0);
const diagnosticsTotal = computed(() =>
    Math.max(props.toolCall.diagnostics?.total ?? 0, diagnostics.value.length),
);
const hiddenDiagnosticsCount = computed(() =>
    Math.max(diagnostics.value.length - VISIBLE_DIAGNOSTICS, 0),
);

const expanded = ref(false);
const rawExpanded = ref(false),
    diagnosticsExpanded = ref(false);

watch(
    hasDiagnostics,
    (present) => {
        if (present) expanded.value = true;
    },
    { immediate: true },
);

const visibleDiagnostics = computed(() =>
    diagnosticsExpanded.value ? diagnostics.value : diagnostics.value.slice(0, VISIBLE_DIAGNOSTICS),
);

const argumentsSummary = computed(() => toolArgumentsSummary(props.toolCall.arguments));

const duration = useToolElapsed(props.toolCall);
const entityRefs = computed(() => toolCallEntityRefViews(props.toolCall, props.sessionId));

/** The projected result is a bounded preview; the local cut is 2000 chars. */
const resultLength = computed(() =>
    typeof props.toolCall.result === "string" ? props.toolCall.result.length : 0,
);

/**
 * Refusal presentation.
 *
 * A refused call keeps its withheld body on every surface, so the refusal code is
 * the only reason the user can ever see — the card must therefore stop presenting
 * it as a completed call. Refusals are judged by `refusalCode`, **not** by `status`:
 * the durable status of a non-CP tool error can still be `completed`.
 */
const refusalCode = computed(() => props.toolCall.refusalCode ?? null);
const refusalReason = computed(() => {
    const code = refusalCode.value;
    if (!code) return "";
    const key = toolRefusalCopyKey(code);
    // An unmapped code still renders the generic line plus the raw code.
    return key ? runtimeT(key) : t("chat.toolRefusedGeneric");
});
// An actionable code gets a code-specific exit instead of the generic
// 「adjust the task or retry later」line, which is actively wrong advice for a
// grant denial (retrying verbatim cannot help — the permission itself is missing).
const refusalHint = computed(() => {
    const key = toolRefusalHintKey(refusalCode.value);
    return key ? runtimeT(key) : t("chat.toolRefusedHint");
});
const grantRecovery = computed(() => errorRecoveryForCode(refusalCode.value));
const grantActions = computed(() =>
    errorRecoveryActionsForCode(refusalCode.value, widenTranslate(t)),
);
const grantContext = computed(() => t("chat.toolGrantContext", { tool: props.toolCall.name }));
const statusLabel = computed(() => {
    if (!refusalCode.value) {
        if (props.toolCall.status === "pending" && props.toolCall.pendingState) {
            if (props.toolCall.pendingState === "awaiting_approval") {
                return t("chat.runState.awaitingApproval");
            }
            if (props.toolCall.pendingState === "queued") return t("chat.runState.queued");
        }
        return t(`chat.toolStatus.${props.toolCall.status}`);
    }
    // 「no permission」and「waiting for your approval」are two different
    // conclusions and must not both read as a bare refusal. A pending approval never
    // carries a refusalCode (it surfaces as the approval modal), so this badge is the
    // place the two can be told apart in the collapsed row.
    return refusalCode.value === "TOOL_GRANT_DENIED"
        ? t("chat.toolStatus.noGrant")
        : t("chat.toolStatus.refused");
});
// A refusal reads as a failure even when the wire status is still `completed`
// (an older Agent, or a durable snapshot that has no refusal field).
const statusMotion = computed(() =>
    toolStatusMotion(refusalCode.value ? "failed" : props.toolCall.status),
);
const statusTone = computed(() =>
    refusalCode.value ? toolStatusTone("failed") : toolStatusTone(props.toolCall.status),
);
// durable job 卡片：档案（jobSummary）给状态与 jobId，
// 输出按字节游标从 CP 续看端点分页拉取（真源仍是容器文件）。
const JOB_TOOL_NAMES = new Set([
    "start_background_process",
    "get_background_process",
    "cancel_background_process",
]);
const isJobCard = computed(
    () => JOB_TOOL_NAMES.has(props.toolCall.name) || !!props.toolCall.jobSummary,
);
const mustExpand = computed(
    () =>
        Boolean(refusalCode.value) ||
        props.toolCall.status === "failed" ||
        props.toolCall.status === "pending" ||
        Boolean(props.toolCall.error) ||
        Boolean(props.toolCall.waitingOn) ||
        isJobCard.value,
);
watch(
    mustExpand,
    (present) => {
        if (present) expanded.value = true;
    },
    { immediate: true },
);
const jobSummary = computed(() => props.toolCall.jobSummary),
    jobOutput = ref(""),
    jobNextOffset = ref(0);
const jobSizeBytes = ref(0),
    jobTruncated = ref(false),
    jobLoaded = ref(false),
    jobLoading = ref(false);
const jobError = ref<string | null>(null);
const resultText = computed(() =>
    typeof props.toolCall.result === "string"
        ? props.toolCall.result
        : props.toolCall.result
          ? JSON.stringify(props.toolCall.result, null, 2)
          : "",
);
const jobHasMore = computed(() => jobLoaded.value && jobNextOffset.value < jobSizeBytes.value);

// 单 job 取消（Workspace access —— 按控制器实际行为，
// 非 owner-only；二次确认；pending 防重复提交；失败不改卡片状态、可重试）。
// canonical 路径 /workspaces/{workspaceId}/jobs/{jobId}/cancel。
const cancelConfirming = ref(false),
    cancelPending = ref(false),
    cancelError = ref<string | null>(null);
const cancelOutcome = ref<"cancelled" | "orphaned" | null>(null);
const displayJobStatus = computed(() => cancelOutcome.value ?? jobSummary.value?.status);
const canCancelJob = computed(
    () =>
        isJobCard.value &&
        jobSummary.value?.status === "running" &&
        !!jobSummary.value?.jobId &&
        !!jobSummary.value?.workspaceId &&
        !cancelOutcome.value,
);

async function submitJobCancel() {
    const workspaceId = jobSummary.value?.workspaceId,
        jobId = jobSummary.value?.jobId;
    if (!workspaceId || !jobId || cancelPending.value) return;
    cancelPending.value = true;
    cancelError.value = null;
    try {
        const result = await api.cancelJob(workspaceId, jobId);
        cancelOutcome.value = result.status === "orphaned" ? "orphaned" : "cancelled";
        cancelConfirming.value = false;
    } catch (err) {
        // 失败不改卡片状态；回到可重试入口（与预览稿一致）
        cancelConfirming.value = false;
        if (err instanceof ApiError) {
            cancelError.value =
                err.problem.code === "JOB_CANCEL_UNCONFIRMED"
                    ? t("chat.jobCancelUnconfirmed")
                    : err.problem.code === "RUNTIME_UNAVAILABLE"
                      ? t("chat.jobCancelUnavailable")
                      : causeErrorToastText(widenTranslate(t), err, t("chat.jobCancelFailed"));
        } else {
            cancelError.value = causeErrorToastText(
                widenTranslate(t),
                err,
                t("chat.jobCancelFailed"),
            );
        }
    } finally {
        cancelPending.value = false;
    }
}

function jobStatusClass(status?: string): string {
    if (status === "running") {
        return "bg-blue-100 text-blue-700 dark:bg-blue-950/40 dark:text-blue-300";
    }
    if (status === "failed") {
        return "bg-background text-destructive";
    }
    return "bg-muted text-muted-foreground";
}

async function loadJobOutput(reset: boolean) {
    const workspaceId = jobSummary.value?.workspaceId,
        jobId = jobSummary.value?.jobId;
    if (!workspaceId || !jobId || jobLoading.value) return;
    jobLoading.value = true;
    jobError.value = null;
    try {
        const chunk = await api.getJobOutput(workspaceId, jobId, {
            stream: "stdout",
            offset: reset ? 0 : jobNextOffset.value,
            limit: 64 * 1024,
        });
        jobOutput.value = reset ? chunk.data : jobOutput.value + chunk.data;
        jobNextOffset.value = chunk.nextOffset;
        jobSizeBytes.value = chunk.sizeBytes;
        jobTruncated.value = chunk.truncated;
        jobLoaded.value = true;
    } catch (err) {
        if (err instanceof ApiError) {
            jobError.value =
                err.problem.code === "JOB_OUTPUT_LOST"
                    ? t("chat.jobOutputLost")
                    : err.problem.code === "JOB_OUTPUT_EXPIRED"
                      ? t("chat.jobOutputExpired")
                      : err.problem.code === "RUNTIME_UNAVAILABLE"
                        ? t("chat.jobOutputUnavailable")
                        : causeErrorToastText(
                              widenTranslate(t),
                              err,
                              t("chat.jobOutputLoadFailed"),
                          );
        } else {
            jobError.value = causeErrorToastText(
                widenTranslate(t),
                err,
                t("chat.jobOutputLoadFailed"),
            );
        }
    } finally {
        jobLoading.value = false;
    }
}
</script>

<template>
    <!--
        2026-11-04 用户裁定（DSH 式过程渲染）：工具调用与思考/推理/refusal 同一条单行可折叠
        chip。外壳替换、**展开体原样搬运**（refusal/diagnostics/job/raw 一律不动）；既有 testid
        全部保留（`tool-card-toggle` 仍挂可点折叠行，waiting-on 两枚在常驻 extra 行）。
    -->
    <ProcessRow
        kind="tool"
        :motion-state="statusMotion"
        :tone="statusTone"
        :label="toolCall.name"
        :summary="argumentsSummary"
        :meta="duration ?? undefined"
        :status="statusLabel"
        :failed="Boolean(refusalCode) || toolCall.status === 'failed'"
        :actor="actor"
        :step="step"
        :total-steps="totalSteps"
        :parallel="parallel"
        expandable
        testid="tool-card"
        toggle-testid="tool-card-toggle"
        v-model:expanded="expanded"
    >
        <template #extra>
            <ToolFailureLine
                v-if="toolCall.status === 'failed' || toolCall.error"
                :error="toolCall.error"
                :error-code="toolCall.errorCode"
                :run-id="runId"
                :tool-call-id="toolCall.id"
                :tool-name="toolCall.name"
                :can-retry="canRetry"
                @retry="emit('retry', $event)"
            />
            <div
                v-if="entityRefs.length"
                class="flex min-w-0 flex-wrap items-center gap-1 border-t border-border/60 px-2 py-1"
                data-testid="tool-entity-refs"
            >
                <template v-for="entity in entityRefs" :key="entity.key">
                    <EntityPeekTrigger
                        v-if="entity.refValue"
                        :ref-value="entity.refValue"
                        :label="entity.label"
                        trigger-class="max-w-full truncate rounded bg-background px-1.5 py-0.5 text-xs text-foreground hover:bg-accent"
                        data-testid="tool-entity-ref-link"
                        :data-entity-kind="entity.kind"
                        >{{ entity.label }}</EntityPeekTrigger
                    >
                    <span
                        v-else
                        class="max-w-full truncate rounded bg-muted px-1.5 py-0.5 text-xs text-muted-foreground"
                        data-testid="tool-entity-ref-text"
                        :data-entity-kind="entity.kind"
                        >{{ entity.label }}</span
                    >
                </template>
            </div>
            <div
                v-if="toolCall.waitingOn"
                class="flex min-w-0 items-center justify-between gap-3 border-t border-border/60 px-2 py-1 text-xs text-muted-foreground"
                role="status"
                data-testid="tool-call-waiting-on"
            >
                <span class="truncate">
                    {{ t("chat.waitingOnChild") }}:
                    {{ toolCall.waitingOn.name ?? t("chat.derivedStateUnnamedChild") }}
                </span>
                <span class="shrink-0" data-testid="tool-call-waiting-status">
                    {{ t(`chat.derivedStateStatus.${toolCall.waitingOn.status}`) }}
                </span>
            </div>
        </template>

        <div class="space-y-2">
            <!--
                The refused call never ran, and its body stays withheld,
                so this block is the only place the reason can appear. It sits
                above diagnostics/raw output on purpose (reason before payload).
            -->
            <div
                v-if="refusalCode"
                class="rounded border border-destructive/40 bg-background p-2"
                data-testid="tool-refusal"
            >
                <ErrorRecoveryNotice
                    v-if="grantRecovery"
                    testid="tool-refusal-recovery"
                    :code="refusalCode"
                    :title="t('chat.toolRefusedTitle')"
                    :copy="runtimeT(grantRecovery.copyKey)"
                    :actions="grantActions"
                    :alternative="runtimeT(grantRecovery.alternativeKey)"
                    :context="grantContext"
                    @action="emit('recover', $event)"
                />
                <template v-else>
                    <div class="font-medium text-destructive">
                        {{ t("chat.toolRefusedTitle") }}
                    </div>
                    <p class="mt-0.5 text-foreground">{{ refusalReason }}</p>
                    <p class="mt-0.5 text-muted-foreground">{{ refusalHint }}</p>
                    <p class="mt-0.5 text-muted-foreground">
                        {{ t("chat.toolRefusedCodeLabel") }}
                        <span class="font-mono" data-testid="tool-refusal-code">{{
                            refusalCode
                        }}</span>
                    </p>
                </template>
            </div>
            <div v-if="hasDiagnostics" class="space-y-1.5" data-testid="tool-diagnostics">
                <div class="flex items-baseline justify-between gap-2">
                    <span class="font-medium text-foreground">{{
                        t("chat.toolDiagnosticsTitle")
                    }}</span>
                    <span class="text-muted-foreground">
                        {{
                            t("chat.toolDiagnosticsSummary", {
                                total: diagnosticsTotal,
                                shown: diagnostics.length,
                            })
                        }}
                    </span>
                </div>
                <ul class="space-y-1">
                    <li
                        v-for="(item, index) in visibleDiagnostics"
                        :key="diagnosticRowKey(item, index)"
                        class="flex items-baseline gap-1 font-mono"
                        :data-testid="`diagnostic-item-${index}`"
                    >
                        <span
                            class="shrink-0 font-medium"
                            :class="diagnosticSeverityClass(item.severity)"
                            >{{ item.severity }}</span
                        >
                        <span
                            v-if="formatDiagnosticLocation(item)"
                            class="shrink-0 text-muted-foreground"
                            >{{ formatDiagnosticLocation(item) }}</span
                        >
                        <span
                            class="min-w-0 flex-1 truncate text-foreground"
                            :title="item.message"
                            >{{ item.message }}</span
                        >
                    </li>
                </ul>
                <button
                    v-if="hiddenDiagnosticsCount > 0 && !diagnosticsExpanded"
                    type="button"
                    class="rounded border px-2 py-1 text-xs text-muted-foreground hover:bg-accent"
                    :aria-expanded="diagnosticsExpanded"
                    data-testid="diagnostics-more"
                    @click="diagnosticsExpanded = true"
                >
                    {{ t("chat.toolDiagnosticsMore", { count: hiddenDiagnosticsCount }) }}
                </button>
            </div>

            <div v-if="isJobCard" class="space-y-1.5" data-testid="job-output-panel">
                <div class="flex items-center gap-2">
                    <span class="font-medium text-foreground">{{ t("chat.jobOutputTitle") }}</span>
                    <span
                        v-if="displayJobStatus"
                        class="rounded px-1.5 py-0.5 text-xs"
                        :class="jobStatusClass(displayJobStatus)"
                        data-testid="job-status"
                        >{{ runtimeT(`chat.jobStatus.${displayJobStatus}`) }}</span
                    >
                    <button
                        type="button"
                        class="ml-auto rounded border px-2 py-1 text-xs hover:bg-accent disabled:opacity-50"
                        :disabled="jobLoading"
                        data-testid="job-output-load"
                        @click="loadJobOutput(true)"
                    >
                        {{ jobLoaded ? t("chat.jobOutputReload") : t("chat.jobOutputLoad") }}
                    </button>
                </div>
                <p v-if="jobSummary?.jobId" class="truncate text-muted-foreground">
                    <ShortIdText :uuid="jobSummary.jobId" />
                </p>
                <pre
                    v-if="jobLoaded"
                    data-testid="job-output-data"
                    class="max-h-64 overflow-auto rounded bg-muted/30 p-2 font-mono whitespace-pre-wrap break-all"
                    >{{ jobOutput || t("chat.jobOutputEmpty") }}</pre>
                <p v-if="jobTruncated" class="text-muted-foreground">
                    {{ t("chat.jobOutputTruncated") }}
                </p>
                <button
                    v-if="jobHasMore"
                    type="button"
                    class="rounded border px-2 py-1 text-xs hover:bg-accent disabled:opacity-50"
                    :disabled="jobLoading"
                    data-testid="job-output-more"
                    @click="loadJobOutput(false)"
                >
                    {{ t("chat.jobOutputMore") }}
                </button>
                <p v-if="jobError" class="text-destructive" data-testid="job-output-error">
                    {{ jobError }}
                </p>

                <div
                    class="flex flex-wrap items-center gap-2 border-t pt-2"
                    data-testid="job-cancel-row"
                >
                    <template v-if="cancelOutcome">
                        <span
                            class="text-green-600 dark:text-green-400"
                            data-testid="job-cancel-success"
                        >
                            {{
                                cancelOutcome === "orphaned"
                                    ? t("chat.jobCancelOrphaned")
                                    : t("chat.jobCancelDone")
                            }}
                        </span>
                    </template>
                    <template v-else-if="cancelPending">
                        <span class="text-muted-foreground" data-testid="job-cancel-pending">{{
                            t("chat.jobCancelPending")
                        }}</span>
                        <button
                            type="button"
                            class="ml-auto rounded border px-2 py-1 text-xs disabled:opacity-50"
                            disabled
                            data-testid="job-cancel-button"
                        >
                            {{ t("chat.jobCancelButton") }}
                        </button>
                    </template>
                    <template v-else-if="cancelConfirming">
                        <span class="text-muted-foreground" data-testid="job-cancel-confirm-hint">
                            {{ t("chat.jobCancelConfirmHint", { jobId: jobSummary?.jobId ?? "" }) }}
                        </span>
                        <span class="ml-auto flex gap-2">
                            <button
                                type="button"
                                class="rounded border border-destructive/50 px-2 py-1 text-xs text-destructive hover:bg-destructive/10 disabled:opacity-50"
                                data-testid="job-cancel-confirm"
                                @click="submitJobCancel"
                            >
                                {{ t("chat.jobCancelConfirm") }}
                            </button>
                            <button
                                type="button"
                                class="rounded border px-2 py-1 text-xs hover:bg-accent disabled:opacity-50"
                                data-testid="job-cancel-back"
                                @click="cancelConfirming = false"
                            >
                                {{ t("chat.jobCancelBack") }}
                            </button>
                        </span>
                    </template>
                    <template v-else>
                        <span class="text-muted-foreground">{{ t("chat.jobCancelHint") }}</span>
                        <button
                            type="button"
                            class="ml-auto rounded border px-2 py-1 text-xs text-muted-foreground transition-colors hover:bg-accent hover:text-foreground disabled:opacity-50"
                            :disabled="!canCancelJob"
                            data-testid="job-cancel-button"
                            @click="cancelConfirming = true"
                        >
                            {{ t("chat.jobCancelButton") }}
                        </button>
                    </template>
                    <p
                        v-if="cancelError"
                        class="w-full text-destructive"
                        data-testid="job-cancel-error"
                    >
                        {{ cancelError }}
                    </p>
                </div>
            </div>

            <div v-if="hasDiagnostics">
                <button
                    type="button"
                    class="flex items-center gap-1 text-xs text-muted-foreground hover:text-foreground"
                    :aria-expanded="rawExpanded"
                    data-testid="raw-output-toggle"
                    @click="rawExpanded = !rawExpanded"
                >
                    <ChevronDown
                        class="size-3 transition-transform"
                        :class="rawExpanded ? 'rotate-180' : ''"
                        aria-hidden="true"
                    />
                    {{ t("chat.toolRawOutput") }}
                </button>
            </div>

            <div v-if="!hasDiagnostics || rawExpanded" class="space-y-2">
                <div class="font-mono text-muted-foreground">
                    <div class="mb-1 font-medium text-foreground">Arguments</div>
                    <pre
                        data-testid="raw-arguments"
                        class="rounded bg-muted/30 p-2 whitespace-pre-wrap break-all"
                        >{{
                            typeof toolCall.arguments === "string"
                                ? toolCall.arguments
                                : JSON.stringify(toolCall.arguments, null, 2)
                        }}</pre>
                </div>
                <div v-if="toolCall.result" class="font-mono">
                    <div class="mb-1 font-medium text-foreground">Result</div>
                    <ToolOutputBlock
                        :text="resultText"
                        testid="raw-result"
                        :wire-truncated="Boolean(toolCall.resultTruncated || resultLength > 2000)"
                        :wire-bytes="toolCall.resultBytes"
                        truncated-testid="tool-result-truncated"
                    />
                </div>
                <div v-if="toolCall.error" class="font-mono">
                    <div class="mb-1 font-medium text-destructive">Error</div>
                    <pre
                        class="rounded bg-background p-2 whitespace-pre-wrap break-all text-destructive"
                        >{{ toolCall.error }}</pre>
                </div>
            </div>

            <ToolApprovalActions
                v-if="toolCall.status === 'pending'"
                :tool-call-id="toolCall.id"
                @approve="emit('approve', $event)"
                @reject="emit('reject', $event)"
            />
        </div>
    </ProcessRow>
</template>
