<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { useRoute } from "vue-router";
import { useT, widenTranslate, useRuntimeT } from "@/i18n/useT";
import { toast } from "vue-sonner";
import { useAuthStore } from "../../../stores/auth";
import { formatDateTime } from "../../../lib/dateFormat";
import { logger } from "../../../lib/logger";
import { shortId } from "../../../lib/shortId";
import {
    canManageScheduledTask,
    scheduledTaskErrorText,
    useScheduledTasksStore,
} from "../stores/scheduledTasks";
import { useWorkspaceSSE } from "../composables/useWorkspaceSSE";
import ScheduledTaskCreateDialog from "../components/ScheduledTaskCreateDialog.vue";
import ScheduledTasksFilters from "../components/ScheduledTasksFilters.vue";
import ScheduledTasksPlaceholders from "../components/ScheduledTasksPlaceholders.vue";
import ScheduledTaskPostponeDialog from "../components/ScheduledTaskPostponeDialog.vue";
import { Button } from "../../../components/ui/button";
import {
    AlertDialog,
    AlertDialogContent,
    AlertDialogHeader,
    AlertDialogTitle,
    AlertDialogDescription,
    AlertDialogFooter,
    AlertDialogCancel,
} from "../../../components/ui/alert-dialog";
import { Plus, RefreshCw } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";

import type { ScheduledTask, ScheduledTaskStatus } from "../../../types";

const route = useRoute(),
    auth = useAuthStore(),
    store = useScheduledTasksStore();
const t = useT();
const runtimeT = useRuntimeT();

const workspaceId = computed(() => {
    const fromRoute = String(route.params.workspaceId ?? "").trim();
    return fromRoute || auth.currentWorkspaceId || "";
});

const showCreateDialog = ref(false),
    postponeTarget = ref<ScheduledTask | null>(null),
    removeTarget = ref<ScheduledTask | null>(null),
    cancelTarget = ref<ScheduledTask | null>(null),
    disposeError = ref(""),
    // 30s 时钟驱动「延迟剩余」倒计时显示（纯 UI，不参与请求节流）。
    now = ref(Date.now());
const clock = setInterval(() => {
    now.value = Date.now();
}, 30_000);
onBeforeUnmount(() => clearInterval(clock));

type StatusFilter = "all" | "active" | "pending" | "done";
const filter = ref<StatusFilter>("all");

const ACTIVE: ReadonlySet<ScheduledTaskStatus> = new Set(["scheduled", "firing"]);
const PENDING: ReadonlySet<ScheduledTaskStatus> = new Set(["missed", "expired"]);
const DONE: ReadonlySet<ScheduledTaskStatus> = new Set(["completed", "cancelled"]);

function matchesFilter(task: ScheduledTask): boolean {
    if (filter.value === "all") return true;
    if (filter.value === "active") return ACTIVE.has(task.status);
    if (filter.value === "pending") return PENDING.has(task.status);
    return DONE.has(task.status);
}

const visibleTasks = computed(() => store.tasks.filter(matchesFilter));
const filterCounts = computed(() => ({
    all: store.tasks.length,
    active: countFor("active"),
    pending: countFor("pending"),
    done: countFor("done"),
}));
const placeholderVisible = computed(
    () => store.tasks.length === 0 || visibleTasks.value.length === 0,
);

function countFor(kind: Exclude<StatusFilter, "all">): number {
    const set = kind === "active" ? ACTIVE : kind === "pending" ? PENDING : DONE;
    return store.tasks.filter((task) => set.has(task.status)).length;
}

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
    // 本档底面是 bg-muted（oklch 0.93），muted-foreground 在其上 4.286 不达标。
    // 与 CodeBlock / ProcessRow 同一族：--muted-foreground 对 --background(4.816)、--card(5.031)
    // 都合格，只与 --muted 这一对不够；换 token 要动 5 个调色板 + 暗色，属设计系统级，
    // 因此只做用法侧换成 text-foreground/60（对 muted 4.903）。
    completed: "border-border bg-muted text-foreground/60",
    cancelled: "border-border bg-transparent text-muted-foreground line-through",
};

function statusLabel(status: ScheduledTaskStatus): string {
    return runtimeT(STATUS_LABEL_KEYS[status]);
}

const MISSED_REASON_KEYS: Record<string, string> = {
    overdue_grace: "workspace.scheduledTasks.reasonOverdue",
    dispatch_failed: "workspace.scheduledTasks.reasonDispatchFailed",
    target_gone: "workspace.scheduledTasks.reasonTargetGone",
};

