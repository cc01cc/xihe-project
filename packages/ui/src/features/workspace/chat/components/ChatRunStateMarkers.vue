<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Clock, ShieldAlert } from "@lucide/vue";
import { Marker, MarkerContent, MarkerIcon } from "@/components/ui/marker";

/**
 * 排队（parked Run）与等待审批两条状态带（task-1098 从 `ChatPanel.vue` 逐字外移）。
 * 位置保持在失败发送提示之后、消息列表之前，与拆分前一致。
 */
defineProps<{
    runQueued: { reason?: string } | null;
    queuedHint: string;
    approval: { tool: string } | null;
    approvalLabel: string;
}>();

const { t } = useI18n();
</script>

<template>
    <!-- PLAN-0631 D31-04: parked Run — say what is happening instead of a silent spinner. -->
    <Marker
        v-if="runQueued"
        data-testid="chat-run-queued"
        role="status"
        aria-live="polite"
        class="mx-4 mt-2 rounded-lg border border-border bg-card px-3 py-2"
    >
        <MarkerIcon>
            <Clock class="size-3.5" aria-hidden="true" />
        </MarkerIcon>
        <MarkerContent>
            <span class="font-medium text-foreground">{{ t("chat.runState.queued") }}</span>
            <span class="ml-2">{{ queuedHint }}</span>
        </MarkerContent>
    </Marker>

    <!-- PLAN-0631 D31-03: approval pending must be a readable status region even when
         the decision modal is dismissed; it is not dismissible and not clickable. -->
    <Marker
        v-if="approval"
        data-testid="chat-approval-waiting"
        role="status"
        aria-live="polite"
        class="mx-4 mt-2 rounded-lg border border-border bg-card px-3 py-2"
    >
        <MarkerIcon>
            <ShieldAlert class="size-3.5" aria-hidden="true" />
        </MarkerIcon>
        <MarkerContent>
            <span class="font-medium text-foreground">{{ approvalLabel }}</span>
            <span class="ml-2">{{ approval.tool }}</span>
        </MarkerContent>
    </Marker>
</template>
