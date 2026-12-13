<script setup lang="ts">
import { computed, ref } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "@/components/ui/empty";
import { Input } from "@/components/ui/input";
import { COMPONENT_CATALOG } from "./component-catalog.generated";
import { catalogStatusCounts, catalogRows } from "./catalogRows";
import { catalogCategoryLabelKey } from "./i18nKeys";
import ComponentCatalogPreview from "./ComponentCatalogPreview.vue";

type Status = "canonical" | "bare-control" | "not-indexed";

const STATUS_COPY: Record<Status, { labelKey: string; descriptionKey: string }> = {
    canonical: {
        labelKey: "catalog.status.canonical",
        descriptionKey: "catalog.statusDescription.canonical",
    },
    "bare-control": {
        labelKey: "catalog.status.bareControl",
        descriptionKey: "catalog.statusDescription.bareControl",
    },
    "not-indexed": {
        labelKey: "catalog.status.notIndexed",
        descriptionKey: "catalog.statusDescription.notIndexed",
    },
};

const t = useT();
const runtimeT = useRuntimeT();
const query = ref("");
const category = ref("all");
const status = ref<"all" | Status>("all");

const rows = catalogRows();

const filtered = computed(() => {
    const needle = query.value.trim().toLocaleLowerCase();
    return rows.filter((component) => {
        if (category.value !== "all" && component.category !== category.value) return false;
        if (status.value !== "all" && component.status !== status.value) return false;
        if (!needle) return true;
        return [
            component.name,
            component.category,
            component.path,
            runtimeT(catalogCategoryLabelKey(component.category)),
            runtimeT(component.categoryDescriptionKey),
            runtimeT(STATUS_COPY[component.status].labelKey),
            ...component.nativeControls,
        ]
            .join("\n")
            .toLocaleLowerCase()
            .includes(needle);
    });
});

const groups = computed(() =>
    COMPONENT_CATALOG.categories
        .map((group) => ({
            ...group,
            filteredComponents: filtered.value.filter(
                (component) => component.category === group.id,
            ),
        }))
        .filter((group) => group.filteredComponents.length > 0),
);

const categoriesWithCounts = computed(() => {
    const counts = new Map<string, number>();
    for (const component of filtered.value) {
        counts.set(component.category, (counts.get(component.category) ?? 0) + 1);
    }
    return COMPONENT_CATALOG.categories.map((group) => ({
        id: group.id,
        visibleCount: counts.get(group.id) ?? 0,
    }));
});

const usedCount = computed(() => rows.filter((component) => component.usageCount > 0).length);
const previewCount = computed(() => rows.filter((component) => component.hasLivePreview).length);
const statusCounts = catalogStatusCounts();

function clearFilters() {
    query.value = "";
    category.value = "all";
    status.value = "all";
}
</script>

