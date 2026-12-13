<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from "vue";
import { useRoute } from "vue-router";
import { useRuntimeT, useT, widenTranslate } from "@/i18n/useT";
import { Download, Plus, RefreshCw } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { apiRaw, request, workspaceHeaders } from "../../../composables/api";
import { formatDateTime } from "../../../lib/dateFormat";
import type { EntityPeekProjection } from "../../../lib/entityPeek";
import type { EntityRef } from "../../../lib/entityRoutes";
import {
    presentCauseError,
    presentLocalError,
    type ErrorPresentation,
} from "../../../lib/errorMessages";
import { validateField, type FormFieldRuleId } from "../../../lib/formValidation";
import { shortId } from "../../../lib/shortId";
import { focusIdFor, parseFocusTarget } from "../../../lib/entityRoutes";
import { useFocusTarget } from "../../../composables/useFocusTarget";
import { Button } from "../../../components/ui/button";
import EntityPeekTrigger from "../../../components/EntityPeekTrigger.vue";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../../components/ui/collapsible";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "../../../components/ui/empty";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "../../../components/ui/tabs";

type DecisionStatus = "proposed" | "effective" | "voided" | "superseded";
type DecisionVisibility = "private" | "workspace";
type ScreenId = "pending" | "unfulfilled" | "review";

interface DecisionRef {
    type: string;
    id: string;
}

interface DecisionRow {
    id: string;
    workspaceId: string;
    projectKey: string | null;
    title: string;
    summary: string;
    status: DecisionStatus;
    visibility: DecisionVisibility;
    decidedBy: string | null;
    decidedByType: string | null;
    decidedAt: string | null;
    replaces: string[];
    revisitWhen: string | null;
    deferUntil: string | null;
    refs: DecisionRef[];
    evidence: string[];
    optionsConsidered: string[];
    createdBy: string;
    createdByType: string;
    createdAt: string;
    updatedAt: string;
    voidReason: string | null;
    unfulfilled: boolean;
    reviewDue: boolean;
}

const t = useT();
const runtimeT = useRuntimeT();

const copy = computed(() => ({
    title: t("workspaceDecisions.title"),
    description: t("workspaceDecisions.description"),
    create: t("workspaceDecisions.create"),
    refresh: t("workspaceDecisions.refresh"),
    export: t("workspaceDecisions.export"),
    loading: t("workspaceDecisions.loading"),
    loadFailed: t("workspaceDecisions.loadFailed"),
    emptyPending: t("workspaceDecisions.emptyPending"),
    emptyPendingDesc: t("workspaceDecisions.emptyPendingDesc"),
    emptyUnfulfilled: t("workspaceDecisions.emptyUnfulfilled"),
    emptyUnfulfilledDesc: t("workspaceDecisions.emptyUnfulfilledDesc"),
    emptyReview: t("workspaceDecisions.emptyReview"),
    emptyReviewDesc: t("workspaceDecisions.emptyReviewDesc"),
    projectKey: t("workspaceDecisions.projectKey"),
    visibility: t("workspaceDecisions.visibility"),
    workspace: t("workspaceDecisions.workspace"),
    private: t("workspaceDecisions.private"),
    decided: t("workspaceDecisions.decided"),
    refs: t("workspaceDecisions.refs"),
    noRefs: t("workspaceDecisions.noRefs"),
    evidence: t("workspaceDecisions.evidence"),
    options: t("workspaceDecisions.options"),
    unfulfilledWarning: t("workspaceDecisions.unfulfilledWarning"),
    reviewWarning: t("workspaceDecisions.reviewWarning"),
    effective: t("workspaceDecisions.effective"),
    void: t("workspaceDecisions.void"),
    voidReason: t("workspaceDecisions.voidReason"),
    confirmVoid: t("workspaceDecisions.confirmVoid"),
    cancel: t("workspaceDecisions.cancel"),
    createTitle: t("workspaceDecisions.titleField"),
    summary: t("workspaceDecisions.summary"),
    projectKeyField: t("workspaceDecisions.projectKeyField"),
    refsField: t("workspaceDecisions.refsField"),
    replacesField: t("workspaceDecisions.replacesField"),
    evidenceField: t("workspaceDecisions.evidenceField"),
    optionsField: t("workspaceDecisions.optionsField"),
    revisitField: t("workspaceDecisions.revisitField"),
    deferField: t("workspaceDecisions.deferField"),
    save: t("workspaceDecisions.save"),
    saving: t("workspaceDecisions.saving"),
    createFailed: t("workspaceDecisions.createFailed"),
    required: t("workspaceDecisions.required"),
    exportFailed: t("workspaceDecisions.exportFailed"),
    statusProposed: t("workspaceDecisions.statusProposed"),
    statusEffective: t("workspaceDecisions.statusEffective"),
    statusVoided: t("workspaceDecisions.statusVoided"),
    statusSuperseded: t("workspaceDecisions.statusSuperseded"),
}));

