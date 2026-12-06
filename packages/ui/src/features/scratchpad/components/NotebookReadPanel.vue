<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { ArrowRight, Search } from "@lucide/vue";
import { Button } from "../../../components/ui/button";
import { Input } from "../../../components/ui/input";
import type { ErrorPresentation } from "../../../lib/errorMessages";

interface NotebookStats {
    lines: number;
    nonEmptyLines: number;
    paragraphs: number;
    codePoints: number;
    utf8Bytes: number;
}

interface NotebookMetadata {
    revision: number;
    ttlDays: number;
    expiresAt: string | null;
    stats: NotebookStats;
    readable: boolean;
}

type ReadMode = "lines" | "paragraphs" | "skip_empty" | "sampled" | "search";

interface ReadWindow {
    text?: string;
    fromLine?: number;
    toLine?: number;
    fromParagraph?: number;
    toParagraph?: number;
    truncated: boolean;
    sampled: boolean;
    mode: ReadMode;
    cursor: { revision: number; nextLine: number; nextParagraph?: number };
    hits?: Array<{ line: number; text: string }>;
}

const props = defineProps<{
    notebook: NotebookMetadata;
    readWindow: ReadWindow | null;
    mode: ReadMode;
    modes: ReadMode[];
    query: string;
    everyN: number;
    reading: boolean;
    loadingRead: boolean;
    error: ErrorPresentation | null;
    formatDate: (value: string | null) => string;
}>();

const emit = defineEmits<{
    "update:mode": [value: ReadMode];
    "update:query": [value: string];
    "update:every-n": [value: number];
    read: [];
    next: [];
}>();

const { t } = useI18n();
const modeLabel = computed<Record<ReadMode, string>>(() => ({
    lines: t("workspaceNav.scratchpadPage.modeLines"),
    paragraphs: t("workspaceNav.scratchpadPage.modeParagraphs"),
    skip_empty: t("workspaceNav.scratchpadPage.modeSkipEmpty"),
    sampled: t("workspaceNav.scratchpadPage.modeSampled"),
    search: t("workspaceNav.scratchpadPage.modeSearch"),
}));
const sampled = computed(() => props.readWindow?.sampled === true);
const hasWindow = computed(() => props.readWindow !== null);
</script>

