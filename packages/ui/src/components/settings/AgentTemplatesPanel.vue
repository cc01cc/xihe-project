<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import {
    api,
    ApiError,
    type AgentTemplateReferences,
    type AgentTemplateSummary,
    type AgentTemplateVersionSummary,
    request,
} from "../../composables/api";
import { formatDate } from "../../lib/dateFormat";
import { presentCauseError } from "../../lib/errorMessages";
import { logger } from "../../lib/logger";
import { LayoutTemplate } from "@lucide/vue";
import SettingsSectionCard from "./SettingsSectionCard.vue";
import { Empty, EmptyDescription, EmptyHeader, EmptyMedia } from "../ui/empty";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";

type TemplateLayer = "instance" | "user" | "workspace-default" | "workspace";
type TemplateRow = AgentTemplateSummary & {
    scope?: string;
    scopeId?: string | null;
    template_kind?: string;
    provider?: string;
    model?: string;
};
/** task-2073: what the settings panel may write through the Agent-template table, not a second schema. */
type TemplatePatch = {
    description?: string;
    systemPrompt?: string;
    toolMode?: "none" | "workspace";
};
type LoadState = "loading" | "ready" | "failed";

const props = withDefaults(
    defineProps<{
        layer: TemplateLayer;
        workspaceId?: string | null;
        readonly?: boolean;
    }>(),
    { workspaceId: null, readonly: false },
);

const { t } = useI18n();
const templates = ref<TemplateRow[]>([]);
const listState = ref<LoadState>("loading");
const listError = ref("");
const selectedId = ref("");
const detail = ref<AgentTemplateSummary | null>(null);
const detailState = ref<LoadState>("loading");
const detailError = ref("");
const versions = ref<AgentTemplateVersionSummary[]>([]);
const versionsState = ref<LoadState>("loading");
const versionsError = ref("");
const references = ref<AgentTemplateReferences | null>(null);
const referencesState = ref<LoadState>("loading");
const referencesError = ref("");
const editing = ref(false);
const editDescription = ref("");
const editSystemPrompt = ref("");
const editToolMode = ref<"none" | "workspace">("none");
const saveError = ref("");
const saveStatus = ref("");
const pendingDeleteId = ref("");
const pendingBumpId = ref("");
const busy = ref(false);

const selectedTemplate = computed(() =>
    templates.value.find((template) => template.id === selectedId.value),
);

const editable = computed(() => !props.readonly);

function errorCopy(cause: unknown, fallback: string): string {
    if (cause instanceof ApiError && cause.problem.status === 403) {
        return t("settings.errorSurface.forbidden");
    }
    const presentation = presentCauseError(t, cause, fallback);
    return presentation.code ? `${presentation.copy}（${presentation.code}）` : presentation.copy;
}

function toolModeLabel(mode: string | undefined): string {
    return mode === "workspace"
        ? t("settings.agentTemplateToolModeWorkspace")
        : t("settings.agentTemplateToolModeNone");
}

function statusLabel(status: string | undefined): string {
    if (status === "active") return t("agentTemplates.versionActive");
    if (status === "archived") return t("agentTemplates.versionArchived");
    return status || t("settings.notSet");
}

function scopeOf(template: TemplateRow): string {
    return template.scope || t("settings.notSet");
}

function scopeIdOf(template: TemplateRow): string {
    return template.scopeId || t("settings.notSet");
}

function typeLabel(template: TemplateRow): string {
    return [template.category, template.templateKind ?? template.template_kind]
        .filter((value): value is string => Boolean(value))
        .join(" / ");
}

function versionOf(template: TemplateRow): string {
    return template.version === undefined
        ? t("settings.notSet")
        : t("agentTemplates.versionLabel", { version: template.version });
}

