<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { BookOpen, Copy, FileJson, GitCompareArrows, History, Link2, Pencil } from "@lucide/vue";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { formatApiType } from "@/lib/apiTypeLabels";
import ContextTemplatesPanelProbeBar from "../../../components/settings/ContextTemplatesPanelProbeBar.vue";
import TemplateSchemaHelp from "../../../components/settings/TemplateSchemaHelp.vue";
import type { ProviderConnection } from "../../../types/providerConnection";
import JsonSourceView from "./JsonSourceView.vue";
import TemplateDiffViewer from "./TemplateDiffViewer.vue";
import TemplateReferenceList from "./TemplateReferenceList.vue";
import {
    builtinTemplateDescriptionKey,
    diffBaseOptions,
    prettyBody,
    TEMPLATE_LAYER_LABEL_KEYS,
    type DiffBaseOption,
    type TemplateFamily,
    type TemplateReference,
    type TemplateRow,
} from "./templateLibrary";

const props = defineProps<{
    family: TemplateFamily;
    selectedRow: TemplateRow;
    families: TemplateFamily[];
    rowReferences: TemplateReference[];
    familyReferences: TemplateReference[];
    revisionReferenceCounts: Map<number, number>;
    connections: ProviderConnection[];
    editEnabled: boolean;
    copyEnabled: boolean;
}>();

const emit = defineEmits<{
    selectRevision: [version: number];
    copy: [row: TemplateRow];
    edit: [row: TemplateRow];
}>();

const { t } = useI18n();

const diffOptions = computed(() =>
    diffBaseOptions(props.family, props.selectedRow, props.families),
);
const diffBaseId = ref<DiffBaseOption["id"] | null>(null);
watch(
    diffOptions,
    (options) => {
        if (!options.some((option) => option.id === diffBaseId.value)) {
            diffBaseId.value = options[0]?.id ?? null;
        }
    },
    { immediate: true },
);
watch(
    () => props.selectedRow.version,
    () => {
        diffBaseId.value = diffOptions.value[0]?.id ?? null;
    },
);

const diffBase = computed(
    () => diffOptions.value.find((option) => option.id === diffBaseId.value) ?? null,
);
const diffOriginal = computed(() =>
    diffBase.value ? prettyBody(diffBase.value.row.bodySource) : "",
);
const diffModified = computed(() => prettyBody(props.selectedRow.bodySource));
const diffSame = computed(
    () => diffBase.value !== null && diffOriginal.value === diffModified.value,
);
const sourceLabel = computed(() => t(TEMPLATE_LAYER_LABEL_KEYS[props.family.layer]));
const description = computed(() => {
    const descriptionKey = builtinTemplateDescriptionKey(props.selectedRow);
    return descriptionKey ? t(descriptionKey) : props.selectedRow.description;
});
const componentsJson = computed(() =>
    props.selectedRow.components ? JSON.stringify(props.selectedRow.components, null, 2) : "",
);

function statusLabel(status: TemplateRow["status"]): string {
    return status === "published"
        ? t("resources.modelTemplates.statusPublished")
        : t("resources.modelTemplates.statusDraft");
}

function diffOptionLabel(id: DiffBaseOption["id"]): string {
    return id === "previous"
        ? t("resources.modelTemplates.diffPrevious")
        : t("resources.modelTemplates.diffBuiltin");
}

function referenceCountFor(version: number): number {
    return props.revisionReferenceCounts.get(version) ?? 0;
}
</script>

