<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute } from "vue-router";
import { AlertCircle, ChevronDown, Plus, RefreshCw, Search, Upload } from "@lucide/vue";

import {
    api,
    type SkillDefinitionSummary,
    type SkillImportResultPayload,
} from "../../composables/api";
import { presentCauseError, type ErrorPresentation } from "../../lib/errorMessages";
import { logger } from "../../lib/logger";
import type { ResourceLayer } from "../../lib/settingsIa";
import { readTabWorkspaceId, tabWorkspaceRevisionRef } from "../../lib/workspaceContext";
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
 * One skill list with definition-layer filters.
 *
 * <p>USER, WORKSPACE and INSTANCE are rows in the same `skill_definitions` collection.
 * The resource page has no page-level layer tabs; the filter pills narrow this one list.
 * The three reads run in parallel so the backend contract stays unchanged.</p>
 */
type SkillScope = "USER" | "WORKSPACE" | "INSTANCE";
type ScopeFilter = "ALL" | SkillScope;
type WriteScope = "instance" | "user";

interface SkillRow {
    skill: SkillDefinitionSummary;
    scope: SkillScope;
}

const props = defineProps<{ layer?: ResourceLayer }>();
const route = useRoute();
const { t, locale } = useI18n();
const auth = useAuthStore();

function filterFromLayer(value: unknown): ScopeFilter | null {
    if (typeof value !== "string") return null;
    const normalized = value.trim().toUpperCase();
    return normalized === "USER" || normalized === "WORKSPACE" || normalized === "INSTANCE"
        ? normalized
        : null;
}

const initialFilter = filterFromLayer(props.layer) ?? filterFromLayer(route.query.layer) ?? "ALL";

const scopeFilter = ref<ScopeFilter>(initialFilter);
const search = ref("");
const loading = ref(false);
const loadError = ref<ErrorPresentation | null>(null);
const partialError = ref(false);
const instanceSkills = ref<SkillDefinitionSummary[]>([]);
const personalSkills = ref<SkillDefinitionSummary[]>([]);
const workspaceSkills = ref<SkillDefinitionSummary[]>([]);
const createOpen = ref(false);
const importOpen = ref(false);
const lastImport = ref<SkillImportResultPayload | null>(null);

const workspaceId = computed(() => {
    void tabWorkspaceRevisionRef().value;
    return readTabWorkspaceId();
});

const open = reactive<Record<string, boolean>>({});
const bodies = reactive<Record<string, { loading: boolean; text: string | null; error: boolean }>>(
    {},
);