const SCREENS: Array<{
    id: ScreenId;
    labelKey: string;
    emptyTitleKey: string;
    emptyDescKey: string;
}> = [
    {
        id: "pending",
        labelKey: "workspaceDecisions.statusProposed",
        emptyTitleKey: "workspaceDecisions.emptyPending",
        emptyDescKey: "workspaceDecisions.emptyPendingDesc",
    },
    {
        id: "unfulfilled",
        labelKey: "workspaceDecisions.tabUnfulfilled",
        emptyTitleKey: "workspaceDecisions.emptyUnfulfilled",
        emptyDescKey: "workspaceDecisions.emptyUnfulfilledDesc",
    },
    {
        id: "review",
        labelKey: "workspaceDecisions.tabReview",
        emptyTitleKey: "workspaceDecisions.emptyReview",
        emptyDescKey: "workspaceDecisions.emptyReviewDesc",
    },
];

const STATUS_LABELS: Record<DecisionStatus, string> = {
    proposed: "workspaceDecisions.statusProposed",
    effective: "workspaceDecisions.statusEffective",
    voided: "workspaceDecisions.statusVoided",
    superseded: "workspaceDecisions.statusSuperseded",
};

const STATUS_CLASSES: Record<DecisionStatus, string> = {
    proposed: "border-amber-500/40 bg-amber-500/10 text-amber-800 dark:text-amber-300",
    effective: "border-emerald-500/40 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300",
    voided: "border-border bg-muted text-muted-foreground line-through",
    superseded: "border-border bg-transparent text-muted-foreground",
};

const route = useRoute();
const workspaceId = computed(() => String(route.params.workspaceId ?? "").trim());
const focusedDecisionId = computed(() => focusIdFor(parseFocusTarget(route.query), "decision"));
const decisions = ref<DecisionRow[] | null>(null);
const loading = ref(false);
const error = ref<ErrorPresentation | null>(null);
const screen = ref<ScreenId>("pending");
const showCreate = ref(false);
const createBusy = ref(false);
const createError = ref("");
const actionBusy = ref("");
const actionError = ref("");
const voidTarget = ref("");
const voidReason = ref("");
const exporting = ref(false);
const form = ref({
    projectKey: "",
    title: "",
    summary: "",
    visibility: "workspace" as DecisionVisibility,
    replaces: "",
    refs: "",
    evidence: "",
    options: "",
    revisitWhen: "",
    deferUntil: "",
});

const tried = ref(false);
/** 一字段一行：ruleId + 取值；错误行按字段名取 showError / primaryIssue。 */
const fieldCheck = (ruleId: FormFieldRuleId, read: () => string) =>
    computed(() => validateField(ruleId, read(), { touched: tried.value }));
