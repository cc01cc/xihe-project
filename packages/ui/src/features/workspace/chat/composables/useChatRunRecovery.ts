import { computed, onMounted, watch, type Ref } from "vue";
import { useChatStore } from "../stores/chat.ts";

/**
 * PLAN-292 M3 (C3)：run recovery banner（task-1098 从 `ChatPanel.vue` 逐字外移）。
 *
 * <p>挂载时问一次 CP「最后一 run 的状态」，只呈现三种诚实态；不轮询、不猜。</p>
 */
export function useChatRunRecovery(opts: {
    sessionId: () => string;
    guidancePanelRef: Ref<{ refetch?: () => void } | null>;
}) {
    const chatStore = useChatStore();
    const runRecovery = computed(() => chatStore.runRecovery[opts.sessionId()] ?? null);

    watch(
        runRecovery,
        (recovery) => {
            if (recovery && opts.guidancePanelRef.value) {
                void opts.guidancePanelRef.value.refetch?.();
            }
        },
        { immediate: true },
    );

    function recoverableRunId(): string | null {
        const msgs = chatStore.getMessages(opts.sessionId());
        for (let i = msgs.length - 1; i >= 0; i--) {
            const msg = msgs[i];
            if (msg.role === "assistant" && msg.runId && msg.runStatus !== "succeeded") {
                return msg.runId;
            }
        }
        return null;
    }

    onMounted(() => {
        const runId = recoverableRunId();
        if (runId) void chatStore.refreshRunRecovery(opts.sessionId(), runId);
    });

    /** A failed/uncertain recovery needs alert semantics; a plain "resumed" is a status. */
    const recoveryBannerRole = computed(() =>
        runRecovery.value?.state === "failed" ? "alert" : "status",
    );

    const recoveryBannerClass = computed(() => {
        switch (runRecovery.value?.state) {
            case "resumed":
                return "border-primary/40 bg-primary/10 text-foreground";
            case "cancelled":
                return "border-border bg-muted/40 text-muted-foreground";
            default:
                return "border-destructive/40 bg-destructive/10 text-foreground";
        }
    });

    return {
        runRecovery,
        recoveryBannerRole,
        recoveryBannerClass,
        recoverableRunId,
    };
}
