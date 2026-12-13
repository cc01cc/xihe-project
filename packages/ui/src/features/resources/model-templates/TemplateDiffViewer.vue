<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import { DiffModeEnum, DiffView } from "@git-diff-view/vue";
import "@git-diff-view/vue/styles/diff-view.css";
import type { DiffFile } from "@git-diff-view/core";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from "@/components/ui/collapsible";
import { diffFileFromText } from "@/composables/useDiffFile";
import { presentCauseError, type ErrorPresentation } from "@/lib/errorMessages";

const props = defineProps<{
    original: string;
    modified: string;
    language?: string;
}>();

const t = useT();
const viewMode = ref<"unified" | "split">("unified");
const diffFile = ref<DiffFile | null>(null);
const diffError = ref<ErrorPresentation | null>(null);

const added = computed(() => diffFile.value?.additionLength ?? 0);
const deleted = computed(() => diffFile.value?.deletionLength ?? 0);
const mode = computed(() =>
    viewMode.value === "unified" ? DiffModeEnum.Unified : DiffModeEnum.Split,
);

function buildDiffFile(): void {
    diffError.value = null;
    diffFile.value = null;
    try {
        const file = diffFileFromText({
            oldFileName: "previous",
            newFileName: "selected",
            oldContent: props.original,
            newContent: props.modified,
            language: props.language ?? "json",
        });
        if (file.diffLineLength === 0) {
            throw new Error("model template diff produced no lines");
        }
        diffFile.value = file;
    } catch (error) {
        diffError.value = presentCauseError(
            widenTranslate(t),
            error,
            t("workspace.diffLoadFailed"),
        );
    }
}

watch(() => [props.original, props.modified, props.language], buildDiffFile, {
    immediate: true,
});
</script>

<template>
    <div
        data-testid="model-template-diff-viewer"
        class="flex h-full min-h-0 flex-col overflow-hidden bg-background"
    >
        <div class="flex flex-wrap items-center gap-2 border-b bg-muted/20 px-3 py-2 text-xs">
            <Badge variant="success" class="font-mono" data-testid="model-template-diff-added">
                +{{ added }}
            </Badge>
            <Badge
                variant="destructive"
                class="font-mono"
                data-testid="model-template-diff-deleted"
            >
                -{{ deleted }}
            </Badge>
            <span
                role="radiogroup"
                :aria-label="t('resources.modelTemplates.diffViewModeLabel')"
                class="ml-auto flex items-center gap-1"
            >
                <Button
                    type="button"
                    size="sm"
                    role="radio"
                    :aria-checked="viewMode === 'unified'"
                    :variant="viewMode === 'unified' ? 'secondary' : 'ghost'"
                    data-testid="model-template-diff-unified"
                    @click="viewMode = 'unified'"
                >
                    {{ t("resources.modelTemplates.diffUnified") }}
                </Button>
                <Button
                    type="button"
                    size="sm"
                    role="radio"
                    :aria-checked="viewMode === 'split'"
                    :variant="viewMode === 'split' ? 'secondary' : 'ghost'"
                    data-testid="model-template-diff-split"
                    @click="viewMode = 'split'"
                >
                    {{ t("resources.modelTemplates.diffSplit") }}
                </Button>
            </span>
        </div>

        <div
            v-if="diffError"
            data-testid="model-template-diff-error"
            role="alert"
            class="p-4 text-sm text-destructive"
        >
            <p>{{ diffError.copy }}</p>
            <Collapsible v-if="diffError.code || diffError.technicalDetail">
                <CollapsibleTrigger as-child>
                    <Button type="button" variant="ghost" size="sm" class="mt-2">
                        {{ t("errors.technicalDetail") }}
                    </Button>
                </CollapsibleTrigger>
                <CollapsibleContent>
                    <p v-if="diffError.code" class="mt-1 text-xs text-muted-foreground">
                        {{ t("errors.errorCodeLabel") }}
                        <code
                            class="rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px] text-foreground"
                        >
                            {{ diffError.code }}
                        </code>
                    </p>
                    <pre
                        v-if="diffError.technicalDetail"
                        class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                        >{{ diffError.technicalDetail }}</pre>
                </CollapsibleContent>
            </Collapsible>
        </div>
        <div v-else-if="diffFile" class="min-h-0 flex-1 overflow-auto">
            <DiffView
                :diff-file="diffFile"
                :diff-view-mode="mode"
                :diff-view-wrap="true"
                :diff-view-font-size="12"
                diff-view-theme="light"
            />
        </div>
        <div
            v-else
            class="flex flex-1 items-center justify-center p-4 text-sm text-muted-foreground"
        >
            {{ t("files.noDiffData") }}
        </div>
    </div>
</template>
