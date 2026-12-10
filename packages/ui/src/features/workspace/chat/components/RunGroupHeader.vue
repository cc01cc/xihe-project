<script setup lang="ts">
/**
 * PLAN-0659 T1.1：session 线程里的 **run 头**（主行 + 失败原因摘要）。
 *
 * 一条 run 头 + 其下缩进的该 run 内容（缩进由 `MessageList` 的容器负责）。失败/取消的 run
 * 由 `MessageList` 默认折叠过程正文，但失败原因仍留在 header；技术码收进 details。
 *
 * 刻意保持中性：只有 failed/cancelled 才染红（注意力预算：danger 只染危险元素）；其余状态
 * 用 muted 文字。`runShortCode` 仅展示，身份一律用 `data-run-id` 全文（见 `runView.ts`）。
 */
import { computed } from "vue";
import { ChevronRight, CircleAlert, ClipboardList } from "@lucide/vue";
import type { Component } from "vue";
import MotionStateIcon, { type MotionState } from "../../../../components/MotionStateIcon.vue";
import StatusTransition from "../../../../components/StatusTransition.vue";
import { runStateLabelKey, runStateTier } from "../runStateView";
import { formatRunDuration, runShortCode } from "../runView";
import { useI18n } from "vue-i18n";

const props = defineProps<{
    runId: string;
    /** wire 状态（`ChatRunResponse["status"] | "interrupted" | undefined`）。 */
    status?: string | null;
    terminalOutcome?: string | null;
    createdAt?: string | null;
    terminalAt?: string | null;
    principalName?: string;
    collapsed: boolean;
    /** 可读失败原因；技术码与原始详情只在下方 details 中。 */
    failureReason?: string | null;
    failureCode?: string | null;
    failureDetail?: string | null;
}>();

defineEmits<{ toggle: []; openAudit: [] }>();

const { t } = useI18n();

const shortCode = computed(() => runShortCode(props.runId));
const duration = computed(() => formatRunDuration(props.createdAt, props.terminalAt));
const failed = computed(
    () =>
        props.status === "failed" ||
        props.status === "cancelled" ||
        props.terminalOutcome === "error" ||
        props.terminalOutcome === "cancelled",
);
const statusLabel = computed(() => {
    const key = props.status ? runStateLabelKey(props.status) : null;
    if (key) return t(key);
    return props.status ?? "";
});
const tier = computed(() => runStateTier(props.status ?? undefined));
interface StatusMotion {
    state: MotionState;
    icon?: Component;
    class?: string;
}
const statusMotion = computed<StatusMotion | null>(() => {
    const currentTier = tier.value;
    if (currentTier === null) return null;
    if (currentTier === "needs-human") {
        return {
            state: "pending",
            icon: CircleAlert,
            class: "text-amber-600 dark:text-amber-400",
        };
    }
    if (currentTier === "active") return { state: "running" };
    if (currentTier === "stopping") return { state: "cancelled" };
    return {
        state: props.status === "succeeded" || props.status === "partial" ? "completed" : "failed",
    };
});
</script>

<template>
    <div
        class="mt-2 px-1 text-xs text-muted-foreground"
        data-testid="run-header"
        :data-run-id="runId"
        :data-run-status="status ?? undefined"
        :data-run-tier="tier ?? undefined"
        :data-failed="failed ? 'true' : undefined"
    >
        <div class="flex items-center gap-1.5">
            <button
                type="button"
                class="flex min-w-0 flex-1 items-center gap-1.5 text-left transition-colors hover:text-foreground"
                :aria-expanded="!collapsed"
                :aria-label="t('chat.runHeader.toggle', { run: shortCode })"
                data-testid="run-header-toggle"
                @click="$emit('toggle')"
            >
                <ChevronRight
                    class="size-3 shrink-0 transition-transform"
                    :class="collapsed ? '' : 'rotate-90'"
                    aria-hidden="true"
                />
                <span class="shrink-0 font-mono" data-testid="run-header-run-id"
                    >run-{{ shortCode }}</span
                >
                <MotionStateIcon
                    v-if="statusMotion"
                    :state="statusMotion.state"
                    :icon="statusMotion.icon"
                    :class="['shrink-0', statusMotion.class]"
                    data-testid="run-header-motion"
                />
                <span
                    v-if="principalName"
                    class="min-w-0 truncate text-foreground/80"
                    data-testid="run-header-principal"
                    >{{ principalName }}</span
                >
                <span class="ml-auto flex shrink-0 items-center gap-2">
                    <span v-if="duration" class="tabular-nums" data-testid="run-header-duration">{{
                        duration
                    }}</span>
                    <span
                        v-if="statusLabel"
                        class="shrink-0"
                        :class="failed ? 'text-destructive' : ''"
                        data-testid="run-header-status"
                    >
                        <StatusTransition :state="props.status ?? 'unknown'" :label="statusLabel" />
                    </span>
                </span>
            </button>
            <button
                type="button"
                class="shrink-0 rounded p-0.5 text-muted-foreground hover:bg-accent hover:text-foreground"
                :aria-label="t('auditPanels.sessionTitle')"
                :title="t('auditPanels.sessionTitle')"
                data-testid="run-header-audit"
                @click="$emit('openAudit')"
            >
                <ClipboardList class="size-3.5" aria-hidden="true" />
            </button>
        </div>
        <details
            v-if="failureReason"
            class="ml-4 mt-1 rounded border border-destructive/20 bg-destructive/5 px-2 py-1"
            data-testid="run-header-failure"
        >
            <summary
                class="cursor-pointer text-destructive marker:text-muted-foreground"
                data-testid="run-header-failure-summary"
            >
                {{ failureReason }}
            </summary>
            <div
                v-if="failureCode || failureDetail"
                class="mt-1 space-y-1 border-t border-destructive/15 pt-1 text-muted-foreground"
                data-testid="run-header-failure-details"
            >
                <p v-if="failureCode" class="font-mono">{{ failureCode }}</p>
                <p v-if="failureDetail" class="whitespace-pre-wrap break-words">
                    {{ failureDetail }}
                </p>
            </div>
        </details>
    </div>
</template>
