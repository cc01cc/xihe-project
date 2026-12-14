<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { api, ApiError, type AgentTemplateSummary, request } from "../../composables/api";
import { presentCauseError } from "../../lib/errorMessages";
import { validateField } from "../../lib/formValidation";
import { logger } from "../../lib/logger";
import { parseAgentTemplateLayerPayload } from "../../services/apiPayloadValidation";
import { LayoutTemplate } from "@lucide/vue";
import SettingsSectionCard from "./SettingsSectionCard.vue";
import AgentTemplateDetailDrawer from "./AgentTemplateDetailDrawer.vue";
import { Empty, EmptyDescription, EmptyHeader, EmptyMedia } from "../ui/empty";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";

type TemplateLayer = "instance" | "user" | "workspace-default" | "workspace";
type TemplateRow = Omit<AgentTemplateSummary, "toolMode"> & {
    toolMode?: "none" | "workspace";
    scope?: string;
    scopeId?: string | null;
    template_kind?: string;
    provider?: string;
    model?: string;
};
/** what the settings panel may write through the Agent-template table, not a second schema. */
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

const t = useT();
const runtimeT = useRuntimeT();
const templates = ref<TemplateRow[]>([]);
const listState = ref<LoadState>("loading");
const listError = ref("");
const selectedId = ref("");
const detailId = ref("");
const detailOpen = ref(false);
const editing = ref(false);
const editDescription = ref("");
const editSystemPrompt = ref("");
const editToolMode = ref<"none" | "workspace">("none");
/**
 * 编辑表单的提交门控：三个字段走共享校验器。
 * `systemPrompt` 借 `principal.systemPrompt` 的判据 —— 全表里只有它表达「系统提示词」这件事，
 * 且上界与 CP 一致（65536）；通用族的 long 档只有 2000，会把正常长度的提示词误判成超长。
 */
const editTried = ref(false);
const editDescriptionValidation = computed(() =>
    validateField("text.optional.long", editDescription.value, { touched: editTried.value }),
);
const editSystemPromptValidation = computed(() =>
    validateField("principal.systemPrompt", editSystemPrompt.value, { touched: editTried.value }),
);
const editToolModeValidation = computed(() =>
    validateField("select.required", editToolMode.value, { touched: editTried.value }),
);
const editSubmitDisabled = computed(
    () =>
        !editDescriptionValidation.value.valid ||
        !editSystemPromptValidation.value.valid ||
        !editToolModeValidation.value.valid,
);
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
    const presentation = presentCauseError(runtimeT, cause, fallback);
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
        const response = parseAgentTemplateLayerPayload(
            await api.getAgentTemplates(
                props.layer,
                props.layer === "workspace" && props.workspaceId ? props.workspaceId : undefined,
            ),
        );
        templates.value = response.templates;
        listState.value = "ready";
        if (selectedId.value && !templates.value.some((row) => row.id === selectedId.value)) {
            closeManagement();
        }
        if (detailId.value && !templates.value.some((row) => row.id === detailId.value)) {
            setDetailOpen(false);
        }
    } catch (cause) {
        logger.warn("Load Agent templates failed", cause);
        templates.value = [];
        listState.value = "failed";
        listError.value = errorCopy(cause, t("agentTemplates.templatesLoadFailed"));
    }
}

function resetManagement(): void {
    selectedId.value = "";
    editing.value = false;
    saveError.value = "";
    saveStatus.value = "";
    pendingDeleteId.value = "";
    pendingBumpId.value = "";
}

function openDetail(template: TemplateRow): void {
    resetManagement();
    detailId.value = template.id;
    detailOpen.value = true;
}

function setDetailOpen(value: boolean): void {
    detailOpen.value = value;
    if (!value) detailId.value = "";
}

function closeManagement(): void {
    resetManagement();
}

