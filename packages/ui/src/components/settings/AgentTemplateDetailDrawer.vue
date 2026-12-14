<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { CircleAlert, GitCompare, History, Link2, Plus, RefreshCw } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import {
    api,
    ApiError,
    type AgentTemplateSummary,
    type AgentTemplateReferences,
    type AgentTemplateVersionSummary,
} from "../../composables/api";
import { formatDate } from "../../lib/dateFormat";
import { presentCauseError, type ErrorPresentation } from "../../lib/errorMessages";
import { validateField } from "../../lib/formValidation";
import { logger } from "../../lib/logger";
import { Badge } from "../ui/badge";
import { Button } from "../ui/button";
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from "../ui/dialog";

/**
 * read-only template detail drawer.
 *
 * <p>Three read faces already exist in CP and the UI client:
 * `GET /agent-templates/{id}`, `/{id}/versions`, `/{id}/references`. This drawer is the first
 * consumer; it deliberately does not route through the retired `agent-config` JSON panel.</p>
 *
 * <p>“Sync to Agent” is a diff surface, not a write surface. CP has no
 * template-to-principal apply route, so the drawer loads the target snapshot and shows the
 * field-by-field gap with no apply control. A fake sync request would be worse than a visible
 * gap: it would claim a contract that does not exist.</p>
 */
const props = withDefaults(
    defineProps<{
        open: boolean;
        templateId: string | null;
        /** Kept for the caller's layer context; the server resolves read scope itself. */
        layer?: "instance" | "user" | "workspace-default" | "workspace";
        workspaceId?: string | null;
        readonly?: boolean;
    }>(),
    {
        layer: "user",
        workspaceId: null,
        readonly: false,
    },
);

const emit = defineEmits<{
    "update:open": [value: boolean];
    created: [principalId: string];
}>();

const t = useT();
const runtimeT = useRuntimeT();
const K = "agentTemplates." as const;

type SectionState<T> =
    | { status: "loading" }
    | { status: "ready"; value: T }
    | { status: "empty"; value: T | null }
    | { status: "error"; error: ErrorPresentation; cause: unknown };

const hasExplicitForbidden = (cause: unknown): boolean =>
    cause instanceof ApiError && cause.problem.status === 403;

const isNotFound = (cause: unknown): boolean =>
    (cause instanceof ApiError && cause.problem.status === 404) ||
    (cause instanceof Error && cause.message.includes("AGENT_TEMPLATE_NOT_FOUND"));

function errorOf(cause: unknown, fallback: string): ErrorPresentation {
    return presentCauseError(runtimeT, cause, fallback);
}

const detail = ref<SectionState<AgentTemplateSummary>>({ status: "loading" });
const versions = ref<SectionState<AgentTemplateVersionSummary[]>>({ status: "loading" });
const references = ref<SectionState<AgentTemplateReferences>>({ status: "loading" });
const forbidden = computed(
    () => detail.value.status === "error" && hasExplicitForbidden(detail.value.cause),
);

const notFound = computed(
    () => detail.value.status === "error" && !forbidden.value && isNotFound(detail.value.cause),
);

const template = computed(() => (detail.value.status === "ready" ? detail.value.value : null));

const versionRows = computed(() =>
    versions.value.status === "ready"
        ? versions.value.value
        : versions.value.status === "empty"
          ? []
          : [],
);

const referenceIds = computed(() =>
    references.value.status === "ready" || references.value.status === "empty"
        ? (references.value.value?.principalIds ?? [])
        : [],
);

const referenceCount = computed(() =>
    references.value.status === "ready" || references.value.status === "empty"
        ? (references.value.value?.count ?? 0)
        : 0,
);

const templateAllowedTools = computed(() => {
    const value = (template.value as AgentTemplateViewExtras | null)?.allowedTools;
    return value === undefined ? [] : listOf(value);
});

const templateAllowedSkills = computed(() => {
    const value = (template.value as AgentTemplateViewExtras | null)?.allowedSkills;
    return value === undefined ? [] : listOf(value);
});

const templateModelIntent = computed(() => {
    const value = (template.value as AgentTemplateViewExtras | null)?.modelIntent;
    return recordOf(value);
});

