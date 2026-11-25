<script setup lang="ts">
import { useI18n } from "vue-i18n";

/**
 * 空会话首屏：标语 + 建议按钮（task-1098 从 `ChatPanel.vue` 逐字外移）。
 */
defineProps<{ suggestions: ReadonlyArray<string> }>();

defineEmits<{ send: [text: string] }>();

const { t } = useI18n();
</script>

<template>
    <div
        class="flex-1 min-h-0 overflow-y-auto flex flex-col items-center justify-center gap-4 px-4"
    >
        <div class="text-2xl font-semibold text-muted-foreground">xihe</div>
        <p class="text-sm text-muted-foreground text-center max-w-md">
            {{ t("chat.emptyGreeting") }}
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
    </div>
</template>
