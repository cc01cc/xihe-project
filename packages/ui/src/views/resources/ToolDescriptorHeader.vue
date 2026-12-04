<script setup lang="ts">
import { RefreshCw } from "@lucide/vue";
import { useI18n } from "vue-i18n";

import { Badge } from "../../components/ui/badge";
import { Button } from "../../components/ui/button";
import type { ToolLayer } from "../../services/toolDescriptors";

/**
 * Shared descriptor surface header. The embedded mode is used when the surrounding workspace or
 * session host already owns the page H1.
 */
defineProps<{
    embedded: boolean;
    writeLayer: ToolLayer;
    loading: boolean;
}>();

const emit = defineEmits<{
    (event: "refresh"): void;
}>();

const { t } = useI18n();

function layerLabel(layer: ToolLayer): string {
    if (layer === "session") return t("resources.toolDescriptors.layerSession");
    if (layer === "workspace") return t("resources.toolDescriptors.layerWorkspace");
    return t("resources.toolDescriptors.layerInstance");
}
</script>

<template>
    <header class="flex flex-wrap items-end justify-between gap-3">
        <div>
            <h1 v-if="!embedded" class="text-sm font-medium">
                {{ t("resources.toolDescriptors.title") }}
            </h1>
            <h2 v-else class="text-sm font-medium">
                {{ t("resources.toolDescriptors.title") }}
            </h2>
            <p class="mt-1 max-w-3xl text-xs text-muted-foreground">
                {{ t("resources.toolDescriptors.description") }}
            </p>
        </div>
        <div class="flex items-center gap-2">
            <Badge variant="secondary">{{ layerLabel(writeLayer) }}</Badge>
            <Button
                variant="outline"
                size="sm"
                data-testid="tool-descriptors-refresh"
                :disabled="loading"
                @click="emit('refresh')"
            >
                <RefreshCw class="size-3.5" aria-hidden="true" />
                {{ t("resources.toolDescriptors.refresh") }}
            </Button>
        </div>
    </header>
</template>
