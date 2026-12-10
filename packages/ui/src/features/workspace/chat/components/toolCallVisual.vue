<script setup lang="ts">
/**
 * PLAN-0688: shared visual shell for the dedicated tool cards.
 *
 * It owns the ProcessRow presentation (status icon/tone/label, duration, actor,
 * expandable body) and the expansion state, so the three cards differ in their
 * data rendering, not in status vocabulary. Status/duration mapping comes from
 * `toolCallStatus.ts`; data parsing and routing stay in ToolCallHost.vue.
 */
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import type { ToolCall } from "../../../../types";
import ProcessRow from "./ProcessRow.vue";
import type { ProcessRowActor } from "./ProcessRow.vue";
import ToolFailureLine from "./ToolFailureLine.vue";
import { toolStatusMotion, toolStatusTone, useToolElapsed } from "./toolCallStatus";

const props = defineProps<{
    toolCall: ToolCall;
    summary?: string;
    actor?: ProcessRowActor;
    card: "command" | "patch" | "read";
    step?: number;
    totalSteps?: number;
    parallel?: boolean;
    runId?: string;
    canRetry?: boolean;
    initiallyExpanded?: boolean;
}>();

const expanded = defineModel<boolean>("expanded", { default: false });
const emit = defineEmits<{ retry: [id: string] }>();
const { t } = useI18n();

const statusTone = computed(() => toolStatusTone(props.toolCall.status));
const statusMotion = computed(() => toolStatusMotion(props.toolCall.status));
const statusLabel = computed(() => {
    if (props.toolCall.status === "pending" && props.toolCall.pendingState) {
        if (props.toolCall.pendingState === "awaiting_approval") {
            return t("chat.runState.awaitingApproval");
        }
        if (props.toolCall.pendingState === "queued") return t("chat.runState.queued");
    }
    return t(`chat.toolStatus.${props.toolCall.status}`);
});

const duration = useToolElapsed(props.toolCall);
const mustExpand = computed(
    () =>
        props.initiallyExpanded === true ||
        props.toolCall.status === "failed" ||
        props.toolCall.status === "pending" ||
        Boolean(props.toolCall.error) ||
        Boolean(props.toolCall.refusalCode),
);
if (mustExpand.value) expanded.value = true;
</script>

<template>
    <ProcessRow
        kind="tool"
        :motion-state="statusMotion"
        :tone="statusTone"
        :label="toolCall.name"
        :summary="summary"
        :meta="duration ?? undefined"
        :status="statusLabel"
        :failed="toolCall.status === 'failed'"
        :actor="actor"
        :step="step"
        :total-steps="totalSteps"
        :parallel="parallel"
        expandable
        testid="tool-card"
        toggle-testid="tool-card-toggle"
        :data-tool-card="card"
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
        </template>
        <slot />
    </ProcessRow>
</template>
