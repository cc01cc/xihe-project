<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRuntimeT, useT, widenTranslate } from "@/i18n/useT";
import { RefreshCw, Search, TriangleAlert } from "@lucide/vue";
import { toast } from "vue-sonner";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import SettingsErrorSurface from "@/components/settings/SettingsErrorSurface.vue";
import { request } from "../../../composables/api";
import { presentCauseError } from "../../../lib/errorMessages";
import { validateField } from "../../../lib/formValidation";
import { logger } from "../../../lib/logger";
import { readTabWorkspaceId } from "../../../lib/workspaceContext";
import {
    parseTemplates,
    readTemplateConfig,
    type TemplateDiagnostic,
} from "../../../services/apiRequestTemplates";
import { useAuthStore } from "../../../stores/auth";
import TemplateCopyDialog from "./TemplateCopyDialog.vue";
import TemplateDetailPanel from "./TemplateDetailPanel.vue";
import TemplateEditorDialog from "./TemplateEditorDialog.vue";
import TemplateLibraryList from "./TemplateLibraryList.vue";
import {
    createTemplateDraft,
    indexReferences,
    refsForFamily,
    refsForRevision,
    templateFamilyKey,
    withTemplateRow,
    type TemplateCopyTypeOption,
    type TemplateRow,
} from "./templateLibrary";
import { validateTemplateForPublish } from "./templateValidation";
import {
    useModelRequestTemplateLibrary,
    type TemplateReadScope,
} from "./useModelRequestTemplateLibrary";

const props = withDefaults(defineProps<{ workspaceId?: string }>(), { workspaceId: "" });

const t = useT();
const runtimeT = useRuntimeT();
const auth = useAuthStore();
const workspaceId = computed(() => props.workspaceId.trim() || readTabWorkspaceId() || "");

const { loading, loadCause, failures, families, references, connections, load } =
    useModelRequestTemplateLibrary();

const search = ref("");
/**
 * 搜索框是即时过滤输入（没有提交动作），只接通用可选档：不发明产品格式判据，只给
 * 「无控制字符 + 长度上限」的通用约束；过滤本身仍按 `visibleFamilies` 的既有逻辑走。
 */
const searchValidation = computed(() => validateField("text.optional.medium", search.value));
const filter = ref<"all" | "builtin" | "custom">("all");
const filterOptions = [
    { id: "all" as const, key: "resources.modelTemplates.filterAll" },
    { id: "builtin" as const, key: "resources.modelTemplates.filterBuiltin" },
    { id: "custom" as const, key: "resources.modelTemplates.filterCustom" },
];
const selectedKey = ref<string | null>(null);
const selectedVersion = ref<number | null>(null);

