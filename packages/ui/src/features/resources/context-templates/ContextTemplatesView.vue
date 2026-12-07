<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { Info, RefreshCw, Search, TriangleAlert } from "@lucide/vue";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import SettingsErrorSurface from "@/components/settings/SettingsErrorSurface.vue";
import { readTabWorkspaceId } from "../../../lib/workspaceContext";
import { useAuthStore } from "../../../stores/auth";
import ContextTemplateDetailPanel from "./ContextTemplateDetailPanel.vue";
import ContextTemplateLibraryList from "./ContextTemplateLibraryList.vue";
import {
    CONTEXT_TEMPLATE_LAYER_LABEL_KEYS,
    bindingsForFamily,
    bindingCountsByFamily,
    bindingCountsByRevision,
    type ContextTemplateBinding,
    type ContextTemplateFamily,
    type ContextTemplateLayer,
} from "./contextTemplateLibrary";
import {
    useContextTemplateLibrary,
    type ContextTemplateReadScope,
    type ContextTemplateSkipReason,
} from "./useContextTemplateLibrary";

type ScopeFilter = "all" | ContextTemplateLayer;

const { t } = useI18n();
const auth = useAuthStore();
const workspaceId = computed(() => readTabWorkspaceId() ?? "");

const { loading, loadCause, failures, skipped, parseIssues, families, bindings, load } =
    useContextTemplateLibrary();

const search = ref("");
const filter = ref<ScopeFilter>("all");
const selectedKey = ref<string | null>(null);
const selectedVersion = ref<number | null>(null);

const activeLayers = computed<ContextTemplateLayer[]>(() => {
    const seen = new Set<ContextTemplateLayer>();
    for (const family of families.value) seen.add(family.layer);
    return [...seen];
});

const filterOptions = computed<Array<{ id: ScopeFilter; labelKey: string }>>(() => [
    { id: "all", labelKey: "resources.contextTemplates.filterAll" },
    ...activeLayers.value.map((layer) => ({
        id: layer,
        labelKey: CONTEXT_TEMPLATE_LAYER_LABEL_KEYS[layer],
    })),
]);

watch(activeLayers, (layers) => {
    if (filter.value !== "all" && !layers.includes(filter.value)) filter.value = "all";
});

const visibleFamilies = computed(() => {
    const needle = search.value.trim().toLocaleLowerCase();
    return families.value.filter((family) => {
        if (filter.value !== "all" && family.layer !== filter.value) return false;
        if (!needle) return true;
        return [
            family.name,
            family.id,
            family.latest.description,
            ...family.latest.components.map((component) => component.type),
        ].some((value) => value.toLocaleLowerCase().includes(needle));
    });
});

watch(
    visibleFamilies,
    (visible) => {
        if (!visible.some((family) => family.key === selectedKey.value)) {
            selectedKey.value = visible[0]?.key ?? null;
            selectedVersion.value = visible[0]?.latest.version ?? null;
        }
    },
    { immediate: true },
);

const selectedFamily = computed(
    () => visibleFamilies.value.find((family) => family.key === selectedKey.value) ?? null,
);
watch(
    () => selectedFamily.value?.key,
    () => {
        selectedVersion.value = selectedFamily.value?.latest.version ?? null;
    },
);

const selectedRevision = computed(() => {
    const family = selectedFamily.value;
    if (!family) return null;
    return (
        family.revisions.find((revision) => revision.version === selectedVersion.value) ??
        family.latest
    );
});

const familyBindings = computed<ContextTemplateBinding[]>(() =>
    selectedFamily.value ? bindingsForFamily(bindings.value, selectedFamily.value) : [],
);
const revisionBindingCounts = computed(() =>
    selectedFamily.value
        ? bindingCountsByRevision(bindings.value, selectedFamily.value)
        : new Map<number, number>(),
);
const referenceCountsByFamily = computed(() => bindingCountsByFamily(bindings.value));

function reload(): void {
    void load(workspaceId.value);
}

function clearFilters(): void {
    search.value = "";
    filter.value = "all";
}