interface AgentTemplateViewExtras extends AgentTemplateSummary {
    modelIntent?: unknown;
    allowedTools?: unknown;
    allowedSkills?: unknown;
    status?: string;
    createdFrom?: string | null;
    sourcePrincipalId?: string | null;
}

function recordOf(value: unknown): Record<string, unknown> | null {
    return typeof value === "object" && value !== null && !Array.isArray(value)
        ? (value as Record<string, unknown>)
        : null;
}

function listOf(value: unknown): string[] {
    if (typeof value === "string") return value ? [value] : [];
    if (!Array.isArray(value)) return [];
    return value
        .flatMap((entry) => {
            if (typeof entry === "string") return [entry];
            if (typeof entry === "object" && entry !== null) {
                const record = entry as Record<string, unknown>;
                if (typeof record.name === "string") return [record.name];
                if (typeof record.id === "string") return [record.id];
            }
            return [];
        })
        .filter(Boolean);
}

function textValue(value: unknown): string {
    return typeof value === "string" && value.length > 0 ? value : "—";
}

function statusTone(status: string | undefined): "outline" | "secondary" | "default" {
    return status === "active" ? "default" : "outline";
}

const scopeLabel = computed(() => {
    const scope = recordOf(template.value)?.scope;
    return typeof scope === "string" ? scope : "—";
});

const originLabel = computed(() =>
    textValue((template.value as AgentTemplateViewExtras | null)?.createdFrom),
);

const sourcePrincipal = computed(() => {
    const source = (template.value as AgentTemplateViewExtras | null)?.sourcePrincipalId;
    return textValue(source);
});

const presetLabel = computed(() => {
    const preset = (template.value as AgentTemplateViewExtras | null)?.presetId;
    return textValue(preset);
});

const categoryLabel = computed(() => {
    const category = (template.value as AgentTemplateViewExtras | null)?.category;
    const kind = (template.value as AgentTemplateViewExtras | null)?.templateKind;
    return [category, kind].filter((item): item is string => typeof item === "string" && !!item);
});

async function loadDetail() {
    const id = props.templateId?.trim();
    if (!id) {
        detail.value = { status: "empty", value: null };
        return;
    }
    detail.value = { status: "loading" };
    try {
        const value = await api.getAgentTemplate(id);
        detail.value = { status: "ready", value };
    } catch (cause) {
        logger.warn("Load agent template detail failed", cause);
        if (isNotFound(cause)) {
            detail.value = {
                status: "error",
                error: errorOf(cause, t(`${K}actionFailed`)),
                cause,
            };
            return;
        }
        detail.value = {
            status: "error",
            error: errorOf(cause, t(`${K}actionFailed`)),
            cause,
        };
    }
}

async function loadVersions() {
    const id = props.templateId?.trim();
    if (!id) {
        versions.value = { status: "empty", value: [] };
        return;
    }
    versions.value = { status: "loading" };
    try {
        const value = await api.getAgentTemplateVersions(id);
        versions.value =
            value.length > 0 ? { status: "ready", value } : { status: "empty", value: [] };
    } catch (cause) {
        logger.warn("Load agent template versions failed", cause);
        versions.value = {
            status: "error",
            error: errorOf(cause, t(`${K}versionsFailed`)),
            cause,
        };
    }
}

async function loadReferences() {
    const id = props.templateId?.trim();
    if (!id) {
        references.value = { status: "empty", value: null };
        return;
    }
    references.value = { status: "loading" };
    try {
        const value = await api.getAgentTemplateReferences(id);
        references.value =
            value.principalIds.length > 0 ? { status: "ready", value } : { status: "empty", value };
    } catch (cause) {
        logger.warn("Load agent template references failed", cause);
        references.value = {
            status: "error",
            error: errorOf(cause, t(`${K}referencesFailed`)),
            cause,
        };
    }
}

async function refreshAll() {
    if (!props.open) return;
    await Promise.all([loadDetail(), loadVersions(), loadReferences()]);
}

// ---- create from template -------------------------------------------------

const createOpen = ref(false);
const createName = ref("");
/**
 * 克隆名走通用族「必填 + ≤64」：本抽屉既有行为接受带空格的名字（CP 是权威判定），
 * 接 `principal.name` 会把这些名字在本地先拦掉 —— 那是改提交语义，不是接线。
 */
