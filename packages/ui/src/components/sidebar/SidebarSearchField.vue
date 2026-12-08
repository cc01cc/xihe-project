<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Search, X } from "@lucide/vue";

defineProps<{ query: string }>();
const emit = defineEmits<{ "update:query": [value: string]; clear: [] }>();
const { t } = useI18n();
</script>

<template>
    <div class="relative">
        <Search
            class="pointer-events-none absolute left-2 top-1/2 size-3.5 -translate-y-1/2 text-muted-foreground"
            aria-hidden="true"
        />
        <input
            :value="query"
            type="text"
            autocomplete="off"
            data-testid="sidebar-session-search"
            class="w-full rounded-md border border-sidebar-border bg-background py-1.5 pl-7 pr-7 text-sm text-sidebar-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-1 focus:ring-ring"
            :placeholder="t('sidebar.search')"
            :aria-label="t('sidebar.searchSessions')"
            @input="emit('update:query', ($event.target as HTMLInputElement).value)"
        />
        <button
            v-if="query"
            type="button"
            data-testid="sidebar-search-clear"
            class="absolute right-1 top-1/2 -translate-y-1/2 rounded p-1 text-muted-foreground transition-colors hover:bg-sidebar-accent"
            :aria-label="t('sidebar.clearSearch')"
            :title="t('sidebar.clearSearch')"
            @click="emit('clear')"
        >
            <X class="size-3.5" aria-hidden="true" />
        </button>
    </div>
</template>
