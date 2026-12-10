<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";

import { request, workspaceHeaders } from "@/composables/api";
import { presentCauseError } from "@/lib/errorMessages";
import { shortId } from "@/lib/shortId";
import {
    parseCatalogMetadata,
    toolLoadPolicy,
    toolNamespace,
    toolRisk,
} from "@/services/toolCatalog";
import { useAuthStore } from "@/stores/auth";
import type { components } from "@/types/generated/openapi";
import { Alert } from "@/components/ui/alert";
import { StatusBadge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "@/components/ui/empty";
import { DataTable, type TableColumn } from "@/components/ui/table";
import LoadingSurface from "@/components/LoadingSurface.vue";
import SessionGrantFieldEditor from "./SessionGrantFieldEditor.vue";

type SessionGrantView = components["schemas"]["SessionGrantView"];
type GrantField = "mcpServers" | "toolNames" | "skillIds" | "credentialIds";
type GrantMode = "inherit" | "none" | "custom";

interface GrantDraftEntry {
    mode: GrantMode;
    selected: string[];
}

type GrantDraft = Record<GrantField, GrantDraftEntry>;

interface GrantOption {
    id: string;
    label: string;
    detail: string;
    selectable: boolean;
}

interface GrantSummaryRow {
    id: GrantField | "fileRoot";
    label: string;
    effective: string;
    source: string;
    narrowed: string;
    /** task-2229: the upper-layer boundary this field was checked against. */
    boundary: string;
}

interface McpToolRow {
    name: string;
    description: string;
    namespace?: string;
    loading?: string;
    alwaysLoad?: boolean;
    risk?: string;
}

interface McpToolsEnvelope {
    result?: {
        tools?: Array<McpToolRow & { name?: unknown; description?: unknown }>;
    };
    error?: { message?: unknown };
}

const props = withDefaults(
    defineProps<{
        sessionId: string | null;
        workspaceId?: string;
    }>(),
    { workspaceId: "" },
);

const { t } = useI18n();
const auth = useAuthStore();

const view = ref<SessionGrantView | null>(null);
const draft = ref<GrantDraft | null>(null);
const loading = ref(false);
const saving = ref(false);
const loadError = ref("");
const saveError = ref("");
const stale = ref(false);
const toolCatalogError = ref("");
const toolCatalog = ref<McpToolRow[]>([]);
const skillNames = ref<Record<string, string>>({});
const credentialLabels = ref<Record<string, string>>({});
let loadGeneration = 0;

const GRANT_ERROR_KEYS: Record<string, string> = {
    TOOL_GRANT_OUT_OF_BOUNDS: "sessionSettings.grantErrorToolOutOfBounds",
    SKILL_GRANT_OUT_OF_BOUNDS: "sessionSettings.grantErrorSkillOutOfBounds",
    CREDENTIAL_GRANT_OUT_OF_BOUNDS: "sessionSettings.grantErrorCredentialOutOfBounds",
    AGENT_TEMPLATE_TOOL_BOUND_EXCEEDED: "sessionSettings.grantErrorTemplateToolBound",
    AGENT_TEMPLATE_SKILL_BOUND_EXCEEDED: "sessionSettings.grantErrorTemplateSkillBound",
    MODEL_NOT_ALLOWED_BY_PRINCIPAL: "sessionSettings.grantErrorModelNotAllowed",
    SESSION_GRANT_STALE: "sessionSettings.grantStale",
};

const summaryColumns = computed<readonly TableColumn<GrantSummaryRow>[]>(() => [
    {
        key: "label",
        label: t("sessionSettings.grantColumnResource"),
        width: "16%",
    },
    {
        key: "effective",
        label: t("sessionSettings.grantColumnEffective"),
        width: "24%",
    },
    {
        key: "source",
        label: t("sessionSettings.grantColumnSource"),
        width: "16%",
    },
    {
        key: "boundary",
        label: t("sessionSettings.grantColumnBoundary"),
        width: "22%",
    },
    {
        key: "narrowed",
        label: t("sessionSettings.grantColumnNarrowed"),
        width: "22%",
    },
]);

const FIELD_LABEL_KEYS: Record<GrantField, string> = {
    mcpServers: "sessionSettings.grantMcpServers",
    toolNames: "sessionSettings.grantTools",
    skillIds: "sessionSettings.grantSkills",
    credentialIds: "sessionSettings.grantCredentials",
};

const SOURCE_LABEL_KEYS: Record<string, string> = {
    session: "sessionSettings.grantSourceSession",
    workspace: "sessionSettings.grantSourceWorkspace",
    binding: "sessionSettings.grantSourceBinding",
    permission: "sessionSettings.grantSourcePermission",
    workspace_default: "sessionSettings.grantSourceWorkspaceDefault",
};

function isSessionGrantView(value: unknown): value is SessionGrantView {
    if (typeof value !== "object" || value === null) return false;
    const candidate = value as Partial<SessionGrantView>;
    return (
        typeof candidate.revision === "number" &&
        Array.isArray(candidate.mcpServers) &&
        Array.isArray(candidate.skillIds) &&
        typeof candidate.sources === "object" &&
        candidate.sources !== null &&
        typeof candidate.available === "object" &&
        candidate.available !== null &&
        typeof candidate.fileRoot === "object" &&
        candidate.fileRoot !== null &&
        (candidate.toolMode === "none" || candidate.toolMode === "workspace")
    );
}

function sourceFor(field: GrantField): string {
    return view.value?.sources[field] ?? "";
}

function effectiveFor(field: GrantField): string[] {
    if (!view.value) return [];
    const value = view.value[field];
    return Array.isArray(value) ? [...value] : [];
}

function modeFromView(field: GrantField): GrantMode {
    if (!view.value) return "inherit";
    const source = sourceFor(field);
    if (source !== "session") return "inherit";
    return effectiveFor(field).length === 0 ? "none" : "custom";
}

function freshDraft(value: SessionGrantView): GrantDraft {
    const seed = (field: GrantField): GrantDraftEntry => ({
        mode:
            field === "toolNames"
                ? value.toolNames === null
                    ? "inherit"
                    : value.toolNames.length === 0
                      ? "none"
                      : "custom"
                : value.sources[field] === "session"
                  ? value[field]?.length
                      ? "custom"
                      : "none"
                  : "inherit",
        selected: Array.isArray(value[field]) ? [...value[field]] : [],
    });
    return {
        mcpServers: seed("mcpServers"),
        toolNames: seed("toolNames"),
        skillIds: seed("skillIds"),
        credentialIds: seed("credentialIds"),
    };
}

function poolFor(field: GrantField): string[] {
    if (!view.value) return [];
    if (field === "mcpServers") return [...view.value.available.mcpServers];
    if (field === "skillIds") return [...view.value.available.skillIds];
    if (field === "credentialIds") return [...view.value.available.credentialIds];
    return toolCatalog.value.map((tool) => tool.name);
}

function knownIdsFor(field: GrantField): string[] {
    const values = new Set(poolFor(field));
    for (const value of effectiveFor(field)) values.add(value);
    return [...values];
}

function isPoolMember(field: GrantField, id: string): boolean {
    if (field === "toolNames") {
        return toolCatalog.value.some((tool) => tool.name === id);
    }
    return poolFor(field).includes(id);
}

function optionLabel(field: GrantField, id: string): string {
    if (field === "skillIds") return skillNames.value[id] ?? shortId(id);
    if (field === "credentialIds") return credentialLabels.value[id] ?? shortId(id);
    return id;
}

function optionDetail(field: GrantField, id: string): string {
    if (field === "toolNames") {
        const tool = toolCatalog.value.find((item) => item.name === id);
        if (!tool) return "";
        const namespace = toolNamespace({ id: tool.name, namespace: tool.namespace });
        const policy = toolLoadPolicy(tool);
        const loadLabel = t(
            policy === "deferred"
                ? "sessionSettings.grantToolLoadDeferred"
                : policy === "alwaysLoad"
                  ? "sessionSettings.grantToolLoadAlways"
                  : "sessionSettings.grantToolLoadEager",
        );
        const risk = t(`sessionSettings.grantToolRisk_${toolRisk(tool)}`);
        const detail = tool.description ? `${tool.description} · ` : "";
        return `${detail}${namespace} · ${loadLabel} · ${risk}`;
    }
    return id;
}

function optionsFor(field: GrantField): GrantOption[] {
    return knownIdsFor(field)
        .sort((left, right) => optionLabel(field, left).localeCompare(optionLabel(field, right)))
        .map((id) => ({
            id,
            label: optionLabel(field, id),
            detail: optionDetail(field, id),
            selectable:
                isPoolMember(field, id) ||
                (field === "toolNames" && effectiveFor(field).includes(id)),
        }));
}

function sourceLabel(source: string): string {
    const key = SOURCE_LABEL_KEYS[source];
    return key ? t(key) : source || t("sessionSettings.grantSourceUnknown");
}

function effectiveText(field: GrantField): string {
    const values = effectiveFor(field);
    if (values.length === 0) return t("sessionSettings.grantNone");
    return values.map((id) => optionLabel(field, id)).join(", ");
}

function narrowedText(field: GrantField): string {
    const source = sourceFor(field);
    const effective = effectiveFor(field).length;
    const pool = poolFor(field).length;
    if (field === "toolNames") {
        return source === "session"
            ? t("sessionSettings.grantToolsNarrowedBySession", { count: effective })
            : t("sessionSettings.grantToolsNotNarrowed");
    }
    if (source === "session") {
        if (effective === pool) {
            return t("sessionSettings.grantSessionSelectionNoFurtherNarrowing", {
                count: effective,
            });
        }
        return t("sessionSettings.grantSessionSelectionNarrowed", { effective, pool });
    }
    if (field === "skillIds" && source === "binding") {
        return t("sessionSettings.grantSkillsFromBinding", { count: effective });
    }
    if (field === "credentialIds" && source === "permission") {
        return t("sessionSettings.grantCredentialsFromPermission", { count: effective });
    }
    return t("sessionSettings.grantInheritedFromPool", { count: effective });
}

/**
 * task-2229: name the boundary the session selection was validated against. `available` is the
 * already-intersected pool CP exposes (workspace pool ∩ Agent template baseline for Skills),
 * so the UI never recomputes the intersection itself.
 */
function boundaryText(field: GrantField): string {
    if (!view.value) return "";
    const pool = poolFor(field).length;
    if (field === "skillIds") {
        return t("sessionSettings.grantBoundarySkills", { count: pool });
    }
    if (field === "credentialIds") {
        return t("sessionSettings.grantBoundaryCredentials", { count: pool });
    }
    if (field === "toolNames") {
        const servers = view.value.mcpServers.length;
        return t("sessionSettings.grantBoundaryTools", { count: pool, servers });
    }
    return t("sessionSettings.grantBoundaryMcp", { count: pool });
}

function fileRootLabel(): string {
    const rootId = view.value?.fileRoot.rootId ?? "";
    if (!rootId) return t("sessionSettings.grantNone");
    const root = auth.workspace?.roots?.find((entry) => entry.id === rootId);
    return root?.alias || root?.path || shortId(rootId);
}

const summaryRows = computed<GrantSummaryRow[]>(() => {
    if (!view.value) return [];
    return [
        ...(["mcpServers", "toolNames", "skillIds", "credentialIds"] as const).map((field) => ({
            id: field,
            label: t(FIELD_LABEL_KEYS[field]),
            effective: effectiveText(field),
            source: sourceLabel(sourceFor(field)),
            boundary: boundaryText(field),
            narrowed: narrowedText(field),
        })),
        {
            id: "fileRoot",
            label: t("sessionSettings.grantFileRoot"),
            effective: fileRootLabel(),
            source: sourceLabel(view.value.fileRoot.source),
            boundary: t("sessionSettings.grantBoundaryFileRoot"),
            narrowed: t("sessionSettings.grantFileRootSingleRoot"),
        },
    ];
});

function setSelected(field: GrantField, ids: string[]): void {
    if (!draft.value || draft.value[field].mode !== "custom") return;
    draft.value[field].selected = [...ids];
    if (!stale.value) saveError.value = "";
}

function setMode(field: GrantField, mode: GrantMode): void {
    if (!draft.value || !view.value) return;
    const entry = draft.value[field];
    if (entry.mode === mode) return;
    entry.mode = mode;
    entry.selected = mode === "custom" ? effectiveFor(field) : [];
    if (!stale.value) saveError.value = "";
}

function entryDirty(field: GrantField): boolean {
    if (!view.value || !draft.value) return false;
    const current = draft.value[field];
    const mode = modeFromView(field);
    if (current.mode !== mode) return true;
    if (current.mode !== "custom") return false;
    const initial = effectiveFor(field);
    return (
        initial.length !== current.selected.length ||
        initial.some((id) => !current.selected.includes(id))
    );
}

const dirty = computed(
    () =>
        dirtyCount.value > 0 ||
        (view.value !== null &&
            (["mcpServers", "toolNames", "skillIds", "credentialIds"] as const).some((field) =>
                entryDirty(field),
            )),
);

const dirtyCount = computed(() =>
    view.value === null
        ? 0
        : (["mcpServers", "toolNames", "skillIds", "credentialIds"] as const).filter((field) =>
              entryDirty(field),
          ).length,
);

function requestValue(field: GrantField): string[] | null {
    const entry = draft.value?.[field];
    if (!entry || entry.mode === "inherit") return null;
    if (entry.mode === "none") return [];
    return [...entry.selected];
}

const canWrite = computed(() => Boolean(props.workspaceId) && view.value !== null);

function errorCopy(cause: unknown, fallback: string): string {
    const problem = (cause as { problem?: { code?: string } } | null | undefined)?.problem;
    const key = problem?.code ? GRANT_ERROR_KEYS[problem.code] : "";
    return key ? t(key) : presentCauseError(t, cause, fallback).copy;
}

function diagnosticText(code: string): string {
    const key = `sessionSettings.grantDiagnostic_${code}`;
    const translated = t(key);
    return translated === key ? t("sessionSettings.grantDiagnosticUnknown", { code }) : translated;
}

function parseNameRows(payload: unknown): Array<{ skillId: string; name: string }> {
    const items = (payload as { items?: unknown } | null)?.items;
    if (!Array.isArray(items)) return [];
    return items.flatMap((entry) => {
        const row = entry as Record<string, unknown>;
        return typeof row.skillId === "string" && typeof row.name === "string"
            ? [{ skillId: row.skillId, name: row.name }]
            : [];
    });
}

async function loadNames(sessionId: string, generation: number): Promise<void> {
    const workspaceId = props.workspaceId.trim();
    const skillRequests: Array<Promise<unknown>> = [request<unknown>("/skills")];
    if (workspaceId) {
        skillRequests.push(
            request<unknown>(
                `/skills?definitionScope=workspace&workspaceId=${encodeURIComponent(workspaceId)}`,
                { headers: workspaceHeaders(workspaceId) },
            ),
        );
    }
    const credentialRequests: Array<Promise<unknown>> = [
        request<unknown>("/credentials?ownerType=USER"),
        request<unknown>("/credentials?ownerType=INSTANCE"),
    ];
    if (workspaceId) {
        credentialRequests.push(
            request<unknown>(
                `/credentials?ownerType=WORKSPACE&ownerId=${encodeURIComponent(workspaceId)}`,
                { headers: workspaceHeaders(workspaceId) },
            ),
        );
    }
    const settled = await Promise.allSettled([...skillRequests, ...credentialRequests]);
    if (generation !== loadGeneration || sessionId !== props.sessionId) return;

    const names: Record<string, string> = {};
    for (const result of settled.slice(0, skillRequests.length)) {
        if (result.status !== "fulfilled") continue;
        for (const row of parseNameRows(result.value)) names[row.skillId] = row.name;
    }
    skillNames.value = names;

    const labels: Record<string, string> = {};
    for (const result of settled.slice(skillRequests.length)) {
        if (result.status !== "fulfilled") continue;
        const credentials = (result.value as { credentials?: unknown } | null)?.credentials;
        if (!Array.isArray(credentials)) continue;
        for (const entry of credentials) {
            const row = entry as Record<string, unknown>;
            if (typeof row.id === "string" && typeof row.label === "string") {
                labels[row.id] = row.label;
            }
        }
    }
    credentialLabels.value = labels;
}

async function loadToolCatalog(sessionId: string, generation: number): Promise<void> {
    const workspaceId = props.workspaceId.trim();
    toolCatalog.value = [];
    toolCatalogError.value = "";
    if (!workspaceId) return;
    try {
        const response = await request<McpToolsEnvelope>("/mcp", {
            method: "POST",
            headers: {
                ...workspaceHeaders(workspaceId),
                Accept: "application/json, text/event-stream",
                "MCP-Protocol-Version": "2026-07-28",
            },
            body: JSON.stringify({
                jsonrpc: "2.0",
                id: Date.now(),
                method: "tools/list",
                params: {},
            }),
        });
        if (generation !== loadGeneration || sessionId !== props.sessionId) return;
        const message = response.error?.message;
        if (typeof message === "string" && message.trim()) {
            throw new Error(message);
        }
        const rows = response.result?.tools;
        toolCatalog.value = Array.isArray(rows)
            ? rows.flatMap((entry) => {
                  if (typeof entry?.name !== "string" || !entry.name) return [];
                  const meta = parseCatalogMetadata(entry);
                  return [
                      {
                          name: entry.name,
                          description:
                              meta.descriptionI18n?.zh?.trim() ||
                              meta.descriptionI18n?.en?.trim() ||
                              (typeof entry.description === "string" ? entry.description : ""),
                          ...meta,
                      },
                  ];
              })
            : [];
    } catch (cause) {
        if (generation !== loadGeneration || sessionId !== props.sessionId) return;
        toolCatalog.value = [];
        toolCatalogError.value = presentCauseError(
            t,
            cause,
            t("sessionSettings.grantToolCatalogFailed"),
        ).copy;
    }
}

function applyView(next: SessionGrantView): void {
    view.value = next;
    draft.value = freshDraft(next);
}

async function load(sessionId: string | null = props.sessionId): Promise<void> {
    const generation = ++loadGeneration;
    view.value = null;
    draft.value = null;
    loading.value = false;
    loadError.value = "";
    saveError.value = "";
    stale.value = false;
    toolCatalog.value = [];
    toolCatalogError.value = "";
    skillNames.value = {};
    credentialLabels.value = {};
    if (!sessionId) return;

    loading.value = true;
    try {
        const next = await request<unknown>(`/sessions/${encodeURIComponent(sessionId)}/grant`);
        if (generation !== loadGeneration || sessionId !== props.sessionId) return;
        if (!isSessionGrantView(next)) throw new Error("Invalid session grant response");
        applyView(next);
        void loadToolCatalog(sessionId, generation);
        void loadNames(sessionId, generation);
    } catch (cause) {
        if (generation !== loadGeneration || sessionId !== props.sessionId) return;
        loadError.value = presentCauseError(t, cause, t("sessionSettings.grantLoadFailed")).copy;
    } finally {
        if (generation === loadGeneration && sessionId === props.sessionId) loading.value = false;
    }
}

async function save(): Promise<void> {
    if (!props.sessionId || !view.value || !dirty.value || saving.value || stale.value) return;
    saving.value = true;
    saveError.value = "";
    try {
        const body = JSON.stringify({
            mcpServers: requestValue("mcpServers"),
            toolNames: requestValue("toolNames"),
            skillIds: requestValue("skillIds"),
            credentialIds: requestValue("credentialIds"),
            revision: view.value.revision,
        });
        const updated = await request<unknown>(
            `/sessions/${encodeURIComponent(props.sessionId)}/grant`,
            {
                method: "PUT",
                headers: { "If-Match": String(view.value.revision) },
                body,
            },
        );
        if (!isSessionGrantView(updated)) throw new Error("Invalid session grant response");
        applyView(updated);
        stale.value = false;
        toast.success(t("sessionSettings.grantSaved"));
    } catch (cause) {
        const code = (cause as { problem?: { code?: string } } | null | undefined)?.problem?.code;
        stale.value = code === "SESSION_GRANT_STALE";
        saveError.value = errorCopy(cause, t("sessionSettings.grantSaveFailed"));
    } finally {
        saving.value = false;
    }
}

watch(
    () => [props.sessionId, props.workspaceId] as const,
    ([sessionId]) => {
        void load(sessionId);
    },
    { immediate: true },
);
</script>

<template>
    <section class="space-y-3 px-3 py-2" data-testid="session-agent-grant-panel">
        <div class="flex flex-wrap items-start justify-between gap-2">
            <div class="min-w-0">
                <p class="font-medium text-foreground">
                    {{ t("sessionSettings.grantAgentScope") }}
                </p>
                <p class="text-muted-foreground">{{ t("sessionSettings.grantDescription") }}</p>
                <ol
                    class="mt-1 flex flex-wrap items-center gap-1 text-[11px] text-muted-foreground"
                    data-testid="session-agent-grant-layers"
                >
                    <li>{{ t("sessionSettings.grantLayerInstance") }}</li>
                    <li aria-hidden="true">›</li>
                    <li>{{ t("sessionSettings.grantLayerWorkspace") }}</li>
                    <li aria-hidden="true">›</li>
                    <li>{{ t("sessionSettings.grantLayerAgent") }}</li>
                    <li aria-hidden="true">›</li>
                    <li class="font-medium text-foreground">
                        {{ t("sessionSettings.grantLayerSession") }}
                    </li>
                    <li aria-hidden="true">›</li>
                    <li>{{ t("sessionSettings.grantLayerRun") }}</li>
                </ol>
            </div>
            <div
                v-if="view"
                class="flex min-w-0 shrink-0 flex-col items-start gap-1"
                data-testid="session-agent-grant-tool-mode"
                data-readonly="true"
            >
                <StatusBadge
                    tone="neutral"
                    :label="
                        view.toolMode === 'none'
                            ? t('sessionSettings.grantToolModeNoWorkspace')
                            : t('sessionSettings.grantToolModeWorkspace')
                    "
                />
                <span class="text-[11px] text-muted-foreground">
                    {{ t("sessionSettings.grantToolModeDerived") }}
                </span>
            </div>
        </div>

        <LoadingSurface
            v-if="loading"
            compact
            :rows="4"
            :label="t('sessionSettings.grantLoading')"
            data-testid="session-agent-grant-loading"
        />

        <Alert
            v-else-if="loadError"
            variant="destructive"
            data-testid="session-agent-grant-load-error"
        >
            <div class="flex flex-wrap items-center justify-between gap-2">
                <span>{{ loadError }}</span>
                <Button
                    type="button"
                    size="xs"
                    variant="outline"
                    data-testid="session-agent-grant-retry-load"
                    @click="load()"
                >
                    {{ t("sessionSettings.grantRetry") }}
                </Button>
            </div>
        </Alert>

        <Empty v-else-if="!sessionId" data-testid="session-agent-grant-empty">
            <EmptyHeader>
                <EmptyTitle>{{ t("sessionSettings.grantNoSession") }}</EmptyTitle>
                <EmptyDescription>{{
                    t("sessionSettings.grantNoSessionDescription")
                }}</EmptyDescription>
            </EmptyHeader>
        </Empty>

        <template v-else-if="view && draft">
            <Alert
                v-if="!workspaceId"
                variant="info"
                data-testid="session-agent-grant-workspaceless"
            >
                {{ t("sessionSettings.grantWorkspaceless") }}
            </Alert>

            <DataTable
                :rows="summaryRows"
                :columns="summaryColumns"
                :row-key="(row: GrantSummaryRow) => row.id"
                table-class="w-full table-fixed text-sm"
                table-wrapper-class="overflow-x-auto"
                header-cell-class="px-2 py-2"
                body-cell-class="px-2 py-2"
                table-test-id="session-agent-grant-summary"
                row-class="align-top"
                data-testid="session-agent-grant-summary-wrap"
            >
                <template #cell-label="{ row }">
                    <span class="font-medium">{{ row.label }}</span>
                </template>
                <template #cell-effective="{ row }">
                    <span class="break-words">{{ row.effective }}</span>
                </template>
                <template #cell-source="{ row }">
                    <StatusBadge
                        :label="row.source"
                        tone="neutral"
                        class="h-auto min-h-5 max-w-full py-0.5 text-left whitespace-normal break-words"
                    />
                </template>
                <template #cell-boundary="{ row }">
                    <span class="text-muted-foreground">{{ row.boundary }}</span>
                </template>
                <template #cell-narrowed="{ row }">
                    <span class="text-muted-foreground">{{ row.narrowed }}</span>
                </template>
            </DataTable>

            <div class="space-y-2">
                <SessionGrantFieldEditor
                    field="mcpServers"
                    :title="t('sessionSettings.grantMcpServers')"
                    :mode="draft.mcpServers.mode"
                    :options="optionsFor('mcpServers')"
                    :selected-ids="draft.mcpServers.selected"
                    :actions-disabled="!workspaceId"
                    @update:mode="(mode) => setMode('mcpServers', mode)"
                    @update:selected-ids="(ids) => setSelected('mcpServers', ids)"
                />

                <Alert
                    v-if="toolCatalogError"
                    variant="warning"
                    data-testid="session-agent-grant-tool-catalog-error"
                >
                    {{ toolCatalogError }}
                </Alert>
                <SessionGrantFieldEditor
                    field="toolNames"
                    :title="t('sessionSettings.grantTools')"
                    :mode="draft.toolNames.mode"
                    :options="optionsFor('toolNames')"
                    :selected-ids="draft.toolNames.selected"
                    :actions-disabled="!workspaceId"
                    @update:mode="(mode) => setMode('toolNames', mode)"
                    @update:selected-ids="(ids) => setSelected('toolNames', ids)"
                />

                <SessionGrantFieldEditor
                    field="skillIds"
                    :title="t('sessionSettings.grantSkills')"
                    :mode="draft.skillIds.mode"
                    :options="optionsFor('skillIds')"
                    :selected-ids="draft.skillIds.selected"
                    :actions-disabled="!workspaceId"
                    @update:mode="(mode) => setMode('skillIds', mode)"
                    @update:selected-ids="(ids) => setSelected('skillIds', ids)"
                />

                <SessionGrantFieldEditor
                    field="credentialIds"
                    :title="t('sessionSettings.grantCredentials')"
                    :mode="draft.credentialIds.mode"
                    :options="optionsFor('credentialIds')"
                    :selected-ids="draft.credentialIds.selected"
                    :actions-disabled="!workspaceId"
                    @update:mode="(mode) => setMode('credentialIds', mode)"
                    @update:selected-ids="(ids) => setSelected('credentialIds', ids)"
                />
            </div>

            <Alert variant="info" data-testid="session-agent-grant-file-root-note">
                {{
                    t("sessionSettings.grantFileRootNote", {
                        root: fileRootLabel(),
                    })
                }}
            </Alert>

            <Alert
                v-if="view.diagnostics.length > 0"
                variant="warning"
                data-testid="session-agent-grant-diagnostics"
            >
                <ul class="space-y-1">
                    <li v-for="code in view.diagnostics" :key="code">
                        {{ diagnosticText(code) }}
                    </li>
                </ul>
            </Alert>

            <Alert
                v-if="saveError"
                variant="destructive"
                data-testid="session-agent-grant-save-error"
            >
                <div class="flex flex-wrap items-center justify-between gap-2">
                    <span>{{ saveError }}</span>
                    <Button
                        v-if="stale"
                        type="button"
                        size="xs"
                        variant="outline"
                        data-testid="session-agent-grant-reload"
                        @click="load()"
                    >
                        {{ t("sessionSettings.grantReload") }}
                    </Button>
                </div>
            </Alert>

            <div class="flex flex-wrap items-center justify-between gap-2">
                <span class="text-muted-foreground" data-testid="session-agent-grant-counts">
                    {{
                        t("sessionSettings.grantDirtyCount", {
                            count: dirtyCount,
                            revision: view.revision,
                        })
                    }}
                </span>
                <Button
                    type="button"
                    size="sm"
                    :disabled="!canWrite || !dirty || saving || stale"
                    data-testid="session-agent-grant-save"
                    @click="save"
                >
                    {{ saving ? t("sessionSettings.grantSaving") : t("sessionSettings.grantSave") }}
                </Button>
            </div>
        </template>
    </section>
</template>
