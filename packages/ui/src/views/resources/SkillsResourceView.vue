<script setup lang="ts">
import { computed, onMounted, reactive, ref } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute } from "vue-router";
import { AlertCircle, ChevronDown, Plus, RefreshCw, Search, Upload } from "@lucide/vue";

import {
    api,
    type SkillDefinitionSummary,
    type SkillImportResultPayload,
} from "../../composables/api";
import { logger } from "../../lib/logger";
import { resolveResourceLayer, type ResourceLayer } from "../../lib/settingsIa";
import { useAuthStore } from "../../stores/auth";
import { Badge } from "../../components/ui/badge";
import { Button } from "../../components/ui/button";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../components/ui/collapsible";
import ResourceDetailLink from "../../components/resources/ResourceDetailLink.vue";
import PersonalSkillCreateDialog from "../../components/settings/PersonalSkillCreateDialog.vue";
import SkillsImportDialog from "../../components/settings/SkillsImportDialog.vue";

/**
 * task-2199 / WUI-019: one skill list with a scope filter.
 *
 * <p>The two scopes are the same `skill_definitions` collection filtered by
 * `definitionScope.type=user|instance`; they are not two page-level modes. Reading both
 * scopes in parallel keeps the backend contract unchanged (no second endpoint).</p>
 */
type SkillScope = "USER" | "INSTANCE";
type ScopeFilter = "ALL" | SkillScope;

interface SkillRow {
    skill: SkillDefinitionSummary;
    scope: SkillScope;
}

const props = defineProps<{ layer?: ResourceLayer }>();
const route = useRoute();
const { t, locale } = useI18n();
const auth = useAuthStore();

const queryLayer =
    props.layer ??
    (typeof route.query.layer === "string"
        ? resolveResourceLayer("skills", route.query.layer)
        : null);
const initialFilter: ScopeFilter =
    queryLayer === "INSTANCE" ? "INSTANCE" : queryLayer === "USER" ? "USER" : "ALL";

const scopeFilter = ref<ScopeFilter>(initialFilter);
const search = ref("");
const loading = ref(false);
const loadError = ref("");
const partialError = ref(false);
const instanceSkills = ref<SkillDefinitionSummary[]>([]);
const personalSkills = ref<SkillDefinitionSummary[]>([]);
const createOpen = ref(false);
const importOpen = ref(false);
const lastImport = ref<SkillImportResultPayload | null>(null);

const open = reactive<Record<string, boolean>>({});
const bodies = reactive<Record<string, { loading: boolean; text: string | null; error: boolean }>>(
    {},
);

const allRows = computed<SkillRow[]>(() => {
    const instance = instanceSkills.value
        .filter((skill) => skill.definitionScope?.type === "instance")
        .map((skill) => ({ skill, scope: "INSTANCE" as const }));
    const personal = personalSkills.value
        .filter((skill) => skill.definitionScope?.type === "user")
        .map((skill) => ({ skill, scope: "USER" as const }));
    return [...instance, ...personal].sort((left, right) =>
        left.skill.name.localeCompare(right.skill.name),
    );
});

const visibleRows = computed(() => {
    const needle = search.value.trim().toLocaleLowerCase();
    return allRows.value.filter((row) => {
        if (scopeFilter.value !== "ALL" && row.scope !== scopeFilter.value) return false;
        if (!needle) return true;
        return [row.skill.name, row.skill.description ?? "", row.skill.sourcePath ?? ""].some(
            (value) => value.toLocaleLowerCase().includes(needle),
        );
    });
});

const countLabel = computed(() => t("settings.skills.count", { count: visibleRows.value.length }));
const actionScope = computed<"instance" | "user">(() =>
    scopeFilter.value === "INSTANCE" ? "instance" : "user",
);
const canWrite = computed(() =>
    actionScope.value === "instance"
        ? auth.hasInstanceAtom("MANAGE_SKILL_LIBRARY")
        : auth.hasInstanceAtom("MANAGE_PERSONAL_SKILLS"),
);
const disabledReason = computed(() =>
    actionScope.value === "instance"
        ? t("settings.skills.import.disabledReason")
        : t("resources.skills.importDisabledReason"),
);
const existingForCreate = computed(() =>
    allRows.value
        .filter((row) => row.scope === (actionScope.value === "instance" ? "INSTANCE" : "USER"))
        .map((row) => ({ name: row.skill.name, version: row.skill.version })),
);

