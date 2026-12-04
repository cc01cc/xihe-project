<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { logger } from "../../lib/logger";
import { api } from "../../composables/api";
import CredentialRoleBlock from "./credentials/CredentialRoleBlock.vue";
import SettingsSectionCard from "./SettingsSectionCard.vue";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";
import { LayoutTemplate } from "@lucide/vue";
import { Empty, EmptyDescription, EmptyHeader, EmptyMedia } from "../ui/empty";

type Permission = { actionClass: string; resource?: string };
type Preset = { id: string; name: string; permissions: Permission[] };
type Template = {
    id: string;
    name: string;
    description: string;
    systemPrompt: string;
    toolMode: "none" | "workspace";
    provider?: string;
    model?: string;
    presetId?: string;
};

const props = defineProps<{
    entries: Record<string, string>;
    saving?: boolean;
    readonly?: boolean;
}>();

const emit = defineEmits<{
    save: [body: Record<string, string>];
    /** task-26：接进设置页离开守卫的**同一套**域级 dirty 通道（父组件聚合表），不是第二套信号。 */
    dirty: [dirty: boolean];
}>();

const { t } = useI18n();
const actions = ["read", "write", "delete", "exec", "network", "credential", "credential_use"],
    presets = ref<Preset[]>([]);
const templates = ref<Template[]>([]),
    selectedTemplateId = ref(""),
    presetName = ref("");
const presetPermissions = ref<Permission[]>([]),
    editingPresetId = ref(""),
    name = ref(""),
    description = ref("");
const systemPrompt = ref(""),
    toolMode = ref<"none" | "workspace">("none"),
    provider = ref(""),
    model = ref("");
const presetId = ref(""),
    error = ref(""),
    malformedConfig = ref(false),
    success = ref(""),
    pendingDeleteId = ref(""),
    pendingPresetDeleteId = ref("");
const ceilingUncovered = ref<string[]>([]),
    ceilingChecking = ref(false);
const pendingPayload = ref<Record<string, string> | null>(null),
    pendingSuccess = ref("");
const pendingKind = ref<
    "template-save" | "template-delete" | "preset-save" | "preset-delete" | null
>(null);

watch(
    () => props.entries,
    (entries) => {
        malformedConfig.value = false;
        presets.value = parseArray<Preset>(entries.presets, isPreset);
        templates.value = parseArray<Template>(entries.templates, isTemplate);
        if (
            pendingPayload.value &&
            entries.presets === pendingPayload.value.presets &&
            entries.templates === pendingPayload.value.templates
        ) {
            success.value = pendingSuccess.value;
            pendingPayload.value = null;
            if (pendingKind.value === "template-save") resetTemplateForm();
            if (pendingKind.value === "template-delete") pendingDeleteId.value = "";
            if (pendingKind.value === "preset-save") {
                editingPresetId.value = "";
                presetName.value = "";
                presetPermissions.value = [];
                ceilingUncovered.value = [];
            }
            pendingKind.value = null;
        }
    },
    { immediate: true, deep: true },
);

watch(
    () => props.saving,
    (saving, wasSaving) => {
        if (wasSaving && !saving && pendingPayload.value) {
            error.value = t("settings.agentTemplateSaveFailed");
            pendingPayload.value = null;
            pendingKind.value = null;
        }
    },
);

const editing = computed(() => !!selectedTemplateId.value);

/**
 * task-1022：枚举人话化。
 *
 * 卡片主显示不再直接渲染 wire 值（`none` / `workspace`）；原始值只保留在「技术详情」里，
 * 供排障与复制。i18n 词表见 `settings.agentTemplateToolMode*`。
 */
function toolModeLabel(mode: Template["toolMode"]): string {
    return mode === "workspace"
        ? t("settings.agentTemplateToolModeWorkspace")
        : t("settings.agentTemplateToolModeNone");
}

