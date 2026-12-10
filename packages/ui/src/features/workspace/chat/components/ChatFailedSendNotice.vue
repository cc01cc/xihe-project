<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from "@/components/ui/collapsible";
import type { ErrorPresentation } from "../../../../lib/errorMessages";
import type { Message } from "../../../../types";

/**
 * task-931 / D-1934 / R65：失败发送的持久提示条。
 * task-1025：错误必须指名「哪条连接 / 哪个模型」。task-1098 从 `ChatPanel.vue` 逐字外移。
 */
defineProps<{
    notice: Message;
    presentation: ErrorPresentation;
    agentName: string | null;
    target: { connection: string; model: string } | null;
}>();

defineEmits<{ retry: [messageId: string] }>();

const { t } = useI18n();
</script>

<template>
    <div
        data-testid="chat-failed-send"
        role="alert"
        class="mx-4 mt-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
    >
        <div class="flex flex-wrap items-center gap-2">
            <span
                v-if="agentName"
                data-testid="chat-failed-send-agent"
                class="font-medium"
                >{{ t("chat.delivery.failureTarget", { name: agentName }) }}</span
            >
            <span class="font-medium">{{ presentation.copy }}</span>
            <span class="text-muted-foreground">
                {{ t("errors.errorCodeLabel") }}
                <code
                    data-testid="chat-failed-send-code"
                    class="select-all rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px]"
                    >{{ notice.errorCode }}</code
                >
            </span>
            <button
                type="button"
                class="ml-auto shrink-0 font-medium text-primary transition hover:underline focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                data-testid="chat-failed-send-retry"
                @click="$emit('retry', notice.id)"
            >
                {{ t("common.retry") }}
            </button>
        </div>
        <p
            v-if="target"
            data-testid="chat-failed-send-target"
            class="mt-1 text-[11px] text-muted-foreground"
        >
            {{
                t("chat.failedSendTarget", {
                    connection: target.connection,
                    model: target.model,
                })
            }}
        </p>
        <Collapsible v-if="presentation.technicalDetail">
            <CollapsibleTrigger as-child>
                <button
                    type="button"
                    class="mt-1 rounded text-xs text-muted-foreground underline underline-offset-2"
                    data-testid="chat-failed-send-detail-toggle"
                >
                    {{ t("errors.technicalDetail") }}
                </button>
            </CollapsibleTrigger>
            <CollapsibleContent>
                <pre
                    data-testid="chat-failed-send-detail-body"
                    class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                    >{{ presentation.technicalDetail }}</pre>
            </CollapsibleContent>
        </Collapsible>
    </div>
</template>
