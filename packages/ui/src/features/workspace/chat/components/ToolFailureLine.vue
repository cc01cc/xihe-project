<script setup lang="ts">
import { computed, ref } from "vue";
import { useI18n } from "vue-i18n";
import { Copy } from "@lucide/vue";
import { logger } from "../../../../lib/logger";
import ToolAuditPanel from "./ToolAuditPanel.vue";

const props = defineProps<{
    error?: string;
    errorCode?: string;
    runId?: string;
    toolCallId: string;
    toolName: string;
    canRetry?: boolean;
}>();

const emit = defineEmits<{ retry: [id: string] }>();
const { t } = useI18n();
const auditOpen = ref(false);
const copied = ref(false);

const errorText = computed(() => props.error?.trim() || t("chat.toolStatus.failed"));
const failurePayload = computed(() =>
    [props.errorCode, props.error].filter((value): value is string => Boolean(value)).join("\n"),
);

async function copyFailure(): Promise<void> {
    if (!failurePayload.value) return;
    try {
        await navigator.clipboard.writeText(failurePayload.value);
        copied.value = true;
        setTimeout(() => {
            copied.value = false;
        }, 2000);
    } catch (cause: unknown) {
        logger.warn("Failed to copy tool failure", cause);
    }
}
</script>

<template>
    <div
        class="flex min-w-0 items-center gap-2 border-t border-destructive/30 bg-destructive/5 px-2 py-1 text-xs text-destructive"
        data-testid="tool-failure-line"
    >
        <span class="min-w-0 flex-1 truncate" :title="error" data-testid="tool-failure-error">
            {{ errorText }}
        </span>
        <button
            v-if="errorCode"
            type="button"
            class="shrink-0 rounded border border-destructive/30 px-1 font-mono text-[11px]"
            :title="errorCode"
            data-testid="tool-failure-code"
            @click="copyFailure"
        >
            {{ errorCode }}
        </button>
        <button
            type="button"
            class="shrink-0 rounded p-0.5 hover:bg-destructive/10"
            :aria-label="copied ? t('chat.copied') : t('chat.copy')"
            :title="copied ? t('chat.copied') : t('chat.copy')"
            data-testid="tool-failure-copy"
            @click="copyFailure"
        >
            <Copy class="size-3" aria-hidden="true" />
        </button>
        <button
            v-if="canRetry"
            type="button"
            class="shrink-0 rounded border border-destructive/30 px-1.5 py-0.5 hover:bg-destructive/10"
            data-testid="tool-failure-retry"
            @click="emit('retry', toolCallId)"
        >
            {{ t("common.retry") }}
        </button>
        <button
            v-if="runId"
            type="button"
            class="shrink-0 rounded border border-destructive/30 px-1.5 py-0.5 hover:bg-destructive/10"
            :aria-expanded="auditOpen"
            data-testid="tool-failure-audit"
            @click="auditOpen = !auditOpen"
        >
            {{ t("auditPanels.openTrace") }}
        </button>
    </div>
    <ToolAuditPanel
        v-if="auditOpen && runId"
        :run-id="runId"
        :tool-call-id="toolCallId"
        :tool-name="toolName"
    />
</template>