/** task-1022：角色名进主显示，UUID 进技术详情；查不到预设时给「不使用预设」而不是空白。 */
function presetLabel(template: Template): string {
    if (!template.presetId) return t("settings.agentTemplateNoRole");
    return (
        presets.value.find((preset) => preset.id === template.presetId)?.name ??
        t("settings.agentTemplateNoRole")
    );
}

function isRecord(value: unknown): value is Record<string, unknown> {
    return typeof value === "object" && value !== null && !Array.isArray(value);
}

function isPreset(value: unknown): value is Preset {
    return (
        isRecord(value) &&
        typeof value.id === "string" &&
        typeof value.name === "string" &&
        Array.isArray(value.permissions) &&
        value.permissions.every(
            (permission) =>
                isRecord(permission) &&
                typeof permission.actionClass === "string" &&
                (permission.resource === undefined || typeof permission.resource === "string"),
        )
    );
}

function isTemplate(value: unknown): value is Template {
    return (
        isRecord(value) &&
        typeof value.id === "string" &&
        typeof value.name === "string" &&
        typeof value.description === "string" &&
        typeof value.systemPrompt === "string" &&
        (value.toolMode === "none" || value.toolMode === "workspace") &&
        (value.provider === undefined || typeof value.provider === "string") &&
        (value.model === undefined || typeof value.model === "string") &&
        (value.presetId === undefined || typeof value.presetId === "string")
    );
}

function parseArray<T>(value: string | undefined, isItem: (item: unknown) => item is T): T[] {
    if (!value) return [];
    try {
        const parsed: unknown = JSON.parse(value);
        if (!Array.isArray(parsed) || !parsed.every(isItem)) malformedConfig.value = true;
        return Array.isArray(parsed) && parsed.every(isItem) ? parsed : [];
    } catch (cause) {
        malformedConfig.value = true;
        logger.warn("Invalid stored Agent template JSON", cause);
        return [];
    }
}

/** 角色权限的稳定文本：按 actionClass+resource 排序后再比，避免「同一个集合、顺序不同」被当成改动。 */
function permissionsText(list: Permission[]): string {
    return JSON.stringify(
        [...list]
            .map((item) => `${item.actionClass}\u0000${item.resource ?? ""}`)
            .sort((a, b) => a.localeCompare(b)),
    );
}
/** 模板表单相对**已存模板**的差异；新建态(`selectedTemplateId` 为空)基准全为空。 */
function templateFormDirty(): boolean {
    const base = templates.value.find((item) => item.id === selectedTemplateId.value);
    return (
        name.value.trim() !== (base?.name ?? "").trim() ||
        description.value.trim() !== (base?.description ?? "").trim() ||
        systemPrompt.value !== (base?.systemPrompt ?? "") ||
        toolMode.value !== (base?.toolMode ?? "none") ||
        provider.value !== (base?.provider ?? "") ||
        model.value !== (base?.model ?? "") ||
        presetId.value !== (base?.presetId ?? "")
    );
}
/** 预设表单相对**已存预设**的差异；新建预设态基准 = 空名 + 空权限。 */
function presetFormDirty(): boolean {
    const base = presets.value.find((item) => item.id === editingPresetId.value);
    return (
        presetName.value.trim() !== (base?.name ?? "").trim() ||
        permissionsText(presetPermissions.value) !== permissionsText(base?.permissions ?? [])
    );
}
/**
 * task-26：本域草稿是否有未保存编辑（模板表单 **或** 预设表单）。
 *
 * <p>基准取自 `props.entries` 解析出来的 `templates`/`presets`（:68-93 的 watch 同步），
 * 而保存成功后父层回填 entries 会让两侧自然相等 ⇒ 不需要在保存回调里手动清标志
 * （手动清会在保存失败时把未保存改动误报成已保存）。</p>
 */
const draftDirty = computed(() => templateFormDirty() || presetFormDirty());
watch(draftDirty, (dirty) => emit("dirty", dirty), { immediate: true });
// 卸载归零，理由同 ConfigDomainPanel.vue:188-192。
onBeforeUnmount(() => emit("dirty", false));