function reasonText(task: ScheduledTask): string {
    if (task.status === "expired") return t("workspace.scheduledTasks.reasonExpiredTtl");
    if (task.missedReason && MISSED_REASON_KEYS[task.missedReason]) {
        return runtimeT(MISSED_REASON_KEYS[task.missedReason]);
    }
    return "";
}

function formatInZone(iso: string | null, timeZone: string): string {
    if (!iso) return t("workspace.scheduledTasks.nextFireNone");
    const date = new Date(iso);
    if (Number.isNaN(date.getTime())) return t("workspace.scheduledTasks.nextFireNone");
    try {
        // 指定时区渲染（其余面一律本地时区）；locale 仍走当前界面语言。
        return formatDateTime(date, undefined, { timeZone, seconds: false });
    } catch {
        // 无效 IANA 时区（后端已拒创建；存量行防御）→ 回退本地时间。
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

function delayRemainingText(task: ScheduledTask): string {
    if (task.triggerKind !== "delay_once" || !task.nextFireAt) return "";
    const remainingMs = new Date(task.nextFireAt).getTime() - now.value;
    if (Number.isNaN(remainingMs) || remainingMs <= 0) return "";
    const totalSeconds = Math.floor(remainingMs / 1000),
        hours = Math.floor(totalSeconds / 3600),
        minutes = Math.floor((totalSeconds % 3600) / 60),
        seconds = totalSeconds % 60,
        pad = (n: number) => String(n).padStart(2, "0");
    return `${pad(hours)}:${pad(minutes)}:${pad(seconds)}`;
}

function triggerText(task: ScheduledTask): string {
    if (task.triggerKind === "cron") {
        const prefix = t("workspace.scheduledTasks.triggerCron");
        return task.cronExpr ? `${prefix} · ${task.cronExpr}` : prefix;
    }
    // interval is a first-class kind. The read DTO is the frozen 17-field contract and
    // therefore carries no intervalSeconds, so the period itself is not rendered here — only the
    // kind. (The create form is where the period is chosen.)
    if (task.triggerKind === "interval") {
        return t("workspace.scheduledTasks.triggerInterval");
    }
    const remaining = delayRemainingText(task);
    const prefix = t("workspace.scheduledTasks.triggerDelay");
    return remaining
        ? `${prefix} · ${t("workspace.scheduledTasks.delayRemaining")} ${remaining}`
        : prefix;
}

function targetText(task: ScheduledTask): string {
    const kind =
        task.targetKind === "session_wakeup"
            ? t("workspace.scheduledTasks.targetSession")
            : t("workspace.scheduledTasks.targetJob");
    return task.targetSessionId ? `${kind} · ${shortId(task.targetSessionId)}` : kind;
}

function creatorLabel(task: ScheduledTask): string {
    if (task.createdBy.type === "agent") return t("workspace.scheduledTasks.creatorAgent");
    return t("workspace.scheduledTasks.creatorHuman");
}

function canManage(task: ScheduledTask): boolean {
    return canManageScheduledTask(task, auth.user);
}

const manageHint = computed(() => t("workspace.scheduledTasks.actionForbidden"));

async function load(force = false) {
    if (!workspaceId.value) return;
    await store.fetchScheduledTasks(workspaceId.value, { force });
}

// 横幅统一在 AppLayout；这里仍保留订阅（实时刷新任务投影）。
useWorkspaceSSE(workspaceId, {
    onEvent: (event) => store.applyWorkspaceEvent(workspaceId.value, event),
});

watch(
    workspaceId,
    () => {
        if (workspaceId.value) void load(true);
    },
    { immediate: true },
);

function refreshAfterDispose() {
    void load(true);
}

function requireWrite(): boolean {
    if (auth.canWriteWorkspace) return true;
    toast.error(t("workspace.viewerReadOnly"));
    return false;
}

async function handleRerun(task: ScheduledTask) {
    if (!requireWrite()) return;
    if (store.mutatingTaskId) return;
    disposeError.value = "";
    try {
        await store.rerunTask(workspaceId.value, task);
        toast.success(t("workspace.scheduledTasks.rerunStarted"));
        refreshAfterDispose();
    } catch (cause) {
        logger.warn("Rerun scheduled task failed", cause);
        disposeError.value = scheduledTaskErrorText(widenTranslate(t), cause);
        toast.error(disposeError.value);
    }
}

async function handleRemove() {
    if (!requireWrite()) return;
    const task = removeTarget.value;
    if (!task || store.mutatingTaskId) return;
    disposeError.value = "";
    try {
        const result = await store.removeTask(workspaceId.value, task);
        toast.success(
            result.changed
                ? t("workspace.scheduledTasks.removeDone")
                : t("workspace.scheduledTasks.removeUnchanged"),
        );
        removeTarget.value = null;
        refreshAfterDispose();
    } catch (cause) {
        logger.warn("Remove scheduled task failed", cause);
        disposeError.value = scheduledTaskErrorText(widenTranslate(t), cause);
        toast.error(disposeError.value);
    }
}

async function handleCancel() {
    if (!requireWrite()) return;
    const task = cancelTarget.value;
    if (!task || store.mutatingTaskId) return;
    disposeError.value = "";
    try {
        await store.cancelTask(workspaceId.value, task);
        toast.success(t("workspace.scheduledTasks.cancelDone"));
        cancelTarget.value = null;
        refreshAfterDispose();
    } catch (cause) {
        logger.warn("Cancel scheduled task failed", cause);
        disposeError.value = scheduledTaskErrorText(widenTranslate(t), cause);
        toast.error(disposeError.value);
    }
}

function openCreate() {
    if (!requireWrite() || !workspaceId.value) return;
    showCreateDialog.value = true;
}
</script>

<template>
    <section class="min-h-full bg-background px-4 py-8 sm:px-8">
        <div class="mx-auto max-w-5xl">
            <header class="mb-6 flex flex-wrap items-start justify-between gap-4">
                <div>
                    <h1
                        data-testid="scheduled-tasks-heading"
                        class="text-2xl font-semibold tracking-tight"
                    >
                        {{ t("workspace.scheduledTasks.title") }}
                    </h1>
                    <p class="mt-2 max-w-2xl text-sm text-muted-foreground">
                        {{ t("workspace.scheduledTasks.subtitle") }}
                    </p>
                </div>
                <div class="flex items-center gap-2">
                    <Button
                        variant="outline"
                        size="sm"
                        data-testid="scheduled-tasks-refresh"
                        @click="() => load(true)"
                    >
                        <RefreshCw class="mr-1 size-3.5" aria-hidden="true" />
                        {{ t("workspace.scheduledTasks.refresh") }}
                    </Button>
                    <Button
                        v-if="auth.canWriteWorkspace"
                        size="sm"
                        data-testid="scheduled-tasks-create"
                        @click="openCreate"
                    >
                        <Plus class="mr-1 size-3.5" aria-hidden="true" />
                        {{ t("workspace.scheduledTasks.create") }}
                    </Button>
                </div>
            </header>

            <!--
                这四颗 chip 是**单选筛选开关**：选中态不能只由 class 表达（border-ring + bg-accent），
                否则 `ariaSnapshot` 里它们全是 `- button "全部 3"`，读屏用户听不出当前在哪个筛选
                （WCAG 4.1.2）。

                形态选 `aria-pressed`，**不选 tablist**：本页筛选不切换 panel，只是过滤同一个
                列表（没有 `aria-controls` 指向的 tabpanel），与仓内既有的单选按下集合同一写法
                （`ToolFacesView` 就是 `:aria-pressed="active === x"`）；
                两套不混用 —— 这里不出现 role=tab / aria-selected。
            -->
            <ScheduledTasksFilters
                :filter="filter"
                :counts="filterCounts"
                @update:filter="filter = $event"
            />

            <ScheduledTasksPlaceholders
                v-if="placeholderVisible"
                :loading="store.loading"
                :total-count="store.tasks.length"
                :error="store.error"
                :visible-count="visibleTasks.length"
                :can-write-workspace="auth.canWriteWorkspace"
                @retry="load(true)"
                @create="openCreate"
            />

            <template v-else>
                <!-- 桌面：表格 -->
                <div class="hidden overflow-hidden rounded-lg border md:block">
                    <table class="w-full border-collapse text-sm">
                        <thead>
                            <tr
                                class="border-b text-left text-xs font-medium text-muted-foreground"
                            >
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
                                <th class="px-4 py-2.5">
                                    {{ t("workspace.scheduledTasks.colActions") }}
                                </th>
                            </tr>
                        </thead>
                        <tbody>
                            <tr
                                v-for="task in visibleTasks"
                                :key="task.id"
                                class="border-b last:border-b-0"
                                data-testid="scheduled-task-row"
                            >
                                <td class="max-w-56 px-4 py-3">
                                    <p class="truncate font-medium" :title="task.prompt ?? ''">
                                        {{ task.prompt || task.cronExpr || shortId(task.id) }}
                                    </p>
                                    <p class="truncate font-mono text-xs text-muted-foreground">
                                        {{ task.cronExpr ? task.cronExpr : shortId(task.id) }}
                                    </p>
                                </td>
                                <td class="px-4 py-3 text-muted-foreground">
                                    {{ triggerText(task) }}
                                </td>
                                <td class="px-4 py-3 text-muted-foreground">
                                    {{ targetText(task) }}
                                </td>
                                <td class="px-4 py-3">
                                    <span
                                        class="inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-xs font-medium"
                                        :class="STATUS_BADGE_CLS[task.status]"
                                        data-testid="scheduled-task-status-row"
                                    >
                                        <span
                                            class="size-1.5 rounded-full bg-current"
                                            aria-hidden="true"
                                        />
                                        {{ statusLabel(task.status) }}
                                    </span>
                                    <span
                                        v-if="task.status === 'missed' && task.missedCount > 0"
                                        class="ml-1.5 inline-block rounded-full border border-amber-500/40 bg-amber-500/10 px-1.5 text-xs text-amber-800 dark:text-amber-300"
                                        data-testid="scheduled-task-missed-count-row"
                                    >
                                        ×{{ task.missedCount }}
                                    </span>
                                    <p
                                        v-if="reasonText(task)"
                                        class="mt-1 text-xs"
                                        :class="
                                            task.status === 'expired'
                                                ? 'text-destructive'
                                                : 'text-amber-800 dark:text-amber-300'
                                        "
                                        data-testid="scheduled-task-reason-row"
                                    >
                                        {{ reasonText(task) }}
                                    </p>
                                </td>
                                <td class="px-4 py-3">
                                    <p>{{ nextFireText(task) }}</p>
                                    <p class="text-xs text-muted-foreground">{{ task.timezone }}</p>
                                </td>
                                <td class="px-4 py-3">
                                    <span class="text-muted-foreground">{{
                                        task.createdBy.name || "—"
                                    }}</span>
                                    <span
                                        class="ml-1.5 inline-block rounded-full border bg-muted px-1.5 py-0.5 text-xs text-foreground/60"
                                        :class="
                                            task.createdBy.type === 'agent'
                                                ? 'border-sky-500/40 bg-sky-500/10 text-sky-700 dark:text-sky-300'
                                                : ''
                                        "
                                        data-testid="scheduled-task-creator-type-row"
                                    >
                                        {{ creatorLabel(task) }}
                                    </span>
                                </td>
                                <td class="px-4 py-3">
                                    <div class="flex flex-wrap items-center gap-1.5">
                                        <template
                                            v-if="
                                                task.status === 'missed' ||
                                                task.status === 'expired'
                                            "
                                        >
                                            <Button
                                                variant="outline"
                                                size="sm"
                                                :disabled="
                                                    !canManage(task) || !!store.mutatingTaskId
                                                "
                                                :title="canManage(task) ? undefined : manageHint"
                                                data-testid="scheduled-task-rerun-row"
                                                @click="() => void handleRerun(task)"
                                            >
                                                {{ t("workspace.scheduledTasks.actionRerun") }}
                                            </Button>
                                            <Button
                                                variant="outline"
                                                size="sm"
                                                :disabled="
                                                    !canManage(task) || !!store.mutatingTaskId
                                                "
                                                :title="canManage(task) ? undefined : manageHint"
                                                data-testid="scheduled-task-postpone-row"
                                                @click="postponeTarget = task"
                                            >
                                                {{ t("workspace.scheduledTasks.actionPostpone") }}
                                            </Button>
                                            <!--
                                                「红只在确认时出现」：行内「移除」是入口，真正不可恢复的移除在
                                                scheduled-task-remove-confirm-btn（destructive）—— 红只该在那里。
                                                可发现性靠位置固定 + 文字标签「移除」+ 禁用时 title 给原因。
                                            -->
                                            <Button
                                                variant="outline"
                                                size="sm"
                                                :disabled="
                                                    !canManage(task) || !!store.mutatingTaskId
                                                "
                                                :title="canManage(task) ? undefined : manageHint"
                                                data-testid="scheduled-task-remove-row"
                                                @click="removeTarget = task"
                                            >
                                                {{ t("workspace.scheduledTasks.actionRemove") }}
                                            </Button>
                                        </template>
                                        <Button
                                            v-else-if="task.status === 'scheduled'"
                                            variant="outline"
                                            size="sm"
                                            :disabled="!canManage(task) || !!store.mutatingTaskId"
                                            :title="canManage(task) ? undefined : manageHint"
                                            data-testid="scheduled-task-cancel-row"
                                            @click="cancelTarget = task"
                                        >
                                            {{ t("workspace.scheduledTasks.actionCancel") }}
                                        </Button>
                                    </div>
                                </td>
                            </tr>
                        </tbody>
                    </table>
                </div>

                <!-- 移动：堆叠卡片 -->
                <div class="space-y-3 md:hidden">
                    <article
                        v-for="task in visibleTasks"
                        :key="task.id"
                        class="rounded-lg border p-4"
                        data-testid="scheduled-task-card"
                    >
                        <div class="flex items-start justify-between gap-2">
                            <p class="min-w-0 break-all font-medium">
                                {{ task.prompt || task.cronExpr || shortId(task.id) }}
                            </p>
                            <span
                                class="inline-flex shrink-0 items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-xs font-medium"
                                :class="STATUS_BADGE_CLS[task.status]"
                                data-testid="scheduled-task-status-card"
                            >
                                <span class="size-1.5 rounded-full bg-current" aria-hidden="true" />
                                {{ statusLabel(task.status) }}
                            </span>
                        </div>
                        <dl class="mt-2 space-y-1 text-xs text-muted-foreground">
                            <div class="flex items-start justify-between gap-2">
                                <dt class="shrink-0">
                                    {{ t("workspace.scheduledTasks.colTrigger") }}
                                </dt>
                                <dd class="text-right">{{ triggerText(task) }}</dd>
                            </div>
                            <div class="flex justify-between gap-2">
                                <dt>{{ t("workspace.scheduledTasks.colTarget") }}</dt>
                                <dd class="text-right">{{ targetText(task) }}</dd>
                            </div>
                            <div class="flex items-start justify-between gap-2">
                                <dt class="shrink-0">
                                    {{ t("workspace.scheduledTasks.colNextFire") }}
                                </dt>
                                <dd class="text-right">
                                    {{ nextFireText(task) }} · {{ task.timezone }}
                                </dd>
                            </div>
                            <div class="flex items-start justify-between gap-2">
                                <dt class="shrink-0">
                                    {{ t("workspace.scheduledTasks.colCreator") }}
                                </dt>
                                <dd class="text-right">
                                    <span class="text-muted-foreground">{{
                                        task.createdBy.name || "—"
                                    }}</span>
                                    <span
                                        class="ml-1.5 inline-block rounded-full border bg-muted px-1.5 py-0.5 text-xs text-foreground/60"
                                        :class="
                                            task.createdBy.type === 'agent'
                                                ? 'border-sky-500/40 bg-sky-500/10 text-sky-700 dark:text-sky-300'
                                                : ''
                                        "
                                        data-testid="scheduled-task-creator-type-card"
                                    >
                                        {{ creatorLabel(task) }}
                                    </span>
                                </dd>
                            </div>
                        </dl>
                        <p
                            v-if="reasonText(task)"
                            class="mt-2 text-xs"
                            :class="
                                task.status === 'expired'
                                    ? 'text-destructive'
                                    : 'text-amber-800 dark:text-amber-300'
                            "
                            data-testid="scheduled-task-reason-card"
                        >
                            <span
                                v-if="task.status === 'missed' && task.missedCount > 0"
                                data-testid="scheduled-task-missed-count-card"
                            >
                                ×{{ task.missedCount }}
                            </span>
                            {{ reasonText(task) }}
                        </p>
                        <div class="mt-3 flex flex-wrap gap-1.5">
                            <template v-if="task.status === 'missed' || task.status === 'expired'">
                                <Button
                                    variant="outline"
                                    size="sm"
                                    :disabled="!canManage(task) || !!store.mutatingTaskId"
                                    :title="canManage(task) ? undefined : manageHint"
                                    data-testid="scheduled-task-rerun-card"
                                    @click="() => void handleRerun(task)"
                                >
                                    {{ t("workspace.scheduledTasks.actionRerun") }}
                                </Button>
                                <Button
                                    variant="outline"
                                    size="sm"
                                    :disabled="!canManage(task) || !!store.mutatingTaskId"
                                    :title="canManage(task) ? undefined : manageHint"
                                    data-testid="scheduled-task-postpone-card"
                                    @click="postponeTarget = task"
                                >
                                    {{ t("workspace.scheduledTasks.actionPostpone") }}
                                </Button>
                                <Button
                                    variant="outline"
                                    size="sm"
                                    :disabled="!canManage(task) || !!store.mutatingTaskId"
                                    :title="canManage(task) ? undefined : manageHint"
                                    data-testid="scheduled-task-remove-card"
                                    @click="removeTarget = task"
                                >
                                    {{ t("workspace.scheduledTasks.actionRemove") }}
                                </Button>
                            </template>
                            <Button
                                v-else-if="task.status === 'scheduled'"
                                variant="outline"
                                size="sm"
                                :disabled="!canManage(task) || !!store.mutatingTaskId"
                                :title="canManage(task) ? undefined : manageHint"
                                data-testid="scheduled-task-cancel-card"
                                @click="cancelTarget = task"
                            >
                                {{ t("workspace.scheduledTasks.actionCancel") }}
                            </Button>
                        </div>
                    </article>
                </div>
            </template>

            <p
                v-if="disposeError"
                class="mt-4 rounded-md border border-destructive/40 px-3 py-2 text-sm text-destructive"
                data-testid="scheduled-tasks-dispose-error"
            >
                {{ disposeError }}
            </p>
        </div>

        <ScheduledTaskCreateDialog
            :open="showCreateDialog"
            :workspace-id="workspaceId"
            @close="showCreateDialog = false"
            @created="refreshAfterDispose"
        />

        <ScheduledTaskPostponeDialog
            :open="postponeTarget !== null"
            :workspace-id="workspaceId"
            :task="postponeTarget"
            @close="postponeTarget = null"
            @postponed="refreshAfterDispose"
        />

        <!-- 移除确认：普通 Button（非 AlertDialogAction），失败时保持对话框打开。 -->
        <AlertDialog
            :open="removeTarget !== null"
            @update:open="(v) => !v && (removeTarget = null)"
        >
            <AlertDialogContent data-testid="scheduled-task-remove-confirm" aria-modal="true">
                <AlertDialogHeader>
                    <AlertDialogTitle class="text-destructive">
                        {{ t("workspace.scheduledTasks.removeConfirmTitle") }}
                    </AlertDialogTitle>
                    <AlertDialogDescription>
                        {{ t("workspace.scheduledTasks.removeConfirmDescription") }}
                    </AlertDialogDescription>
                </AlertDialogHeader>
                <p v-if="disposeError" class="text-sm text-destructive">{{ disposeError }}</p>
                <AlertDialogFooter>
                    <AlertDialogCancel>{{ t("common.cancel") }}</AlertDialogCancel>
                    <Button
                        variant="destructive"
                        :disabled="!!store.mutatingTaskId"
                        data-testid="scheduled-task-remove-confirm-btn"
                        @click="() => void handleRemove()"
                    >
                        <LoaderCircle
                            v-if="store.mutatingTaskId"
                            class="mr-1 inline-block size-3"
                            aria-hidden="true"
                        />
                        {{ t("workspace.scheduledTasks.removeConfirm") }}
                    </Button>
                </AlertDialogFooter>
            </AlertDialogContent>
        </AlertDialog>

        <!-- 取消确认（scheduled → cancelled）。 -->
        <AlertDialog
            :open="cancelTarget !== null"
            @update:open="(v) => !v && (cancelTarget = null)"
        >
            <AlertDialogContent data-testid="scheduled-task-cancel-confirm" aria-modal="true">
                <AlertDialogHeader>
                    <AlertDialogTitle>
                        {{ t("workspace.scheduledTasks.cancelConfirmTitle") }}
                    </AlertDialogTitle>
                    <AlertDialogDescription>
                        {{ t("workspace.scheduledTasks.cancelConfirmDescription") }}
                    </AlertDialogDescription>
                </AlertDialogHeader>
                <p v-if="disposeError" class="text-sm text-destructive">{{ disposeError }}</p>
                <AlertDialogFooter>
                    <AlertDialogCancel>{{ t("common.cancel") }}</AlertDialogCancel>
                    <Button
                        variant="destructive"
                        :disabled="!!store.mutatingTaskId"
                        data-testid="scheduled-task-cancel-confirm-btn"
                        @click="() => void handleCancel()"
                    >
                        <LoaderCircle
                            v-if="store.mutatingTaskId"
                            class="mr-1 inline-block size-3"
                            aria-hidden="true"
                        />
                        {{ t("workspace.scheduledTasks.cancelConfirm") }}
                    </Button>
                </AlertDialogFooter>
            </AlertDialogContent>
        </AlertDialog>
    </section>
</template>