const checks = {
    title: fieldCheck("text.required.medium", () => form.value.title),
    projectKey: fieldCheck("text.optional.medium", () => form.value.projectKey),
    visibility: fieldCheck("select.required", () => form.value.visibility),
    revisit: fieldCheck("text.optional.medium", () => form.value.revisitWhen),
    summary: fieldCheck("textarea.required.20000", () => form.value.summary),
    refs: fieldCheck("textarea.optional.2000", () => form.value.refs),
    replaces: fieldCheck("textarea.optional.2000", () => form.value.replaces),
    evidence: fieldCheck("textarea.optional.20000", () => form.value.evidence),
    options: fieldCheck("textarea.optional.20000", () => form.value.options),
};
const submitGate = computed(() => Object.values(checks).some((c) => c.value.submitDisabled));

const counts = computed(() => ({
    pending: decisions.value?.filter((row) => row.status === "proposed").length ?? 0,
    unfulfilled:
        decisions.value?.filter((row) => row.status === "effective" && row.unfulfilled).length ?? 0,
    review:
        decisions.value?.filter((row) => row.status === "effective" && row.reviewDue).length ?? 0,
}));

function matchesScreen(row: DecisionRow, id: ScreenId): boolean {
    if (id === "pending") return row.status === "proposed";
    if (id === "unfulfilled") return row.status === "effective" && row.unfulfilled;
    return row.status === "effective" && row.reviewDue;
}

function rowsFor(id: ScreenId): DecisionRow[] {
    return (decisions.value ?? []).filter((row) => matchesScreen(row, id));
}

async function load(): Promise<void> {
    const workspace = workspaceId.value;
    if (!workspace) {
        decisions.value = [];
        return;
    }
    loading.value = true;
    error.value = null;
    actionError.value = "";
    try {
        const rows = await request<DecisionRow[]>(
            `/workspaces/${encodeURIComponent(workspace)}/decisions`,
            { headers: workspaceHeaders(workspace) },
        );
        decisions.value = Array.isArray(rows) ? rows : [];
        prepareFocusedScreen();
    } catch (cause) {
        decisions.value = null;
        error.value = presentCauseError(widenTranslate(t), cause, copy.value.loadFailed);
    } finally {
        loading.value = false;
    }
}

function splitLines(value: string): string[] {
    return value
        .split(/\r?\n/)
        .map((line) => line.trim())
        .filter((line) => line.length > 0);
}

function parseRefs(value: string): DecisionRef[] {
    return splitLines(value).map((line) => {
        const separator = line.indexOf(":");
        if (separator <= 0) return { type: "", id: line };
        return { type: line.slice(0, separator).trim(), id: line.slice(separator + 1).trim() };
    });
}

function parseReplaces(value: string): string[] {
    return value
        .split(/[\s,]+/)
        .map((item) => item.trim())
        .filter((item) => item.length > 0);
}

function toIso(value: string): string | null {
    if (!value) return null;
    const parsed = new Date(value);
    return Number.isNaN(parsed.getTime()) ? null : parsed.toISOString();
}

async function createDecision(): Promise<void> {
    tried.value = true;
    createError.value = "";
    if (submitGate.value) return;
    createBusy.value = true;
    try {
        await request(`/workspaces/${encodeURIComponent(workspaceId.value)}/decisions`, {
            method: "POST",
            headers: workspaceHeaders(workspaceId.value),
            body: JSON.stringify({
                projectKey: form.value.projectKey.trim() || null,
                title: form.value.title.trim(),
                summary: form.value.summary,
                visibility: form.value.visibility,
                replaces: parseReplaces(form.value.replaces),
                revisitWhen: toIso(form.value.revisitWhen),
                deferUntil: toIso(form.value.deferUntil),
                refs: parseRefs(form.value.refs),
                evidence: splitLines(form.value.evidence),
                optionsConsidered: splitLines(form.value.options),
            }),
        });
        form.value = {
            projectKey: "",
            title: "",
            summary: "",
            visibility: "workspace",
            replaces: "",
            refs: "",
            evidence: "",
            options: "",
            revisitWhen: "",
            deferUntil: "",
        };
        showCreate.value = false;
        await load();
    } catch (cause) {
        createError.value = presentCauseError(
            widenTranslate(t),
            cause,
            copy.value.createFailed,
        ).copy;
    } finally {
        createBusy.value = false;
    }
}

