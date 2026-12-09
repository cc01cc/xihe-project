<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Alert, AlertDescription } from "@/components/ui/alert";
import { Button } from "@/components/ui/button";
import LoadingSurface from "@/components/LoadingSurface.vue";

defineProps<{
    connection: "snapshot" | "live" | "stale";
    loading: boolean;
    loadFailed: boolean;
    hasData: boolean;
}>();

const emit = defineEmits<{ retry: [] }>();
const { t } = useI18n();
</script>

<template>
    <Alert
        v-if="connection === 'stale'"
        variant="warning"
        role="status"
        class="px-2 py-1.5 text-xs"
        data-testid="monitor-stale-banner"
    >
        <AlertDescription>{{ t("monitor.staleNote") }}</AlertDescription>
    </Alert>
    <Alert
        v-if="loadFailed && hasData"
        variant="destructive"
        class="flex flex-wrap items-center gap-2 px-2 py-1.5 text-xs"
        data-testid="monitor-fetch-failed-banner"
    >
        <AlertDescription class="flex-1">{{ t("monitor.loadFailed") }}</AlertDescription>
        <Button variant="outline" size="xs" @click="emit('retry')">
            {{ t("monitor.retry") }}
        </Button>
    </Alert>
    <LoadingSurface
        v-if="loading"
        compact
        :rows="2"
        :label="t('monitor.loading')"
        testid="monitor-loading"
    />
    <Alert
        v-else-if="!hasData"
        variant="destructive"
        class="flex flex-col items-center gap-2 px-3 py-6 text-xs"
        data-testid="monitor-error"
    >
        <AlertDescription>{{ t("monitor.loadFailed") }}</AlertDescription>
        <Button variant="outline" size="sm" @click="emit('retry')">
            {{ t("monitor.retry") }}
        </Button>
    </Alert>
</template>
