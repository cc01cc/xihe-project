<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import type { MessagePart, ToolCall } from "../../../../types";
import type { ProcessRowActor } from "./ProcessRow.vue";
import ReasoningPart from "./parts/ReasoningPart.vue";
import ToolCallHost from "./ToolCallHost.vue";
import { groupStatusCounts, groupToolCallProcess, toolCallStepNumbers } from "./toolCallProcess";
import type { ErrorRecoveryActionId } from "../../../../lib/errorRecovery";

const props = defineProps<{
    reasoningParts: Array<Extract<MessagePart, { type: "reasoning" }>>;
    toolCalls?: ToolCall[];
    actor?: ProcessRowActor;
    sessionId?: string;
    runId?: string;
    canRetry?: boolean;
}>();

const emit = defineEmits<{
    approve: [id: string];
    reject: [id: string];
    retry: [id: string];
    recover: [action: ErrorRecoveryActionId];
}>();

const { t } = useI18n();
const tools = computed(() => props.toolCalls ?? []);
const groups = computed(() => groupToolCallProcess(tools.value));
const steps = computed(() => toolCallStepNumbers(tools.value));
</script>

<template>
    <div
        v-if="reasoningParts.length || tools.length"
        class="mt-1.5 w-full space-y-1"
        data-testid="message-process-timeline"
    >
        <ReasoningPart
            v-for="(part, index) in reasoningParts"
            :key="`reasoning-${index}`"
            :content="part.content"
            :actor="actor"
        />

        <section
            v-for="(group, groupIndex) in groups"
            :key="`tool-group-${groupIndex}`"
            class="space-y-1"
            :data-parallel="group.parallel ? 'true' : undefined"
            data-testid="tool-step-group"
        >
            <div
                v-if="group.parallel"
                class="flex items-center gap-2 px-2 text-[11px] text-muted-foreground"
                data-testid="tool-step-group-header"
            >
                <span aria-hidden="true">⇉</span>
                <span class="font-mono tabular-nums">
                    #{{ steps.get(group.calls[0]!.id) }}–#{{
                        steps.get(group.calls[group.calls.length - 1]!.id)
                    }}
                </span>
                <span class="tabular-nums">×{{ group.calls.length }}</span>
                <span
                    v-if="groupStatusCounts(group.calls).running"
                    class="tabular-nums text-blue-700 dark:text-blue-300"
                >
                    {{ t("chat.toolStatus.running") }}
                    {{ groupStatusCounts(group.calls).running }}
                </span>
                <span
                    v-if="groupStatusCounts(group.calls).waiting"
                    class="tabular-nums text-amber-800 dark:text-amber-300"
                >
                    {{ t("chat.toolStatus.pending") }}
                    {{ groupStatusCounts(group.calls).waiting }}
                </span>
                <span
                    v-if="groupStatusCounts(group.calls).failed"
                    class="tabular-nums text-destructive"
                >
                    {{ t("chat.toolStatus.failed") }}
                    {{ groupStatusCounts(group.calls).failed }}
                </span>
            </div>

            <ToolCallHost
                v-for="call in group.calls"
                :key="call.id"
                :tool-call="call"
                :actor="actor"
                :session-id="sessionId"
                :run-id="runId"
                :step="steps.get(call.id)"
                :total-steps="tools.length"
                :parallel="group.parallel"
                :can-retry="canRetry"
                @approve="emit('approve', $event)"
                @reject="emit('reject', $event)"
                @retry="emit('retry', $event)"
                @recover="emit('recover', $event)"
            />
        </section>
    </div>
</template>
