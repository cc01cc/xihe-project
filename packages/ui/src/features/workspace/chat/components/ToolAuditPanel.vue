<script setup lang="ts">
import { computed, ref } from "vue";
import { useI18n } from "vue-i18n";
import { api } from "../../../../composables/api";
import { logger } from "../../../../lib/logger";
import type { RunTraceEvent, RunTraceResponse } from "../../../../types";

const props = defineProps<{
    runId: string;
    toolCallId: string;
    toolName: string;
}>();

const { t } = useI18n();
const loading = ref(false);
const failed = ref(false);
const trace = ref<RunTraceResponse | null>(null);

const events = computed(() =>
    (trace.value?.events ?? []).filter(
        (event: RunTraceEvent) =>
            event.references.toolCallId === props.toolCallId ||
            (event.toolName !== null && event.toolName === props.toolName),
    ),
);

async function load(): Promise<void> {
    if (loading.value) return;
    loading.value = true;
    failed.value = false;
    try {
        trace.value = await api.getRunTrace(props.runId, { limit: 100 });
    } catch (cause: unknown) {
        logger.warn("Failed to load tool audit trace", cause);
        failed.value = true;
    } finally {
        loading.value = false;
    }
}

void load();
</script>

<template>
    <div class="space-y-1 border-t border-border/60 px-2 py-1.5 text-xs" data-testid="tool-audit">
        <div class="font-medium text-foreground">{{ t("auditPanels.traceTitle") }}</div>
        <p v-if="loading" class="text-muted-foreground">
            {{ t("auditPanels.traceLoading") }}
        </p>
        <p v-else-if="failed" class="flex items-center gap-2 text-destructive">
            <span>{{ t("auditPanels.detailFailed") }}</span>
            <button type="button" class="underline" @click="load">{{ t("common.retry") }}</button>
        </p>
        <ul
            v-else-if="events.length"
            class="space-y-0.5 font-mono text-[11px] text-muted-foreground"
        >
            <li
                v-for="event in events"
                :key="event.eventId"
                class="flex min-w-0 items-center gap-2"
                data-testid="tool-audit-event"
            >
                <span class="shrink-0 text-foreground">{{ event.kind }}</span>
                <span class="shrink-0">{{ event.status ?? "" }}</span>
                <span v-if="event.errorCode" class="shrink-0 text-destructive">{{
                    event.errorCode
                }}</span>
            </li>
        </ul>
        <p v-else class="text-muted-foreground">{{ t("auditPanels.traceEmpty") }}</p>
    </div>
</template>