function openManage(template: TemplateRow): void {
    setDetailOpen(false);
    selectedId.value = template.id;
    startEdit(template);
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
    editTried.value = true;
    if (!selectedId.value || busy.value) return;
    if (!editSystemPrompt.value.trim()) {
        saveError.value = t("settings.agentTemplateRequired");
        return;
    }
    // 既有「必填」文案先走；长度/控制字符等新判据由共享校验器兜住。
    if (editSubmitDisabled.value) return;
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
        await loadList();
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
        closeManagement();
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
        closeManagement();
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
        closeManagement();
        setDetailOpen(false);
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
                            {{ t("settings.revisionsLabel") }}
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
                            <div class="flex justify-end gap-1">
                                <button
                                    type="button"
                                    class="rounded border px-2 py-1 text-xs"
                                    :data-testid="`agent-template-open-${template.id}`"
                                    @click="openDetail(template)"
                                >
                                    {{ t("agentTemplates.detailTitle") }}
                                </button>
                                <button
                                    v-if="editable"
                                    type="button"
                                    class="rounded border px-2 py-1 text-xs"
                                    :data-testid="`agent-template-manage-${template.id}`"
                                    @click="openManage(template)"
                                >
                                    {{ t("settings.agentTemplateEdit") }}
                                </button>
                            </div>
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

        <AgentTemplateDetailDrawer
            :open="detailOpen"
            :template-id="detailId || null"
            :layer="layer"
            :workspace-id="workspaceId"
            :readonly="readonly"
            @update:open="setDetailOpen"
            @created="loadList()"
        />

        <section
            v-if="editable && selectedTemplate"
            data-testid="agent-template-manage"
            class="space-y-4 rounded-md border p-3"
        >
            <div class="flex flex-wrap items-center justify-between gap-2">
                <h4 class="text-sm font-medium">{{ t("settings.agentTemplateEdit") }}</h4>
                <button
                    type="button"
                    class="text-xs underline"
                    data-testid="agent-template-manage-close"
                    @click="closeManagement"
                >
                    {{ t("common.close") }}
                </button>
            </div>

            <div class="space-y-2">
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
                                : t("settings.revisionsLabel")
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
                            data-form-field="text.optional.long"
                            maxlength="500"
                            :aria-label="t('settings.agentTemplateDescription')"
                            data-testid="agent-template-edit-description"
                            class="w-full rounded border bg-background px-2 py-1 text-sm"
                            :disabled="busy"
                        />
                        <p
                            v-if="editDescriptionValidation.showError"
                            class="text-xs text-destructive"
                        >
                            {{ t(editDescriptionValidation.primaryIssue!.messageKey) }}
                        </p>
                    </label>
                    <label class="block space-y-1 text-xs">
                        <span>{{ t("settings.agentTemplatePrompt") }}</span>
                        <textarea
                            v-model="editSystemPrompt"
                            data-form-field="principal.systemPrompt"
                            required
                            rows="5"
                            :aria-label="t('settings.agentTemplatePrompt')"
                            data-testid="agent-template-edit-prompt"
                            class="w-full rounded border bg-background px-2 py-1 text-sm"
                            :disabled="busy"
                        />
                        <p
                            v-if="editSystemPromptValidation.showError"
                            class="text-xs text-destructive"
                        >
                            {{ t(editSystemPromptValidation.primaryIssue!.messageKey) }}
                        </p>
                    </label>
                    <label class="block space-y-1 text-xs">
                        <span>{{ t("settings.agentTemplateToolMode") }}</span>
                        <Select v-model="editToolMode" data-form-field="select.required">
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
                        <p v-if="editToolModeValidation.showError" class="text-xs text-destructive">
                            {{ t(editToolModeValidation.primaryIssue!.messageKey) }}
                        </p>
                    </label>
                    <div class="flex flex-wrap gap-2">
                        <button
                            type="submit"
                            class="rounded bg-primary px-3 py-1.5 text-xs text-primary-foreground disabled:opacity-50"
                            :disabled="busy || editSubmitDisabled"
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