<template>
    <div class="min-h-screen min-w-0 bg-background text-foreground">
        <header class="sticky top-0 z-20 border-b border-border bg-background/95 backdrop-blur">
            <div class="mx-auto flex max-w-[1840px] flex-wrap items-center gap-3 px-8 py-3">
                <div class="min-w-0">
                    <p class="text-sm font-semibold tracking-tight">
                        {{ t("catalog.title") }}
                    </p>
                    <p class="text-xs text-muted-foreground">
                        {{ t("catalog.subtitle") }}
                    </p>
                </div>
                <div class="ml-auto flex flex-wrap items-center gap-2">
                    <Badge variant="outline">{{
                        t("catalog.summary.categories", {
                            count: COMPONENT_CATALOG.summary.categories,
                        })
                    }}</Badge>
                    <Badge variant="outline">{{
                        t("catalog.summary.components", {
                            count: COMPONENT_CATALOG.summary.components,
                        })
                    }}</Badge>
                    <Badge variant="secondary">{{
                        t("catalog.summary.canonical", { count: statusCounts.canonical })
                    }}</Badge>
                    <Badge variant="outline">{{
                        t("catalog.summary.withPreview", { count: previewCount })
                    }}</Badge>
                </div>
            </div>
        </header>

        <main class="mx-auto max-w-[1840px] px-8 py-8">
            <div class="grid grid-cols-1 gap-6 lg:grid-cols-[15rem_minmax(0,1fr)]">
                <aside class="min-w-0 space-y-3 lg:sticky lg:top-20 lg:self-start">
                    <div class="rounded-lg border border-border bg-card p-3">
                        <label class="mb-1.5 block text-xs font-medium" for="catalog-search">{{
                            t("catalog.search.label")
                        }}</label>
                        <Input
                            id="catalog-search"
                            v-model="query"
                            data-testid="catalog-search"
                            :placeholder="t('catalog.search.placeholder')"
                        />
                        <div
                            class="mt-3 flex items-center justify-between text-xs text-muted-foreground"
                        >
                            <span>{{
                                t("catalog.search.showing", {
                                    visible: filtered.length,
                                    total: rows.length,
                                })
                            }}</span>
                            <Button
                                size="xs"
                                variant="ghost"
                                data-testid="catalog-clear"
                                @click="clearFilters"
                            >
                                {{ t("catalog.search.clear") }}
                            </Button>
                        </div>
                    </div>

                    <div class="rounded-lg border border-border bg-card p-2">
                        <p class="px-2 py-1 text-xs font-medium text-muted-foreground">
                            {{ t("catalog.filter.status") }}
                        </p>
                        <div class="space-y-0.5">
                            <Button
                                variant="ghost"
                                data-testid="catalog-status-all"
                                class="h-auto w-full justify-between px-2 py-1.5 text-left text-sm font-normal"
                                :class="
                                    status === 'all'
                                        ? 'bg-selected-bg font-medium text-selected-fg hover:bg-selected-bg'
                                        : ''
                                "
                                :aria-pressed="status === 'all'"
                                @click="status = 'all'"
                            >
                                <span>{{ t("catalog.filter.all") }}</span>
                                <span class="font-mono text-xs text-muted-foreground">{{
                                    rows.length
                                }}</span>
                            </Button>
                            <Button
                                v-for="key in ['canonical', 'bare-control', 'not-indexed'] as const"
                                :key="key"
                                variant="ghost"
                                :data-testid="`catalog-status-${key}`"
                                class="h-auto w-full justify-between px-2 py-1.5 text-left text-sm font-normal"
                                :class="
                                    status === key
                                        ? 'bg-selected-bg font-medium text-selected-fg hover:bg-selected-bg'
                                        : ''
                                "
                                :title="runtimeT(STATUS_COPY[key].descriptionKey)"
                                :aria-pressed="status === key"
                                @click="status = key"
                            >
                                <span>{{ runtimeT(STATUS_COPY[key].labelKey) }}</span>
                                <span class="font-mono text-xs text-muted-foreground">{{
                                    statusCounts[key]
                                }}</span>
                            </Button>
                        </div>
                    </div>

                    <nav
                        class="rounded-lg border border-border bg-card p-2"
                        :aria-label="t('catalog.filter.categoriesLabel')"
                    >
                        <p class="px-2 py-1 text-xs font-medium text-muted-foreground">
                            {{
                                t("catalog.filter.categories", {
                                    count: COMPONENT_CATALOG.summary.categories,
                                })
                            }}
                        </p>
                        <div
                            class="max-h-[calc(100vh-22rem)] space-y-0.5 overflow-y-auto max-lg:max-h-64"
                        >
                            <Button
                                variant="ghost"
                                data-testid="catalog-category-all"
                                class="h-auto w-full justify-between px-2 py-1.5 text-left text-sm font-normal"
                                :class="
                                    category === 'all'
                                        ? 'bg-selected-bg font-medium text-selected-fg hover:bg-selected-bg'
                                        : ''
                                "
                                :aria-pressed="category === 'all'"
                                @click="category = 'all'"
                            >
                                <span>{{ t("catalog.filter.all") }}</span>
                                <span class="font-mono text-xs text-muted-foreground">{{
                                    filtered.length
                                }}</span>
                            </Button>
                            <Button
                                v-for="group in categoriesWithCounts"
                                :key="group.id"
                                variant="ghost"
                                :data-testid="`catalog-category-${group.id}`"
                                class="h-auto w-full justify-between gap-2 px-2 py-1.5 text-left text-sm font-normal"
                                :class="
                                    category === group.id
                                        ? 'bg-selected-bg font-medium text-selected-fg hover:bg-selected-bg'
                                        : ''
                                "
                                :title="runtimeT(catalogCategoryLabelKey(group.id))"
                                :aria-pressed="category === group.id"
                                @click="category = group.id"
                            >
                                <span class="truncate">{{
                                    runtimeT(catalogCategoryLabelKey(group.id))
                                }}</span>
                                <span class="font-mono text-xs text-muted-foreground">{{
                                    group.visibleCount
                                }}</span>
                            </Button>
                        </div>
                    </nav>

                    <div class="space-y-1 px-1 text-xs text-muted-foreground">
                        <p>{{ t("catalog.footnote.usage", { count: usedCount }) }}</p>
                        <p>{{ t("catalog.footnote.legend") }}</p>
                    </div>
                </aside>

                <section class="space-y-6" aria-labelledby="catalog-inventory">
                    <div class="flex flex-wrap items-end justify-between gap-3">
                        <div>
                            <h1 id="catalog-inventory" class="text-lg font-semibold tracking-tight">
                                {{ t("catalog.inventory.title") }}
                            </h1>
                            <p class="text-sm text-muted-foreground">
                                {{ t("catalog.inventory.description") }}
                            </p>
                        </div>
                        <div class="hidden flex-wrap gap-2 text-xs sm:flex">
                            <Badge variant="secondary">{{
                                t("catalog.inventory.matching", { count: filtered.length })
                            }}</Badge>
                            <Badge variant="outline">{{
                                t("catalog.inventory.visibleCategories", { count: groups.length })
                            }}</Badge>
                        </div>
                    </div>

                    <div v-if="groups.length" class="space-y-8">
                        <section
                            v-for="group in groups"
                            :key="group.id"
                            :data-testid="`catalog-group-${group.id}`"
                            class="space-y-3"
                            :aria-labelledby="`catalog-group-${group.id}`"
                        >
                            <div class="flex items-baseline gap-2 border-b border-border pb-2">
                                <h2
                                    :id="`catalog-group-${group.id}`"
                                    class="text-base font-semibold tracking-tight"
                                >
                                    {{ runtimeT(catalogCategoryLabelKey(group.id)) }}
                                </h2>
                                <span class="text-xs text-muted-foreground">{{
                                    runtimeT(group.descriptionKey)
                                }}</span>
                                <span class="ml-auto font-mono text-xs text-muted-foreground">{{
                                    group.filteredComponents.length
                                }}</span>
                            </div>

                            <div
                                class="grid grid-cols-1 gap-3 md:grid-cols-[repeat(2,minmax(0,1fr))] xl:grid-cols-[repeat(3,minmax(0,1fr))]"
                            >
                                <article
                                    v-for="component in group.filteredComponents"
                                    :key="`${component.category}/${component.name}`"
                                    :data-testid="`catalog-row-${component.name}`"
                                    class="flex flex-col gap-3 rounded-lg border border-border bg-card p-3"
                                >
                                    <div class="flex items-start justify-between gap-2">
                                        <div class="min-w-0">
                                            <h3 class="truncate text-sm font-medium">
                                                {{ component.name }}
                                            </h3>
                                            <code
                                                class="block break-all font-mono text-[11px] text-muted-foreground"
                                                >{{ component.path }}</code
                                            >
                                        </div>
                                        <Badge
                                            :variant="
                                                component.status === 'canonical'
                                                    ? 'secondary'
                                                    : 'outline'
                                            "
                                            :data-testid="`catalog-status-badge-${component.name}`"
                                            :title="
                                                runtimeT(
                                                    STATUS_COPY[component.status].descriptionKey,
                                                )
                                            "
                                        >
                                            {{ runtimeT(STATUS_COPY[component.status].labelKey) }}
                                        </Badge>
                                    </div>

                                    <div class="flex flex-wrap items-center gap-1.5 text-xs">
                                        <Badge variant="outline">{{
                                            runtimeT(catalogCategoryLabelKey(component.category))
                                        }}</Badge>
                                        <Badge
                                            v-if="component.hasLivePreview"
                                            variant="secondary"
                                            >{{ t("catalog.inventory.hasPreview") }}</Badge
                                        >
                                        <span class="text-muted-foreground"
                                            >{{ t("catalog.inventory.usageLabel") }}
                                            <span class="font-mono">{{
                                                component.usageCount
                                            }}</span></span
                                        >
                                        <span
                                            v-if="component.nativeControls.length"
                                            class="text-muted-foreground"
                                            :title="component.nativeControls.join(', ')"
                                        >
                                            {{
                                                t("catalog.inventory.nativeControls", {
                                                    controls: component.nativeControls.join(" / "),
                                                })
                                            }}
                                        </span>
                                    </div>

                                    <div
                                        v-if="
                                            component.usedBy.length &&
                                            component.status !== 'canonical'
                                        "
                                        class="truncate text-[11px] text-muted-foreground"
                                        :title="component.usedBy.join('\n')"
                                    >
                                        {{ component.usedBy.slice(0, 2).join(" · ") }}
                                    </div>

                                    <ComponentCatalogPreview
                                        v-if="component.hasLivePreview"
                                        :name="component.name"
                                        class="mt-auto"
                                    />
                                    <p v-else class="mt-auto text-[11px] text-muted-foreground">
                                        {{ t("catalog.inventory.noPreview") }}
                                    </p>
                                </article>
                            </div>
                        </section>
                    </div>

                    <Empty v-else class="border">
                        <EmptyHeader>
                            <EmptyTitle>{{ t("catalog.empty.title") }}</EmptyTitle>
                            <EmptyDescription>{{
                                t("catalog.empty.description")
                            }}</EmptyDescription>
                        </EmptyHeader>
                        <Button
                            size="sm"
                            variant="outline"
                            data-testid="catalog-empty-clear"
                            @click="clearFilters"
                        >
                            {{ t("catalog.empty.clear") }}
                        </Button>
                    </Empty>
                </section>
            </div>
        </main>
    </div>
</template>
