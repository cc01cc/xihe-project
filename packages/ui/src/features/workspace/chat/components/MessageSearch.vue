<script setup lang="ts">
import { ref } from "vue";
import { useI18n } from "vue-i18n";
import { CircleX, Search, X } from "@lucide/vue";

const { t } = useI18n();

const model = defineModel<string>("modelValue", { required: true }),
    emit = defineEmits<{ close: [] }>();
const inputRef = ref<HTMLInputElement | null>(null);

function focusInput(): void {
    inputRef.value?.focus();
}

function clearQuery(): void {
    model.value = "";
    focusInput();
}

defineExpose({ focusInput });
</script>

<template>
    <div
        role="search"
        class="flex items-center gap-1 bg-background border rounded-lg shadow-lg px-3 py-1.5"
    >
        <Search class="size-3.5 shrink-0 text-muted-foreground" aria-hidden="true" />
        <input
            ref="inputRef"
            v-model="model"
            type="text"
            data-testid="message-search-input"
            :aria-label="t('chat.searchMessages')"
            :placeholder="t('chat.searchPlaceholder')"
            class="w-48 text-xs bg-transparent outline-none placeholder:text-muted-foreground focus:outline-none focus-visible:outline-none"
            @keydown.esc.stop.prevent="emit('close')"
        />
        <button
            v-if="model.length > 0"
            type="button"
            data-testid="message-search-clear"
            class="rounded-sm text-muted-foreground transition-colors hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring/50 focus-visible:outline-none"
            :aria-label="t('sidebar.clearSearch')"
            :title="t('sidebar.clearSearch')"
            @click="clearQuery"
        >
            <CircleX class="size-3.5" aria-hidden="true" />
        </button>
        <button
            type="button"
            data-testid="message-search-close"
            class="rounded-sm text-muted-foreground transition-colors hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring/50 focus-visible:outline-none"
            :aria-label="t('common.closeSearch')"
            :title="t('common.closeSearch')"
            @click="emit('close')"
        >
            <X class="size-3.5" aria-hidden="true" />
        </button>
    </div>
</template>
