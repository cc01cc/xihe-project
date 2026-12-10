<script setup lang="ts">
import { useI18n } from "vue-i18n";
import MotionStateIcon from "@/components/MotionStateIcon.vue";

defineProps<{
    phase: "loading" | "error" | "ready" | "empty";
    error: string | null;
}>();
defineEmits<{ retry: [] }>();

const { t } = useI18n();
</script>

<template>
    <div
        v-if="phase === 'error'"
        data-testid="chat-history-error"
        role="alert"
        class="flex flex-1 flex-col items-center justify-center gap-3 px-4 text-center"
    >
        <p class="max-w-md text-sm text-destructive">{{ error }}</p>
        <button
            type="button"
            data-testid="chat-history-retry"
            class="rounded-md border border-border px-3 py-1.5 text-xs hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            @click="$emit('retry')"
        >
            {{ t("common.retry") }}
        </button>
    </div>
    <div
        v-else
        data-testid="chat-history-loading"
        role="status"
        aria-live="polite"
        aria-busy="true"
        class="flex flex-1 items-center justify-center gap-2 text-sm text-muted-foreground"
    >
        <MotionStateIcon state="running" size="size-4" />
        {{ t("common.loading") }}
    </div>
</template>
