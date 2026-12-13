<script setup lang="ts">
import { computed, onMounted } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { useRouter } from "vue-router";
import { CalendarClock, RefreshCw } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { Button } from "../../components/ui/button";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../components/ui/collapsible";
import { formatDateTime } from "../../lib/dateFormat";
import { shortId } from "../../lib/shortId";
import {
    useScheduledTasksStore,
    type ScheduledTaskOverviewRow,
} from "../../features/workspace/stores/scheduledTasks";
import { WORKSPACE_PICKER_PATH } from "../../lib/routes";
import { navigateToWorkspacePicker } from "../../lib/workspacePickerNavigation";
import type { ScheduledTask, ScheduledTaskStatus } from "../../types";

const t = useT();
const runtimeT = useRuntimeT();
const router = useRouter();
const store = useScheduledTasksStore();

const rows = computed(() => store.overviewRows);
const initialLoading = computed(
    () => store.overviewLoading && !store.overviewLoaded && rows.value.length === 0,
);

const STATUS_LABEL_KEYS: Record<ScheduledTaskStatus, string> = {
    scheduled: "workspace.scheduledTasks.statusScheduled",
    firing: "workspace.scheduledTasks.statusFiring",
    missed: "workspace.scheduledTasks.statusMissed",
    expired: "workspace.scheduledTasks.statusExpired",
    completed: "workspace.scheduledTasks.statusCompleted",
    cancelled: "workspace.scheduledTasks.statusCancelled",
};

const STATUS_BADGE_CLS: Record<ScheduledTaskStatus, string> = {
    scheduled: "border-sky-500/40 bg-sky-500/10 text-sky-700 dark:text-sky-300",
    firing: "border-emerald-500/40 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300",
    missed: "border-amber-500/40 bg-amber-500/10 text-amber-800 dark:text-amber-300",
    expired: "border-destructive/40 bg-background text-destructive",
    completed: "border-border bg-muted text-foreground/60",
    cancelled: "border-border bg-transparent text-muted-foreground line-through",
};

function statusLabel(status: ScheduledTaskStatus): string {
    return runtimeT(STATUS_LABEL_KEYS[status]);
}

function formatInZone(iso: string | null, timeZone: string): string {
    if (!iso) return t("workspace.scheduledTasks.nextFireNone");
    const date = new Date(iso);
    if (Number.isNaN(date.getTime())) return t("workspace.scheduledTasks.nextFireNone");
    try {
        return formatDateTime(date, undefined, { timeZone, seconds: false });
    } catch {
        return formatDateTime(date, undefined, { seconds: false });
    }
}

function nextFireText(task: ScheduledTask): string {
    if (task.status === "firing") return t("workspace.scheduledTasks.nextFireRunning");
    if (task.status === "missed") return t("workspace.scheduledTasks.nextFireStopped");
    if (task.status === "completed" || task.status === "cancelled") {
        return t("workspace.scheduledTasks.nextFireNone");
    }
    return formatInZone(task.nextFireAt, task.timezone);
}

function triggerText(task: ScheduledTask): string {
    if (task.triggerKind === "cron") {
        const prefix = t("workspace.scheduledTasks.triggerCron");
        return task.cronExpr ? `${prefix} · ${task.cronExpr}` : prefix;
    }
    if (task.triggerKind === "interval") {
        return t("workspace.scheduledTasks.triggerInterval");
    }
    return t("workspace.scheduledTasks.triggerDelay");
}

function targetText(task: ScheduledTask): string {
    const kind =
        task.targetKind === "session_wakeup"
            ? t("workspace.scheduledTasks.targetSession")
            : t("workspace.scheduledTasks.targetJob");
    return task.targetSessionId ? `${kind} · ${shortId(task.targetSessionId)}` : kind;
}

function creatorLabel(task: ScheduledTask): string {
    return task.createdBy.type === "agent"
        ? t("workspace.scheduledTasks.creatorAgent")
        : t("workspace.scheduledTasks.creatorHuman");
}

