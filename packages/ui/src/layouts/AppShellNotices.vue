<script setup lang="ts">
import { useI18n } from "vue-i18n";

import SseSubscriberLimitNotice from "../features/workspace/components/SseSubscriberLimitNotice.vue";
import { Alert, AlertDescription } from "../components/ui/alert";
import { Button } from "../components/ui/button";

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

    <Alert
        v-if="firstPendingOtherSession"
        data-testid="global-pending-approval-banner"
        variant="warning"
        role="status"
        class="sticky top-0 z-20 flex shrink-0 items-center justify-between gap-3 rounded-none border-x-0 border-t-0 px-4 py-3 text-sm backdrop-blur-sm"
    >
        <div class="min-w-0">
            <AlertDescription class="font-medium text-current">{{
                t("sidebar.pendingApprovalBanner")
            }}</AlertDescription>
            <p class="text-xs text-muted-foreground">
                <span class="tabular-nums">{{ pendingForOtherSessionCount }}</span>
                {{ t("sidebar.pendingApprovalCount") }}
            </p>
        </div>
        <Button
            type="button"
            variant="outline"
            size="sm"
            class="shrink-0"
            data-testid="global-pending-approval-go-to"
            @click="emit('goToFirstPendingSession')"
        >
            {{ t("sidebar.pendingApprovalGoTo") }}
        </Button>
    </Alert>
    <div data-testid="pending-approval-live" aria-live="polite" class="sr-only">
        {{ t("sidebar.pendingApprovalLive") }}: {{ totalPendingApprovalCount }}
    </div>
</template>
