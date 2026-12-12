<script setup lang="ts">
import { computed, reactive, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { ChevronDown, ChevronUp, FileSearch, LockKeyhole } from "@lucide/vue";
import MotionStateIcon from "../../../components/MotionStateIcon.vue";
import { ApiError } from "../../../composables/api";
import { useAuthStore } from "../../../stores/auth";
import { formatDateTime } from "../../../lib/dateFormat";
import { logger } from "../../../lib/logger";
import { shortOpaqueId } from "../../../lib/settingsDisplayLabels";
import { Button } from "../../../components/ui/button";
import { Input } from "../../../components/ui/input";
import { workspaceAuditLogsApi, type WorkspaceAuditEntry } from "../workspaceAuditLogs";
import { governanceActionLabel, governanceResourceLabel } from "../workspaceGovernanceLogLabels";

const props = defineProps<{ workspaceId: string }>();

const { t } = useI18n();
const auth = useAuthStore();
const PAGE_SIZE = 20;
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

interface AuditQuery {
    action?: string;
    actorId?: string;
    from?: string;
    to?: string;
}

const draft = reactive({ action: "", actorId: "", from: "", to: "" });
const applied = ref<AuditQuery>({});
const entries = ref<WorkspaceAuditEntry[]>([]);
const page = ref(0);
const totalElements = ref(0);
const totalPages = ref(0);
const loading = ref(false);
const denied = ref(false);
const error = ref<unknown>(null);
const filterError = ref("");
const expandedIds = ref<Set<string>>(new Set());

let requestToken = 0;

function isDenied(cause: unknown): boolean {
    if (!(cause instanceof ApiError)) return false;
    return (
        cause.problem.status === 403 ||
        cause.problem.code === "FORBIDDEN" ||
        cause.problem.code === "WORKSPACE_FORBIDDEN"
    );
}

function localInstant(value: string): string | undefined {
    if (!value) return undefined;
    const parsed = new Date(value);
    return Number.isNaN(parsed.getTime()) ? undefined : parsed.toISOString();
}

function buildQuery(): AuditQuery | null {
    const action = draft.action.trim();
    const actorId = draft.actorId.trim();
    if (actorId && !UUID_PATTERN.test(actorId)) {
        filterError.value = t("settings.workspaceAuditActorInvalid");
        return null;
    }
    const from = localInstant(draft.from);
    const to = localInstant(draft.to);
    if (draft.from && !from) {
        filterError.value = t("settings.workspaceAuditRangeInvalid");
        return null;
    }
    if (draft.to && !to) {
        filterError.value = t("settings.workspaceAuditRangeInvalid");
        return null;
    }
    if (from && to && Date.parse(from) >= Date.parse(to)) {
        filterError.value = t("settings.workspaceAuditRangeInvalid");
        return null;
    }
    return {
        ...(action ? { action } : {}),
        ...(actorId ? { actorId } : {}),
        ...(from ? { from } : {}),
        ...(to ? { to } : {}),
    };
}

async function load(): Promise<void> {
    if (!props.workspaceId) return;
    const token = ++requestToken;
    loading.value = true;
    error.value = null;
    denied.value = false;
    try {
        const result = await workspaceAuditLogsApi.list(props.workspaceId, {
            ...applied.value,
            page: page.value,
            size: PAGE_SIZE,
        });
        if (token !== requestToken) return;
        entries.value = result.entries;
        totalElements.value = result.totalElements;
        totalPages.value = result.totalPages;
        page.value = result.totalPages === 0 ? 0 : Math.min(result.page, result.totalPages - 1);
    } catch (cause) {
        if (token !== requestToken) return;
        entries.value = [];
        totalElements.value = 0;
        totalPages.value = 0;
        if (isDenied(cause)) {
            denied.value = true;
        } else {
            logger.warn("workspace_governance_log_load_failed", cause);
            error.value = cause;
        }
    } finally {
        if (token === requestToken) loading.value = false;
    }
}

function resetState(): void {
    applied.value = {};
    draft.action = "";
    draft.actorId = "";
    draft.from = "";
    draft.to = "";
    filterError.value = "";
    expandedIds.value = new Set();
    page.value = 0;
    entries.value = [];
    totalElements.value = 0;
    totalPages.value = 0;
    error.value = null;
    denied.value = false;
}

function applyFilters(): void {
    filterError.value = "";
    const query = buildQuery();
    if (query === null) return;
    applied.value = query;
    page.value = 0;
    expandedIds.value = new Set();
    void load();
}

function resetFilters(): void {
    resetState();
    void load();
}

function retryLoad(): void {
    void load();
}

function changePage(delta: number): void {
    const next = page.value + delta;
    if (loading.value || next < 0 || next >= totalPages.value) return;
    page.value = next;
    expandedIds.value = new Set();
    void load();
}

function toggleDetail(id: string): void {
    const next = new Set(expandedIds.value);
    if (next.has(id)) next.delete(id);
    else next.add(id);
    expandedIds.value = next;
}

function actionLabel(entry: WorkspaceAuditEntry): string {
    return governanceActionLabel(t, entry.action);
}

function resourceLabel(entry: WorkspaceAuditEntry): string {
    const type = governanceResourceLabel(t, entry.resourceType);
    const id = shortOpaqueId(entry.resourceId);
    if (type && id) return `${type} · ${id}`;
    return type || id || t("settings.workspaceAuditNoResource");
}

function actorLabel(entry: WorkspaceAuditEntry): string {
    const actorId = entry.actorUserId;
    if (!actorId) return t("settings.workspaceAuditSystemActor");
    if (actorId === auth.user?.id) {
        return auth.user?.name || auth.user?.username || auth.user?.email || shortOpaqueId(actorId);
    }
    return shortOpaqueId(actorId);
}

function actorTitle(entry: WorkspaceAuditEntry): string | undefined {
    return entry.actorUserId ?? undefined;
}

function detailText(entry: WorkspaceAuditEntry): string {
    return entry.detail || t("settings.workspaceAuditNoDetail");
}

function timeLabel(value: string): string {
    return formatDateTime(value, t("settings.auditNotAvailable"));
}

function isExpanded(id: string): boolean {
    return expandedIds.value.has(id);
}

const hasEntries = computed(() => entries.value.length > 0);

watch(
    () => props.workspaceId,
    (workspaceId) => {
        resetState();
        if (workspaceId) void load();
    },
    { immediate: true },
);
</script>

<template>
    <section data-testid="workspace-governance-log" class="min-w-0 space-y-4">
        <header class="flex flex-wrap items-end justify-between gap-3">
            <div class="min-w-0">
                <h2 class="text-xl font-semibold tracking-tight">
                    {{ t("settings.workspaceAuditTitle") }}
                </h2>
                <p class="mt-1 text-sm text-muted-foreground">
                    {{ t("settings.workspaceAuditDesc") }}
                </p>
            </div>
            <span
                v-if="!denied && !error"
                class="text-xs text-muted-foreground"
                data-testid="workspace-audit-count"
            >
                {{ t("settings.workspaceAuditCount", { count: totalElements }) }}
            </span>
        </header>

        <form
            class="grid gap-3 rounded-lg border bg-card p-3 md:grid-cols-2 xl:grid-cols-4"
            data-testid="workspace-audit-filters"
            data-form-kind="filter"
            @submit.prevent="applyFilters"
        >
            <label class="grid min-w-0 gap-1 text-xs text-muted-foreground">
                <span>{{ t("settings.workspaceAuditAction") }}</span>
                <Input
                    v-model="draft.action"
                    data-testid="workspace-audit-filter-action"
                    :placeholder="t('settings.workspaceAuditActionPlaceholder')"
                />
            </label>
            <label class="grid min-w-0 gap-1 text-xs text-muted-foreground">
                <span>{{ t("settings.workspaceAuditActor") }}</span>
                <Input
                    v-model="draft.actorId"
                    data-testid="workspace-audit-filter-actor"
                    :placeholder="t('settings.workspaceAuditActorPlaceholder')"
                />
            </label>
            <label class="grid min-w-0 gap-1 text-xs text-muted-foreground">
                <span>{{ t("settings.workspaceAuditFrom") }}</span>
                <Input
                    v-model="draft.from"
                    type="datetime-local"
                    step="1"
                    data-testid="workspace-audit-filter-from"
                />
            </label>
            <label class="grid min-w-0 gap-1 text-xs text-muted-foreground">
                <span>{{ t("settings.workspaceAuditTo") }}</span>
                <Input
                    v-model="draft.to"
                    type="datetime-local"
                    step="1"
                    data-testid="workspace-audit-filter-to"
                />
            </label>
            <div class="flex flex-wrap items-center gap-2 md:col-span-2 xl:col-span-4">
                <Button type="submit" size="sm" data-testid="workspace-audit-apply">
                    {{ t("settings.workspaceAuditApply") }}
                </Button>
                <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="workspace-audit-reset"
                    @click="resetFilters"
                >
                    {{ t("settings.workspaceAuditReset") }}
                </Button>
                <span
                    v-if="filterError"
                    role="alert"
                    data-testid="workspace-audit-filter-error"
                    class="text-xs text-destructive"
                >
                    {{ filterError }}
                </span>
            </div>
        </form>

        <div
            v-if="loading"
            role="status"
            data-testid="workspace-audit-loading"
            class="flex items-center gap-2 rounded-lg border bg-card px-4 py-6 text-sm text-muted-foreground"
        >
            <MotionStateIcon state="running" class="size-4" />
            {{ t("common.loading") }}
        </div>

        <div
            v-else-if="denied"
            data-testid="workspace-audit-denied"
            class="flex items-start gap-3 rounded-lg border border-dashed bg-muted/30 px-4 py-5"
        >
            <LockKeyhole class="mt-0.5 size-5 shrink-0 text-muted-foreground" aria-hidden="true" />
            <div class="min-w-0">
                <p class="text-sm font-medium text-foreground">
                    {{ t("settings.workspaceAuditDenied") }}
                </p>
            </div>
        </div>

        <div
            v-else-if="error"
            role="alert"
            data-testid="workspace-audit-failed"
            class="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-destructive/30 bg-background px-4 py-3 text-sm text-destructive"
        >
            <span class="min-w-0">{{ t("settings.workspaceAuditLoadFailed") }}</span>
            <Button
                variant="outline"
                size="sm"
                data-testid="workspace-audit-retry"
                @click="retryLoad"
            >
                {{ t("settings.workspaceAuditRetry") }}
            </Button>
        </div>

        <div
            v-else-if="!hasEntries"
            data-testid="workspace-audit-empty"
            class="rounded-lg border bg-card px-4 py-10 text-center text-sm text-muted-foreground"
        >
            <FileSearch class="mx-auto mb-2 size-5" aria-hidden="true" />
            {{ t("settings.workspaceAuditEmpty") }}
        </div>

        <template v-else>
            <ul
                class="divide-y divide-border rounded-lg border bg-card"
                data-testid="workspace-audit-list"
            >
                <li
                    v-for="entry in entries"
                    :key="entry.id"
                    class="px-3 py-3"
                    :data-testid="`workspace-audit-entry-${entry.id}`"
                >
                    <div class="flex flex-wrap items-start justify-between gap-2">
                        <div class="min-w-0 flex-1">
                            <p
                                class="truncate text-sm font-medium"
                                :data-audit-action="entry.action"
                            >
                                {{ actionLabel(entry) }}
                            </p>
                            <div
                                class="mt-1 flex flex-wrap gap-x-3 gap-y-1 text-xs text-muted-foreground"
                            >
                                <span :data-audit-resource-type="entry.resourceType ?? undefined"
                                    >{{ t("settings.workspaceAuditResource") }}:
                                    {{ resourceLabel(entry) }}</span
                                >
                                <span :title="actorTitle(entry)">
                                    {{ t("settings.workspaceAuditActor") }}: {{ actorLabel(entry) }}
                                </span>
                                <span>{{ timeLabel(entry.createdAt) }}</span>
                                <span
                                    v-if="!entry.requestId"
                                    :data-testid="`workspace-audit-request-missing-${entry.id}`"
                                >
                                    {{ t("settings.auditRequestId") }}:
                                    {{ t("settings.workspaceAuditRequestIdMissing") }}
                                </span>
                                <div v-else class="inline-flex min-w-0 items-baseline gap-1">
                                    {{ t("settings.auditRequestId") }}:
                                    <details
                                        class="inline-block min-w-0"
                                        :data-testid="`workspace-audit-request-${entry.id}`"
                                    >
                                        <summary
                                            class="cursor-pointer underline underline-offset-2 hover:no-underline focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                                        >
                                            {{ t("settings.workspaceAuditRequestIdShow") }}
                                        </summary>
                                        <code
                                            class="mt-1 block max-w-full rounded bg-muted px-2 py-1 font-mono break-all select-all"
                                            :data-testid="`workspace-audit-request-value-${entry.id}`"
                                            >{{ entry.requestId }}</code
                                        >
                                    </details>
                                </div>
                            </div>
                        </div>
                        <Button
                            type="button"
                            variant="ghost"
                            size="sm"
                            class="shrink-0"
                            :aria-expanded="isExpanded(entry.id)"
                            :aria-controls="`workspace-audit-detail-${entry.id}`"
                            :data-testid="`workspace-audit-detail-toggle-${entry.id}`"
                            @click="toggleDetail(entry.id)"
                        >
                            <ChevronUp
                                v-if="isExpanded(entry.id)"
                                class="size-3.5"
                                aria-hidden="true"
                            />
                            <ChevronDown v-else class="size-3.5" aria-hidden="true" />
                            {{
                                isExpanded(entry.id)
                                    ? t("settings.workspaceAuditHideDetail")
                                    : t("settings.workspaceAuditShowDetail")
                            }}
                        </Button>
                    </div>
                    <div
                        v-if="isExpanded(entry.id)"
                        :id="`workspace-audit-detail-${entry.id}`"
                        :data-testid="`workspace-audit-detail-${entry.id}`"
                        class="mt-3 rounded-md border bg-muted/30 px-3 py-2"
                    >
                        <dl class="grid gap-1 text-xs text-muted-foreground">
                            <div class="flex min-w-0 gap-2">
                                <dt class="shrink-0">
                                    {{ t("settings.workspaceAuditRawAction") }}
                                </dt>
                                <dd class="min-w-0 font-mono break-all select-all">
                                    {{ entry.action }}
                                </dd>
                            </div>
                            <div v-if="entry.resourceType" class="flex min-w-0 gap-2">
                                <dt class="shrink-0">
                                    {{ t("settings.workspaceAuditRawResource") }}
                                </dt>
                                <dd class="min-w-0 font-mono break-all select-all">
                                    {{ entry.resourceType }}
                                </dd>
                            </div>
                            <div v-if="entry.requestId" class="flex min-w-0 gap-2">
                                <dt class="shrink-0">{{ t("settings.auditRequestId") }}</dt>
                                <dd class="min-w-0 font-mono break-all select-all">
                                    {{ entry.requestId }}
                                </dd>
                            </div>
                            <div v-if="entry.resourceId" class="flex min-w-0 gap-2">
                                <dt class="shrink-0">{{ t("settings.workspaceAuditResource") }}</dt>
                                <dd class="min-w-0 font-mono break-all select-all">
                                    {{ entry.resourceId }}
                                </dd>
                            </div>
                        </dl>
                        <p
                            data-testid="workspace-audit-detail-body"
                            class="mt-2 text-sm break-words whitespace-pre-wrap"
                        >
                            {{ detailText(entry) }}
                        </p>
                    </div>
                </li>
            </ul>
            <footer
                class="flex items-center justify-between rounded-lg border bg-card px-3 py-2 text-xs text-muted-foreground"
            >
                <Button
                    variant="ghost"
                    size="sm"
                    :disabled="page === 0 || loading"
                    data-testid="workspace-audit-previous"
                    @click="changePage(-1)"
                >
                    {{ t("settings.auditPrevious") }}
                </Button>
                <span>{{ page + 1 }} / {{ Math.max(totalPages, 1) }}</span>
                <Button
                    variant="ghost"
                    size="sm"
                    :disabled="page + 1 >= totalPages || loading"
                    data-testid="workspace-audit-next"
                    @click="changePage(1)"
                >
                    {{ t("settings.auditNext") }}
                </Button>
            </footer>
        </template>
    </section>
</template>
