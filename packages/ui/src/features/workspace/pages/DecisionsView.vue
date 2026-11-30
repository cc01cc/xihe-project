<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRoute } from "vue-router";
import { useI18n } from "vue-i18n";
import { Download, LoaderCircle, Plus, RefreshCw } from "@lucide/vue";
import { apiRaw, request, workspaceHeaders } from "../../../composables/api";
import { formatDateTime } from "../../../lib/dateFormat";
import { presentCauseError } from "../../../lib/errorMessages";
import { shortId } from "../../../lib/shortId";
import { Button } from "../../../components/ui/button";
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

const copy = {
    title: "决策记录",
    description: "待裁定 / 已生效未落实 / 到期复核；生效但没挂 task 的决策会在这里显式告警。",
    create: "新建决策",
    refresh: "刷新",
    export: "导出",
    loading: "决策加载中…",
    loadFailed: "决策加载失败",
    emptyPending: "暂无待裁定决策",
    emptyPendingDesc: "新建一条 proposed 决策，确认后再由工作区管理员裁定生效。",
    emptyUnfulfilled: "没有已生效未落实的决策",
    emptyUnfulfilledDesc: "所有已生效决策都挂了至少一个 task 引用。",
    emptyReview: "没有到期复核项",
    emptyReviewDesc: "到达 revisitWhen / deferUntil 的生效决策会出现在这里。",
    projectKey: "项目线",
    visibility: "可见性",
    workspace: "工作区",
    private: "私有",
    decided: "裁定",
    refs: "引用",
    noRefs: "无引用",
    evidence: "证据",
    options: "备选",
    unfulfilledWarning: "已生效但没挂 task —— 这条决策还没有落在执行物上。",
    reviewWarning: "已到复核时间 —— 请确认继续有效、被取代或作废。",
    effective: "裁定生效",
    void: "作废",
    voidReason: "作废理由（可选）",
    confirmVoid: "确认作废",
    cancel: "取消",
    createTitle: "标题",
    summary: "正文/结论",
    projectKeyField: "项目线标签",
    refsField: "引用（每行 type:id）",
    replacesField: "取代的决策 id（逗号分隔）",
    evidenceField: "证据（每行一条）",
    optionsField: "被否决的备选（每行一条）",
    revisitField: "复核时间",
    deferField: "推迟到",
    save: "提交为 proposed",
    saving: "提交中…",
    createFailed: "创建失败",
    required: "标题与正文必填",
    exportFailed: "导出失败",
    statusProposed: "待裁定",
    statusEffective: "已生效",
    statusVoided: "已作废",
    statusSuperseded: "已被取代",
} as const;

const SCREENS: Array<{ id: ScreenId; label: string; emptyTitle: string; emptyDesc: string }> = [
    {
        id: "pending",
        label: "待裁定",
        emptyTitle: copy.emptyPending,
        emptyDesc: copy.emptyPendingDesc,
    },
    {
        id: "unfulfilled",
        label: "已生效未落实",
        emptyTitle: copy.emptyUnfulfilled,
        emptyDesc: copy.emptyUnfulfilledDesc,
    },
    {
        id: "review",
        label: "到期复核",
        emptyTitle: copy.emptyReview,
        emptyDesc: copy.emptyReviewDesc,
    },
];

const STATUS_LABELS: Record<DecisionStatus, string> = {
    proposed: copy.statusProposed,
    effective: copy.statusEffective,
    voided: copy.statusVoided,
    superseded: copy.statusSuperseded,
};

const STATUS_CLASSES: Record<DecisionStatus, string> = {
    proposed: "border-amber-500/40 bg-amber-500/10 text-amber-800 dark:text-amber-300",
    effective: "border-emerald-500/40 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300",
    voided: "border-border bg-muted text-muted-foreground line-through",
    superseded: "border-border bg-transparent text-muted-foreground",
};

