<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Clock, ShieldAlert } from "@lucide/vue";
import { Marker, MarkerContent, MarkerIcon } from "@/components/ui/marker";

/**
 * 排队（parked Run）与等待审批两条状态带。
 * 位置固定在失败发送提示之后、消息列表之前。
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
    <!-- Parked Run：说明正在发生什么，而不是给一个无声 spinner。 -->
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

    <!-- 等待审批必须是可读的状态区域，即使决定弹窗已被关闭；它不可关闭、不可点击。 -->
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
