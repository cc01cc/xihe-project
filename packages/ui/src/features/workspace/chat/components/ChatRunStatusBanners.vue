<script setup lang="ts">
import { useI18n } from "vue-i18n";
import type { SessionStreamState } from "../composables/useSSE.ts";

/**
 * PLAN-292 M3 (C3)：run recovery banner（task-1098 从 `ChatPanel.vue` 逐字外移）。
 * 位置保持在 derived-state 面板之前，与拆分前一致。
 *
 * task-1956：会话流状态是本会话 SSE 的独立状态，不复用 run recovery 的文案、testid
 * 或操作。`connected` 不渲染；`reconnecting` 只说明自动重试；`disconnected` 才给
 * 唯一的手动重连入口。
 */
defineProps<{
    recovery: { message: string } | null;
    recoveryClass: string;
    recoveryRole: "alert" | "status";
    sessionStreamState: SessionStreamState;
    sessionStreamDetail: string | null;
}>();

defineEmits<{ dismissRecovery: []; reconnectSessionStream: [] }>();

const { t } = useI18n();
</script>

<template>
    <div class="contents">
        <div
            v-if="recovery"
            data-testid="run-recovery-banner"
            class="flex items-center justify-between gap-3 mx-4 mt-3 px-3 py-2 rounded-lg border text-sm"
            :class="recoveryClass"
            :role="recoveryRole"
        >
            <span>{{ recovery.message }}</span>
            <button
                type="button"
                class="px-2 py-0.5 text-xs rounded border border-border hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring shrink-0"
                data-testid="run-recovery-dismiss"
                @click="$emit('dismissRecovery')"
            >
                {{ t("chat.runRecoveryDismiss") }}
            </button>
        </div>

        <div
            v-if="sessionStreamState !== 'connected'"
            data-testid="session-stream-banner"
            :data-session-stream-state="sessionStreamState"
            class="flex items-center justify-between gap-3 mx-4 mt-2 px-3 py-1.5 rounded-md border border-dashed text-xs"
            :class="
                sessionStreamState === 'disconnected'
                    ? 'border-amber-500/40 bg-amber-500/10'
                    : 'border-border bg-muted/30 text-muted-foreground'
            "
            :role="sessionStreamState === 'disconnected' ? 'alert' : 'status'"
            aria-live="polite"
            aria-atomic="true"
        >
            <span class="flex min-w-0 flex-col gap-0.5">
                <span class="font-medium">
                    {{
                        sessionStreamState === "disconnected"
                            ? t("chat.sessionStreamDisconnected")
                            : t("chat.sessionStreamReconnecting")
                    }}
                </span>
                <span v-if="sessionStreamState === 'disconnected'" class="text-muted-foreground">
                    {{ sessionStreamDetail || t("chat.sessionStreamDisconnectedHint") }}
                </span>
            </span>
            <button
                v-if="sessionStreamState === 'disconnected'"
                type="button"
                class="px-2 py-0.5 text-xs rounded border border-border bg-background hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring shrink-0"
                data-testid="session-stream-reconnect"
                @click="$emit('reconnectSessionStream')"
            >
                {{ t("chat.sessionStreamReconnect") }}
            </button>
        </div>
    </div>
</template>