<template>
    <section
        class="flex min-w-0 flex-col gap-3 rounded-xl border bg-card p-4"
        data-testid="scratchpad-read-panel"
    >
        <div class="flex items-start justify-between gap-3">
            <div>
                <h2 class="text-base font-semibold">
                    {{ t("workspaceNav.scratchpadPage.readTitle") }}
                </h2>
                <p class="mt-1 text-xs text-muted-foreground">
                    {{ t("workspaceNav.scratchpadPage.readHint") }}
                </p>
            </div>
            <span class="shrink-0 text-xs text-muted-foreground">
                {{ t("workspaceNav.scratchpadPage.revision", { revision: notebook.revision }) }}
            </span>
        </div>

        <div class="flex flex-wrap items-center gap-2">
            <div class="flex flex-wrap gap-1 rounded-lg border p-1" role="group">
                <button
                    v-for="item in modes"
                    :key="item"
                    type="button"
                    class="rounded-md px-2 py-1 text-xs font-medium transition-colors"
                    :class="
                        mode === item
                            ? 'bg-primary text-primary-foreground'
                            : 'text-muted-foreground hover:bg-muted'
                    "
                    :aria-pressed="mode === item"
                    :data-testid="`scratchpad-read-mode-${item}`"
                    @click="emit('update:mode', item)"
                >
                    {{ modeLabel[item] }}
                </button>
            </div>
            <label
                v-if="mode === 'sampled'"
                class="flex items-center gap-2 text-xs text-muted-foreground"
            >
                {{ t("workspaceNav.scratchpadPage.sampleEvery") }}
                <Input
                    :model-value="everyN"
                    type="number"
                    min="2"
                    max="50"
                    class="w-20"
                    data-testid="scratchpad-every-n"
                    @update:model-value="emit('update:every-n', Number($event))"
                />
            </label>
            <Button :disabled="reading" data-testid="scratchpad-read" @click="emit('read')">
                <Search class="mr-2 size-4" aria-hidden="true" />
                {{ t("workspaceNav.scratchpadPage.read") }}
            </Button>
        </div>

        <label
            v-if="mode === 'search'"
            for="scratchpad-read-query"
            class="text-xs text-muted-foreground"
        >
            {{ t("workspaceNav.scratchpadPage.searchLabel") }}
            <Input
                id="scratchpad-read-query"
                :model-value="query"
                class="mt-1"
                :placeholder="t('workspaceNav.scratchpadPage.searchPlaceholder')"
                data-testid="scratchpad-read-query"
                @update:model-value="emit('update:query', String($event))"
            />
        </label>

        <p
            v-if="error"
            class="rounded-lg border border-destructive/40 px-3 py-2 text-sm text-destructive"
            role="alert"
            data-testid="scratchpad-read-error"
        >
            {{ error.copy }}
        </p>

        <div
            v-if="reading"
            class="flex min-h-40 flex-1 items-center justify-center rounded-lg border border-dashed p-4 text-sm text-muted-foreground"
            role="status"
        >
            {{ t("workspaceNav.scratchpadPage.reading") }}
        </div>
        <div
            v-else-if="!hasWindow"
            class="flex min-h-40 flex-1 items-center justify-center rounded-lg border border-dashed p-4 text-center text-sm text-muted-foreground"
            data-testid="scratchpad-read-empty"
        >
            {{ t("workspaceNav.scratchpadPage.readEmpty") }}
        </div>
        <div v-else class="flex min-h-0 flex-1 flex-col gap-3">
            <div
                v-if="sampled"
                class="rounded-md border border-amber-500/40 bg-amber-500/10 px-2 py-1 text-xs"
                role="note"
                data-testid="scratchpad-sampled"
            >
                {{ t("workspaceNav.scratchpadPage.sampledNotice") }}
            </div>
            <pre
                class="min-h-40 flex-1 overflow-auto whitespace-pre-wrap rounded-lg border bg-muted/30 p-3 font-mono text-xs"
                data-testid="scratchpad-read-text"
            ><template v-if="readWindow?.hits?.length"><span
                        v-for="hit in readWindow.hits"
                        :key="hit.line"
                        class="block"
                    >{{ hit.line }} {{ hit.text }}</span></template><template v-else>{{ readWindow?.text }}</template></pre>
            <div
                class="flex flex-wrap items-center justify-between gap-2 text-xs text-muted-foreground"
            >
                <span data-testid="scratchpad-read-range">
                    <template v-if="readWindow?.mode === 'paragraphs'">
                        {{
                            t("workspaceNav.scratchpadPage.paragraphRange", {
                                from: readWindow?.fromParagraph ?? 0,
                                to: readWindow?.toParagraph ?? 0,
                            })
                        }}
                    </template>
                    <template v-else-if="readWindow?.mode === 'search'">
                        {{
                            t("workspaceNav.scratchpadPage.searchRange", {
                                count: readWindow?.hits?.length ?? 0,
                            })
                        }}
                    </template>
                    <template v-else>
                        {{
                            t("workspaceNav.scratchpadPage.lineRange", {
                                from: readWindow?.fromLine ?? 0,
                                to: readWindow?.toLine ?? 0,
                            })
                        }}
                    </template>
                </span>
                <span v-if="readWindow?.truncated" class="font-medium">
                    {{ t("workspaceNav.scratchpadPage.truncated") }}
                </span>
            </div>
            <Button
                v-if="readWindow?.truncated"
                variant="outline"
                :disabled="loadingRead"
                data-testid="scratchpad-read-next"
                @click="emit('next')"
            >
                {{ t("workspaceNav.scratchpadPage.nextWindow") }}
                <ArrowRight class="ml-2 size-4" aria-hidden="true" />
            </Button>
        </div>
        <p class="text-xs text-muted-foreground">
            {{ t("workspaceNav.scratchpadPage.expires") }} {{ formatDate(notebook.expiresAt) }}
        </p>
    </section>
</template>
