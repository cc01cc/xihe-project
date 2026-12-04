<script setup lang="ts">
import { ref } from "vue";
import { useI18n } from "vue-i18n";

const { t } = useI18n();

const model = defineModel<string>("modelValue", { required: true }),
    emit = defineEmits<{ close: [] }>();
const inputRef = ref<HTMLInputElement | null>(null);

function focusInput(): void {
    inputRef.value?.focus();
}

defineExpose({ focusInput });
</script>

<template>
    <div
        role="search"
        class="flex items-center gap-1 bg-background border rounded-lg shadow-lg px-3 py-1.5"
    >
        <input
            ref="inputRef"
            v-model="model"
            type="search"
            data-testid="message-search-input"
            :aria-label="t('chat.searchMessages')"
            :placeholder="t('chat.searchPlaceholder')"
            class="w-48 text-xs bg-transparent outline-none placeholder:text-muted-foreground"
            @keydown.esc.stop.prevent="emit('close')"
        />
        <button
            type="button"
            class="text-muted-foreground hover:text-foreground transition-colors"
            :aria-label="t('common.closeSearch')"
            @click="emit('close')"
        >
            <svg
                width="14"
                height="14"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                stroke-width="2"
                aria-hidden="true"
            >
                <path d="M18 6L6 18M6 6l12 12" />
            </svg>
        </button>
    </div>
</template>
