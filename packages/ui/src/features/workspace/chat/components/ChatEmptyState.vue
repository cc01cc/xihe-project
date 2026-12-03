<script setup lang="ts">
import { useI18n } from "vue-i18n";

/**
 * 空会话首屏：标语 + 建议按钮（task-1098 从 `ChatPanel.vue` 逐字外移）。
 *
 * task-1528 / task-1796：欢迎语只在会话存在「可用 Agent」时出现；没有默认 TO 收件人时
 * 换成「消息只保存、不会触发回复」的说明，避免与 composer 的接收人提示同屏矛盾。
 */
defineProps<{
    suggestions: ReadonlyArray<string>;
    hasAgentRecipient: boolean;
    /** Whether the composer already has a default TO target for this session. */
    hasDefaultTo: boolean;
}>();

defineEmits<{ send: [text: string]; addAgent: [] }>();

const { t } = useI18n();
</script>

<template>
    <div
        class="flex-1 min-h-0 overflow-y-auto flex flex-col items-center justify-center gap-4 px-4"
    >
        <div class="text-2xl font-semibold text-muted-foreground">{{ t("chat.brandName") }}</div>
        <!-- An agent exists, but no recipient is selected: explain the consequence without a reply promise. -->
        <p
            v-if="hasAgentRecipient && !hasDefaultTo"
            class="max-w-md text-center text-sm text-muted-foreground"
            data-testid="chat-empty-no-default-to"
        >
            {{ t("chat.emptyNoDefaultTo") }}
        </p>
        <template v-else-if="hasAgentRecipient">
            <p class="text-sm text-muted-foreground text-center max-w-md">
                {{ t("chat.emptyGreeting", { brand: t("chat.brandName") }) }}
            </p>
            <div class="flex flex-wrap gap-2 justify-center max-w-md">
                <button
                    v-for="suggestion in suggestions"
                    :key="suggestion"
                    class="px-3 py-1.5 text-xs rounded-full border border-border bg-muted/30 text-muted-foreground hover:text-foreground hover:bg-accent transition-colors"
                    @click="$emit('send', suggestion)"
                >
                    {{ suggestion }}
                </button>
            </div>
        </template>
        <template v-else>
            <p
                class="text-sm text-muted-foreground text-center max-w-md"
                data-testid="chat-no-agent-greeting"
            >
                {{ t("chat.noAgentGreeting") }}
            </p>
            <p class="max-w-full overflow-x-auto whitespace-nowrap text-xs text-muted-foreground">
                {{ t("chat.noAgentHint") }}
            </p>
            <button
                type="button"
                class="px-3 py-1.5 text-xs rounded bg-primary text-primary-foreground hover:opacity-90"
                data-testid="chat-add-agent"
                @click="$emit('addAgent')"
            >
                {{ t("chat.addAgentAction") }}
            </button>
        </template>
    </div>
</template>
