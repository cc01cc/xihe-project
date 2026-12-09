<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { formatDateTime } from "../../lib/dateFormat";
import type { AuditEntryDetail, AuditTimelineEvent } from "@/types";

/**
 * task-2183 · 执行链下钻（只读）。
 *
 * <p>与会话/MCP 两个入口面板共用这一份展示：数据只来自 `useAuditStore().selectedDetail`，
 * 这里不持有第二个 detail 请求，也不改写 store 的筛选状态。</p>
 */
const props = defineProps<{
    detail: AuditEntryDetail | null;
    loading: boolean;
}>();

const { t } = useI18n();

function transition(event: AuditTimelineEvent): string {
    return [event.fromStatus, event.toStatus].filter(Boolean).join(" → ");
}

function eventMeta(event: AuditTimelineEvent): string {
    return [
        event.actorType,
        event.errorCode,
        event.cancelReason,
        event.terminalOutcome,
        event.decisionKind,
    ]
        .filter(Boolean)
        .join(" · ");
}

function time(value?: string | null): string {
    return formatDateTime(value, t("settings.auditNotAvailable"));
}

const timeline = computed(() => props.detail?.timeline ?? []);
const attempts = computed(() => props.detail?.attempts ?? []);
</script>

<template>
    <section data-testid="audit-trace" class="space-y-3">
        <h3 class="text-xs font-medium tracking-widest text-muted-foreground">
            {{ t("auditPanels.traceTitle") }}
        </h3>
        <p v-if="loading" class="text-sm text-muted-foreground">
            {{ t("auditPanels.traceLoading") }}
        </p>
        <p
            v-else-if="!detail || (timeline.length === 0 && attempts.length === 0)"
            data-testid="audit-trace-empty"
            class="text-sm text-muted-foreground"
        >
            {{ t("auditPanels.traceEmpty") }}
        </p>
        <template v-else>
            <div v-if="attempts.length > 0" class="space-y-2">
                <h4 class="text-xs text-muted-foreground">{{ t("auditPanels.attempts") }}</h4>
                <ul class="space-y-2">
                    <li
                        v-for="attempt in attempts"
                        :key="attempt.id"
                        class="flex items-center justify-between gap-3 border-l-2 border-border pl-3 text-sm"
                    >
                        <span>
                            <span class="font-medium">{{ attempt.stage }}</span>
                            <span class="text-xs text-muted-foreground">
                                {{ attempt.module }} #{{ attempt.retryNo }}
                            </span>
                        </span>
                        <span class="shrink-0 text-xs text-muted-foreground">
                            {{ attempt.status }} · {{ attempt.durationMs ?? 0 }}ms
                        </span>
                    </li>
                </ul>
            </div>
            <ul v-if="timeline.length > 0" class="space-y-2">
                <li
                    v-for="event in timeline"
                    :key="event.sequence"
                    class="flex flex-wrap items-center justify-between gap-2 border-l-2 border-border pl-3 text-sm"
                >
                    <span class="font-mono text-xs">{{ event.eventType }}</span>
                    <span class="text-xs text-muted-foreground">
                        {{ transition(event) }}
                        <template v-if="eventMeta(event)"> · {{ eventMeta(event) }}</template>
                        <template v-if="event.createdAt"> · {{ time(event.createdAt) }}</template>
                    </span>
                </li>
            </ul>
        </template>
    </section>
</template>