async function loadList(): Promise<void> {
    listState.value = "loading";
    listError.value = "";
    try {
        const response = await api.getAgentTemplates(
            props.layer,
            props.layer === "workspace" && props.workspaceId ? props.workspaceId : undefined,
        );
        templates.value = response.templates as TemplateRow[];
        listState.value = "ready";
        if (selectedId.value && !templates.value.some((row) => row.id === selectedId.value)) {
            closeDetail();
        }
    } catch (cause) {
        logger.warn("Load Agent templates failed", cause);
        templates.value = [];
        listState.value = "failed";
        listError.value = errorCopy(cause, t("agentTemplates.templatesLoadFailed"));
    }
}

async function loadDetail(templateId: string): Promise<void> {
    detailState.value = "loading";
    detailError.value = "";
    try {
        detail.value = await api.getAgentTemplate(templateId);
        detailState.value = "ready";
    } catch (cause) {
        logger.warn("Load Agent template detail failed", cause);
        detail.value = null;
        detailState.value = "failed";
        detailError.value = errorCopy(cause, t("agentTemplates.actionFailed"));
    }
}

async function loadVersions(templateId: string): Promise<void> {
    versionsState.value = "loading";
    versionsError.value = "";
    try {
        versions.value = await api.getAgentTemplateVersions(templateId);
        versionsState.value = "ready";
    } catch (cause) {
        logger.warn("Load Agent template versions failed", cause);
        versions.value = [];
        versionsState.value = "failed";
        versionsError.value = errorCopy(cause, t("agentTemplates.versionsFailed"));
    }
}

async function loadReferences(templateId: string): Promise<void> {
    referencesState.value = "loading";
    referencesError.value = "";
    try {
        references.value = await api.getAgentTemplateReferences(templateId);
        referencesState.value = "ready";
    } catch (cause) {
        logger.warn("Load Agent template references failed", cause);
        references.value = null;
        referencesState.value = "failed";
        referencesError.value = errorCopy(cause, t("agentTemplates.referencesFailed"));
    }
}

async function openDetail(template: TemplateRow): Promise<void> {
    selectedId.value = template.id;
    editing.value = false;
    saveError.value = "";
    saveStatus.value = "";
    pendingDeleteId.value = "";
    pendingBumpId.value = "";
    await Promise.all([
        loadDetail(template.id),
        loadVersions(template.id),
        loadReferences(template.id),
    ]);
}

function closeDetail(): void {
    selectedId.value = "";
    detail.value = null;
    versions.value = [];
    references.value = null;
    editing.value = false;
    saveError.value = "";
    saveStatus.value = "";
    pendingDeleteId.value = "";
    pendingBumpId.value = "";
}

function startEdit(template: TemplateRow): void {
    editing.value = true;
    saveError.value = "";
    saveStatus.value = "";
    editDescription.value = template.description ?? "";
    editSystemPrompt.value = template.systemPrompt ?? "";
    editToolMode.value = template.toolMode === "workspace" ? "workspace" : "none";
}

async function saveEdit(): Promise<void> {
    if (!selectedId.value || busy.value) return;
    if (!editSystemPrompt.value.trim()) {
        saveError.value = t("settings.agentTemplateRequired");
        return;
    }
    busy.value = true;
    saveError.value = "";
    saveStatus.value = "";
    try {
        await request<AgentTemplateSummary>(
            `/agent-templates/${encodeURIComponent(selectedId.value)}`,
            {
                method: "PATCH",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({
                    description: editDescription.value,
                    systemPrompt: editSystemPrompt.value,
                    toolMode: editToolMode.value,
                } satisfies TemplatePatch),
            },
        );
        saveStatus.value = t("settings.agentTemplateSaved");
        editing.value = false;
        await Promise.all([loadList(), loadDetail(selectedId.value)]);
    } catch (cause) {
        logger.warn("Update Agent template failed", cause);
        saveError.value = errorCopy(cause, t("settings.agentTemplateSaveFailed"));
    } finally {
        busy.value = false;
    }
}