const route = useRoute();
const { t } = useI18n();
const workspaceId = computed(() => String(route.params.workspaceId ?? "").trim());
const decisions = ref<DecisionRow[] | null>(null);
const loading = ref(false);
const error = ref("");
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
    error.value = "";
    actionError.value = "";
    try {
        const rows = await request<DecisionRow[]>(
            `/workspaces/${encodeURIComponent(workspace)}/decisions`,
            { headers: workspaceHeaders(workspace) },
        );
        decisions.value = Array.isArray(rows) ? rows : [];
    } catch (cause) {
        decisions.value = null;
        error.value = cause instanceof Error ? cause.message : String(cause);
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
    createError.value = "";
    if (!form.value.title.trim() || !form.value.summary.trim()) {
        createError.value = copy.required;
        return;
    }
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
        createError.value = presentCauseError(t, cause, copy.createFailed).copy;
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
        actionError.value = presentCauseError(t, cause, copy.createFailed).copy;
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
        error.value = copy.exportFailed;
    } finally {
        exporting.value = false;
    }
}

function statusLabel(status: DecisionStatus): string {
    return STATUS_LABELS[status];
}

function statusClass(status: DecisionStatus): string {
    return STATUS_CLASSES[status];
}

function refsText(row: DecisionRow): string {
    return row.refs.length === 0
        ? copy.noRefs
        : row.refs.map((entry) => `${entry.type}:${entry.id}`).join(" · ");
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
                        class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                        maxlength="200"
                    />
                </label>
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ copy.projectKeyField }}</span>
                    <input
                        v-model="form.projectKey"
                        class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                        maxlength="80"
                    />
                </label>
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ copy.visibility }}</span>
                    <select
                        v-model="form.visibility"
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
                        type="datetime-local"
                        class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    />
                </label>
            </div>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ copy.summary }}</span>
                <textarea
                    v-model="form.summary"
                    class="min-h-24 rounded-md border border-border bg-background px-2 py-1.5 text-sm"
                    maxlength="20000"
                />
            </label>
            <div class="grid gap-3 sm:grid-cols-2">
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ copy.refsField }}</span>
                    <textarea
                        v-model="form.refs"
                        class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 font-mono text-xs"
                    />
                </label>
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ copy.replacesField }}</span>
                    <textarea
                        v-model="form.replaces"
                        class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 font-mono text-xs"
                    />
                </label>
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ copy.evidenceField }}</span>
                    <textarea
                        v-model="form.evidence"
                        class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 text-xs"
                    />
                </label>
                <label class="flex flex-col gap-1 text-xs">
                    <span>{{ copy.optionsField }}</span>
                    <textarea
                        v-model="form.options"
                        class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 text-xs"
                    />
                </label>
            </div>
            <p v-if="createError" class="text-xs text-destructive" role="alert">
                {{ createError }}
            </p>
            <div class="flex justify-end gap-2">
                <Button variant="ghost" size="sm" @click="showCreate = false">{{
                    copy.cancel
                }}</Button>
                <Button size="sm" :disabled="createBusy" @click="createDecision">
                    {{ createBusy ? copy.saving : copy.save }}
                </Button>
            </div>
        </div>

        <div v-if="loading" class="flex items-center gap-2 text-sm text-muted-foreground">
            <LoaderCircle class="size-4 animate-spin" aria-hidden="true" />
            {{ copy.loading }}
        </div>
        <div
            v-else-if="error"
            class="flex items-center gap-2 text-sm text-destructive"
            role="alert"
        >
            <span>{{ copy.loadFailed }}</span>
            <Button variant="outline" size="sm" @click="load">{{ t("common.retry") }}</Button>
        </div>
        <Tabs v-else v-model="screen" class="min-h-0 flex-1">
            <p v-if="actionError" class="text-sm text-destructive" role="alert">
                {{ actionError }}
            </p>
            <TabsList class="w-fit">
                <TabsTrigger v-for="item in SCREENS" :key="item.id" :value="item.id">
                    {{ item.label }}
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
                        <EmptyTitle>{{ item.emptyTitle }}</EmptyTitle>
                        <EmptyDescription>{{ item.emptyDesc }}</EmptyDescription>
                    </EmptyHeader>
                </Empty>
                <div v-else class="flex flex-col gap-2">
                    <article
                        v-for="row in rowsFor(item.id)"
                        :key="row.id"
                        class="flex flex-col gap-2 rounded-lg border border-border bg-card p-3"
                        :data-testid="`decision-${row.id}`"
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
                            <span>{{ copy.refs }}: {{ refsText(row) }}</span>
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