function persist(nextPresets: Preset[], nextTemplates: Template[], message: string) {
    if (malformedConfig.value || pendingPayload.value) return;
    error.value = "";
    success.value = "";
    pendingPayload.value = {
        presets: JSON.stringify(nextPresets),
        templates: JSON.stringify(nextTemplates),
    };
    pendingSuccess.value = message;
    emit("save", pendingPayload.value);
}

function resetTemplateForm() {
    selectedTemplateId.value = "";
    name.value = "";
    description.value = "";
    systemPrompt.value = "";
    toolMode.value = "none";
    provider.value = "";
    model.value = "";
    presetId.value = "";
    pendingDeleteId.value = "";
}

function editTemplate(template: Template) {
    selectedTemplateId.value = template.id;
    name.value = template.name;
    description.value = template.description ?? "";
    systemPrompt.value = template.systemPrompt ?? "";
    toolMode.value = template.toolMode;
    provider.value = template.provider ?? "";
    model.value = template.model ?? "";
    presetId.value = template.presetId ?? "";
}

function saveTemplate() {
    if (props.saving || pendingPayload.value) return;
    if (!name.value.trim() || !systemPrompt.value.trim()) {
        error.value = t("settings.agentTemplateRequired");
        return;
    }
    const id = selectedTemplateId.value || crypto.randomUUID();
    const template: Template = {
        id,
        name: name.value.trim(),
        description: description.value.trim(),
        systemPrompt: systemPrompt.value,
        toolMode: toolMode.value,
        ...(provider.value.trim() ? { provider: provider.value.trim() } : {}),
        ...(model.value.trim() ? { model: model.value.trim() } : {}),
        ...(presetId.value ? { presetId: presetId.value } : {}),
    };
    const next = templates.value.some((item) => item.id === id)
        ? templates.value.map((item) => (item.id === id ? template : item))
        : [...templates.value, template];
    pendingKind.value = "template-save";
    persist(presets.value, next, t("settings.agentTemplateSaved"));
}

function deleteTemplate(template: Template) {
    if (props.saving || pendingPayload.value) return;
    if (pendingDeleteId.value !== template.id) {
        pendingDeleteId.value = template.id;
        pendingPresetDeleteId.value = "";
        return;
    }
    const next = templates.value.filter((item) => item.id !== template.id);
    pendingKind.value = "template-delete";
    persist(presets.value, next, t("settings.agentTemplateDeleted"));
}

async function savePreset() {
    if (props.saving || pendingPayload.value || ceilingChecking.value) return;
    if (!presetName.value.trim()) {
        error.value = t("settings.agentRoleRequired");
        return;
    }
    error.value = "";
    ceilingUncovered.value = [];
    const permissions = presetPermissions.value.map((permission) => ({
        actionClass: permission.actionClass,
        resource: permission.resource?.trim() || "*",
    }));
    const hasCredentialAtoms = permissions.some(
        (permission) =>
            permission.actionClass === "credential_use" &&
            permission.resource.startsWith("credential:"),
    );
    if (hasCredentialAtoms) {
        ceilingChecking.value = true;
        try {
            const result = await api.precheckCredentialAtoms(permissions);
            const uncoveredCredentialAtoms = result.uncovered.filter((atom) =>
                atom.includes("credential"),
            );
            if (uncoveredCredentialAtoms.length > 0) {
                ceilingUncovered.value = uncoveredCredentialAtoms;
                return;
            }
        } catch (cause) {
            error.value = t("credentials.roleCeilingCheckFailed");
            logger.warn("Credential ceiling precheck failed", cause);
            return;
        } finally {
            ceilingChecking.value = false;
        }
    }
    const id = editingPresetId.value || crypto.randomUUID();
    const preset: Preset = {
        id,
        name: presetName.value.trim(),
        permissions,
    };
    const next = presets.value.some((item) => item.id === id)
        ? presets.value.map((item) => (item.id === id ? preset : item))
        : [...presets.value, preset];
    pendingKind.value = "preset-save";
    persist(next, templates.value, t("settings.agentRoleSaved"));
}