async function confirmArchive(template: TemplateRow): Promise<void> {
    if (busy.value) return;
    if (pendingDeleteId.value !== template.id) {
        pendingDeleteId.value = template.id;
        pendingBumpId.value = "";
        return;
    }
    busy.value = true;
    saveError.value = "";
    saveStatus.value = "";
    try {
        await request<AgentTemplateSummary>(
            `/agent-templates/${encodeURIComponent(template.id)}/archive`,
            { method: "POST" },
        );
        saveStatus.value = t("settings.agentTemplateDeleted");
        pendingDeleteId.value = "";
        await loadList();
        closeDetail();
    } catch (cause) {
        logger.warn("Archive Agent template failed", cause);
        saveError.value = errorCopy(cause, t("settings.agentTemplateSaveFailed"));
    } finally {
        busy.value = false;
    }
}

async function confirmBumpVersion(template: TemplateRow): Promise<void> {
    if (busy.value) return;
    if (pendingBumpId.value !== template.id) {
        pendingBumpId.value = template.id;
        pendingDeleteId.value = "";
        return;
    }
    busy.value = true;
    saveError.value = "";
    saveStatus.value = "";
    try {
        await request<AgentTemplateSummary>(
            `/agent-templates/${encodeURIComponent(template.id)}/bump-version`,
            { method: "POST" },
        );
        saveStatus.value = t("settings.agentTemplateSaved");
        pendingBumpId.value = "";
        await loadList();
        closeDetail();
    } catch (cause) {
        logger.warn("Bump Agent template version failed", cause);
        saveError.value = errorCopy(cause, t("settings.agentTemplateSaveFailed"));
    } finally {
        busy.value = false;
    }
}

function canArchive(template: TemplateRow): boolean {
    return editable.value && template.status !== "archived";
}

watch(
    () => [props.layer, props.workspaceId] as const,
    () => {
        closeDetail();
        void loadList();
    },
);

onMounted(() => {
    void loadList();
});
</script>