const allRows = computed<SkillRow[]>(() => {
    const scopeOrder: Record<SkillScope, number> = { USER: 0, WORKSPACE: 1, INSTANCE: 2 };
    const rows: SkillRow[] = [
        ...personalSkills.value
            .filter((skill) => skill.definitionScope?.type === "user")
            .map((skill) => ({ skill, scope: "USER" as const })),
        ...workspaceSkills.value
            .filter(
                (skill) =>
                    skill.definitionScope?.type === "workspace" &&
                    (!skill.definitionScope.workspaceId ||
                        skill.definitionScope.workspaceId === workspaceId.value),
            )
            .map((skill) => ({ skill, scope: "WORKSPACE" as const })),
        ...instanceSkills.value
            .filter((skill) => skill.definitionScope?.type === "instance")
            .map((skill) => ({ skill, scope: "INSTANCE" as const })),
    ];
    return rows.sort(
        (left, right) =>
            left.skill.name.localeCompare(right.skill.name) ||
            scopeOrder[left.scope] - scopeOrder[right.scope],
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
const actionScope = computed<WriteScope | null>(() =>
    scopeFilter.value === "USER" ? "user" : scopeFilter.value === "INSTANCE" ? "instance" : null,
);
const canWrite = computed(() =>
    actionScope.value === null
        ? false
        : actionScope.value === "instance"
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
        .filter(
            (row) =>
                row.scope ===
                (actionScope.value === "instance"
                    ? "INSTANCE"
                    : actionScope.value === "user"
                      ? "USER"
                      : ""),
        )
        .map((row) => ({ name: row.skill.name, version: row.skill.version })),
);
const writeScope = computed<WriteScope>(() => actionScope.value ?? "user");
const workspaceFilterUnavailable = computed(
    () => scopeFilter.value === "WORKSPACE" && !workspaceId.value,
);

const filterOptions: Array<{ id: ScopeFilter; labelKey: string }> = [
    { id: "ALL", labelKey: "resources.skills.filterAll" },
    { id: "USER", labelKey: "resources.layerUser" },
    { id: "WORKSPACE", labelKey: "resources.layerWorkspace" },
    { id: "INSTANCE", labelKey: "resources.layerInstance" },
];

function requestScopeLabel(scope: SkillScope): string {
    if (scope === "INSTANCE") return t("resources.layerInstance");
    if (scope === "WORKSPACE") return t("resources.layerWorkspace");
    return t("resources.layerUser");
}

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
    return requestScopeLabel(scope);
}

async function load(): Promise<void> {
    loading.value = true;
    loadError.value = null;
    partialError.value = false;
    const currentWorkspaceId = workspaceId.value;
    const workspaceRequest: Promise<SkillDefinitionSummary[]> = currentWorkspaceId
        ? api.listWorkspaceSkillDefinitions(currentWorkspaceId)
        : Promise.resolve([]);
    const [instance, personal, workspace] = await Promise.allSettled([
        api.listSkillDefinitions(),
        api.listPersonalSkills(),
        workspaceRequest,
    ]);
    instanceSkills.value =
        instance.status === "fulfilled"
            ? instance.value.filter((skill) => skill.definitionScope?.type === "instance")
            : [];
    personalSkills.value =
        personal.status === "fulfilled"
            ? personal.value.filter((skill) => skill.definitionScope?.type === "user")
            : [];
    workspaceSkills.value = workspace.status === "fulfilled" ? workspace.value : [];
    const failures = [instance, personal, workspace].filter(
        (result) => result.status === "rejected",
    );
    if (failures.length === 3) {
        const cause = failures[0].reason;
        loadError.value = presentCauseError(t, cause, t("resources.skills.loadErrorTitle"));
        logger.warn("Failed to load all skill scopes", cause);
    } else if (failures.length > 0) {
        partialError.value = true;
        logger.warn(`Failed to load ${failures.length} skill scope(s)`);
    }
    loading.value = false;
}

function rowKey(row: SkillRow): string {
    return `${row.scope}:${row.skill.skillId}`;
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

watch(workspaceId, (next, previous) => {
    if (previous !== undefined && next !== previous) void load();
});

watch(scopeFilter, () => {
    createOpen.value = false;
    importOpen.value = false;
});
</script>

<template>
    <div data-testid="skills-resource-view" class="space-y-4">
        <header class="flex flex-wrap items-baseline gap-x-3 gap-y-1">
            <h2 class="text-base font-medium">{{ t("settings.skills.title") }}</h2>
            <span class="text-xs text-muted-foreground">{{ countLabel }}</span>
            <div class="ml-auto flex flex-wrap items-center gap-2">
                <template v-if="actionScope">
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
                </template>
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
        <p
            v-if="!actionScope"
            data-testid="skills-choose-write-layer"
            class="text-xs leading-5 text-muted-foreground"
        >
            {{ t("resources.skills.chooseWriteLayer") }}
        </p>
        <p
            v-else-if="!canWrite"
            data-testid="skills-write-disabled"
            class="text-xs leading-5 text-muted-foreground"
        >
            {{ disabledReason }}
        </p>

        <div class="flex flex-col gap-2 sm:flex-row sm:items-center">
            <div class="relative min-w-0 flex-1">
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
            </div>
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
            <p class="text-xs">{{ loadError.copy }}</p>
            <p v-if="loadError.code" class="font-mono text-xs text-muted-foreground">
                {{ t("errors.errorCodeLabel") }} <code>{{ loadError.code }}</code>
            </p>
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
            v-if="!loading && !loadError && workspaceFilterUnavailable"
            data-testid="skills-workspace-unavailable"
            class="rounded-lg border border-dashed px-4 py-8 text-center text-sm text-muted-foreground"
        >
            {{ t("resources.skills.workspaceFilterNoWorkspace") }}
        </div>

        <div
            v-else-if="!loading && !loadError && visibleRows.length === 0"
            data-testid="skills-empty"
            class="rounded-lg border border-dashed px-4 py-8 text-center text-sm text-muted-foreground"
        >
            {{
                scopeFilter === "WORKSPACE"
                    ? t("resources.skills.emptyWorkspace")
                    : t("resources.skills.emptyUnified")
            }}
        </div>

        <ul v-else-if="!loading && !loadError" data-testid="skills-unified-list" class="space-y-2">
            <li
                v-for="row in visibleRows"
                :key="rowKey(row)"
                :data-testid="`skill-item-${row.skill.skillId}`"
                :data-skill-scope="row.scope"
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

        <!-- 面板级「上次导入结果」摘要。对话框内的结果 Alert 用 `skills-import-result`
             （`SkillsImportDialog.vue`）：两个面可能同时在 DOM，同一个 testid 命中两处会让
             消费方在 strict mode 下直接撞红，所以这里用 -summary 后缀区分。 -->
        <section
            v-if="lastImport"
            data-testid="skills-import-summary"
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
            v-if="actionScope"
            :open="createOpen"
            :submit="submitImport"
            :existing="existingForCreate"
            :scope="writeScope"
            @update:open="createOpen = $event"
            @imported="onImported"
        />
        <SkillsImportDialog
            v-if="actionScope"
            :open="importOpen"
            :scope="writeScope"
            :submit="submitImport"
            @update:open="importOpen = $event"
            @imported="onImported"
        />
    </div>
</template>