async function changeState(id: string, action: "effective" | "voided"): Promise<void> {
    actionBusy.value = id;
    actionError.value = "";
    try {
        await request(
            `/workspaces/${encodeURIComponent(workspaceId.value)}/decisions/${encodeURIComponent(id)}/${action}`,
            {
                method: "POST",
                headers: workspaceHeaders(workspaceId.value),
                body:
                    action === "voided" ? JSON.stringify({ reason: voidReason.value }) : undefined,
            },
        );
        voidTarget.value = "";
        voidReason.value = "";
        await load();
    } catch (cause) {
        actionError.value = presentCauseError(
            widenTranslate(t),
            cause,
            copy.value.createFailed,
        ).copy;
    } finally {
        actionBusy.value = "";
    }
}

async function exportDecisions(): Promise<void> {
    exporting.value = true;
    try {
        const response = await apiRaw(
            `/workspaces/${encodeURIComponent(workspaceId.value)}/decisions/export`,
            { headers: workspaceHeaders(workspaceId.value) },
        );
        const text = await response.text();
        const url = URL.createObjectURL(new Blob([text], { type: "application/json" }));
        const anchor = document.createElement("a");
        anchor.href = url;
        anchor.download = `decisions-${workspaceId.value}.json`;
        document.body.append(anchor);
        anchor.click();
        anchor.remove();
        URL.revokeObjectURL(url);
    } catch {
        error.value = presentLocalError(copy.value.exportFailed);
    } finally {
        exporting.value = false;
    }
}

function screenForDecision(id: string): ScreenId | null {
    const row = (decisions.value ?? []).find((item) => item.id === id);
    if (!row) return null;
    const matched = SCREENS.find((item) => matchesScreen(row, item.id));
    return matched?.id ?? null;
}

function prepareFocusedScreen(): void {
    const id = focusedDecisionId.value;
    if (!id) return;
    const targetScreen = screenForDecision(id);
    if (targetScreen) screen.value = targetScreen;
    void nextTick(() => applyFocusedDecision());
}

const {
    highlightedId: highlightedDecisionId,
    apply: applyFocusedDecision,
    reset: resetFocusedDecision,
} = useFocusTarget({
    kind: "decision",
    query: () => route.query,
    ready: () => !loading.value && error.value === null && decisions.value !== null,
    selector: (id) => `[data-testid="decision-${CSS.escape(id)}"]`,
});

watch(focusedDecisionId, () => {
    if (!focusedDecisionId.value) resetFocusedDecision();
    else {
        prepareFocusedScreen();
        void applyFocusedDecision();
    }
});

watch([screen, loading, decisions], () => {
    void applyFocusedDecision();
});

function statusLabel(status: DecisionStatus): string {
    return runtimeT(STATUS_LABELS[status]);
}

function statusClass(status: DecisionStatus): string {
    return STATUS_CLASSES[status];
}

function decisionPeek(row: DecisionRow): EntityPeekProjection {
    return {
        kind: "decision",
        id: row.id,
        workspaceId: workspaceId.value || row.workspaceId,
        title: row.title,
        subtitle: row.projectKey,
        statusLabel: statusLabel(row.status),
        summary: row.summary,
        timeLabel: row.decidedAt ? formatDateTime(row.decidedAt) : null,
        participants: row.decidedBy ? [shortId(row.decidedBy)] : [],
        refs: row.refs
            .filter(
                (
                    entry,
                ): entry is typeof entry & {
                    type: "task" | "decision" | "calendar" | "announcement" | "session";
                } =>
                    ["task", "decision", "calendar", "announcement", "session"].includes(
                        entry.type,
                    ),
            )
            .map((entry) => ({
                kind: entry.type,
                id: entry.id,
                workspaceId: row.workspaceId,
            })),
    };
}

