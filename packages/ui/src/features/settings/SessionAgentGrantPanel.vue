<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useRuntimeT, useT, widenTranslate } from "@/i18n/useT";
import { toast } from "vue-sonner";

import { request, workspaceHeaders } from "@/composables/api";
import { presentCauseError } from "@/lib/errorMessages";
import { shortId } from "@/lib/shortId";
import { parseCatalogMetadata } from "@/services/toolCatalog";
import { useAuthStore } from "@/stores/auth";

import { Alert } from "@/components/ui/alert";
import { StatusBadge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "@/components/ui/empty";
import { DataTable, type TableColumn } from "@/components/ui/table";
import LoadingSurface from "@/components/LoadingSurface.vue";
import SessionGrantFieldEditor from "./SessionGrantFieldEditor.vue";

import {
    FIELD_LABEL_KEYS,
    GRANT_ERROR_KEYS,
    effectiveFor as effectiveForValue,
    effectiveText as effectiveTextValue,
    freshDraft as freshDraftFrom,
    isSessionGrantView as isSessionGrantViewCheck,
    modeFromView as modeFromViewValue,
    narrowedText as narrowedTextValue,
    optionsFor as optionsForValue,
    poolFor as poolForValue,
    sourceFor as sourceForValue,
    sourceLabel as sourceLabelFrom,
    type GrantDraft,
    type GrantField,
    type GrantMode,
    type GrantOption,
    type GrantSummaryRow,
    type GrantModel,
    type McpToolRow,
    type SessionGrantView,
    type McpToolsEnvelope,
} from "./sessionAgentGrantModel";

const props = withDefaults(
    defineProps<{
        sessionId: string | null;
        workspaceId?: string;
    }>(),
    { workspaceId: "" },
);

const t = useT();
const runtimeT = useRuntimeT();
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

function grantModel(): GrantModel {
    return {
        view: view.value,
        toolCatalog: toolCatalog.value,
        skillNames: skillNames.value,
        credentialLabels: credentialLabels.value,
        t: t as GrantModel["t"],
    };
}

const isSessionGrantView = (value: unknown): value is SessionGrantView =>
    isSessionGrantViewCheck(value);
const sourceFor = (field: GrantField): string => sourceForValue(view.value, field);
const effectiveFor = (field: GrantField): string[] => effectiveForValue(view.value, field);
const modeFromView = (field: GrantField): GrantMode => modeFromViewValue(view.value, field);
const freshDraft = (value: SessionGrantView): GrantDraft => freshDraftFrom(value);
const poolFor = (field: GrantField): string[] => poolForValue(view.value, toolCatalog.value, field);

const optionsFor = (field: GrantField): GrantOption[] => optionsForValue(grantModel(), field);
const sourceLabel = (source: string): string => sourceLabelFrom(widenTranslate(t), source);
const effectiveText = (field: GrantField): string => effectiveTextValue(grantModel(), field);
const narrowedText = (field: GrantField): string => narrowedTextValue(grantModel(), field);

/**
 * Names the boundary the session selection was validated against. `available` is the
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
            label: runtimeT(FIELD_LABEL_KEYS[field]),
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
    return key ? runtimeT(key) : presentCauseError(widenTranslate(t), cause, fallback).copy;
}

function diagnosticText(code: string): string {
    const key = `sessionSettings.grantDiagnostic_${code}`;
    const translated = runtimeT(key);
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
            widenTranslate(t),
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
        loadError.value = presentCauseError(
            widenTranslate(t),
            cause,
            t("sessionSettings.grantLoadFailed"),
        ).copy;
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
