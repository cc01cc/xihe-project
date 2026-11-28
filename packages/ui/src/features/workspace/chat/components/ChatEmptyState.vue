<script setup lang="ts">
import { useI18n } from "vue-i18n";

/**
 * 空会话首屏：标语 + 建议按钮（task-1098 从 `ChatPanel.vue` 逐字外移）。
 *
 * task-1528：欢迎语只在会话存在默认 TO 智能体时渲染；没有智能体时显示引导和添加入口。
 */
defineProps<{
    suggestions: ReadonlyArray<string>;
    hasDefaultToAgent: boolean;
}>();

defineEmits<{ send: [text: string]; addAgent: [] }>();

const { t } = useI18n();
</script>

<template>
    <div
        class="flex-1 min-h-0 overflow-y-auto flex flex-col items-center justify-center gap-4 px-4"
    >
        <div class="text-2xl font-semibold text-muted-foreground">{{ t("chat.brandName") }}</div>
        <template v-if="hasDefaultToAgent">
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