const DECISION_REF_KINDS = ["task", "decision", "calendar", "announcement", "session"] as const;
type DecisionRefKind = (typeof DECISION_REF_KINDS)[number];

function decisionRefKind(type: string): DecisionRefKind | null {
    return (DECISION_REF_KINDS as readonly string[]).includes(type)
        ? (type as DecisionRefKind)
        : null;
}

interface LinkedDecisionRef {
    key: string;
    label: string;
    entity: EntityRef;
    peek: EntityPeekProjection;
}

function linkedRefs(row: DecisionRow): LinkedDecisionRef[] {
    const workspace = row.workspaceId || workspaceId.value;
    const linked: LinkedDecisionRef[] = [];
    for (const entry of row.refs) {
        const kind = decisionRefKind(entry.type);
        const id = entry.id.trim();
        if (!kind || id.length === 0) continue;
        const label = `${entry.type}:${shortId(entry.id)}`;
        linked.push({
            key: `${entry.type}:${entry.id}`,
            label,
            entity: { kind, id, workspaceId: workspace },
            peek: { kind, id, workspaceId: workspace, title: label },
        });
    }
    return linked;
}

function plainRefs(row: DecisionRow): Array<{ key: string; label: string }> {
    return row.refs
        .filter((entry) => !decisionRefKind(entry.type) || entry.id.trim().length === 0)
        .map((entry) => ({
            key: `${entry.type}:${entry.id}`,
            label: `${entry.type}:${shortId(entry.id)}`,
        }));
}

watch(workspaceId, () => {
    void load();
});

onMounted(() => {
    void load();
});
</script>