function workspaceLabel(row: ScheduledTaskOverviewRow): string {
    if (!row.workspaceId) return "—";
    return store.overviewWorkspaceNames[row.workspaceId] || shortId(row.workspaceId);
}

function workspacePath(row: ScheduledTaskOverviewRow): string {
    return row.workspaceId
        ? `/workbench/${encodeURIComponent(row.workspaceId)}/scheduled-tasks`
        : "/workbench";
}

function taskLabel(task: ScheduledTask): string {
    return task.prompt || task.cronExpr || shortId(task.id);
}

function load(force = false) {
    void store.fetchScheduledTaskOverview({ force });
}

function openWorkspacePicker(): void {
    navigateToWorkspacePicker(router);
}

onMounted(() => load());
</script>

<template>
    <main
        id="main-content"
        tabindex="-1"
        class="flex min-h-0 flex-1 flex-col overflow-y-auto bg-card"
        data-testid="scheduled-tasks-page"
    >
        <header class="border-b">
            <div
                class="mx-auto flex w-full max-w-6xl flex-wrap items-start justify-between gap-4 px-6 pt-4 pb-3"
            >
                <div>
                    <h1 class="text-2xl leading-tight font-semibold tracking-tight">
                        {{ t("workspace.scheduledTasks.overviewTitle") }}
                    </h1>
                    <p class="mt-1 max-w-3xl text-sm text-muted-foreground">
                        {{ t("workspace.scheduledTasks.overviewSubtitle") }}
                    </p>
                </div>
                <Button
                    variant="outline"
                    size="sm"
                    data-testid="scheduled-tasks-overview-refresh"
                    :disabled="store.overviewLoading"
                    @click="load(true)"
                >
                    <LoaderCircle
                        v-if="store.overviewLoading"
                        class="mr-1 size-3.5"
                        aria-hidden="true"
                    />
                    <RefreshCw v-else class="mr-1 size-3.5" aria-hidden="true" />
                    {{ t("workspace.scheduledTasks.refresh") }}
                </Button>
            </div>
        </header>

        <div class="mx-auto w-full max-w-6xl px-6 py-4">
            <div
                v-if="store.overviewError && rows.length === 0"
                class="rounded-lg border border-destructive/40 p-6 text-sm text-destructive"
                data-testid="scheduled-tasks-overview-error"
            >
                <p data-testid="scheduled-tasks-overview-error-copy" role="alert">
                    {{ store.overviewError.copy }}
                </p>
                <Collapsible v-if="store.overviewError.code || store.overviewError.technicalDetail">
                    <CollapsibleTrigger as-child>
                        <button
                            type="button"
                            data-testid="scheduled-tasks-overview-error-detail-toggle"
                            class="mt-2 rounded text-xs text-muted-foreground underline underline-offset-2"
                        >
                            {{ t("errors.technicalDetail") }}
                        </button>
                    </CollapsibleTrigger>
                    <CollapsibleContent>
                        <p
                            v-if="store.overviewError.code"
                            class="mt-1 text-xs text-muted-foreground"
                        >
                            {{ t("errors.errorCodeLabel") }}
                            <code
                                class="select-all rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px] text-foreground"
                                data-testid="scheduled-tasks-overview-error-code"
                            >
                                {{ store.overviewError.code }}
                            </code>
                        </p>
                        <pre
                            v-if="store.overviewError.technicalDetail"
                            class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                            >{{ store.overviewError.technicalDetail }}</pre>
                    </CollapsibleContent>
                </Collapsible>
                <Button
                    variant="outline"
                    size="sm"
                    class="mt-3"
                    data-testid="scheduled-tasks-overview-retry"
                    @click="load(true)"
                >
                    {{ t("workspace.scheduledTasks.retry") }}
                </Button>
            </div>

            <div
                v-else-if="initialLoading"
                class="rounded-lg border p-6 text-sm text-muted-foreground"
                data-testid="scheduled-tasks-overview-loading"
            >
                <LoaderCircle class="mr-1 inline-block size-4" aria-hidden="true" />
                {{ t("workspace.scheduledTasks.loading") }}
            </div>

            <div
                v-else-if="rows.length === 0"
                class="rounded-lg border p-12 text-center text-muted-foreground"
                data-testid="scheduled-tasks-overview-empty"
            >
                <CalendarClock class="mx-auto size-8 opacity-60" aria-hidden="true" />
                <h2 class="mt-3 font-medium text-foreground">
                    {{ t("workspace.scheduledTasks.emptyTitle") }}
                </h2>
                <p class="mx-auto mt-1 max-w-lg text-sm">
                    {{ t("workspace.scheduledTasks.emptyDescription") }}
                </p>
                <Button as-child variant="outline" size="sm" class="mt-4">
                    <a
                        :href="WORKSPACE_PICKER_PATH"
                        data-testid="scheduled-tasks-overview-empty-action"
                        @click.prevent="openWorkspacePicker"
                    >
                        {{ t("resources.workspaceMissing.action") }}
                    </a>
                </Button>
            </div>

            <template v-else>
                <div
                    v-if="store.overviewError"
                    class="mb-4 rounded-md border border-destructive/40 px-3 py-2 text-sm text-destructive"
                    data-testid="scheduled-tasks-overview-stale-error"
                >
                    {{ store.overviewError.copy }}
                </div>

                <div
                    class="hidden overflow-x-auto rounded-lg border md:block"
                    data-testid="scheduled-tasks-overview-table"
                >
                    <table class="w-full min-w-[980px] border-collapse text-sm">
                        <thead>
                            <tr
                                class="border-b text-left text-xs font-medium text-muted-foreground"
                            >
                                <th class="px-4 py-2.5">
                                    {{ t("workspaceNav.workspaceContainer") }}
                                </th>
                                <th class="px-4 py-2.5">
                                    {{ t("workspace.scheduledTasks.colTask") }}
                                </th>
                                <th class="px-4 py-2.5">
                                    {{ t("workspace.scheduledTasks.colTrigger") }}
                                </th>
                                <th class="px-4 py-2.5">
                                    {{ t("workspace.scheduledTasks.colTarget") }}
                                </th>
                                <th class="px-4 py-2.5">
                                    {{ t("workspace.scheduledTasks.colStatus") }}
                                </th>
                                <th class="px-4 py-2.5">
                                    {{ t("workspace.scheduledTasks.colNextFire") }}
                                </th>
                                <th class="px-4 py-2.5">
                                    {{ t("workspace.scheduledTasks.colCreator") }}
                                </th>
                            </tr>
                        </thead>
                        <tbody>
                            <tr
                                v-for="row in rows"
                                :key="`${row.workspaceId ?? 'none'}:${row.task.id}`"
                                class="border-b last:border-b-0"
                                data-testid="scheduled-tasks-overview-row"
                            >
                                <td class="px-4 py-3 align-top">
                                    <router-link
                                        :to="workspacePath(row)"
                                        class="font-mono text-xs text-foreground underline underline-offset-2"
                                        :title="row.workspaceId ?? undefined"
                                        data-testid="scheduled-tasks-overview-workspace-link"
                                    >
                                        {{ workspaceLabel(row) }}
                                    </router-link>
                                </td>
                                <td class="max-w-72 px-4 py-3 align-top">
                                    <p class="truncate font-medium" :title="taskLabel(row.task)">
                                        {{ taskLabel(row.task) }}
                                    </p>
                                    <p class="truncate font-mono text-xs text-muted-foreground">
                                        {{ shortId(row.task.id) }}
                                    </p>
                                </td>
                                <td class="px-4 py-3 align-top text-muted-foreground">
                                    {{ triggerText(row.task) }}
                                </td>
                                <td class="px-4 py-3 align-top text-muted-foreground">
                                    {{ targetText(row.task) }}
                                </td>
                                <td class="px-4 py-3 align-top">
                                    <span
                                        class="inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-xs font-medium"
                                        :class="STATUS_BADGE_CLS[row.task.status]"
                                        data-testid="scheduled-tasks-overview-status"
                                    >
                                        <span
                                            class="size-1.5 rounded-full bg-current"
                                            aria-hidden="true"
                                        />
                                        {{ statusLabel(row.task.status) }}
                                    </span>
                                </td>
                                <td class="px-4 py-3 align-top">
                                    <p>{{ nextFireText(row.task) }}</p>
                                    <p class="text-xs text-muted-foreground">
                                        {{ row.task.timezone }}
                                    </p>
                                </td>
                                <td class="px-4 py-3 align-top">
                                    <p class="text-muted-foreground">
                                        {{ row.task.createdBy.name || "—" }}
                                    </p>
                                    <span
                                        class="mt-1 inline-block rounded-full border bg-muted px-1.5 py-0.5 text-xs text-foreground/60"
                                        :class="
                                            row.task.createdBy.type === 'agent'
                                                ? 'border-sky-500/40 bg-sky-500/10 text-sky-700 dark:text-sky-300'
                                                : ''
                                        "
                                    >
                                        {{ creatorLabel(row.task) }}
                                    </span>
                                </td>
                            </tr>
                        </tbody>
                    </table>
                </div>

                <div class="space-y-3 md:hidden" data-testid="scheduled-tasks-overview-cards">
                    <article
                        v-for="row in rows"
                        :key="`${row.workspaceId ?? 'none'}:${row.task.id}`"
                        class="rounded-lg border p-4"
                        data-testid="scheduled-tasks-overview-card"
                    >
                        <div class="flex items-start justify-between gap-3">
                            <div class="min-w-0">
                                <router-link
                                    :to="workspacePath(row)"
                                    class="font-mono text-xs text-muted-foreground underline underline-offset-2"
                                    :title="row.workspaceId ?? undefined"
                                >
                                    {{ workspaceLabel(row) }}
                                </router-link>
                                <p class="mt-1 break-words font-medium">
                                    {{ taskLabel(row.task) }}
                                </p>
                            </div>
                            <span
                                class="inline-flex shrink-0 items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-xs font-medium"
                                :class="STATUS_BADGE_CLS[row.task.status]"
                            >
                                <span class="size-1.5 rounded-full bg-current" aria-hidden="true" />
                                {{ statusLabel(row.task.status) }}
                            </span>
                        </div>
                        <dl class="mt-3 space-y-1.5 text-xs text-muted-foreground">
                            <div class="flex items-start justify-between gap-3">
                                <dt>{{ t("workspace.scheduledTasks.colTrigger") }}</dt>
                                <dd class="text-right">{{ triggerText(row.task) }}</dd>
                            </div>
                            <div class="flex items-start justify-between gap-3">
                                <dt>{{ t("workspace.scheduledTasks.colTarget") }}</dt>
                                <dd class="text-right">{{ targetText(row.task) }}</dd>
                            </div>
                            <div class="flex items-start justify-between gap-3">
                                <dt>{{ t("workspace.scheduledTasks.colNextFire") }}</dt>
                                <dd class="text-right">
                                    {{ nextFireText(row.task) }} · {{ row.task.timezone }}
                                </dd>
                            </div>
                            <div class="flex items-start justify-between gap-3">
                                <dt>{{ t("workspace.scheduledTasks.colCreator") }}</dt>
                                <dd class="text-right">
                                    {{ row.task.createdBy.name || "—" }} ·
                                    {{ creatorLabel(row.task) }}
                                </dd>
                            </div>
                        </dl>
                    </article>
                </div>
            </template>
        </div>
    </main>
</template>
