<script setup lang="ts">
import { useI18n } from "vue-i18n";

import SseSubscriberLimitNotice from "../features/workspace/components/SseSubscriberLimitNotice.vue";

defineProps<{
    userChannelLimitActive: boolean;
    sseNoticeState: "limit" | "reconnecting" | "disconnected" | undefined;
    firstPendingOtherSession: unknown | null;
    pendingForOtherSessionCount: number;
    totalPendingApprovalCount: number;
}>();

const emit = defineEmits<{
    retryUserChannel: [];
    retryWorkspaceChannel: [];
    goToFirstPendingSession: [];
}>();

const { t } = useI18n();
</script>

<template>
    <!-- BL-335 / task-1516：SSE 链路的唯一横幅（limit / disconnected / reconnecting）。 -->
    <SseSubscriberLimitNotice
        v-if="userChannelLimitActive"
        channel="user"
        state="limit"
        code="USER_CHANNEL_FULL"
        :on-retry="() => emit('retryUserChannel')"
    />
    <SseSubscriberLimitNotice
        v-if="sseNoticeState"
        channel="workspace"
        :state="sseNoticeState"
        :on-retry="() => emit('retryWorkspaceChannel')"
    />

    <div
        v-if="firstPendingOtherSession"
        data-testid="global-pending-approval-banner"
        class="sticky top-0 z-20 flex shrink-0 items-center justify-between gap-3 border-b border-amber-500/40 bg-amber-500/10 px-4 py-3 text-sm backdrop-blur-sm"
        role="status"
    >
        <div class="min-w-0">
            <p class="font-medium">{{ t("sidebar.pendingApprovalBanner") }}</p>
            <p class="text-xs text-muted-foreground">
                <span class="tabular-nums">{{ pendingForOtherSessionCount }}</span>
                {{ t("sidebar.pendingApprovalCount") }}
            </p>
        </div>
        <button
            type="button"
            data-testid="global-pending-approval-go-to"
            class="shrink-0 rounded-md border border-amber-500/40 px-3 py-1.5 text-sm font-medium transition hover:bg-amber-500/10 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            @click="emit('goToFirstPendingSession')"
        >
            {{ t("sidebar.pendingApprovalGoTo") }}
        </button>
    </div>
    <div data-testid="pending-approval-live" aria-live="polite" class="sr-only">
        {{ t("sidebar.pendingApprovalLive") }}: {{ totalPendingApprovalCount }}
    </div>
</template>
