<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Download, RefreshCw } from "@lucide/vue";
import { Button } from "../../../components/ui/button";
import { Checkbox } from "../../../components/ui/checkbox";

defineProps<{
    compact: boolean;
    loading: boolean;
    exporting: boolean;
    preferringPanel: boolean;
}>();
const emit = defineEmits<{
    refresh: [];
    export: [];
    "update:preferringPanel": [value: boolean | "indeterminate"];
}>();
const { t } = useI18n();
</script>

<template>
    <header class="flex flex-wrap items-start justify-between gap-4">
        <div class="min-w-0">
            <h1
                :class="compact ? 'text-lg font-semibold' : 'text-2xl font-semibold tracking-tight'"
            >
                {{ t("workspaceNav.scratchpadPage.title") }}
            </h1>
            <p v-if="!compact" class="mt-1 max-w-3xl text-sm text-muted-foreground">
                {{ t("workspaceNav.scratchpadPage.description") }}
            </p>
        </div>
        <div class="flex flex-wrap items-center gap-2">
            <Button
                variant="ghost"
                size="sm"
                :aria-label="t('workspaceNav.scratchpadPage.refresh')"
                :disabled="loading"
                data-testid="scratchpad-refresh"
                @click="emit('refresh')"
            >
                <RefreshCw class="size-4" aria-hidden="true" />
            </Button>
            <Button
                data-testid="scratchpad-export"
                variant="outline"
                :disabled="exporting"
                @click="emit('export')"
            >
                <Download class="mr-2 size-4" aria-hidden="true" />
                {{
                    exporting
                        ? t("workspaceNav.scratchpadPage.exporting")
                        : t("workspaceNav.scratchpadPage.export")
                }}
            </Button>
            <label class="flex cursor-pointer items-center gap-2 text-xs text-muted-foreground">
                <Checkbox
                    :model-value="preferringPanel"
                    :aria-label="t('workspaceNav.scratchpadPage.openInNewSessions')"
                    data-testid="scratchpad-prefer-panel"
                    @update:model-value="emit('update:preferringPanel', $event)"
                />
                {{ t("workspaceNav.scratchpadPage.openInNewSessions") }}
            </label>
        </div>
    </header>
</template>
