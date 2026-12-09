<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Archive, FileText, Plus, RotateCcw } from "@lucide/vue";
import { Button } from "../../../components/ui/button";
import type { NotebookMetadata } from "../lib/notebookWire";

defineProps<{
    notebooks: NotebookMetadata[];
    selectedId: string | null;
    includeArchived: boolean;
    loading: boolean;
}>();

const emit = defineEmits<{
    select: [notebook: NotebookMetadata];
    create: [];
    "toggle-archived": [];
    restore: [notebook: NotebookMetadata];
}>();

const { t, locale } = useI18n();

function formatUpdated(value: string): string {
    return new Intl.DateTimeFormat(locale.value === "en" ? "en-US" : "zh-Hans", {
        dateStyle: "short",
        timeStyle: "short",
    }).format(new Date(value));
}
</script>

<template>
    <aside
        class="flex min-h-0 flex-col gap-3 rounded-xl border bg-card p-3"
        data-testid="scratchpad-list"
    >
        <div class="flex items-center justify-between gap-2">
            <div class="inline-flex rounded-lg border p-0.5">
                <button
                    type="button"
                    class="rounded-md px-2.5 py-1 text-xs"
                    :class="!includeArchived ? 'bg-muted font-medium' : 'text-muted-foreground'"
                    data-testid="scratchpad-tab-active"
                    @click="includeArchived && emit('toggle-archived')"
                >
                    {{ t("workspaceNav.scratchpadPage.activeTab") }}
                </button>
                <button
                    type="button"
                    class="rounded-md px-2.5 py-1 text-xs"
                    :class="includeArchived ? 'bg-muted font-medium' : 'text-muted-foreground'"
                    data-testid="scratchpad-tab-archived"
                    @click="!includeArchived && emit('toggle-archived')"
                >
                    {{ t("workspaceNav.scratchpadPage.archivedTab") }}
                </button>
            </div>
            <Button
                size="sm"
                :disabled="loading"
                data-testid="scratchpad-new"
                @click="emit('create')"
            >
                <Plus class="mr-1 size-4" aria-hidden="true" />
                {{ t("workspaceNav.scratchpadPage.newNotebook") }}
            </Button>
        </div>

        <div
            v-if="notebooks.length === 0"
            class="px-2 py-8 text-center text-sm text-muted-foreground"
        >
            {{
                includeArchived
                    ? t("workspaceNav.scratchpadPage.noArchived")
                    : t("workspaceNav.scratchpadPage.noNotebooks")
            }}
        </div>

        <ul v-else class="min-h-0 space-y-1 overflow-y-auto" role="list">
            <li v-for="notebook in notebooks" :key="notebook.id">
                <div
                    class="group flex items-start gap-1 rounded-lg border border-transparent hover:bg-muted"
                    :class="selectedId === notebook.id ? 'border-border bg-muted' : ''"
                >
                    <button
                        type="button"
                        class="min-w-0 flex-1 px-2.5 py-2 text-left"
                        :data-testid="`scratchpad-item-${notebook.id}`"
                        @click="emit('select', notebook)"
                    >
                        <span class="flex items-center gap-2">
                            <Archive
                                v-if="notebook.archivedAt"
                                class="size-3.5 shrink-0 text-muted-foreground"
                                aria-hidden="true"
                            />
                            <FileText
                                v-else
                                class="size-3.5 shrink-0 text-muted-foreground"
                                aria-hidden="true"
                            />
                            <span class="truncate text-sm font-medium">{{ notebook.title }}</span>
                        </span>
                        <span class="mt-1 block truncate text-xs text-muted-foreground">
                            {{ formatUpdated(notebook.updatedAt) }} ·
                            {{ t("workspaceNav.scratchpadPage.statLines") }}
                            {{ notebook.stats.lines }}
                        </span>
                    </button>
                    <Button
                        v-if="notebook.archivedAt"
                        variant="ghost"
                        size="icon"
                        class="mt-1 mr-1 size-7 shrink-0"
                        :aria-label="t('workspaceNav.scratchpadPage.restore')"
                        :data-testid="`scratchpad-restore-${notebook.id}`"
                        @click="emit('restore', notebook)"
                    >
                        <RotateCcw class="size-3.5" aria-hidden="true" />
                    </Button>
                </div>
            </li>
        </ul>
    </aside>
</template>
