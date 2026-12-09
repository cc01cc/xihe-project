<script setup lang="ts">
import { useI18n } from "vue-i18n";

defineProps<{
    workspaceId: string;
    visible: boolean;
    hasMore: boolean;
    pageSize: number;
}>();

const emit = defineEmits<{ showMore: [] }>();
const { t } = useI18n();
</script>

<template>
    <div v-if="visible" class="px-2 pb-1">
        <button
            v-if="hasMore"
            type="button"
            :data-testid="`sidebar-workspace-group-more-${workspaceId}`"
            class="w-full rounded-md px-2 py-1 text-left text-xs text-muted-foreground transition-colors hover:bg-sidebar-accent hover:text-sidebar-accent-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            @click="emit('showMore')"
        >
            {{ t("sidebar.showMoreSessions", { count: pageSize }) }}
        </button>
        <p
            v-else
            :data-testid="`sidebar-workspace-group-all-${workspaceId}`"
            class="px-2 py-1 text-xs text-muted-foreground/70"
        >
            {{ t("sidebar.allSessionsShown") }}
        </p>
    </div>
</template>
