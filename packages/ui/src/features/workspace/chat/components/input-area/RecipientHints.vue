<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Info } from "@lucide/vue";

/**
 * composer 收件人栏的非阻塞提示（没有接收人的普通消息 / 深链不可满足）。
 * 来源：InputArea.vue（task-1584 结构拆分）。
 */
defineProps<{
    showNoRecipientHint: boolean;
    unsatRecipients: string[];
}>();

const emit = defineEmits<{
    "dismiss-unsat": [];
}>();

const { t } = useI18n();
</script>

<template>
    <div
        v-if="showNoRecipientHint"
        data-testid="composer-no-recipient-hint"
        role="status"
        class="flex items-start gap-2 px-2 text-xs text-muted-foreground"
    >
        <Info class="mt-0.5 size-3.5 shrink-0" aria-hidden="true" />
        <span class="min-w-0 flex-1 leading-relaxed">{{ t("chat.input.toEmptyHint") }}</span>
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