function addCredentialAtoms(atoms: Array<{ actionClass: string; resource: string }>) {
    for (const atom of atoms) {
        if (
            !presetPermissions.value.some(
                (permission) =>
                    permission.actionClass === atom.actionClass &&
                    permission.resource === atom.resource,
            )
        ) {
            presetPermissions.value.push({ ...atom });
        }
    }
}

function removeCredentialAtom(resource: string) {
    presetPermissions.value = presetPermissions.value.filter(
        (permission) =>
            !(permission.actionClass === "credential_use" && permission.resource === resource),
    );
}

function editPreset(preset: Preset) {
    editingPresetId.value = preset.id;
    presetName.value = preset.name;
    presetPermissions.value = preset.permissions.map((permission) => ({ ...permission }));
    ceilingUncovered.value = [];
}

/**
 * task-109 站点 2：预设删除原先**首击即持久化**（无任何确认），而红色已经画在入口上。
 * 按 DEV-011:155「这个元素如果消失，用户会误操作吗？」—— 会（预设连同其权限配置一起消失），
 * 属 L4；:153 又要求红只在确认时出现。故补成两段式（与模板删除同形态），红改由
 * pendingPresetDeleteId 条件驱动 —— **先有确认面，颜色才有落点**。
 */
function deletePreset(preset: Preset) {
    if (props.saving || pendingPayload.value) return;
    if (templates.value.some((template) => template.presetId === preset.id)) return;
    if (pendingPresetDeleteId.value !== preset.id) {
        pendingPresetDeleteId.value = preset.id;
        pendingDeleteId.value = "";
        return;
    }
    const next = presets.value.filter((item) => item.id !== preset.id);
    pendingKind.value = "preset-delete";
    pendingPresetDeleteId.value = "";
    persist(next, templates.value, t("settings.agentRoleDeleted"));
}

function cancelPresetEdit() {
    editingPresetId.value = "";
    presetName.value = "";
    presetPermissions.value = [];
    ceilingUncovered.value = [];
}
</script>

