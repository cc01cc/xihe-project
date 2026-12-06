<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { NotebookPen } from "@lucide/vue";

const { t } = useI18n();
</script>

<template>
    <div
        class="flex flex-col items-center justify-center gap-2 rounded-xl border border-dashed bg-card p-8 text-center"
        data-testid="scratchpad-empty"
    >
        <NotebookPen class="size-9 text-muted-foreground" aria-hidden="true" />
        <h2 class="text-base font-semibold">
            {{ t("workspaceNav.scratchpadPage.emptyTitle") }}
        </h2>
        <p class="max-w-md text-sm text-muted-foreground">
            {{ t("workspaceNav.scratchpadPage.emptyBody") }}
        </p>
    </div>
</template>