<template>
    <SettingsSectionCard
        data-testid="agent-config-panel"
        :title="t('settings.agentTemplatesHeading')"
        :description="t('settings.agentTemplateSnapshotNote')"
        :heading-level="3"
        body-class="space-y-4"
    >
        <p
            v-if="listState === 'loading'"
            data-testid="agent-template-list-loading"
            class="text-sm text-muted-foreground"
        >
            {{ t("common.loading") }}
        </p>
        <p
            v-else-if="listState === 'failed'"
            role="alert"
            data-testid="agent-template-list-error"
            class="rounded-md border border-destructive/40 px-3 py-2 text-sm text-destructive"
        >
            {{ listError }}
        </p>
        <div v-else-if="templates.length > 0" class="overflow-x-auto rounded-md border">
            <table
                class="w-full border-collapse text-left text-sm"
                data-testid="agent-template-table"
            >
                <thead class="bg-muted/50 text-xs text-muted-foreground">
                    <tr>
                        <th scope="col" class="px-3 py-2 font-medium">
                            {{ t("settings.agentTemplateName") }}
                        </th>
                        <th scope="col" class="px-3 py-2 font-medium">
                            {{ t("settings.agentTemplateDescription") }}
                        </th>
                        <th scope="col" class="px-3 py-2 font-medium">
                            {{ t("settings.agentTemplatePrompt") }}
                        </th>
                        <th scope="col" class="px-3 py-2 font-medium">
                            {{ t("settings.agentTemplateToolMode") }}
                        </th>
                        <th scope="col" class="px-3 py-2 font-medium">
                            {{ t("agentTemplates.saveAsScope") }}
                        </th>
                        <th scope="col" class="px-3 py-2 font-medium">
                            {{ t("settings.instanceResources.credentials.columnKind") }}
                        </th>
                        <th scope="col" class="px-3 py-2 font-medium">
                            {{ t("settings.apiRequest.revisions") }}
                        </th>
                        <th scope="col" class="px-3 py-2 font-medium">
                            {{ t("common.entityPeek.statusLabel") }}
                        </th>
                        <th scope="col" class="px-3 py-2 text-right font-medium">
                            {{ t("settings.instanceResources.columnActions") }}
                        </th>
                    </tr>
                </thead>
                <tbody>
                    <tr
                        v-for="template in templates"
                        :key="template.id"
                        :data-testid="`agent-template-row-${template.id}`"
                        class="border-t align-top"
                    >
                        <td class="max-w-48 px-3 py-2 font-medium break-words">
                            {{ template.name }}
                        </td>
                        <td class="max-w-56 px-3 py-2 text-muted-foreground break-words">
                            {{ template.description || t("settings.notSet") }}
                        </td>
                        <td class="max-w-72 px-3 py-2 text-xs break-words whitespace-pre-wrap">
                            {{ template.systemPrompt || t("settings.notSet") }}
                        </td>
                        <td class="px-3 py-2 whitespace-nowrap">
                            {{ toolModeLabel(template.toolMode) }}
                        </td>
                        <td class="px-3 py-2">
                            <span class="block">{{ scopeOf(template) }}</span>
                            <span class="block font-mono text-xs text-muted-foreground">
                                {{ scopeIdOf(template) }}
                            </span>
                        </td>
                        <td class="px-3 py-2 break-words">
                            {{ typeLabel(template) || t("settings.notSet") }}
                        </td>
                        <td class="px-3 py-2 whitespace-nowrap">
                            {{ versionOf(template) }}
                        </td>
                        <td class="px-3 py-2 whitespace-nowrap">
                            {{ statusLabel(template.status) }}
                        </td>
                        <td class="px-3 py-2 text-right">
                            <button
                                type="button"
                                class="rounded border px-2 py-1 text-xs"
                                :data-testid="`agent-template-open-${template.id}`"
                                @click="openDetail(template)"
                            >
                                {{ t("agentTemplates.detailTitle") }}
                            </button>
                        </td>
                    </tr>
                </tbody>
            </table>
        </div>
        <Empty v-else data-testid="agent-config-empty" class="border border-dashed p-3">
            <EmptyHeader class="gap-1">
                <EmptyMedia variant="icon">
                    <LayoutTemplate class="size-4" aria-hidden="true" />
                </EmptyMedia>
                <EmptyDescription>{{ t("settings.agentTemplateEmpty") }}</EmptyDescription>
            </EmptyHeader>
        </Empty>

        <section
            v-if="selectedId"
            data-testid="agent-template-detail"
            class="space-y-4 rounded-md border p-3"
        >
            <div class="flex flex-wrap items-center justify-between gap-2">
                <h4 class="text-sm font-medium">{{ t("agentTemplates.detailTitle") }}</h4>
                <button
                    type="button"
                    class="text-xs underline"
                    data-testid="agent-template-detail-close"
                    @click="closeDetail"
                >
                    {{ t("common.close") }}
                </button>
            </div>

            <p v-if="detailState === 'loading'" class="text-sm text-muted-foreground">
                {{ t("common.loading") }}
            </p>
            <p
                v-else-if="detailState === 'failed'"
                role="alert"
                data-testid="agent-template-detail-error"
                class="text-sm text-destructive"
            >
                {{ detailError }}
            </p>
            <p v-else-if="!detail" class="text-sm text-muted-foreground">
                {{ t("agentTemplates.templatesLoadFailed") }}
            </p>
            <template v-else>
                <dl
                    class="grid gap-2 text-sm sm:grid-cols-2"
                    data-testid="agent-template-detail-fields"
                >
                    <div>
                        <dt class="text-xs text-muted-foreground">
                            {{ t("settings.agentTemplateName") }}
                        </dt>
                        <dd>{{ detail.name }}</dd>
                    </div>
                    <div>
                        <dt class="text-xs text-muted-foreground">
                            {{ t("settings.agentTemplateDescription") }}
                        </dt>
                        <dd>{{ detail.description || t("settings.notSet") }}</dd>
                    </div>
                    <div>
                        <dt class="text-xs text-muted-foreground">
                            {{ t("settings.agentTemplateToolMode") }}
                        </dt>
                        <dd>{{ toolModeLabel(detail.toolMode) }}</dd>
                    </div>
                    <div>
                        <dt class="text-xs text-muted-foreground">
                            {{ t("agentTemplates.saveAsScope") }}
                        </dt>
                        <dd>
                            {{
                                selectedTemplate ? scopeOf(selectedTemplate) : t("settings.notSet")
                            }}
                        </dd>
                    </div>
                </dl>
                <div>
                    <h5 class="text-xs font-medium text-muted-foreground">
                        {{ t("settings.agentTemplatePrompt") }}
                    </h5>
                    <pre
                        class="mt-1 max-h-48 overflow-auto rounded border bg-muted/30 p-2 text-xs whitespace-pre-wrap break-words"
                        data-testid="agent-template-detail-prompt"
                        >{{ detail.systemPrompt }}</pre>
                </div>
            </template>

            <div class="space-y-2" data-testid="agent-template-versions">
                <h5 class="text-sm font-medium">{{ t("agentTemplates.versionsTitle") }}</h5>
                <p v-if="versionsState === 'loading'" class="text-sm text-muted-foreground">
                    {{ t("agentTemplates.versionsLoading") }}
                </p>
                <p
                    v-else-if="versionsState === 'failed'"
                    role="alert"
                    data-testid="agent-template-versions-error"
                    class="text-sm text-destructive"
                >
                    {{ versionsError }}
                </p>
                <p
                    v-else-if="versions.length === 0"
                    data-testid="agent-template-versions-empty"
                    class="rounded border border-dashed p-2 text-sm text-muted-foreground"
                >
                    {{ t("agentTemplates.versionsEmpty") }}
                </p>
                <ol v-else class="space-y-1" data-testid="agent-template-versions-list">
                    <li
                        v-for="version in versions"
                        :key="version.id"
                        :data-testid="`agent-template-version-${version.id}`"
                        class="flex flex-wrap items-center justify-between gap-2 rounded border px-2 py-1 text-xs"
                    >
                        <span>
                            {{ t("agentTemplates.versionLabel", { version: version.version }) }}
                            · {{ version.name }}
                        </span>
                        <span class="text-muted-foreground">
                            {{ formatDate(version.updatedAt) }} · {{ statusLabel(version.status) }}
                        </span>
                    </li>
                </ol>
            </div>

            <div class="space-y-2" data-testid="agent-template-references">
                <h5 class="text-sm font-medium">{{ t("agentTemplates.referencesTitle") }}</h5>
                <p v-if="referencesState === 'loading'" class="text-sm text-muted-foreground">
                    {{ t("agentTemplates.referencesLoading") }}
                </p>
                <p
                    v-else-if="referencesState === 'failed'"
                    role="alert"
                    data-testid="agent-template-references-error"
                    class="text-sm text-destructive"
                >
                    {{ referencesError }}
                </p>
                <p
                    v-else-if="!references || references.principalIds.length === 0"
                    data-testid="agent-template-references-empty"
                    class="rounded border border-dashed p-2 text-sm text-muted-foreground"
                >
                    {{ t("agentTemplates.referencesEmpty") }}
                </p>
                <ul v-else class="space-y-1" data-testid="agent-template-references-list">
                    <li
                        v-for="principalId in references.principalIds"
                        :key="principalId"
                        :data-testid="`agent-template-reference-${principalId}`"
                        class="rounded border px-2 py-1 font-mono text-xs break-all"
                    >
                        {{ principalId }}
                    </li>
                </ul>
            </div>

            <div v-if="editable && selectedTemplate" class="space-y-2 border-t pt-3">
                <div class="flex flex-wrap gap-2">
                    <button
                        type="button"
                        class="rounded border px-2 py-1 text-xs"
                        :data-testid="`agent-template-edit-${selectedTemplate.id}`"
                        :disabled="busy"
                        @click="startEdit(selectedTemplate)"
                    >
                        {{ t("settings.agentTemplateEdit") }}
                    </button>
                    <button
                        type="button"
                        class="rounded border px-2 py-1 text-xs"
                        :data-testid="`agent-template-bump-${selectedTemplate.id}`"
                        :disabled="busy"
                        @click="confirmBumpVersion(selectedTemplate)"
                    >
                        {{
                            pendingBumpId === selectedTemplate.id
                                ? t("agentTemplates.confirmAction")
                                : t("settings.apiRequest.revisions")
                        }}
                    </button>
                    <button
                        v-if="canArchive(selectedTemplate)"
                        type="button"
                        class="rounded border px-2 py-1 text-xs"
                        :class="pendingDeleteId === selectedTemplate.id ? 'text-destructive' : ''"
                        :data-testid="`agent-template-archive-${selectedTemplate.id}`"
                        :disabled="busy"
                        @click="confirmArchive(selectedTemplate)"
                    >
                        {{
                            pendingDeleteId === selectedTemplate.id
                                ? t("settings.agentTemplateConfirmDelete")
                                : t("agentTemplates.versionArchived")
                        }}
                    </button>
                </div>

                <form
                    v-if="editing"
                    class="space-y-2 rounded border p-2"
                    data-testid="agent-template-edit-form"
                    @submit.prevent="saveEdit"
                >
                    <p class="text-xs font-medium">{{ t("settings.agentTemplateEdit") }}</p>
                    <label class="block space-y-1 text-xs">
                        <span>{{ t("settings.agentTemplateDescription") }}</span>
                        <input
                            v-model="editDescription"
                            maxlength="500"
                            :aria-label="t('settings.agentTemplateDescription')"
                            data-testid="agent-template-edit-description"
                            class="w-full rounded border bg-background px-2 py-1 text-sm"
                            :disabled="busy"
                        />
                    </label>
                    <label class="block space-y-1 text-xs">
                        <span>{{ t("settings.agentTemplatePrompt") }}</span>
                        <textarea
                            v-model="editSystemPrompt"
                            required
                            rows="5"
                            :aria-label="t('settings.agentTemplatePrompt')"
                            data-testid="agent-template-edit-prompt"
                            class="w-full rounded border bg-background px-2 py-1 text-sm"
                            :disabled="busy"
                        />
                    </label>
                    <label class="block space-y-1 text-xs">
                        <span>{{ t("settings.agentTemplateToolMode") }}</span>
                        <Select v-model="editToolMode">
                            <SelectTrigger
                                :aria-label="t('settings.agentTemplateToolMode')"
                                data-testid="agent-template-edit-tool-mode"
                                class="w-full rounded border bg-background px-2 py-1 text-sm"
                                :disabled="busy"
                            >
                                <SelectValue />
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem value="none">
                                    {{ t("settings.agentTemplateToolModeNone") }}
                                </SelectItem>
                                <SelectItem value="workspace">
                                    {{ t("settings.agentTemplateToolModeWorkspace") }}
                                </SelectItem>
                            </SelectContent>
                        </Select>
                    </label>
                    <div class="flex flex-wrap gap-2">
                        <button
                            type="submit"
                            class="rounded bg-primary px-3 py-1.5 text-xs text-primary-foreground disabled:opacity-50"
                            :disabled="busy"
                            data-testid="agent-template-edit-save"
                        >
                            {{ busy ? t("common.saving") : t("common.save") }}
                        </button>
                        <button
                            type="button"
                            class="rounded border px-3 py-1.5 text-xs"
                            :disabled="busy"
                            data-testid="agent-template-edit-cancel"
                            @click="editing = false"
                        >
                            {{ t("common.cancel") }}
                        </button>
                    </div>
                </form>
            </div>

            <p
                v-if="saveError"
                role="alert"
                data-testid="agent-template-save-error"
                class="text-sm text-destructive"
            >
                {{ saveError }}
            </p>
            <p
                v-if="saveStatus"
                role="status"
                data-testid="agent-template-save-status"
                class="text-sm text-emerald-700 dark:text-emerald-300"
            >
                {{ saveStatus }}
            </p>
        </section>
    </SettingsSectionCard>
</template>