<template>
    <SettingsSectionCard
        data-testid="agent-config-panel"
        :title="t('settings.agentTemplatesHeading')"
        :description="t('settings.agentTemplateSnapshotNote')"
        :heading-level="3"
        body-class="space-y-4"
    >
        <p v-if="malformedConfig" role="alert" class="text-sm text-destructive">
            {{ t("settings.agentTemplateConfigInvalid") }}
        </p>
        <form
            v-if="!readonly"
            class="space-y-3 rounded-md border p-3"
            data-testid="agent-template-form"
            @submit.prevent="saveTemplate"
        >
            <h4 class="text-sm font-medium">
                {{ editing ? t("settings.agentTemplateEdit") : t("settings.agentTemplateCreate") }}
            </h4>
            <label class="block space-y-1 text-sm">
                <span>{{ t("settings.agentTemplateName") }}</span>
                <input
                    v-model="name"
                    required
                    maxlength="120"
                    :aria-label="t('settings.agentTemplateName')"
                    data-testid="agent-template-name"
                    class="w-full rounded-md border bg-background px-3 py-2"
                />
            </label>
            <label class="block space-y-1 text-sm">
                <span>{{ t("settings.agentTemplateDescription") }}</span>
                <input
                    v-model="description"
                    maxlength="500"
                    :aria-label="t('settings.agentTemplateDescription')"
                    data-testid="agent-template-description"
                    class="w-full rounded-md border bg-background px-3 py-2"
                />
            </label>
            <label class="block space-y-1 text-sm">
                <span>{{ t("settings.agentTemplatePrompt") }}</span>
                <textarea
                    v-model="systemPrompt"
                    required
                    rows="5"
                    :aria-label="t('settings.agentTemplatePrompt')"
                    data-testid="agent-template-prompt"
                    class="w-full rounded-md border bg-background px-3 py-2"
                />
            </label>
            <div class="grid gap-3 sm:grid-cols-2">
                <label class="block space-y-1 text-sm">
                    <span>{{ t("settings.agentTemplateToolMode") }}</span>
                    <Select
                        :model-value="toolMode"
                        @update:model-value="
                            (value) => (toolMode = String(value) as 'none' | 'workspace')
                        "
                    >
                        <SelectTrigger
                            :aria-label="t('settings.agentTemplateToolMode')"
                            data-testid="agent-template-tool-mode"
                            class="w-full rounded-md border bg-background px-3 py-2"
                        >
                            <SelectValue />
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem value="none">{{
                                t("settings.agentTemplateToolModeNone")
                            }}</SelectItem>
                            <SelectItem value="workspace">{{
                                t("settings.agentTemplateToolModeWorkspace")
                            }}</SelectItem>
                        </SelectContent>
                    </Select>
                </label>
                <label class="block space-y-1 text-sm">
                    <span>{{ t("settings.agentTemplateRole") }}</span>
                    <Select
                        :model-value="presetId || '__none__'"
                        @update:model-value="
                            (value) => (presetId = value === '__none__' ? '' : String(value ?? ''))
                        "
                    >
                        <SelectTrigger
                            :aria-label="t('settings.agentTemplateRole')"
                            data-testid="agent-template-role"
                            class="w-full rounded-md border bg-background px-3 py-2"
                        >
                            <SelectValue>{{
                                presetId
                                    ? (presets.find((preset) => preset.id === presetId)?.name ??
                                      presetId)
                                    : t("settings.agentTemplateNoRole")
                            }}</SelectValue>
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem value="__none__">{{
                                t("settings.agentTemplateNoRole")
                            }}</SelectItem>
                            <SelectItem
                                v-for="preset in presets"
                                :key="preset.id"
                                :value="preset.id"
                            >
                                {{ preset.name }}
                            </SelectItem>
                        </SelectContent>
                    </Select>
                </label>
                <label class="block space-y-1 text-sm">
                    <span>{{ t("settings.agentTemplateProvider") }}</span>
                    <input
                        v-model="provider"
                        :aria-label="t('settings.agentTemplateProvider')"
                        data-testid="agent-template-provider"
                        class="w-full rounded-md border bg-background px-3 py-2"
                    />
                </label>
                <label class="block space-y-1 text-sm">
                    <span>{{ t("settings.agentTemplateModel") }}</span>
                    <input
                        v-model="model"
                        :aria-label="t('settings.agentTemplateModel')"
                        data-testid="agent-template-model"
                        class="w-full rounded-md border bg-background px-3 py-2"
                    />
                </label>
            </div>
            <div class="flex flex-wrap gap-2">
                <button
                    type="submit"
                    data-testid="agent-template-save"
                    :disabled="saving || malformedConfig"
                    class="rounded-md bg-primary px-3 py-2 text-sm text-primary-foreground disabled:opacity-50"
                >
                    {{ saving ? t("common.saving") : t("common.save") }}
                </button>
                <button
                    v-if="editing"
                    type="button"
                    data-testid="agent-template-cancel-edit"
                    class="rounded-md border px-3 py-2 text-sm"
                    @click="resetTemplateForm"
                >
                    {{ t("common.cancel") }}
                </button>
            </div>
        </form>

        <div class="space-y-2" :aria-label="t('common.agentTemplates')">
            <article
                v-for="template in templates"
                :key="template.id"
                class="flex flex-wrap items-start justify-between gap-3 rounded-md border p-3"
                :data-testid="`agent-template-${template.id}`"
            >
                <div class="min-w-0">
                    <h4 class="truncate text-sm font-medium">{{ template.name }}</h4>
                    <p class="mt-1 text-xs text-muted-foreground">
                        {{ presetLabel(template) }}
                        · {{ toolModeLabel(template.toolMode) }} ·
                        {{ template.provider || t("settings.notSet") }} /
                        {{ template.model || t("settings.notSet") }}
                    </p>
                    <!--
                        task-1022：UUID / wire 枚举收进「技术详情」折叠（默认收起）。
                        主显示只留用户能读懂的字段；技术标识仍然可见、可复制，只是不占首屏。
                    -->
                    <details class="mt-1" :data-testid="`agent-template-tech-${template.id}`">
                        <summary class="cursor-pointer text-xs text-muted-foreground">
                            {{ t("settings.agentTemplateTechDetails") }}
                        </summary>
                        <dl class="mt-1 space-y-0.5 text-xs text-muted-foreground">
                            <div class="flex min-w-0 gap-2">
                                <dt class="shrink-0">
                                    {{ t("settings.agentTemplateTechId") }}
                                </dt>
                                <dd class="min-w-0 break-all font-mono">{{ template.id }}</dd>
                            </div>
                            <div class="flex min-w-0 gap-2">
                                <dt class="shrink-0">
                                    {{ t("settings.agentTemplateTechPreset") }}
                                </dt>
                                <dd class="min-w-0 break-all">
                                    {{ presetLabel(template) }}
                                </dd>
                            </div>
                            <div class="flex min-w-0 gap-2">
                                <dt class="shrink-0">
                                    {{ t("settings.agentTemplateToolModeRaw") }}
                                </dt>
                                <dd class="min-w-0 font-mono">{{ template.toolMode }}</dd>
                            </div>
                        </dl>
                    </details>
                </div>
                <div v-if="!readonly" class="flex gap-2">
                    <button
                        type="button"
                        class="text-xs underline"
                        :data-testid="`agent-template-edit-${template.id}`"
                        @click="editTemplate(template)"
                    >
                        {{ t("settings.agentTemplateEdit") }}
                    </button>
                    <button
                        type="button"
                        class="text-xs underline disabled:opacity-40"
                        :class="
                            pendingDeleteId === template.id
                                ? 'text-destructive'
                                : 'text-muted-foreground hover:text-foreground'
                        "
                        :disabled="malformedConfig || saving"
                        :data-testid="`agent-template-delete-${template.id}`"
                        @click="deleteTemplate(template)"
                    >
                        {{
                            pendingDeleteId === template.id
                                ? t("settings.agentTemplateConfirmDelete")
                                : t("common.delete")
                        }}
                    </button>
                </div>
            </article>
            <Empty
                v-if="templates.length === 0"
                data-testid="agent-config-empty"
                class="border border-dashed p-3"
            >
                <!-- 原文案与「下方新建表单即出口」的结构不变：只换渲染件。 -->
                <EmptyHeader class="gap-1">
                    <EmptyMedia variant="icon">
                        <LayoutTemplate class="size-4" aria-hidden="true" />
                    </EmptyMedia>
                    <EmptyDescription>{{ t("settings.agentTemplateEmpty") }}</EmptyDescription>
                </EmptyHeader>
            </Empty>
        </div>

        <form
            v-if="!readonly"
            class="space-y-2 rounded-md border p-3"
            data-testid="agent-role-form"
            @submit.prevent="savePreset"
        >
            <h4 class="text-sm font-medium">
                {{ editingPresetId ? t("settings.agentRoleEdit") : t("settings.agentRoleCreate") }}
            </h4>
            <input
                v-model="presetName"
                required
                maxlength="120"
                :aria-label="t('settings.agentRoleName')"
                data-testid="agent-role-name"
                class="w-full rounded-md border bg-background px-3 py-2 text-sm"
            />
            <div class="space-y-2">
                <div
                    v-for="(permission, index) in presetPermissions"
                    :key="index"
                    class="grid grid-cols-[1fr_1fr_auto] gap-2"
                >
                    <Select v-model="permission.actionClass">
                        <SelectTrigger
                            :data-testid="`agent-role-action-${index}`"
                            :aria-label="`${t('settings.agentRolePermission')} ${index + 1}`"
                            class="min-w-0 rounded-md border bg-background px-2 py-1 text-xs"
                        >
                            <SelectValue />
                        </SelectTrigger>
                        <SelectContent>
                            <SelectItem v-for="action in actions" :key="action" :value="action">
                                {{ action }}
                            </SelectItem>
                        </SelectContent>
                    </Select>
                    <input
                        v-model="permission.resource"
                        :aria-label="`${t('settings.agentRoleResource')} ${index + 1}`"
                        :data-testid="`agent-role-resource-${index}`"
                        class="min-w-0 rounded-md border bg-background px-2 py-1 text-xs"
                    />
                    <button
                        type="button"
                        :aria-label="t('common.delete')"
                        class="text-xs text-muted-foreground underline hover:text-foreground"
                        @click="presetPermissions.splice(index, 1)"
                    >
                        {{ t("common.delete") }}
                    </button>
                </div>
                <button
                    type="button"
                    data-testid="agent-role-add-permission"
                    class="rounded-md border px-2 py-1 text-xs"
                    @click="presetPermissions.push({ actionClass: 'read', resource: '*' })"
                >
                    {{ t("settings.agentRoleAddPermission") }}
                </button>
            </div>
            <CredentialRoleBlock
                :permissions="presetPermissions"
                @add="addCredentialAtoms"
                @remove="removeCredentialAtom"
            />
            <div
                v-if="ceilingUncovered.length > 0"
                data-testid="agent-role-ceiling-warning"
                class="rounded-md border border-destructive/30 bg-background p-2 text-xs text-destructive"
            >
                <p>{{ t("credentials.roleCeilingBlocked") }}</p>
                <ul class="mt-1 list-disc pl-4">
                    <li v-for="atom in ceilingUncovered" :key="atom">{{ atom }}</li>
                </ul>
            </div>
            <button
                type="submit"
                data-testid="agent-role-save"
                :disabled="saving || malformedConfig || ceilingChecking"
                class="rounded-md border px-3 py-2 text-sm disabled:opacity-50"
            >
                {{ ceilingChecking ? t("credentials.roleCeilingChecking") : t("common.save") }}
            </button>
            <button
                v-if="editingPresetId"
                type="button"
                data-testid="agent-role-cancel-edit"
                class="ml-2 text-sm underline"
                @click="cancelPresetEdit"
            >
                {{ t("common.cancel") }}
            </button>
        </form>

        <ul class="space-y-1 text-xs">
            <li
                v-for="preset in presets"
                :key="preset.id"
                class="flex items-center justify-between gap-2"
                :data-testid="`agent-role-${preset.id}`"
            >
                <span
                    >{{ preset.name }} ·
                    {{
                        preset.permissions
                            .map((item) => `${item.actionClass}:${item.resource ?? "*"}`)
                            .join(", ") || t("settings.agentRoleNoPermissions")
                    }}</span
                >
                <span v-if="!readonly" class="flex gap-2">
                    <button
                        type="button"
                        class="underline disabled:opacity-40"
                        :disabled="saving || !!pendingPayload"
                        :data-testid="`agent-role-edit-${preset.id}`"
                        @click="editPreset(preset)"
                    >
                        {{ t("settings.agentTemplateEdit") }}
                    </button>
                    <!-- 站点 2：入口中性；pendingPresetDeleteId 那一态才是红的确认步。 -->
                    <button
                        type="button"
                        class="underline disabled:opacity-40"
                        :class="
                            pendingPresetDeleteId === preset.id
                                ? 'text-destructive'
                                : 'text-muted-foreground hover:text-foreground'
                        "
                        :disabled="
                            malformedConfig ||
                            saving ||
                            templates.some((template) => template.presetId === preset.id)
                        "
                        :data-testid="`agent-role-delete-${preset.id}`"
                        @click="deletePreset(preset)"
                    >
                        {{
                            pendingPresetDeleteId === preset.id
                                ? t("settings.agentTemplateConfirmDelete")
                                : t("common.delete")
                        }}
                    </button>
                </span>
            </li>
        </ul>

        <p v-if="error" role="alert" class="text-sm text-destructive">{{ error }}</p>
        <p
            v-if="success"
            role="status"
            data-testid="agent-template-save-status"
            class="text-sm text-emerald-700 dark:text-emerald-300"
        >
            {{ success }}
        </p>
    </SettingsSectionCard>
</template>
