<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { RefreshCw } from "@lucide/vue";
import { StatusBadge, type StatusTone } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";

const props = defineProps<{
    connection: "snapshot" | "live" | "stale";
}>();

const emit = defineEmits<{ retry: [] }>();
const { t } = useI18n();

const connectionTone = computed<StatusTone>(() => {
    if (props.connection === "live") return "success";
    if (props.connection === "stale") return "warning";
    return "neutral";
});
</script>

<template>
    <div class="flex shrink-0 items-center gap-2 border-b px-3 py-1.5 text-xs">
        <StatusBadge
            :tone="connectionTone"
            :label="t(`monitor.connection.${connection}`)"
            data-testid="monitor-connection-chip"
        />
        <span class="flex-1" />
        <Button
            variant="ghost"
            size="icon-sm"
            data-testid="monitor-refresh"
            :title="t('monitor.refresh')"
            :aria-label="t('monitor.refresh')"
            @click="emit('retry')"
        >
            <RefreshCw class="size-3.5" aria-hidden="true" />
        </Button>
    </div>
</template>