const filterOptions: Array<{ id: ScopeFilter; labelKey: string }> = [
    { id: "ALL", labelKey: "resources.skills.filterAll" },
    { id: "USER", labelKey: "resources.layerUser" },
    { id: "INSTANCE", labelKey: "resources.layerInstance" },
];

function formatTime(iso: string | null): string {
    if (!iso) return "—";
    const date = new Date(iso);
    if (Number.isNaN(date.getTime())) return "—";
    return new Intl.DateTimeFormat(locale.value, {
        dateStyle: "medium",
        timeStyle: "short",
    }).format(date);
}

function scopeLabel(scope: SkillScope): string {
    return scope === "INSTANCE" ? t("resources.layerInstance") : t("resources.layerUser");
}

async function load(): Promise<void> {
    loading.value = true;
    loadError.value = "";
    partialError.value = false;
    const [instance, personal] = await Promise.allSettled([
        api.listSkillDefinitions(),
        api.listPersonalSkills(),
    ]);
    instanceSkills.value =
        instance.status === "fulfilled"
            ? instance.value.filter((skill) => skill.definitionScope?.type === "instance")
            : [];
    personalSkills.value =
        personal.status === "fulfilled"
            ? personal.value.filter((skill) => skill.definitionScope?.type === "user")
            : [];
    if (instance.status === "rejected" && personal.status === "rejected") {
        const cause = instance.reason;
        loadError.value = cause instanceof Error ? cause.message : String(cause);
        logger.warn("Failed to load skills: " + loadError.value);
    } else if (instance.status === "rejected" || personal.status === "rejected") {
        partialError.value = true;
        logger.warn("One skill scope failed to load");
    }
    loading.value = false;
}

async function toggleBody(skill: SkillDefinitionSummary): Promise<void> {
    const id = skill.skillId;
    open[id] = !open[id];
    if (!open[id]) return;
    const cached = bodies[id];
    if (cached && (cached.text !== null || cached.loading)) return;
    bodies[id] = { loading: true, text: null, error: false };
    try {
        const detail = await api.getSkillDefinition(id, true);
        bodies[id] = { loading: false, text: detail?.body ?? null, error: false };
    } catch (cause) {
        logger.warn(`Failed to load skill body ${id}`, cause);
        bodies[id] = { loading: false, text: null, error: true };
    }
}

function submitImport(payload: Parameters<typeof api.importSkillDefinitions>[0]) {
    return api.importSkillDefinitions(payload);
}

async function onImported(result: SkillImportResultPayload): Promise<void> {
    lastImport.value = result;
    await load();
}

onMounted(() => {
    void auth.ensureSelfPermissions();
    void load();
});
</script>

