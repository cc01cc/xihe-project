<script setup lang="ts">
import { useI18n } from "vue-i18n";

/**
 * PLAN-292 M3 (C3)：run recovery banner（task-1098 从 `ChatPanel.vue` 逐字外移）。
 * 位置保持在 derived-state 面板之前，与拆分前一致。
 */
defineProps<{
    recovery: { message: string } | null;
    recoveryClass: string;
    recoveryRole: "alert" | "status";
}>();

defineEmits<{ dismissRecovery: [] }>();

const { t } = useI18n();
</script>

<template>
    <div
        v-if="recovery"
        data-testid="run-recovery-banner"
        class="flex items-center justify-between gap-3 mx-4 mt-3 px-3 py-2 rounded-lg border text-sm"
        :class="recoveryClass"
        :role="recoveryRole"
    >
        <span>{{ recovery.message }}</span>
        <button
            class="px-2 py-0.5 text-xs rounded border border-border hover:bg-accent shrink-0"
            data-testid="run-recovery-dismiss"
            @click="$emit('dismissRecovery')"
        >
            {{ t("chat.runRecoveryDismiss") }}
        </button>
    </div>
</template>
