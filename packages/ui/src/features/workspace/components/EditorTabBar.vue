<script setup lang="ts">
import type { OpenFile } from "../../../types";
import { useI18n } from "vue-i18n";
import { X } from "@lucide/vue";

const { t } = useI18n();

defineProps<{
    openFiles: OpenFile[];
    activePath: string | null;
    activeRootId?: string | null;
}>();

const emit = defineEmits<{
    select: [path: string, rootId?: string];
    close: [path: string, rootId?: string];
}>();
</script>

<template>
    <div
        v-if="openFiles.length > 0"
        class="flex items-center border-b bg-muted/20 shrink-0 overflow-x-auto"
    >
        <div
            v-for="file in openFiles"
            :key="`${file.rootId ?? ''}:${file.path}`"
            role="tab"
            :aria-selected="
                file.path === activePath && (file.rootId ?? null) === (activeRootId ?? null)
            "
            tabindex="0"
            class="flex items-center gap-1.5 px-3 py-1.5 text-xs border-r hover:bg-accent/50 transition-colors shrink-0 cursor-pointer"
            :class="
                file.path === activePath && (file.rootId ?? null) === (activeRootId ?? null)
                    ? 'bg-background font-medium'
                    : 'text-muted-foreground'
            "
            @click="emit('select', file.path, file.rootId)"
            @keydown.enter="emit('select', file.path, file.rootId)"
        >
            <span>{{ file.modified ? "●" : "" }}</span>
            <span class="truncate max-w-24">{{ file.name }}</span>
            <button
                class="ml-1 p-0.5 rounded hover:bg-accent hover:text-foreground"
                :aria-label="t('common.closeTab')"
                @click.stop="emit('close', file.path, file.rootId)"
            >
                <X class="size-3" aria-hidden="true" />
            </button>
        </div>
    </div>
</template>