const createTried = ref(false);
const createNameValidation = computed(() =>
    validateField("text.required.short", createName.value, { touched: createTried.value }),
);
const creating = ref(false);
const createError = ref<ErrorPresentation | null>(null);

function openCreate() {
    createName.value = "";
    createError.value = null;
    createOpen.value = true;
}

async function submitCreate() {
    createTried.value = true;
    if (creating.value || props.readonly) return;
    const name = createName.value.trim();
    if (!name || !template.value) return;
    if (createNameValidation.value.submitDisabled) return;
    creating.value = true;
    createError.value = null;
    try {
        const created = await api.createAgentPrincipal({
            name,
            templateId: template.value.id,
        });
        emit("created", created.principalId);
        createOpen.value = false;
        createName.value = "";
    } catch (cause) {
        logger.warn("Create agent from template failed", cause);
        createError.value = errorOf(cause, t(`${K}actionFailed`));
    } finally {
        creating.value = false;
    }
}

// ---- sync diff ------------------------------------------------------------

const syncOpen = ref(false);
const syncPrincipalId = ref("");
/**
 * 目标 Agent 的 id 输入是**查找框**（@change 即取快照，没有提交动作）：
 * 只接输入卫生判据（可选文本 / 长度 / 控制字符），不参与任何提交门控。
 * 没有「UUID 格式」规则可接 —— 记作规则缺口，不硬凑。
 */
const syncTried = ref(false);
const syncPrincipalIdValidation = computed(() =>
    validateField("text.optional.medium", syncPrincipalId.value, { touched: syncTried.value }),
);
const syncLoading = ref(false);
const syncError = ref<ErrorPresentation | null>(null);
const syncSnapshot = ref<Record<string, unknown> | null>(null);

interface DiffRow {
    key: string;
    label: string;
    current: string;
    target: string;
    changed: boolean;
}

function display(value: unknown): string {
    if (value === null || value === undefined || value === "") return "—";
    if (typeof value === "string") return value;
    if (typeof value === "number" || typeof value === "boolean") return String(value);
    return JSON.stringify(value);
}

const syncDiff = computed<DiffRow[]>(() => {
    const snapshot = syncSnapshot.value;
    if (!snapshot || !template.value) return [];
    const model = templateModelIntent.value;
    return [
        {
            key: "templateName",
            label: "templateName",
            current: textValue(template.value.name),
            target: display(snapshot.templateName),
            changed: snapshot.templateName !== template.value.name,
        },
        {
            key: "systemPrompt",
            label: "systemPrompt",
            current: textValue(template.value.systemPrompt),
            target: display(snapshot.systemPrompt),
            changed: snapshot.systemPrompt !== template.value.systemPrompt,
        },
        {
            key: "defaultModelProvider",
            label: "defaultModelProvider",
            current: textValue(model?.provider),
            target: display(snapshot.defaultModelProvider),
            changed: snapshot.defaultModelProvider !== (model?.provider ?? null),
        },
        {
            key: "defaultModelName",
            label: "defaultModelName",
            current: textValue(model?.model),
            target: display(snapshot.defaultModelName),
            changed: snapshot.defaultModelName !== (model?.model ?? null),
        },
        {
            key: "toolMode",
            label: "toolMode",
            current: textValue((template.value as AgentTemplateViewExtras | null)?.toolMode),
            target: "n/a (principal read face)",
            changed: false,
        },
    ];
});

function openSync() {
    syncPrincipalId.value = "";
    syncSnapshot.value = null;
    syncError.value = null;
    syncOpen.value = true;
}

async function loadSyncTarget() {
    const id = syncPrincipalId.value.trim();
    if (!id) {
        syncSnapshot.value = null;
        syncError.value = null;
        return;
    }
    syncLoading.value = true;
    syncError.value = null;
    try {
        syncSnapshot.value = (await api.getAgentPrincipal(id)) as unknown as Record<
            string,
            unknown
        >;
    } catch (cause) {
        logger.warn("Load agent snapshot for template diff failed", cause);
        syncSnapshot.value = null;
        syncError.value = errorOf(cause, t(`${K}actionFailed`));
    } finally {
        syncLoading.value = false;
    }
}

const close = () => emit("update:open", false);