function failureText(scope: ContextTemplateReadScope): string {
    switch (scope) {
        case "instance":
            return t("resources.contextTemplates.partialInstance");
        case "user":
            return t("resources.contextTemplates.partialUser");
        case "workspace-default":
            return t("resources.contextTemplates.partialWorkspaceDefault");
        case "workspace":
            return t("resources.contextTemplates.partialWorkspace");
        case "sessions":
            return t("resources.contextTemplates.partialSessions");
        default:
            return t("resources.contextTemplates.partialGeneric");
    }
}

function skipText(reason: ContextTemplateSkipReason): string {
    return reason === "permission"
        ? t("resources.contextTemplates.skipPermission")
        : t("resources.contextTemplates.skipWorkspace");
}

function selectFamily(family: ContextTemplateFamily): void {
    selectedKey.value = family.key;
    selectedVersion.value = family.latest.version;
}

function selectFamilyKey(key: string): void {
    const family = visibleFamilies.value.find((item) => item.key === key);
    if (family) selectFamily(family);
}

onMounted(async () => {
    await auth.ensureSelfPermissions();
    reload();
});
</script>

<template>
    <div data-testid="context-templates-view" class="space-y-4">
        <header class="space-y-1">
            <h2 class="text-lg font-semibold">{{ t("resources.contextTemplates.title") }}</h2>
            <p class="max-w-4xl text-sm text-muted-foreground">
                {{ t("resources.contextTemplates.description") }}
            </p>
        </header>

        <section
            data-testid="context-templates-readonly"
            class="flex items-start gap-2 rounded-md border bg-muted/30 px-3 py-2 text-xs"
        >
            <Info class="mt-0.5 size-4 shrink-0 text-muted-foreground" aria-hidden="true" />
            <div class="space-y-1">
                <p class="font-medium">{{ t("resources.contextTemplates.readOnlyTitle") }}</p>
                <p class="leading-relaxed text-muted-foreground">
                    {{ t("resources.contextTemplates.readOnlyBody") }}
                </p>
            </div>
        </section>

        <details class="rounded-md border px-3 py-2 text-xs">
            <summary class="cursor-pointer select-none font-medium">
                {{ t("resources.contextTemplates.layerRulesTitle") }}
            </summary>
            <ul class="mt-2 space-y-1 text-muted-foreground">
                <li>{{ t("resources.contextTemplates.layerRuleInstance") }}</li>
                <li>{{ t("resources.contextTemplates.layerRuleUser") }}</li>
                <li>{{ t("resources.contextTemplates.layerRuleWorkspaceDefault") }}</li>
                <li>{{ t("resources.contextTemplates.layerRuleWorkspace") }}</li>
            </ul>
        </details>

        <div class="flex flex-col gap-2 sm:flex-row sm:items-center">
            <label class="relative min-w-0 flex-1">
                <Search
                    class="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground"
                    aria-hidden="true"
                />
                <Input
                    v-model="search"
                    data-testid="context-templates-search"
                    class="pl-8"
                    :placeholder="t('resources.contextTemplates.searchPlaceholder')"
                    :aria-label="t('resources.contextTemplates.searchPlaceholder')"
                />
            </label>
            <div class="flex flex-wrap items-center gap-1.5">
                <Button
                    v-for="option in filterOptions"
                    :key="option.id"
                    type="button"
                    size="sm"
                    :variant="filter === option.id ? 'secondary' : 'outline'"
                    :data-testid="`context-templates-filter-${option.id}`"
                    @click="filter = option.id"
                >
                    {{ t(option.labelKey) }}
                </Button>
                <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="context-templates-refresh"
                    :disabled="loading"
                    @click="reload"
                >
                    <RefreshCw class="size-3.5" aria-hidden="true" />
                    {{ t("resources.contextTemplates.refresh") }}
                </Button>
            </div>
        </div>

        <SettingsErrorSurface
            v-if="loadCause"
            data-testid="context-templates-error"
            :cause="loadCause"
            @retry="reload"
        />

        <div
            v-if="failures.length > 0 && !loadCause"
            data-testid="context-templates-partial"
            class="flex items-start gap-2 rounded-md border border-amber-300 bg-amber-50 px-3 py-2 text-xs text-amber-900"
        >
            <TriangleAlert class="mt-0.5 size-4 shrink-0" aria-hidden="true" />
            <ul class="space-y-0.5">
                <li v-for="failure in failures" :key="failure.scope">
                    {{ failureText(failure.scope) }}
                </li>
            </ul>
        </div>

        <div
            v-if="parseIssues.length > 0"
            data-testid="context-templates-parse-issues"
            class="rounded-md border border-amber-300 bg-amber-50 px-3 py-2 text-xs text-amber-900"
        >
            <p class="font-medium">{{ t("resources.contextTemplates.parseIssuesTitle") }}</p>
            <ul class="mt-1 space-y-0.5">
                <li v-for="issue in parseIssues" :key="issue" class="font-mono break-all">
                    {{ issue }}
                </li>
            </ul>
        </div>

        <div
            v-if="skipped.length > 0"
            data-testid="context-templates-skipped"
            class="flex flex-wrap gap-x-3 gap-y-1 rounded-md border border-dashed px-3 py-2 text-xs text-muted-foreground"
        >
            <span v-for="item in skipped" :key="item.scope">
                {{ t(CONTEXT_TEMPLATE_LAYER_LABEL_KEYS[item.scope]) }} ·
                {{ skipText(item.reason) }}
            </span>
        </div>

        <div
            v-if="loading && families.length === 0"
            data-testid="context-templates-loading"
            class="rounded-lg border px-4 py-10 text-center text-sm text-muted-foreground"
        >
            {{ t("resources.contextTemplates.loading") }}
        </div>

        <div
            v-else-if="!loadCause && families.length === 0"
            data-testid="context-templates-empty"
            class="rounded-lg border px-4 py-10 text-center"
        >
            <h2 class="text-sm font-medium">{{ t("resources.contextTemplates.emptyTitle") }}</h2>
            <p class="mt-1 text-xs text-muted-foreground">
                {{ t("resources.contextTemplates.emptyBody") }}
            </p>
        </div>

        <div
            v-else-if="visibleFamilies.length === 0"
            data-testid="context-templates-no-match"
            class="rounded-lg border px-4 py-10 text-center"
        >
            <h2 class="text-sm font-medium">{{ t("resources.contextTemplates.noMatchTitle") }}</h2>
            <p class="mt-1 text-xs text-muted-foreground">
                {{ t("resources.contextTemplates.noMatchBody") }}
            </p>
            <Button
                type="button"
                variant="outline"
                size="sm"
                class="mt-3"
                data-testid="context-templates-clear-filters"
                @click="clearFilters"
            >
                {{ t("resources.contextTemplates.clearFilters") }}
            </Button>
        </div>

        <div v-else class="grid gap-4 lg:grid-cols-[20rem_minmax(0,1fr)]">
            <ContextTemplateLibraryList
                :families="visibleFamilies"
                :selected-key="selectedKey"
                :binding-counts="referenceCountsByFamily"
                @select="selectFamilyKey"
            />
            <ContextTemplateDetailPanel
                v-if="selectedFamily && selectedRevision"
                :family="selectedFamily"
                :selected-revision="selectedRevision"
                :family-bindings="familyBindings"
                :revision-binding-counts="revisionBindingCounts"
                @select-revision="(version) => (selectedVersion = version)"
            />
            <div
                v-else
                data-testid="context-template-placeholder"
                class="flex min-h-40 items-center justify-center rounded-lg border text-xs text-muted-foreground"
            >
                {{ t("resources.contextTemplates.selectHint") }}
            </div>
        </div>

        <section
            data-testid="context-templates-api-gap"
            class="rounded-md border border-dashed px-3 py-2 text-xs text-muted-foreground"
        >
            <p class="font-medium text-foreground">
                {{ t("resources.contextTemplates.apiGapTitle") }}
            </p>
            <p class="mt-1 leading-relaxed">
                {{ t("resources.contextTemplates.apiGapBody") }}
            </p>
        </section>
    </div>
</template>