<template>
    <div data-testid="skills-resource-view" class="space-y-4">
        <header class="flex flex-wrap items-baseline gap-x-3 gap-y-1">
            <h2 class="text-base font-medium">{{ t("settings.skills.title") }}</h2>
            <span class="text-xs text-muted-foreground">{{ countLabel }}</span>
            <div class="ml-auto flex flex-wrap items-center gap-2">
                <Button
                    size="sm"
                    :disabled="!canWrite"
                    :title="canWrite ? t('resources.skills.create.cta') : disabledReason"
                    data-testid="skills-create"
                    @click="createOpen = true"
                >
                    <Plus class="size-3.5" aria-hidden="true" />
                    {{ t("resources.skills.create.cta") }}
                </Button>
                <Button
                    variant="outline"
                    size="sm"
                    :disabled="!canWrite"
                    :title="canWrite ? t('resources.skills.importMine') : disabledReason"
                    data-testid="skills-import"
                    @click="importOpen = true"
                >
                    <Upload class="size-3.5" aria-hidden="true" />
                    {{ t("resources.skills.importMine") }}
                </Button>
                <Button
                    variant="outline"
                    size="sm"
                    :disabled="loading"
                    data-testid="skills-refresh"
                    @click="load"
                >
                    <RefreshCw class="size-3.5" aria-hidden="true" />
                    {{ t("settings.skills.retry") }}
                </Button>
            </div>
        </header>

        <p class="text-xs leading-5 text-muted-foreground">
            {{ t("resources.skills.unifiedSubtitle") }}
        </p>
        <p v-if="!canWrite" class="text-xs leading-5 text-muted-foreground">
            {{ disabledReason }}
        </p>

        <div class="flex flex-col gap-2 sm:flex-row sm:items-center">
            <label class="relative min-w-0 flex-1">
                <Search
                    class="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground"
                    aria-hidden="true"
                />
                <input
                    v-model="search"
                    data-testid="skills-search"
                    class="h-9 w-full rounded-md border bg-background pr-3 pl-8 text-sm"
                    :placeholder="t('resources.skills.searchPlaceholder')"
                    :aria-label="t('resources.skills.searchPlaceholder')"
                />
            </label>
            <div class="flex flex-wrap items-center gap-1.5">
                <Button
                    v-for="option in filterOptions"
                    :key="option.id"
                    type="button"
                    size="sm"
                    :variant="scopeFilter === option.id ? 'secondary' : 'outline'"
                    :data-testid="`skills-scope-filter-${option.id.toLowerCase()}`"
                    @click="scopeFilter = option.id"
                >
                    {{ t(option.labelKey) }}
                </Button>
            </div>
        </div>

        <div
            v-if="loading"
            data-testid="skills-loading"
            class="rounded-lg border px-4 py-8 text-center text-sm text-muted-foreground"
        >
            {{ t("settings.skills.loading") }}
        </div>

        <div
            v-else-if="loadError"
            data-testid="skills-load-error"
            class="flex flex-col items-center gap-2 rounded-lg border px-4 py-8 text-sm text-destructive"
        >
            <AlertCircle class="size-6" aria-hidden="true" />
            <p>{{ t("settings.skills.errorTitle") }}</p>
            <p class="text-xs">{{ loadError }}</p>
            <Button variant="outline" size="sm" data-testid="skills-retry" @click="load">
                {{ t("settings.skills.retry") }}
            </Button>
        </div>

        <div
            v-if="partialError && !loadError"
            data-testid="skills-partial"
            class="rounded-md border border-amber-300 bg-amber-50 px-3 py-2 text-xs text-amber-900"
        >
            {{ t("resources.skills.partialLoad") }}
        </div>

        <div
            v-if="!loading && !loadError && visibleRows.length === 0"
            data-testid="skills-empty"
            class="rounded-lg border border-dashed px-4 py-8 text-center text-sm text-muted-foreground"
        >
            {{ t("resources.skills.emptyUnified") }}
        </div>

        <ul v-else-if="!loading && !loadError" data-testid="skills-unified-list" class="space-y-2">
            <li
                v-for="row in visibleRows"
                :key="row.skill.skillId"
                :data-testid="`skill-item-${row.skill.skillId}`"
                class="rounded-lg border border-border bg-card px-3 py-2.5"
            >
                <div class="flex flex-wrap items-center gap-2">
                    <span class="text-sm font-medium">{{ row.skill.name }}</span>
                    <Badge variant="secondary" class="text-xs font-normal">
                        {{ scopeLabel(row.scope) }}
                    </Badge>
                    <Badge
                        v-if="row.skill.oversize"
                        variant="outline"
                        class="border-amber-500/40 text-xs font-normal text-amber-700 dark:text-amber-400"
                    >
                        {{ t("settings.skills.badgeOversize") }}
                    </Badge>
                    <Badge
                        v-if="row.scope === 'INSTANCE' && row.skill.trusted"
                        variant="outline"
                        class="text-xs font-normal"
                    >
                        {{ t("settings.skills.badgeTrusted") }}
                    </Badge>
                    <ResourceDetailLink
                        resource-id="skills"
                        :layer="row.scope"
                        :pk="row.skill.skillId"
                        :name="row.skill.name"
                    />
                </div>
                <p
                    v-if="row.skill.description"
                    class="mt-1 text-sm leading-5 text-muted-foreground"
                >
                    {{ row.skill.description }}
                </p>
                <p class="mt-1 text-xs text-muted-foreground">
                    <span>{{
                        t("settings.skills.metaVersion", { version: row.skill.version })
                    }}</span>
                    <span class="mx-1.5 text-border">·</span>
                    <span>{{
                        t("settings.skills.metaTokens", { count: row.skill.bodyTokensEst })
                    }}</span>
                    <span class="mx-1.5 text-border">·</span>
                    <span>{{
                        t("settings.skills.metaUpdated", { time: formatTime(row.skill.updatedAt) })
                    }}</span>
                    <template v-if="row.skill.attachments.length">
                        <span class="mx-1.5 text-border">·</span>
                        <span>{{
                            t("settings.skills.attachments", {
                                count: row.skill.attachments.length,
                            })
                        }}</span>
                    </template>
                </p>
                <p
                    class="mt-0.5 truncate text-xs text-muted-foreground"
                    :title="row.skill.sourcePath"
                >
                    {{ t("settings.skills.metaSource", { path: row.skill.sourcePath }) }}
                </p>

                <Collapsible
                    :open="Boolean(open[row.skill.skillId])"
                    class="mt-2"
                    @update:open="toggleBody(row.skill)"
                >
                    <CollapsibleTrigger as-child>
                        <Button
                            variant="ghost"
                            size="sm"
                            :data-testid="`skill-body-toggle-${row.skill.skillId}`"
                            class="h-7 px-2 text-xs"
                        >
                            <ChevronDown
                                class="size-3.5 transition-transform"
                                :class="{ 'rotate-180': Boolean(open[row.skill.skillId]) }"
                                aria-hidden="true"
                            />
                            {{
                                open[row.skill.skillId]
                                    ? t("settings.skills.hideBody")
                                    : t("settings.skills.showBody")
                            }}
                        </Button>
                    </CollapsibleTrigger>
                    <CollapsibleContent>
                        <div class="mt-1 rounded-md border border-border bg-muted/30 px-3 py-2">
                            <p
                                v-if="bodies[row.skill.skillId]?.loading"
                                class="text-xs text-muted-foreground"
                            >
                                {{ t("settings.skills.bodyLoading") }}
                            </p>
                            <p
                                v-else-if="bodies[row.skill.skillId]?.error"
                                class="text-xs text-destructive"
                            >
                                {{ t("settings.skills.bodyFailed") }}
                            </p>
                            <p
                                v-else-if="!bodies[row.skill.skillId]?.text"
                                class="text-xs text-muted-foreground"
                            >
                                {{ t("settings.skills.bodyEmpty") }}
                            </p>
                            <pre
                                v-else
                                :aria-label="t('settings.skills.bodyAriaLabel')"
                                class="max-h-64 overflow-auto text-xs leading-5 whitespace-pre-wrap break-words text-foreground"
                                >{{ bodies[row.skill.skillId]?.text }}</pre>
                        </div>
                    </CollapsibleContent>
                </Collapsible>
            </li>
        </ul>

        <section
            v-if="lastImport"
            data-testid="skills-import-result"
            class="rounded-lg border border-border bg-muted/30 px-3 py-2.5 text-xs"
        >
            <p class="text-sm font-medium">{{ t("resources.skills.importResultTitle") }}</p>
            <p class="mt-1">
                {{
                    t("resources.skills.importResultLine", {
                        created: lastImport.summary.created,
                        updated: lastImport.summary.updated,
                        unchanged: lastImport.summary.unchanged,
                        rejected: lastImport.summary.rejected,
                        oversize: lastImport.summary.oversize,
                    })
                }}
            </p>
        </section>

        <PersonalSkillCreateDialog
            :open="createOpen"
            :submit="submitImport"
            :existing="existingForCreate"
            :scope="actionScope"
            @update:open="createOpen = $event"
            @imported="onImported"
        />
        <SkillsImportDialog
            :open="importOpen"
            :scope="actionScope"
            :submit="submitImport"
            @update:open="importOpen = $event"
            @imported="onImported"
        />
    </div>
</template>
