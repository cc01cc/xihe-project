<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { NotebookPen } from "@lucide/vue";
import type { ErrorPresentation } from "../../../lib/errorMessages";

defineProps<{
    loading: boolean;
    hasNotebook: boolean;
    loadError: ErrorPresentation | null;
    exportError: ErrorPresentation | null;
    notice: string;
}>();

const { t } = useI18n();
</script>

<template>
    <p
        v-if="loadError"
        class="rounded-lg border border-destructive/40 px-3 py-2 text-sm text-destructive"
        role="alert"
        data-testid="scratchpad-load-error"
    >
        {{ loadError.copy }}
    </p>
    <p
        v-if="exportError"
        class="rounded-lg border border-destructive/40 px-3 py-2 text-sm text-destructive"
        role="alert"
        data-testid="scratchpad-export-error"
    >
        {{ exportError.copy }}
    </p>
    <p v-if="notice" class="text-sm text-muted-foreground" role="status">{{ notice }}</p>
    <div
        v-if="loading && !hasNotebook"
        class="flex min-h-40 flex-col items-center justify-center gap-2 rounded-xl border bg-card p-6 text-center"
        role="status"
        data-testid="scratchpad-loading"
    >
        <NotebookPen class="size-8 text-muted-foreground" aria-hidden="true" />
        <p class="text-sm text-muted-foreground">{{ t("workspaceNav.scratchpadPage.loading") }}</p>
    </div>
</template>