<template>
    <article
        data-testid="model-template-detail"
        class="min-w-0 space-y-4 rounded-lg border bg-background p-4"
    >
        <header class="flex flex-wrap items-start justify-between gap-3">
            <div class="min-w-0">
                <div class="flex flex-wrap items-center gap-2">
                    <h2 class="min-w-0 truncate text-base font-semibold">{{ family.name }}</h2>
                    <Badge v-if="family.builtin" variant="secondary" class="text-[10px]">
                        {{ t("resources.modelTemplates.builtinBadge") }}
                    </Badge>
                    <Badge v-else variant="outline" class="text-[10px]">
                        {{ t("resources.modelTemplates.customBadge") }}
                    </Badge>
                    <Badge variant="outline" class="text-[10px]">{{ sourceLabel }}</Badge>
                    <Badge
                        :variant="selectedRow.status === 'published' ? 'secondary' : 'outline'"
                        class="text-[10px]"
                    >
                        {{ statusLabel(selectedRow.status) }}
                    </Badge>
                </div>
                <p v-if="description" class="mt-1 text-xs text-muted-foreground">
                    {{ description }}
                </p>
                <p class="mt-1 text-xs text-muted-foreground">
                    {{ formatApiType(selectedRow.apiTypeId, selectedRow.apiTypeVersion, t) }}
                </p>
            </div>
            <div class="flex flex-wrap items-center gap-2">
                <Button
                    v-if="copyEnabled"
                    type="button"
                    size="sm"
                    data-testid="model-template-copy"
                    @click="emit('copy', selectedRow)"
                >
                    <Copy class="size-3.5" aria-hidden="true" />
                    {{ t("resources.modelTemplates.copyToMine") }}
                </Button>
                <Button
                    v-if="editEnabled"
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="model-template-edit"
                    @click="emit('edit', selectedRow)"
                >
                    <Pencil class="size-3.5" aria-hidden="true" />
                    {{ t("resources.modelTemplates.editTemplate") }}
                </Button>
            </div>
        </header>

        <section class="space-y-2" :aria-label="t('resources.modelTemplates.bodyTitle')">
            <h3 class="flex items-center gap-1.5 text-sm font-medium">
                <FileJson class="size-4" aria-hidden="true" />
                {{ t("resources.modelTemplates.bodyTitle") }}
            </h3>
            <JsonSourceView :value="selectedRow.bodySource" test-id="model-template-body" />
        </section>

        <section
            v-if="componentsJson"
            data-testid="model-template-components"
            class="space-y-2"
            :aria-label="t('resources.modelTemplates.componentsTitle')"
        >
            <h3 class="flex items-center gap-1.5 text-sm font-medium">
                <BookOpen class="size-4" aria-hidden="true" />
                {{ t("resources.modelTemplates.componentsTitle") }}
            </h3>
            <p class="text-xs text-muted-foreground">
                {{ t("resources.modelTemplates.componentsBody") }}
            </p>
            <JsonSourceView :value="componentsJson" test-id="model-template-components-json" />
        </section>

        <details class="rounded-md border px-3 py-2 text-xs" open>
            <summary
                class="flex cursor-pointer items-center gap-1.5 select-none text-sm font-medium"
            >
                <GitCompareArrows class="size-4" aria-hidden="true" />
                {{ t("resources.modelTemplates.diffTitle") }}
            </summary>
            <div class="mt-2 space-y-2">
                <div v-if="diffOptions.length > 0" class="flex flex-wrap gap-2">
                    <Button
                        v-for="option in diffOptions"
                        :key="option.id"
                        type="button"
                        size="sm"
                        :variant="diffBaseId === option.id ? 'secondary' : 'outline'"
                        @click="diffBaseId = option.id"
                    >
                        {{ diffOptionLabel(option.id) }} ·
                        {{
                            t("resources.modelTemplates.revisionVersion", {
                                n: option.row.version,
                            })
                        }}
                    </Button>
                </div>
                <div data-testid="model-template-diff" :data-base="diffBase?.id ?? ''">
                    <p v-if="!diffBase" class="text-xs text-muted-foreground">
                        {{ t("resources.modelTemplates.diffNoBase") }}
                    </p>
                    <p v-else-if="diffSame" class="text-xs text-muted-foreground">
                        {{ t("resources.modelTemplates.diffSame") }}
                    </p>
                    <div v-else class="h-96 overflow-hidden rounded-md border">
                        <TemplateDiffViewer
                            :original="diffOriginal"
                            :modified="diffModified"
                            language="json"
                        />
                    </div>
                </div>
            </div>
        </details>

        <TemplateSchemaHelp />

        <dl class="grid gap-2 rounded-md border bg-muted/20 p-3 text-xs sm:grid-cols-4">
            <div>
                <dt class="text-muted-foreground">
                    {{ t("resources.modelTemplates.currentRevision") }}
                </dt>
                <dd class="mt-0.5 font-medium">
                    {{
                        t("resources.modelTemplates.revisionVersion", { n: family.latest.version })
                    }}
                </dd>
            </div>
            <div>
                <dt class="text-muted-foreground">
                    {{ t("resources.modelTemplates.latestPublished") }}
                </dt>
                <dd class="mt-0.5 font-medium">
                    {{
                        family.latestPublished
                            ? t("resources.modelTemplates.revisionVersion", {
                                  n: family.latestPublished.version,
                              })
                            : "—"
                    }}
                </dd>
            </div>
            <div>
                <dt class="text-muted-foreground">
                    {{ t("resources.modelTemplates.revisionCount") }}
                </dt>
                <dd class="mt-0.5 font-medium">{{ family.revisions.length }}</dd>
            </div>
            <div>
                <dt class="text-muted-foreground">
                    {{ t("resources.modelTemplates.referenceCount") }}
                </dt>
                <dd class="mt-0.5 font-medium">
                    {{
                        t("resources.modelTemplates.revisionSummary", {
                            selected: rowReferences.length,
                            total: familyReferences.length,
                        })
                    }}
                </dd>
            </div>
        </dl>

        <section class="space-y-2" :aria-label="t('resources.modelTemplates.revisions')">
            <h3 class="flex items-center gap-1.5 text-sm font-medium">
                <History class="size-4" aria-hidden="true" />
                {{ t("resources.modelTemplates.revisions") }}
            </h3>
            <div class="flex flex-wrap gap-2">
                <button
                    v-for="revision in family.revisions"
                    :key="revision.version"
                    type="button"
                    :data-testid="`model-template-revision-${revision.version}`"
                    :aria-pressed="revision.version === selectedRow.version"
                    class="rounded-md border px-3 py-2 text-left text-xs transition-colors hover:bg-muted"
                    :class="
                        revision.version === selectedRow.version
                            ? 'border-primary/40 bg-muted'
                            : 'bg-background'
                    "
                    @click="emit('selectRevision', revision.version)"
                >
                    <span class="flex items-center gap-1.5 font-medium">
                        {{ t("resources.modelTemplates.revisionVersion", { n: revision.version }) }}
                        <Badge
                            :variant="revision.status === 'published' ? 'secondary' : 'outline'"
                            class="text-[10px]"
                        >
                            {{ statusLabel(revision.status) }}
                        </Badge>
                    </span>
                    <span class="mt-0.5 block text-muted-foreground">
                        {{
                            t("resources.modelTemplates.revisionRefs", {
                                count: referenceCountFor(revision.version),
                            })
                        }}
                    </span>
                </button>
            </div>
        </section>

        <section class="space-y-2" :aria-label="t('resources.modelTemplates.references')">
            <h3 class="flex items-center gap-1.5 text-sm font-medium">
                <Link2 class="size-4" aria-hidden="true" />
                {{ t("resources.modelTemplates.references") }}
            </h3>
            <p
                v-if="rowReferences.length === 0 && familyReferences.length > 0"
                class="text-xs text-muted-foreground"
            >
                {{
                    t("resources.modelTemplates.referencesEmptyRevision", {
                        count: familyReferences.length,
                    })
                }}
            </p>
            <TemplateReferenceList :references="rowReferences" />
        </section>

        <section class="rounded-md border bg-muted/30 p-3 text-xs">
            <h3 class="font-medium">{{ t("resources.modelTemplates.effectiveTitle") }}</h3>
            <p class="mt-1 leading-relaxed text-muted-foreground">
                {{ t("resources.modelTemplates.effectiveBody") }}
            </p>
        </section>

        <details data-testid="model-template-raw-json" class="rounded-md border px-3 py-2 text-xs">
            <summary class="cursor-pointer select-none font-medium">
                <BookOpen class="mr-1 inline size-3.5" aria-hidden="true" />
                {{ t("resources.modelTemplates.rawJson") }}
            </summary>
            <p class="mt-1 text-muted-foreground">
                {{ t("resources.modelTemplates.rawJsonHint") }}
            </p>
            <JsonSourceView
                class="mt-2"
                :value="selectedRow.bodySource"
                test-id="model-template-raw-json-source"
            />
        </details>

        <div data-testid="model-template-probe">
            <ContextTemplatesPanelProbeBar
                :template-id="selectedRow.id"
                :template-version="selectedRow.version"
                :api-type-id="selectedRow.apiTypeId"
                :api-type-version="selectedRow.apiTypeVersion"
                :body-source="selectedRow.bodySource"
                :connections="connections"
            />
        </div>
    </article>
</template>