<template>
    <section
        class="flex h-full min-h-0 flex-col gap-4 overflow-y-auto p-6"
        data-testid="decisions-page"
    >
        <header class="flex flex-wrap items-start justify-between gap-2">
            <div class="min-w-0">
                <h1 class="text-lg font-semibold">{{ copy.title }}</h1>
                <p class="mt-1 max-w-3xl text-sm text-muted-foreground">{{ copy.description }}</p>
            </div>
            <div class="flex shrink-0 flex-wrap items-center gap-1.5">
                <Button variant="ghost" size="sm" @click="load">
                    <RefreshCw class="size-3.5" aria-hidden="true" />
                    {{ copy.refresh }}
                </Button>
                <Button variant="outline" size="sm" :disabled="exporting" @click="exportDecisions">
                    <Download class="size-3.5" aria-hidden="true" />
                    {{ copy.export }}
                </Button>
                <Button size="sm" @click="showCreate = !showCreate">
                    <Plus class="size-3.5" aria-hidden="true" />
                    {{ copy.create }}
                </Button>
            </div>
        </header>

        <div
            v-if="showCreate"
            class="flex flex-col gap-3 rounded-lg border border-border bg-card p-4"
            data-testid="decisions-create"
        >
            <div class="grid gap-3 sm:grid-cols-2">
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ copy.createTitle }}</span>
                    <input
                        v-model="form.title"
                        data-form-field="text.required.medium"
                        class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                        maxlength="200"
                    />
                    <p
                        v-if="checks.title.value.showError"
                        class="text-xs text-destructive"
                        data-testid="decisions-form-title-error"
                    >
                        {{ t(checks.title.value.primaryIssue!.messageKey) }}
                    </p>
                </label>
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ copy.projectKeyField }}</span>
                    <input
                        v-model="form.projectKey"
                        data-form-field="text.optional.medium"
                        class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                        maxlength="80"
                    />
                    <p
                        v-if="checks.projectKey.value.showError"
                        class="text-xs text-destructive"
                        data-testid="decisions-form-project-key-error"
                    >
                        {{ t(checks.projectKey.value.primaryIssue!.messageKey) }}
                    </p>
                </label>
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ copy.visibility }}</span>
                    <select
                        v-model="form.visibility"
                        data-form-field="select.required"
                        class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    >
                        <option value="workspace">{{ copy.workspace }}</option>
                        <option value="private">{{ copy.private }}</option>
                    </select>
                </label>
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ copy.revisitField }}</span>
                    <input
                        v-model="form.revisitWhen"
                        data-form-field="text.optional.medium"
                        type="datetime-local"
                        class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    />
                    <p
                        v-if="checks.visibility.value.showError"
                        class="text-xs text-destructive"
                        data-testid="decisions-form-visibility-error"
                    >
                        {{ t(checks.visibility.value.primaryIssue!.messageKey) }}
                    </p>
                    <p
                        v-if="checks.revisit.value.showError"
                        class="text-xs text-destructive"
                        data-testid="decisions-form-revisit-error"
                    >
                        {{ t(checks.revisit.value.primaryIssue!.messageKey) }}
                    </p>
                </label>
            </div>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ copy.summary }}</span>
                <textarea
                    v-model="form.summary"
                    data-form-field="textarea.required.20000"
                    class="min-h-24 rounded-md border border-border bg-background px-2 py-1.5 text-sm"
                    maxlength="20000"
                />
                <p
                    v-if="checks.summary.value.showError"
                    class="text-xs text-destructive"
                    data-testid="decisions-form-summary-error"
                >
                    {{ t(checks.summary.value.primaryIssue!.messageKey) }}
                </p>
            </label>
            <div class="grid gap-3 sm:grid-cols-2">
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ copy.refsField }}</span>
                    <textarea
                        v-model="form.refs"
                        data-form-field="textarea.optional.2000"
                        class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 font-mono text-xs"
                    />
                    <p
                        v-if="checks.refs.value.showError"
                        class="text-xs text-destructive"
                        data-testid="decisions-form-refs-error"
                    >
                        {{ t(checks.refs.value.primaryIssue!.messageKey) }}
                    </p>
                </label>
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ copy.replacesField }}</span>
                    <textarea
                        v-model="form.replaces"
                        data-form-field="textarea.optional.2000"
                        class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 font-mono text-xs"
                    />
                    <p
                        v-if="checks.replaces.value.showError"
                        class="text-xs text-destructive"
                        data-testid="decisions-form-replaces-error"
                    >
                        {{ t(checks.replaces.value.primaryIssue!.messageKey) }}
                    </p>
                </label>
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ copy.evidenceField }}</span>
                    <textarea
                        v-model="form.evidence"
                        data-form-field="textarea.optional.20000"
                        class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 text-xs"
                    />
                    <p
                        v-if="checks.evidence.value.showError"
                        class="text-xs text-destructive"
                        data-testid="decisions-form-evidence-error"
                    >
                        {{ t(checks.evidence.value.primaryIssue!.messageKey) }}
                    </p>
                </label>
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ copy.optionsField }}</span>
                    <textarea
                        v-model="form.options"
                        data-form-field="textarea.optional.20000"
                        class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 text-xs"
                    />
                    <p
                        v-if="checks.options.value.showError"
                        class="text-xs text-destructive"
                        data-testid="decisions-form-options-error"
                    >
                        {{ t(checks.options.value.primaryIssue!.messageKey) }}
                    </p>
                </label>
            </div>
            <p v-if="createError" class="text-xs text-destructive" role="alert">
                {{ createError }}
            </p>
            <div class="flex justify-end gap-2">
                <Button variant="ghost" size="sm" @click="showCreate = false">{{
                    copy.cancel
                }}</Button>
                <Button
                    size="sm"
                    :disabled="createBusy || submitGate"
                    data-testid="decisions-form-save"
                    @click="createDecision"
                >
                    {{ createBusy ? copy.saving : copy.save }}
                </Button>
            </div>
        </div>

        <div v-if="loading" class="flex items-center gap-2 text-sm text-muted-foreground">
            <LoaderCircle class="size-4" aria-hidden="true" />
            {{ copy.loading }}
        </div>
        <div v-else-if="error" class="flex flex-col gap-2 text-sm text-destructive" role="alert">
            <p>{{ error.copy }}</p>
            <Collapsible v-if="error.code || error.technicalDetail">
                <CollapsibleTrigger as-child>
                    <button
                        type="button"
                        class="w-fit rounded text-xs text-muted-foreground underline underline-offset-2"
                    >
                        {{ t("errors.technicalDetail") }}
                    </button>
                </CollapsibleTrigger>
                <CollapsibleContent>
                    <p v-if="error.code" class="mt-1 text-xs text-muted-foreground">
                        {{ t("errors.errorCodeLabel") }}
                        <code
                            class="select-all rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px] text-foreground"
                            >{{ error.code }}</code
                        >
                    </p>
                    <pre
                        v-if="error.technicalDetail"
                        class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                        >{{ error.technicalDetail }}</pre>
                </CollapsibleContent>
            </Collapsible>
            <Button variant="outline" size="sm" @click="load">{{ t("common.retry") }}</Button>
        </div>
        <Tabs v-else v-model="screen" class="min-h-0 flex-1">
            <p v-if="actionError" class="text-sm text-destructive" role="alert">
                {{ actionError }}
            </p>
            <TabsList class="w-fit">
                <TabsTrigger v-for="item in SCREENS" :key="item.id" :value="item.id">
                    {{ runtimeT(item.labelKey) }}
                    <span class="ml-1 text-xs tabular-nums text-muted-foreground">
                        {{ counts[item.id] }}
                    </span>
                </TabsTrigger>
            </TabsList>
            <TabsContent v-for="item in SCREENS" :key="item.id" :value="item.id" class="mt-3">
                <Empty
                    v-if="rowsFor(item.id).length === 0"
                    :data-testid="`decisions-empty-${item.id}`"
                >
                    <EmptyHeader>
                        <EmptyTitle>{{ runtimeT(item.emptyTitleKey) }}</EmptyTitle>
                        <EmptyDescription>{{ runtimeT(item.emptyDescKey) }}</EmptyDescription>
                    </EmptyHeader>
                </Empty>
                <div v-else class="flex flex-col gap-2">
                    <article
                        v-for="row in rowsFor(item.id)"
                        :key="row.id"
                        class="flex flex-col gap-2 rounded-lg border bg-card p-3 transition-colors"
                        :class="
                            highlightedDecisionId === row.id
                                ? 'border-primary ring-2 ring-primary/40'
                                : 'border-border'
                        "
                        :data-testid="`decision-${row.id}`"
                        :data-focused="highlightedDecisionId === row.id ? 'true' : undefined"
                    >
                        <div class="flex flex-wrap items-center gap-2">
                            <h2 class="min-w-0 flex-1 truncate text-sm font-semibold">
                                {{ row.title }}
                            </h2>
                            <span
                                v-if="row.projectKey"
                                class="rounded border border-border bg-muted px-1.5 py-0.5 text-[11px] text-muted-foreground"
                            >
                                {{ row.projectKey }}
                            </span>
                            <EntityPeekTrigger
                                class="shrink-0"
                                :ref-value="{
                                    kind: 'decision',
                                    id: row.id,
                                    workspaceId: row.workspaceId,
                                }"
                                :projection="decisionPeek(row)"
                                :label="t('common.entityPeek.preview')"
                                trigger-class="rounded border px-1.5 py-0.5 text-[11px] text-muted-foreground underline-offset-2 hover:bg-accent hover:underline focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                                data-testid="decision-peek"
                            />
                            <span
                                v-if="row.visibility === 'private'"
                                class="rounded border border-border px-1.5 py-0.5 text-[11px] text-muted-foreground"
                            >
                                {{ copy.private }}
                            </span>
                            <span
                                class="rounded border px-1.5 py-0.5 text-[11px]"
                                :class="statusClass(row.status)"
                            >
                                {{ statusLabel(row.status) }}
                            </span>
                        </div>
                        <p class="whitespace-pre-wrap text-sm text-foreground/90">
                            {{ row.summary }}
                        </p>
                        <div
                            v-if="row.unfulfilled"
                            class="rounded border border-amber-500/40 bg-amber-500/10 px-2 py-1 text-xs text-amber-800 dark:text-amber-300"
                        >
                            {{ copy.unfulfilledWarning }}
                        </div>
                        <div
                            v-if="row.reviewDue"
                            class="rounded border border-sky-500/40 bg-sky-500/10 px-2 py-1 text-xs text-sky-800 dark:text-sky-300"
                        >
                            {{ copy.reviewWarning }}
                        </div>
                        <div
                            class="flex flex-wrap gap-x-4 gap-y-1 text-[11px] text-muted-foreground"
                        >
                            <div class="inline-flex flex-wrap items-center gap-1.5">
                                <span>{{ copy.refs }}:</span>
                                <span v-if="row.refs.length === 0" class="text-muted-foreground">
                                    {{ copy.noRefs }}
                                </span>
                                <template v-else>
                                    <EntityPeekTrigger
                                        v-for="ref in linkedRefs(row)"
                                        :key="ref.key"
                                        :ref-value="ref.entity"
                                        :projection="ref.peek"
                                        trigger-class="rounded border px-1.5 py-0.5 font-mono text-[11px] text-muted-foreground underline-offset-2 hover:bg-accent hover:underline focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                                        :data-testid="`decision-ref-${ref.key}`"
                                    >
                                        {{ ref.label }}
                                    </EntityPeekTrigger>
                                    <span
                                        v-for="ref in plainRefs(row)"
                                        :key="ref.key"
                                        class="font-mono"
                                        :title="ref.label"
                                    >
                                        {{ ref.label }}
                                    </span>
                                </template>
                            </div>
                            <span v-if="row.decidedBy">
                                {{ copy.decided }}: {{ shortId(row.decidedBy) }}
                                {{ row.decidedAt ? formatDateTime(row.decidedAt) : "" }}
                            </span>
                            <span v-if="row.revisitWhen">
                                {{ copy.revisitField }}: {{ formatDateTime(row.revisitWhen) }}
                            </span>
                            <span v-if="row.deferUntil">
                                {{ copy.deferField }}: {{ formatDateTime(row.deferUntil) }}
                            </span>
                            <span v-if="row.voidReason">{{ row.voidReason }}</span>
                        </div>
                        <div class="flex flex-wrap justify-end gap-1.5">
                            <Button
                                v-if="row.status === 'proposed'"
                                size="sm"
                                :disabled="actionBusy === row.id"
                                @click="changeState(row.id, 'effective')"
                            >
                                {{ copy.effective }}
                            </Button>
                            <Button
                                v-if="row.status === 'effective'"
                                variant="outline"
                                size="sm"
                                :disabled="actionBusy === row.id"
                                @click="voidTarget = voidTarget === row.id ? '' : row.id"
                            >
                                {{ copy.void }}
                            </Button>
                        </div>
                        <div
                            v-if="voidTarget === row.id"
                            class="flex flex-col gap-2 rounded border border-border/60 bg-muted/20 p-2"
                        >
                            <textarea
                                v-model="voidReason"
                                class="min-h-14 rounded-md border border-border bg-background px-2 py-1 text-xs"
                                :placeholder="copy.voidReason"
                                maxlength="2000"
                            />
                            <div class="flex justify-end gap-2">
                                <Button variant="ghost" size="sm" @click="voidTarget = ''">
                                    {{ copy.cancel }}
                                </Button>
                                <Button size="sm" @click="changeState(row.id, 'voided')">
                                    {{ copy.confirmVoid }}
                                </Button>
                            </div>
                        </div>
                    </article>
                </div>
            </TabsContent>
        </Tabs>
    </section>
</template>