const visibleFamilies = computed(() => {
    const needle = search.value.trim().toLocaleLowerCase();
    return families.value.filter((family) => {
        if (filter.value === "builtin" && !family.builtin) return false;
        if (filter.value === "custom" && family.builtin) return false;
        if (!needle) return true;
        return [family.name, family.id, family.apiTypeId, family.latest.description ?? ""].some(
            (value) => value.toLocaleLowerCase().includes(needle),
        );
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
    { immediate: true },
);
const selectedRow = computed<TemplateRow | null>(() => {
    const family = selectedFamily.value;
    if (!family) return null;
    return (
        family.revisions.find((revision) => revision.version === selectedVersion.value) ??
        family.latest
    );
});

const referenceIndex = computed(() => indexReferences(references.value));
const rowReferences = computed(() =>
    selectedRow.value ? refsForRevision(referenceIndex.value, selectedRow.value) : [],
);
const familyReferences = computed(() =>
    selectedFamily.value ? refsForFamily(referenceIndex.value, selectedFamily.value) : [],
);
const revisionReferenceCounts = computed(() => {
    const counts = new Map<number, number>();
    const family = selectedFamily.value;
    if (!family) return counts;
    for (const revision of family.revisions) {
        counts.set(revision.version, refsForRevision(referenceIndex.value, revision).length);
    }
    return counts;
});
const referenceCountsByFamily = computed(() => {
    const counts = new Map<string, number>();
    for (const family of families.value) {
        counts.set(family.key, refsForFamily(referenceIndex.value, family).length);
    }
    return counts;
});

const editEnabled = computed(() => {
    const family = selectedFamily.value;
    if (!family) return false;
    if (family.layer === "user") return true;
    return family.layer === "instance" && auth.hasInstanceAdminCapability && !family.builtin;
});
const copyEnabled = computed(
    () => selectedRow.value !== null && selectedRow.value.layer !== "user",
);

const editorOpen = ref(false);
const editorLayer = ref<"instance" | "user">("user");
const editorTemplateId = ref<string | null>(null);
const editorVersion = ref<number | null>(null);

const copyOpen = ref(false);
const copySource = ref<TemplateRow | null>(null);
const copySaving = ref(false);
const copyError = ref("");
const copyDiagnostics = ref<TemplateDiagnostic[]>([]);
const copyTypeOptions = computed<TemplateCopyTypeOption[]>(() => {
    const options = new Map<string, TemplateCopyTypeOption>();
    const add = (option: TemplateCopyTypeOption) => {
        const key = `${option.apiTypeId}@${option.apiTypeVersion}`;
        if (!options.has(key)) options.set(key, option);
    };
    for (const family of families.value) {
        if (family.builtin && family.latestPublished) {
            add({
                apiTypeId: family.latestPublished.apiTypeId,
                apiTypeVersion: family.latestPublished.apiTypeVersion,
                bodySource: family.latestPublished.bodySource,
                components: family.latestPublished.components,
            });
        }
    }
    if (copySource.value) {
        add({
            apiTypeId: copySource.value.apiTypeId,
            apiTypeVersion: copySource.value.apiTypeVersion,
            bodySource: copySource.value.bodySource,
            components: copySource.value.components,
        });
    }
    return [...options.values()];
});

function failureText(scope: TemplateReadScope): string {
    switch (scope) {
        case "instance":
            return t("resources.modelTemplates.partialInstance");
        case "user":
            return t("resources.modelTemplates.partialUser");
        case "workspace-default":
            return t("resources.modelTemplates.partialWorkspaceDefault");
        case "workspace":
            return t("resources.modelTemplates.partialWorkspace");
        case "connections":
            return t("resources.modelTemplates.partialConnections");
        case "sessions":
            return t("resources.modelTemplates.partialSessions");
        default:
            return t("resources.modelTemplates.partialGeneric");
    }
}

function reload(): void {
    void load(workspaceId.value);
}

function clearFilters(): void {
    search.value = "";
    filter.value = "all";
}

function openCopy(row: TemplateRow): void {
    copySource.value = row;
    copyError.value = "";
    copyDiagnostics.value = [];
    copyOpen.value = true;
}

function openEditor(row: TemplateRow): void {
    if (row.layer !== "user" && row.layer !== "instance") return;
    editorLayer.value = row.layer;
    editorTemplateId.value = row.id;
    editorVersion.value = row.version;
    editorOpen.value = true;
}

function openCreateEditor(): void {
    editorLayer.value = "user";
    editorTemplateId.value = null;
    editorVersion.value = null;
    editorOpen.value = true;
}

function closeEditor(): void {
    editorOpen.value = false;
}

async function reloadAfterEditor(): Promise<void> {
    await load(workspaceId.value);
}

function closeCopy(): void {
    if (!copySaving.value) copyOpen.value = false;
}

async function submitCopy(payload: {
    name: string;
    description: string;
    bodySource: string;
    publish: boolean;
    apiTypeId: string;
    apiTypeVersion: number;
    components?: unknown[];
}): Promise<void> {
    const source = copySource.value;
    if (!source || copySaving.value) return;
    copySaving.value = true;
    copyError.value = "";
    copyDiagnostics.value = [];
    try {
        const draft = createTemplateDraft({
            source,
            name: payload.name,
            description: payload.description,
            bodySource: payload.bodySource,
            status: payload.publish ? "published" : "draft",
            apiTypeId: payload.apiTypeId,
            apiTypeVersion: payload.apiTypeVersion,
            components: payload.components,
        });
        if (payload.publish) {
            const result = await validateTemplateForPublish(draft);
            if (!result.valid) {
                copyDiagnostics.value = result.diagnostics;
                copyError.value = t("resources.modelTemplates.copyPublishInvalid");
                return;
            }
        }
        const entries = await readTemplateConfig("user");
        const rows = parseTemplates(entries.templates);
        const nextRows = withTemplateRow(rows, draft);
        const body = JSON.stringify({ ...entries, templates: JSON.stringify(nextRows) });
        await request("/config/user/model-config", {
            method: "PUT",
            body,
        });
        toast.success(t("resources.modelTemplates.copySaved"));
        copyOpen.value = false;
        await load(workspaceId.value);
        selectedKey.value = templateFamilyKey({ layer: "user", id: draft.id });
        selectedVersion.value = 1;
    } catch (cause) {
        logger.warn("Model request template copy failed", cause);
        const presented = presentCauseError(
            widenTranslate(t),
            cause,
            t("resources.modelTemplates.copySaveFailed"),
        );
        copyError.value = presented.copy;
    } finally {
        copySaving.value = false;
    }
}

onMounted(reload);
</script>

<template>
    <div data-testid="model-templates-view" class="space-y-4">
        <p class="max-w-4xl text-sm text-muted-foreground">
            {{ t("resources.modelTemplates.description") }}
        </p>

        <div class="flex flex-col gap-2 sm:flex-row sm:items-center">
            <label class="relative min-w-0 flex-1">
                <Search
                    class="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground"
                    aria-hidden="true"
                />
                <Input
                    v-model="search"
                    data-testid="model-templates-search"
                    data-form-field="text.optional.medium"
                    class="pl-8"
                    :placeholder="t('resources.modelTemplates.searchPlaceholder')"
                    :aria-label="t('resources.modelTemplates.searchPlaceholder')"
                />
                <span v-if="searchValidation.showError" class="mt-1 block text-xs text-destructive">
                    {{ t(searchValidation.primaryIssue!.messageKey) }}
                </span>
            </label>
            <div class="flex flex-wrap items-center gap-1.5">
                <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="model-templates-new"
                    @click="openCreateEditor"
                >
                    {{ t("resources.modelTemplates.newTemplate") }}
                </Button>
                <Button
                    v-for="option in filterOptions"
                    :key="option.id"
                    type="button"
                    size="sm"
                    :variant="filter === option.id ? 'secondary' : 'outline'"
                    :data-testid="`model-templates-filter-${option.id}`"
                    @click="filter = option.id"
                >
                    {{ runtimeT(option.key) }}
                </Button>
                <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="model-templates-refresh"
                    :disabled="loading"
                    @click="reload"
                >
                    <RefreshCw class="size-3.5" aria-hidden="true" />
                    {{ t("resources.modelTemplates.refresh") }}
                </Button>
            </div>
        </div>

        <SettingsErrorSurface
            v-if="loadCause"
            data-testid="model-templates-error"
            :cause="loadCause"
            @retry="reload"
        />

        <div
            v-if="failures.length > 0 && !loadCause"
            data-testid="model-templates-partial"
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
            v-if="loading && families.length === 0"
            data-testid="model-templates-loading"
            class="rounded-lg border px-4 py-10 text-center text-sm text-muted-foreground"
        >
            {{ t("resources.modelTemplates.loading") }}
        </div>

        <div
            v-else-if="!loadCause && families.length === 0"
            data-testid="model-templates-empty"
            class="rounded-lg border px-4 py-10 text-center"
        >
            <h2 class="text-sm font-medium">{{ t("resources.modelTemplates.emptyTitle") }}</h2>
            <p class="mt-1 text-xs text-muted-foreground">
                {{ t("resources.modelTemplates.emptyBody") }}
            </p>
        </div>

        <div
            v-else-if="visibleFamilies.length === 0"
            data-testid="model-templates-no-match"
            class="rounded-lg border px-4 py-10 text-center"
        >
            <h2 class="text-sm font-medium">{{ t("resources.modelTemplates.noMatchTitle") }}</h2>
            <p class="mt-1 text-xs text-muted-foreground">
                {{ t("resources.modelTemplates.noMatchBody") }}
            </p>
            <Button
                type="button"
                variant="outline"
                size="sm"
                class="mt-3"
                data-testid="model-templates-clear-filters"
                @click="clearFilters"
            >
                {{ t("resources.modelTemplates.clearFilters") }}
            </Button>
        </div>

        <div v-else class="grid gap-4 lg:grid-cols-[20rem_minmax(0,1fr)]">
            <TemplateLibraryList
                :families="visibleFamilies"
                :selected-key="selectedKey"
                :reference-counts="referenceCountsByFamily"
                @select="(key) => (selectedKey = key)"
            />
            <TemplateDetailPanel
                v-if="selectedFamily && selectedRow"
                :family="selectedFamily"
                :selected-row="selectedRow"
                :families="families"
                :row-references="rowReferences"
                :family-references="familyReferences"
                :revision-reference-counts="revisionReferenceCounts"
                :connections="connections"
                :edit-enabled="editEnabled"
                :copy-enabled="copyEnabled"
                @select-revision="(version) => (selectedVersion = version)"
                @copy="openCopy"
                @edit="openEditor"
            />
            <div
                v-else
                data-testid="model-template-placeholder"
                class="flex min-h-40 items-center justify-center rounded-lg border text-xs text-muted-foreground"
            >
                {{ t("resources.modelTemplates.selectHint") }}
            </div>
        </div>

        <TemplateCopyDialog
            :open="copyOpen"
            :source="copySource"
            :saving="copySaving"
            :error="copyError"
            :diagnostics="copyDiagnostics"
            :type-options="copyTypeOptions"
            @close="closeCopy"
            @submit="submitCopy"
        />
        <TemplateEditorDialog
            :open="editorOpen"
            :layer="editorLayer"
            :initial-template-id="editorTemplateId"
            :initial-version="editorVersion"
            @close="closeEditor"
            @saved="reloadAfterEditor"
        />
    </div>
</template>