watch(
    () => [props.open, props.templateId] as const,
    ([open]) => {
        if (open) void refreshAll();
        else {
            detail.value = { status: "loading" };
            versions.value = { status: "loading" };
            references.value = { status: "loading" };
            createOpen.value = false;
            syncOpen.value = false;
        }
    },
    { immediate: true },
);
</script>

<template>
    <Dialog :open="open" @update:open="(value: boolean) => !value && close()">
        <DialogContent
            width="config"
            data-testid="agent-template-detail-drawer"
            class="max-h-[85vh] overflow-y-auto"
        >
            <DialogHeader>
                <DialogTitle data-testid="agent-template-detail-title">
                    {{ t(`${K}detailTitle`) }}
                </DialogTitle>
                <DialogDescription class="sr-only">
                    {{ t(`${K}syncHint`) }}
                </DialogDescription>
            </DialogHeader>

            <div class="flex items-center justify-end">
                <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="agent-template-detail-refresh"
                    :disabled="detail.status === 'loading'"
                    @click="refreshAll"
                >
                    <RefreshCw aria-hidden="true" />
                    {{ t("common.refresh") }}
                </Button>
            </div>

            <div
                v-if="forbidden"
                data-testid="agent-template-detail-forbidden"
                class="rounded-md border border-destructive/30 bg-background p-3 text-sm text-destructive"
                role="alert"
            >
                {{ t(`${K}actionForbidden`) }}
            </div>

            <div
                v-else-if="notFound"
                data-testid="agent-template-detail-not-found"
                class="rounded-md border border-dashed bg-background p-3 text-sm"
                role="status"
            >
                {{ t(`${K}actionFailed`) }} · AGENT_TEMPLATE_NOT_FOUND
            </div>

            <div
                v-else-if="detail.status === 'error'"
                data-testid="agent-template-detail-error"
                class="rounded-md border border-destructive/30 bg-background p-3 text-sm text-destructive"
                role="alert"
            >
                {{ detail.error.copy
                }}<template v-if="detail.error.code">（{{ detail.error.code }}）</template>
            </div>

            <div
                v-else-if="detail.status === 'loading'"
                class="flex items-center gap-2 p-3 text-sm text-muted-foreground"
                data-testid="agent-template-detail-loading"
            >
                <LoaderCircle class="size-4" aria-hidden="true" />
                {{ t("common.loading") }}
            </div>

            <div
                v-else-if="!template"
                class="rounded-md border border-dashed p-3 text-sm"
                data-testid="agent-template-detail-empty"
            >
                {{ t(`${K}templatesLoadFailed`) }}
            </div>

            <div v-else class="space-y-6">
                <section class="space-y-3" data-testid="agent-template-detail-identity">
                    <div class="flex flex-wrap items-center gap-2">
                        <h3 class="text-base font-semibold">{{ template.name }}</h3>
                        <Badge
                            v-if="template.version !== undefined"
                            variant="outline"
                            data-testid="agent-template-detail-version-badge"
                        >
                            {{ t(`${K}versionLabel`, { version: template.version }) }}
                        </Badge>
                        <Badge variant="outline" data-testid="agent-template-detail-scope">
                            {{ scopeLabel }}
                        </Badge>
                        <Badge
                            v-if="template.status"
                            :variant="statusTone(template.status)"
                            data-testid="agent-template-detail-status"
                        >
                            {{
                                template.status === "active"
                                    ? t(`${K}versionActive`)
                                    : t(`${K}versionArchived`)
                            }}
                        </Badge>
                    </div>
                    <p
                        class="text-sm text-muted-foreground"
                        data-testid="agent-template-detail-description"
                    >
                        {{ template.description || "—" }}
                    </p>
                    <dl class="grid gap-2 text-sm sm:grid-cols-2">
                        <div>
                            <dt class="text-xs text-muted-foreground">scope</dt>
                            <dd>{{ scopeLabel }}</dd>
                        </div>
                        <div>
                            <dt class="text-xs text-muted-foreground">createdFrom</dt>
                            <dd>{{ originLabel }}</dd>
                        </div>
                        <div>
                            <dt class="text-xs text-muted-foreground">sourcePrincipalId</dt>
                            <dd>{{ sourcePrincipal }}</dd>
                        </div>
                        <div>
                            <dt class="text-xs text-muted-foreground">presetId</dt>
                            <dd>{{ presetLabel }}</dd>
                        </div>
                        <div v-if="categoryLabel.length">
                            <dt class="text-xs text-muted-foreground">category / templateKind</dt>
                            <dd>{{ categoryLabel.join(" / ") }}</dd>
                        </div>
                    </dl>
                    <div>
                        <h4 class="text-xs font-medium text-muted-foreground">systemPrompt</h4>
                        <pre
                            class="mt-1 max-h-48 overflow-auto whitespace-pre-wrap break-words rounded border bg-muted/30 p-2 text-xs"
                            data-testid="agent-template-detail-system-prompt"
                            >{{ template.systemPrompt || "—" }}</pre>
                    </div>
                    <div class="grid gap-2 text-sm sm:grid-cols-2">
                        <div>
                            <dt class="text-xs text-muted-foreground">modelIntent</dt>
                            <dd>
                                {{
                                    textValue(templateModelIntent?.provider) === "—"
                                        ? "—"
                                        : textValue(templateModelIntent?.provider) +
                                          " / " +
                                          textValue(templateModelIntent?.model)
                                }}
                            </dd>
                        </div>
                        <div>
                            <dt class="text-xs text-muted-foreground">toolMode</dt>
                            <dd>{{ template.toolMode }}</dd>
                        </div>
                        <div>
                            <dt class="text-xs text-muted-foreground">allowedTools</dt>
                            <dd>
                                {{
                                    templateAllowedTools.length
                                        ? templateAllowedTools.join(", ")
                                        : "—"
                                }}
                            </dd>
                        </div>
                        <div>
                            <dt class="text-xs text-muted-foreground">allowedSkills</dt>
                            <dd>
                                {{
                                    templateAllowedSkills.length
                                        ? templateAllowedSkills.join(", ")
                                        : "—"
                                }}
                            </dd>
                        </div>
                    </div>
                </section>

                <section class="space-y-2" data-testid="agent-template-detail-versions">
                    <div class="flex items-center gap-2">
                        <History class="size-4 text-muted-foreground" aria-hidden="true" />
                        <h3 class="text-sm font-medium">{{ t(`${K}versionsTitle`) }}</h3>
                    </div>
                    <div
                        v-if="versions.status === 'loading'"
                        class="flex items-center gap-2 text-sm text-muted-foreground"
                        data-testid="agent-template-detail-versions-loading"
                    >
                        <LoaderCircle class="size-4" aria-hidden="true" />
                        {{ t(`${K}versionsLoading`) }}
                    </div>
                    <div
                        v-else-if="versions.status === 'error'"
                        class="rounded-md border border-destructive/30 p-3 text-sm text-destructive"
                        role="alert"
                        data-testid="agent-template-detail-versions-error"
                    >
                        {{ versions.error.copy
                        }}<template v-if="versions.error.code"
                            >（{{ versions.error.code }}）</template
                        >
                    </div>
                    <div
                        v-else-if="versionRows.length === 0"
                        class="rounded-md border border-dashed p-3 text-sm text-muted-foreground"
                        data-testid="agent-template-detail-versions-empty"
                    >
                        {{ t(`${K}versionsEmpty`) }}
                    </div>
                    <ol v-else class="space-y-1" data-testid="agent-template-detail-versions-list">
                        <li
                            v-for="version in versionRows"
                            :key="version.id"
                            :data-testid="`agent-template-detail-version-${version.id}`"
                            class="flex flex-wrap items-center justify-between gap-2 rounded border px-3 py-2 text-sm"
                        >
                            <div class="min-w-0">
                                <span class="font-medium">{{
                                    t(`${K}versionLabel`, { version: version.version })
                                }}</span>
                                <span class="ml-2 text-xs text-muted-foreground">{{
                                    version.name
                                }}</span>
                            </div>
                            <div class="flex items-center gap-2 text-xs text-muted-foreground">
                                <span>{{ formatDate(version.updatedAt) }}</span>
                                <Badge variant="outline">
                                    {{
                                        version.status === "active"
                                            ? t(`${K}versionActive`)
                                            : t(`${K}versionArchived`)
                                    }}
                                </Badge>
                            </div>
                        </li>
                    </ol>
                </section>

                <section class="space-y-2" data-testid="agent-template-detail-references">
                    <div class="flex items-center gap-2">
                        <Link2 class="size-4 text-muted-foreground" aria-hidden="true" />
                        <h3 class="text-sm font-medium">{{ t(`${K}referencesTitle`) }}</h3>
                        <span
                            v-if="references.status === 'ready' || references.status === 'empty'"
                            class="text-xs text-muted-foreground"
                            data-testid="agent-template-detail-references-count"
                        >
                            {{ t(`${K}referencesCount`, { count: referenceCount }) }}
                        </span>
                    </div>
                    <div
                        v-if="references.status === 'loading'"
                        class="flex items-center gap-2 text-sm text-muted-foreground"
                        data-testid="agent-template-detail-references-loading"
                    >
                        <LoaderCircle class="size-4" aria-hidden="true" />
                        {{ t(`${K}referencesLoading`) }}
                    </div>
                    <div
                        v-else-if="references.status === 'error'"
                        class="rounded-md border border-destructive/30 p-3 text-sm text-destructive"
                        role="alert"
                        data-testid="agent-template-detail-references-error"
                    >
                        {{ references.error.copy
                        }}<template v-if="references.error.code"
                            >（{{ references.error.code }}）</template
                        >
                    </div>
                    <div
                        v-else-if="referenceIds.length === 0"
                        class="rounded-md border border-dashed p-3 text-sm text-muted-foreground"
                        data-testid="agent-template-detail-references-empty"
                    >
                        {{ t(`${K}referencesEmpty`) }}
                    </div>
                    <ul
                        v-else
                        class="space-y-1"
                        data-testid="agent-template-detail-references-list"
                    >
                        <li
                            v-for="principalId in referenceIds"
                            :key="principalId"
                            :data-testid="`agent-template-detail-reference-${principalId}`"
                            class="truncate rounded border px-3 py-2 font-mono text-xs"
                        >
                            {{ principalId }}
                        </li>
                    </ul>
                </section>

                <section
                    class="space-y-3 border-t pt-4"
                    data-testid="agent-template-detail-actions"
                >
                    <div class="flex flex-wrap gap-2">
                        <Button
                            v-if="!readonly"
                            type="button"
                            size="sm"
                            data-testid="agent-template-detail-create"
                            :disabled="!template"
                            @click="openCreate"
                        >
                            <Plus aria-hidden="true" />
                            {{ t(`${K}createFromTemplate`) }}
                        </Button>
                        <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            data-testid="agent-template-detail-sync"
                            :disabled="!template"
                            @click="openSync"
                        >
                            <GitCompare aria-hidden="true" />
                            {{ t(`${K}syncToAgent`) }}
                        </Button>
                    </div>
                    <p class="text-xs text-muted-foreground">{{ t(`${K}syncHint`) }}</p>
                </section>
            </div>
        </DialogContent>
    </Dialog>

    <Dialog :open="createOpen" @update:open="createOpen = $event">
        <DialogContent width="form" data-testid="agent-template-create-from-template">
            <DialogHeader>
                <DialogTitle>{{ t(`${K}createFromTemplate`) }}</DialogTitle>
                <DialogDescription>{{ t(`${K}cloneDesc`) }}</DialogDescription>
            </DialogHeader>
            <label class="block text-sm">
                <span class="text-xs text-muted-foreground">{{ t(`${K}cloneName`) }}</span>
                <input
                    v-model="createName"
                    data-form-field="text.required.short"
                    data-testid="agent-template-create-name"
                    class="mt-1 w-full rounded border bg-background px-2 py-1.5 text-sm"
                    :aria-label="t(`${K}cloneName`)"
                />
                <p v-if="createNameValidation.showError" class="text-xs text-destructive">
                    {{ t(createNameValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <p class="text-xs text-muted-foreground">{{ t(`${K}noCopyNotice`) }}</p>
            <div
                v-if="createError"
                role="alert"
                class="text-sm text-destructive"
                data-testid="agent-template-create-error"
            >
                {{ createError.copy }}
            </div>
            <DialogFooter>
                <Button
                    type="button"
                    variant="ghost"
                    data-testid="agent-template-create-cancel"
                    @click="createOpen = false"
                >
                    {{ t(`${K}confirmCancel`) }}
                </Button>
                <Button
                    type="button"
                    data-testid="agent-template-create-confirm"
                    :disabled="
                        creating || !createName.trim() || createNameValidation.submitDisabled
                    "
                    @click="submitCreate"
                >
                    <LoaderCircle v-if="creating" aria-hidden="true" />
                    {{ t(`${K}confirmAction`) }}
                </Button>
            </DialogFooter>
        </DialogContent>
    </Dialog>

    <Dialog :open="syncOpen" @update:open="syncOpen = $event">
        <DialogContent width="workbench" data-testid="agent-template-sync-diff">
            <DialogHeader>
                <DialogTitle>{{ t(`${K}syncToAgent`) }}</DialogTitle>
                <DialogDescription>{{ t(`${K}syncHint`) }}</DialogDescription>
            </DialogHeader>
            <label class="block text-sm">
                <span class="text-xs text-muted-foreground">{{ t(`${K}syncTargetLabel`) }}</span>
                <input
                    v-model="syncPrincipalId"
                    data-form-field="text.optional.medium"
                    data-testid="agent-template-sync-target"
                    class="mt-1 w-full rounded border bg-background px-2 py-1.5 font-mono text-xs"
                    :aria-label="t(`${K}syncTargetLabel`)"
                    @change="loadSyncTarget"
                />
                <p v-if="syncPrincipalIdValidation.showError" class="text-xs text-destructive">
                    {{ t(syncPrincipalIdValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <div
                v-if="syncLoading"
                class="flex items-center gap-2 text-sm text-muted-foreground"
                data-testid="agent-template-sync-loading"
            >
                <LoaderCircle class="size-4" aria-hidden="true" />
                {{ t("common.loading") }}
            </div>
            <div
                v-else-if="syncError"
                role="alert"
                class="text-sm text-destructive"
                data-testid="agent-template-sync-error"
            >
                {{ syncError.copy }}
            </div>
            <div
                v-else-if="!syncSnapshot"
                class="rounded-md border border-dashed p-3 text-sm text-muted-foreground"
                data-testid="agent-template-sync-empty"
            >
                {{ t(`${K}pickerRequired`) }}
            </div>
            <div v-else class="space-y-3" data-testid="agent-template-sync-diff-body">
                <table class="w-full text-sm">
                    <thead>
                        <tr class="text-left text-xs text-muted-foreground">
                            <th class="py-1">field</th>
                            <th class="py-1">{{ t(`${K}templateSource`) }}</th>
                            <th class="py-1">target Agent</th>
                            <th class="py-1">diff</th>
                        </tr>
                    </thead>
                    <tbody>
                        <tr
                            v-for="row in syncDiff"
                            :key="row.key"
                            :data-testid="`agent-template-sync-row-${row.key}`"
                            class="border-t"
                        >
                            <td class="py-1 font-mono text-xs">{{ row.label }}</td>
                            <td class="max-w-56 break-words py-1">{{ row.current }}</td>
                            <td class="max-w-56 break-words py-1">{{ row.target }}</td>
                            <td class="py-1">
                                <Badge v-if="row.changed" variant="outline">changed</Badge>
                                <span v-else class="text-xs text-muted-foreground">same</span>
                            </td>
                        </tr>
                    </tbody>
                </table>
                <div
                    class="flex items-start gap-2 rounded-md border border-dashed p-3 text-sm"
                    data-testid="agent-template-sync-gap"
                    role="note"
                >
                    <CircleAlert
                        class="mt-0.5 size-4 shrink-0 text-muted-foreground"
                        aria-hidden="true"
                    />
                    <div class="space-y-1">
                        <p>{{ t(`${K}syncHint`) }}</p>
                        <p class="font-mono text-xs text-muted-foreground">
                            PATCH /agent-principals/{principalId}/apply-template
                        </p>
                    </div>
                </div>
            </div>
            <DialogFooter>
                <Button
                    type="button"
                    variant="ghost"
                    data-testid="agent-template-sync-cancel"
                    @click="syncOpen = false"
                >
                    {{ t(`${K}confirmCancel`) }}
                </Button>
            </DialogFooter>
        </DialogContent>
    </Dialog>
</template>
