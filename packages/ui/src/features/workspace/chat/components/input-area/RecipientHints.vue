<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Info } from "@lucide/vue";

/**
 * composer 收件人栏的两条一次性提示（显式空 TO / 深链不可满足）。
 * 来源：InputArea.vue（task-1584 结构拆分，模板与 testid 原样搬迁，无行为变更）。
 */
defineProps<{
    showToEmptyHint: boolean;
    unsatRecipients: string[];
}>();

const emit = defineEmits<{
    "dismiss-to-empty": [];
    "dismiss-unsat": [];
}>();

const { t } = useI18n();
</script>

<template>
    <div
        v-if="showToEmptyHint"
        data-testid="chat-to-empty-hint"
        role="status"
        class="flex items-start gap-2 px-2 text-xs text-muted-foreground"
    >
        <Info class="mt-0.5 size-3.5 shrink-0" aria-hidden="true" />
        <span class="min-w-0 flex-1 leading-relaxed">{{ t("chat.input.toEmptyHint") }}</span>
        <button
            type="button"
            data-testid="chat-to-empty-hint-dismiss"
            class="shrink-0 rounded-sm px-1 transition-colors hover:text-foreground"
            @click="emit('dismiss-to-empty')"
        >
            {{ t("chat.input.toEmptyHintDismiss") }}
        </button>
    </div>
    <div
        v-if="unsatRecipients.length > 0"
        data-testid="compose-deeplink-unsat-hint"
        role="status"
        class="flex items-start gap-2 px-2 text-xs text-muted-foreground"
    >
        <Info class="mt-0.5 size-3.5 shrink-0" aria-hidden="true" />
        <span class="min-w-0 flex-1 space-y-0.5 leading-relaxed">
            <span class="block">
                {{
                    t("chat.input.composeDeeplinkUnsat", {
                        count: unsatRecipients.length,
                        ids: unsatRecipients.join("、"),
                    })
                }}
            </span>
            <span class="block">{{ t("chat.input.composeDeeplinkUnsatWhy") }}</span>
        </span>
        <button
            type="button"
            data-testid="compose-deeplink-unsat-dismiss"
            class="shrink-0 rounded-sm px-1 transition-colors hover:text-foreground"
            @click="emit('dismiss-unsat')"
        >
            {{ t("chat.input.toEmptyHintDismiss") }}
        </button>
    </div>
</template>
