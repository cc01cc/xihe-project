<script setup lang="ts">
import { computed, reactive, ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { Check, ClipboardList, Link2, Pencil, Play, Plus, Trash2, Unlink } from "@lucide/vue";
import { validateField } from "../../../lib/formValidation";
import { logger } from "../../../lib/logger";
import { presentCauseError, type ErrorPresentation } from "../../../lib/errorMessages";
import { formatDate } from "../../../lib/dateFormat";
import { shortId } from "../../../lib/shortId";
import { useAuthStore } from "../../../stores/auth";
import { Badge } from "../../../components/ui/badge";
import EntityLink from "../../../components/EntityLink.vue";
import EntityPeekTrigger from "../../../components/EntityPeekTrigger.vue";
import { Button } from "../../../components/ui/button";
import {
    AlertDialog,
    AlertDialogAction,
    AlertDialogCancel,
    AlertDialogContent,
    AlertDialogDescription,
    AlertDialogFooter,
    AlertDialogHeader,
    AlertDialogTitle,
    AlertDialogTrigger,
} from "../../../components/ui/alert-dialog";
import { Alert, AlertDescription, AlertTitle } from "../../../components/ui/alert";
import {
    Empty,
    EmptyDescription,
    EmptyHeader,
    EmptyMedia,
    EmptyTitle,
} from "../../../components/ui/empty";
import { Input } from "../../../components/ui/input";
import { Label } from "../../../components/ui/label";
import { ScrollArea } from "../../../components/ui/scroll-area";
import { Skeleton } from "../../../components/ui/skeleton";
import { Textarea } from "../../../components/ui/textarea";
import SettingsSectionCard from "../../../components/settings/SettingsSectionCard.vue";
import WorkspaceAuditPanel from "../../../components/audit/WorkspaceAuditPanel.vue";
import { useFocusTarget } from "../../../composables/useFocusTarget";
import type { EntityPeekProjection } from "../../../lib/entityPeek";
import type { EntityRef } from "../../../lib/entityRoutes";
import TeamBoardPanel from "../chat/components/TeamBoardPanel.vue";
import {
    normalizeTeamTaskProjection,
    teamBoardStatusLabelKey,
    TEAM_BOARD_STATUS_DOT_CLASS,
} from "../chat/teamTasks";
import {
    countWorkspaceTasks,
    normalizeWorkspaceTaskProjection,
    workspaceTasksApi,
    type ApiWorkspaceTaskRef,
    type WorkspaceTaskView,
} from "../workspaceTasks";

type Mode = "workspace" | "session" | "detail";

const props = withDefaults(
    defineProps<{
        workspaceId: string;
        mode?: Mode;
        sessionId?: string | null;
        taskId?: string | null;
    }>(),
    { mode: "workspace", sessionId: null, taskId: null },
);

const emit = defineEmits<{
    select: [taskId: string];
}>();

const t = useT();
const runtimeT = useRuntimeT();
const auth = useAuthStore();
const K = "workspaceTask." as const;
const detail = ref<WorkspaceTaskView | null>(null);
type TaskListSnapshot =
    | { phase: "idle"; rows: WorkspaceTaskView[]; error: null }
    | { phase: "loading"; rows: WorkspaceTaskView[]; error: null }
    | { phase: "ready"; rows: WorkspaceTaskView[]; error: null }
    | { phase: "error"; rows: WorkspaceTaskView[]; error: ErrorPresentation };
const taskList = ref<TaskListSnapshot>({ phase: "idle", rows: [], error: null });
const loadError = computed(() => taskList.value.error);
const actionError = ref<ErrorPresentation | null>(null);
const saving = ref(false);
const selectedId = ref<string | null>(props.taskId);
const composerOpen = ref(false);
const editing = ref(false);
const form = reactive({
    subject: "",
    description: "",
    acceptanceCriteria: "",
    ownerName: "",
});
/**
 * 任务编辑器的共享校验接入：subject 必填（DOM maxlength=200 ⇒ medium），
 * 描述/验收标准是多行 textarea（走 textarea.*，允许换行），ownerName 可选（DOM maxlength=128）。
 */
const tried = ref(false);
const subjectValidation = computed(() =>
    validateField("text.required.medium", form.subject, { touched: tried.value }),
);
const acceptanceValidation = computed(() =>
    validateField("textarea.optional.20000", form.acceptanceCriteria, { touched: tried.value }),
);
const descriptionValidation = computed(() =>
    validateField("textarea.optional.20000", form.description, { touched: tried.value }),
);
const ownerValidation = computed(() =>
    validateField("text.optional.medium", form.ownerName, { touched: tried.value }),
);
const submitGate = computed(
    () =>
        subjectValidation.value.submitDisabled ||
        acceptanceValidation.value.submitDisabled ||
        descriptionValidation.value.submitDisabled ||
        ownerValidation.value.submitDisabled,
);
const teamRows = ref<ReturnType<typeof normalizeTeamTaskProjection> | null>(null);
const teamLoading = ref(false);
const teamError = ref<string | null>(null);

const isSession = computed(() => props.mode === "session");
const isWorkspace = computed(() => props.mode === "workspace");
const canWrite = computed(() => auth.canWriteWorkspace);
const counts = computed(() => countWorkspaceTasks(taskList.value.rows));
const selected = computed(
    () =>
        detail.value ?? taskList.value.rows.find((row) => row.taskId === selectedId.value) ?? null,
);

function presentError(cause: unknown): ErrorPresentation {
    return presentCauseError(runtimeT, cause, t("common.error"));
}

function resetForm() {
    form.subject = "";
    form.description = "";
    form.acceptanceCriteria = "";
    form.ownerName = "";
    editing.value = false;
}

function openCreate() {
    if (!canWrite.value) return;
    resetForm();
    composerOpen.value = true;
}

function openEdit(task: WorkspaceTaskView) {
    if (!canWrite.value) return;
    form.subject = task.subject;
    form.description = task.description ?? "";
    form.acceptanceCriteria = task.acceptanceCriteria ?? "";
    form.ownerName = task.ownerName ?? "";
    editing.value = true;
    composerOpen.value = true;
}

function closeComposer() {
    composerOpen.value = false;
    resetForm();
}

function selectTask(task: WorkspaceTaskView) {
    highlightedTaskId.value = null;
    selectedId.value = task.taskId;
    detail.value = task;
    emit("select", task.taskId);
}

function dependencyLabel(taskId: string): string {
    const task = taskList.value.rows.find((row) => row.taskId === taskId);
    return task === undefined ? shortId(taskId) : task.label;
}

function taskPeek(task: WorkspaceTaskView): EntityPeekProjection {
    return {
        kind: "task",
        id: task.taskId,
        workspaceId: props.workspaceId,
        title: task.subject,
        subtitle: task.label,
        statusLabel: t(teamBoardStatusLabelKey(task.displayStatus)),
        summary: task.description,
        timeLabel: formatDate(task.updatedAt),
        participants: task.ownerName ? [task.ownerName] : [],
    };
}

const TASK_REF_KINDS = ["task", "decision", "calendar", "announcement", "session"] as const;
type TaskRefKind = (typeof TASK_REF_KINDS)[number];

function taskRefKind(kind: string): TaskRefKind | null {
    return (TASK_REF_KINDS as readonly string[]).includes(kind) ? (kind as TaskRefKind) : null;
}

function taskRefEntity(entry: ApiWorkspaceTaskRef): EntityRef | null {
    const kind = taskRefKind(entry.kind);
    const id = entry.id.trim();
    if (!kind || id.length === 0) return null;
    return { kind, id, workspaceId: props.workspaceId };
}

function dependencyEntity(taskId: string): EntityRef | null {
    const id = taskId.trim();
    return id.length === 0 ? null : { kind: "task", id, workspaceId: props.workspaceId };
}

function dependencyPeek(taskId: string): EntityPeekProjection {
    const task = taskList.value.rows.find((row) => row.taskId === taskId);
    if (task) return taskPeek(task);
    return {
        kind: "task",
        id: taskId,
        workspaceId: props.workspaceId,
        title: dependencyLabel(taskId),
    };
}

function refPeek(entry: ApiWorkspaceTaskRef, kind: TaskRefKind): EntityPeekProjection {
    return {
        kind,
        id: entry.id,
        workspaceId: props.workspaceId,
        title: `${entry.kind}:${shortId(entry.id)}`,
    };
}

const blockedByRows = computed(() =>
    (selected.value?.blockedBy ?? []).map((taskId) => ({
        taskId,
        label: dependencyLabel(taskId),
        entity: dependencyEntity(taskId),
        peek: dependencyPeek(taskId),
    })),
);

const detailRefRows = computed(() =>
    (selected.value?.refs ?? []).map((entry) => {
        const kind = taskRefKind(entry.kind);
        return {
            key: `${entry.kind}:${entry.id}`,
            label: `${entry.kind}:${shortId(entry.id)}`,
            entity: taskRefEntity(entry),
            peek: kind ? refPeek(entry, kind) : null,
        };
    }),
);

type ExecutionRow = WorkspaceTaskView["executions"][number] & {
    sessionEntity: EntityRef | null;
    runEntity: EntityRef | null;
};

const executionRows = computed(() => {
    const rows: ExecutionRow[] = [];
    for (const execution of selected.value?.executions ?? []) {
        rows.push({
            ...execution,
            sessionEntity: execution.sessionId
                ? ({
                      kind: "session",
                      id: execution.sessionId,
                      workspaceId: props.workspaceId,
                  } satisfies EntityRef)
                : null,
            runEntity:
                execution.runId && execution.sessionId
                    ? ({
                          kind: "run",
                          id: execution.runId,
                          sessionId: execution.sessionId,
                          workspaceId: props.workspaceId,
                      } satisfies EntityRef)
                    : null,
        });
    }
    return rows;
});

function sessionLinked(task: WorkspaceTaskView): boolean {
    return task.executions.some(
        (execution) => execution.sessionId === props.sessionId && !execution.retired,
    );
}

function applyRows(raw: unknown[]): WorkspaceTaskView[] {
    const projection = normalizeWorkspaceTaskProjection(raw);
    if (projection.droppedMalformed > 0) {
        logger.warn("workspace_task_rows_dropped", {
            malformed: projection.droppedMalformed,
        });
    }
    return projection.rows;
}

async function reload() {
    taskList.value = { phase: "loading", rows: [], error: null };
    actionError.value = null;
    try {
        let nextRows: WorkspaceTaskView[];
        if (props.mode === "detail" && props.taskId !== null) {
            const task = await workspaceTasksApi.get(props.workspaceId, props.taskId);
            nextRows = applyRows([task]);
            detail.value = nextRows[0] ?? null;
        } else if (props.mode === "session") {
            if (props.sessionId === null) {
                nextRows = [];
                detail.value = null;
            } else {
                const raw = await workspaceTasksApi.listSession(props.sessionId);
                nextRows = applyRows(raw);
                detail.value = nextRows.find((row) => row.taskId === selectedId.value) ?? null;
            }
        } else {
            const raw = await workspaceTasksApi.listWorkspace(props.workspaceId);
            nextRows = applyRows(raw);
            detail.value = nextRows.find((row) => row.taskId === selectedId.value) ?? null;
        }
        taskList.value = { phase: "ready", rows: nextRows, error: null };
    } catch (cause) {
        taskList.value = { phase: "error", rows: [], error: presentError(cause) };
        detail.value = null;
        logger.warn("workspace_tasks_load_failed", cause);
    }
    if (isSession.value && props.sessionId !== null) {
        await loadTeamBoard();
    }
}

async function loadTeamBoard() {
    teamLoading.value = true;
    teamError.value = null;
    try {
        const board = await workspaceTasksApi.getSessionTeamBoard(props.sessionId as string);
        teamRows.value = normalizeTeamTaskProjection(board.tasks, board.teamRootSessionId);
    } catch (cause) {
        teamError.value = presentError(cause).copy;
        logger.warn("workspace_task_team_board_load_failed", cause);
    } finally {
        teamLoading.value = false;
    }
}

const { highlightedId: highlightedTaskId, apply: applyFocusedTask } = useFocusTarget({
    kind: "task",
    query: () => ({ focus: props.taskId ? `task:${props.taskId}` : undefined }),
    ready: () => taskList.value.phase === "ready" || taskList.value.phase === "error",
    selector: (id) => `[data-task-id="${CSS.escape(id)}"]`,
});

async function mutate(action: () => Promise<unknown>) {
    if (!canWrite.value) return;
    saving.value = true;
    actionError.value = null;
    try {
        await action();
        await reload();
    } catch (cause) {
        actionError.value = presentError(cause);
        logger.warn("workspace_task_mutation_failed", cause);
    } finally {
        saving.value = false;
    }
}

async function saveComposer() {
    tried.value = true;
    if (submitGate.value) return;
    const input = {
        subject: form.subject.trim(),
        description: form.description.trim() || null,
        acceptanceCriteria: form.acceptanceCriteria.trim() || null,
        ownerName: form.ownerName.trim() || null,
        ownerKind: editing.value ? (selected.value?.ownerKind ?? null) : null,
        ownerPrincipalId: editing.value ? (selected.value?.ownerPrincipalId ?? null) : null,
        blockedBy: editing.value ? (selected.value?.blockedBy ?? []) : [],
        refs: editing.value ? (selected.value?.refs ?? []) : [],
    };
    await mutate(async () => {
        if (editing.value && selected.value !== null) {
            await workspaceTasksApi.updateDetails({
                workspaceId: props.workspaceId,
                taskId: selected.value.taskId,
                expectedRevision: selected.value.revision,
                task: input,
            });
        } else {
            await workspaceTasksApi.createTask(props.workspaceId, input);
        }
        closeComposer();
    });
}

async function startTask(task: WorkspaceTaskView) {
    await mutate(() => workspaceTasksApi.start(props.workspaceId, task.taskId, task.revision));
}

async function completeTask(task: WorkspaceTaskView) {
    await mutate(() => workspaceTasksApi.complete(props.workspaceId, task.taskId, task.revision));
}

async function deleteTask(task: WorkspaceTaskView) {
    await mutate(async () => {
        await workspaceTasksApi.delete(props.workspaceId, task.taskId, task.revision);
        if (selectedId.value === task.taskId) selectedId.value = null;
    });
}

async function linkSession(task: WorkspaceTaskView) {
    await mutate(() =>
        workspaceTasksApi.addExecution(props.workspaceId, task.taskId, {
            sessionId: props.sessionId,
        }),
    );
}

async function retireExecution(task: WorkspaceTaskView, linkId: string) {
    await mutate(() => workspaceTasksApi.retireExecution(props.workspaceId, task.taskId, linkId));
}

watch(
    () => [props.workspaceId, props.mode, props.sessionId, props.taskId] as const,
    async () => {
        selectedId.value = props.taskId;
        await reload();
        if (props.taskId) await applyFocusedTask();
    },
    { immediate: true },
);
</script>

<template>
    <div class="space-y-3" data-testid="workspace-task-panel">
        <Alert v-if="actionError" variant="destructive" data-testid="workspace-task-action-error">
            <AlertTitle>{{ t("common.error") }}</AlertTitle>
            <AlertDescription>
                <p>{{ actionError.copy }}</p>
                <details
                    v-if="actionError.code || actionError.technicalDetail"
                    class="mt-2 text-xs"
                >
                    <summary class="cursor-pointer text-muted-foreground">
                        {{ t("errors.technicalDetail") }}
                    </summary>
                    <p v-if="actionError.code" class="mt-1 text-muted-foreground">
                        {{ t("errors.errorCodeLabel") }}
                        <code
                            class="select-all rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px] text-foreground"
                            data-testid="workspace-task-action-error-code"
                            >{{ actionError.code }}</code
                        >
                    </p>
                    <pre
                        v-if="actionError.technicalDetail"
                        class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                        data-testid="workspace-task-action-error-detail"
                        >{{ actionError.technicalDetail }}</pre>
                </details>
            </AlertDescription>
        </Alert>

        <SettingsSectionCard
            v-if="isWorkspace || isSession"
            :title="isSession ? t(`${K}sessionTitle`) : t(`${K}workspaceTitle`)"
            :description="isSession ? t(`${K}sessionDescription`) : t(`${K}workspaceDescription`)"
            :heading-level="isWorkspace ? 1 : 2"
            data-testid="workspace-task-list-section"
        >
            <template v-if="isWorkspace" #actions>
                <Button
                    v-if="canWrite"
                    size="sm"
                    type="button"
                    data-testid="workspace-task-create"
                    @click="openCreate"
                >
                    <Plus class="size-4" aria-hidden="true" />
                    {{ t(`${K}create`) }}
                </Button>
            </template>

            <div
                v-if="taskList.phase === 'ready'"
                class="mb-2 flex flex-wrap items-center gap-3 text-xs text-muted-foreground"
                data-testid="workspace-task-counts"
            >
                <span>{{ t(`${K}counts`, counts) }}</span>
                <span class="inline-flex items-center gap-1">
                    <span class="size-1.5 rounded-full bg-amber-500" />
                    {{
                        t(`${K}blockedCount`, {
                            count: taskList.rows.filter((row) => row.blocked).length,
                        })
                    }}
                </span>
            </div>

            <div
                v-if="taskList.phase === 'loading'"
                class="space-y-2"
                data-testid="workspace-task-loading"
            >
                <Skeleton class="h-8 w-full" />
                <Skeleton class="h-8 w-5/6" />
            </div>

            <Alert v-else-if="loadError" variant="destructive" data-testid="workspace-task-error">
                <AlertTitle>{{ t("teamBoard.errorTitle") }}</AlertTitle>
                <AlertDescription>
                    <p data-testid="workspace-task-error-copy" role="alert">
                        {{ loadError.copy }}
                    </p>
                    <details
                        v-if="loadError.code || loadError.technicalDetail"
                        class="mt-2 text-xs"
                    >
                        <summary class="cursor-pointer text-muted-foreground">
                            {{ t("errors.technicalDetail") }}
                        </summary>
                        <p v-if="loadError.code" class="mt-1 text-muted-foreground">
                            {{ t("errors.errorCodeLabel") }}
                            <code
                                class="select-all rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px] text-foreground"
                                data-testid="workspace-task-error-code"
                                >{{ loadError.code }}</code
                            >
                        </p>
                        <pre
                            v-if="loadError.technicalDetail"
                            class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                            data-testid="workspace-task-error-detail"
                            >{{ loadError.technicalDetail }}</pre>
                    </details>
                    <Button
                        variant="outline"
                        size="sm"
                        class="mt-3"
                        data-testid="workspace-task-retry"
                        @click="reload"
                    >
                        {{ t("common.retry") }}
                    </Button>
                </AlertDescription>
            </Alert>

            <Empty v-else-if="taskList.rows.length === 0" data-testid="workspace-task-empty">
                <EmptyHeader>
                    <EmptyMedia variant="icon">
                        <ClipboardList class="size-4" aria-hidden="true" />
                    </EmptyMedia>
                    <EmptyTitle>{{ t(`${K}emptyTitle`) }}</EmptyTitle>
                    <EmptyDescription>{{ t(`${K}emptyDescription`) }}</EmptyDescription>
                </EmptyHeader>
            </Empty>

            <ScrollArea v-else class="max-h-96" data-testid="workspace-task-data">
                <ul class="divide-y divide-border rounded-md border">
                    <li
                        v-for="task in taskList.rows"
                        :key="task.taskId"
                        :data-task-id="task.taskId"
                        :data-focused="highlightedTaskId === task.taskId ? 'true' : undefined"
                    >
                        <div
                            class="flex items-center gap-2 px-3 py-2 transition-colors"
                            :class="
                                highlightedTaskId === task.taskId
                                    ? 'bg-primary/10 ring-2 ring-primary/40 ring-inset'
                                    : task.taskId === selectedId
                                      ? 'bg-muted/50'
                                      : ''
                            "
                        >
                            <span
                                class="size-2 shrink-0 rounded-full"
                                :class="TEAM_BOARD_STATUS_DOT_CLASS[task.displayStatus]"
                                :title="t(teamBoardStatusLabelKey(task.displayStatus))"
                                data-testid="workspace-task-status"
                            />
                            <button
                                type="button"
                                class="min-w-0 flex-1 truncate rounded text-left text-sm"
                                :aria-label="t(`${K}selectTask`, { label: task.label })"
                                data-testid="workspace-task-select"
                                @click="selectTask(task)"
                            >
                                <span class="mr-2 font-mono text-xs text-muted-foreground">
                                    {{ task.label }}
                                </span>
                                <span>{{ task.subject }}</span>
                            </button>
                            <Badge v-if="task.blocked" variant="outline" class="shrink-0">
                                {{ t(`${K}blocked`) }}
                            </Badge>
                            <Badge v-if="task.ownerName" variant="secondary" class="shrink-0">
                                {{ task.ownerName }}
                            </Badge>
                            <EntityPeekTrigger
                                class="shrink-0"
                                :ref-value="{
                                    kind: 'task',
                                    id: task.taskId,
                                    workspaceId: props.workspaceId,
                                }"
                                :projection="taskPeek(task)"
                                :label="t('common.entityPeek.preview')"
                                trigger-class="rounded border px-1.5 py-0.5 text-[11px] text-muted-foreground underline-offset-2 hover:bg-accent hover:underline focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                                data-testid="workspace-task-peek"
                            />
                        </div>
                    </li>
                </ul>
            </ScrollArea>
        </SettingsSectionCard>

        <WorkspaceAuditPanel v-if="isWorkspace" :workspace-id="workspaceId" />

        <SettingsSectionCard
            v-if="composerOpen"
            :title="editing ? t(`${K}editTitle`) : t(`${K}createTitle`)"
            variant="nested"
            data-testid="workspace-task-composer"
        >
            <form class="grid gap-3" @submit.prevent="saveComposer">
                <div class="grid gap-1.5">
                    <Label for="workspace-task-subject">{{ t(`${K}subject`) }}</Label>
                    <Input
                        id="workspace-task-subject"
                        v-model="form.subject"
                        data-form-field="text.required.medium"
                        maxlength="200"
                        required
                        data-testid="workspace-task-subject"
                    />
                    <p
                        v-if="subjectValidation.showError"
                        class="text-xs text-destructive"
                        data-testid="workspace-task-subject-error"
                    >
                        {{ t(subjectValidation.primaryIssue!.messageKey) }}
                    </p>
                </div>
                <div class="grid gap-1.5">
                    <Label for="workspace-task-acceptance">{{ t(`${K}acceptanceCriteria`) }}</Label>
                    <Textarea
                        id="workspace-task-acceptance"
                        v-model="form.acceptanceCriteria"
                        data-form-field="textarea.optional.20000"
                        rows="3"
                        data-testid="workspace-task-acceptance"
                    />
                    <p
                        v-if="acceptanceValidation.showError"
                        class="text-xs text-destructive"
                        data-testid="workspace-task-acceptance-error"
                    >
                        {{ t(acceptanceValidation.primaryIssue!.messageKey) }}
                    </p>
                </div>
                <div class="grid gap-1.5">
                    <Label for="workspace-task-description">{{ t(`${K}description`) }}</Label>
                    <Textarea
                        id="workspace-task-description"
                        v-model="form.description"
                        data-form-field="textarea.optional.20000"
                        rows="3"
                        data-testid="workspace-task-description"
                    />
                    <p
                        v-if="descriptionValidation.showError"
                        class="text-xs text-destructive"
                        data-testid="workspace-task-description-error"
                    >
                        {{ t(descriptionValidation.primaryIssue!.messageKey) }}
                    </p>
                </div>
                <div class="grid gap-1.5">
                    <Label for="workspace-task-owner">{{ t(`${K}owner`) }}</Label>
                    <Input
                        id="workspace-task-owner"
                        v-model="form.ownerName"
                        data-form-field="text.optional.medium"
                        maxlength="128"
                        :placeholder="t(`${K}ownerPlaceholder`)"
                        data-testid="workspace-task-owner"
                    />
                    <p
                        v-if="ownerValidation.showError"
                        class="text-xs text-destructive"
                        data-testid="workspace-task-owner-error"
                    >
                        {{ t(ownerValidation.primaryIssue!.messageKey) }}
                    </p>
                </div>
                <div class="flex justify-end gap-2">
                    <Button type="button" variant="outline" size="sm" @click="closeComposer">
                        {{ t("common.cancel") }}
                    </Button>
                    <Button
                        type="submit"
                        size="sm"
                        :disabled="saving || submitGate"
                        data-testid="workspace-task-save"
                    >
                        {{ t("common.save") }}
                    </Button>
                </div>
            </form>
        </SettingsSectionCard>

        <SettingsSectionCard
            v-if="selected"
            :title="selected.label"
            :description="selected.subject"
            data-testid="workspace-task-detail"
        >
            <template #actions>
                <div class="flex flex-wrap gap-1.5">
                    <Button
                        v-if="canWrite && selected.status === 'pending' && !selected.blocked"
                        size="sm"
                        :disabled="saving"
                        data-testid="workspace-task-start"
                        @click="startTask(selected)"
                    >
                        <Play class="size-4" aria-hidden="true" />
                        {{ t(`${K}start`) }}
                    </Button>
                    <Button
                        v-if="canWrite && selected.status === 'in_progress'"
                        size="sm"
                        :disabled="saving"
                        data-testid="workspace-task-complete"
                        @click="completeTask(selected)"
                    >
                        <Check class="size-4" aria-hidden="true" />
                        {{ t(`${K}complete`) }}
                    </Button>
                    <Button
                        v-if="
                            canWrite &&
                            (selected.status === 'pending' || selected.status === 'in_progress')
                        "
                        size="sm"
                        variant="outline"
                        :disabled="saving"
                        data-testid="workspace-task-edit"
                        @click="openEdit(selected)"
                    >
                        <Pencil class="size-4" aria-hidden="true" />
                        {{ t(`${K}edit`) }}
                    </Button>
                    <Button
                        v-if="canWrite && isSession && !sessionLinked(selected)"
                        size="sm"
                        variant="outline"
                        :disabled="saving"
                        data-testid="workspace-task-link-session"
                        @click="linkSession(selected)"
                    >
                        <Link2 class="size-4" aria-hidden="true" />
                        {{ t(`${K}linkSession`) }}
                    </Button>
                    <AlertDialog v-if="canWrite && selected.status !== 'deleted'">
                        <AlertDialogTrigger as-child>
                            <Button
                                size="sm"
                                variant="ghost"
                                :disabled="saving"
                                data-testid="workspace-task-delete"
                            >
                                <Trash2 class="size-4" aria-hidden="true" />
                                {{ t("common.delete") }}
                            </Button>
                        </AlertDialogTrigger>
                        <AlertDialogContent>
                            <AlertDialogHeader>
                                <AlertDialogTitle>{{ t(`${K}deleteTitle`) }}</AlertDialogTitle>
                                <AlertDialogDescription>
                                    {{ t(`${K}deleteDescription`, { label: selected.label }) }}
                                </AlertDialogDescription>
                            </AlertDialogHeader>
                            <AlertDialogFooter>
                                <AlertDialogCancel>{{ t("common.cancel") }}</AlertDialogCancel>
                                <AlertDialogAction @click="deleteTask(selected)">
                                    {{ t("common.delete") }}
                                </AlertDialogAction>
                            </AlertDialogFooter>
                        </AlertDialogContent>
                    </AlertDialog>
                </div>
            </template>

            <dl class="grid gap-2 text-sm">
                <div class="flex flex-wrap items-center gap-2">
                    <dt class="text-xs text-muted-foreground">{{ t(`${K}status`) }}</dt>
                    <dd>{{ t(teamBoardStatusLabelKey(selected.displayStatus)) }}</dd>
                </div>
                <div>
                    <dt class="text-xs text-muted-foreground">{{ t(`${K}acceptanceCriteria`) }}</dt>
                    <dd class="whitespace-pre-wrap break-words">
                        {{ selected.acceptanceCriteria ?? t(`${K}notSet`) }}
                    </dd>
                </div>
                <div>
                    <dt class="text-xs text-muted-foreground">{{ t(`${K}description`) }}</dt>
                    <dd class="whitespace-pre-wrap break-words">
                        {{ selected.description ?? t(`${K}notSet`) }}
                    </dd>
                </div>
                <div v-if="selected.blockedBy.length > 0">
                    <dt class="text-xs text-muted-foreground">{{ t(`${K}blockedBy`) }}</dt>
                    <dd class="mt-1 flex flex-wrap gap-1.5">
                        <template v-for="row in blockedByRows" :key="row.taskId">
                            <EntityPeekTrigger
                                v-if="row.entity"
                                :ref-value="row.entity"
                                :projection="row.peek"
                                trigger-class="rounded border px-1.5 py-0.5 font-mono text-[11px] text-muted-foreground underline-offset-2 hover:bg-accent hover:underline focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                                :data-testid="`workspace-task-blocked-${row.taskId}`"
                            >
                                {{ row.label }}
                            </EntityPeekTrigger>
                            <Badge v-else variant="outline" class="font-mono" :title="row.label">
                                {{ row.label }}
                            </Badge>
                        </template>
                    </dd>
                </div>
                <div>
                    <dt class="text-xs text-muted-foreground">{{ t(`${K}refs`) }}</dt>
                    <dd v-if="selected.refs.length === 0" class="text-muted-foreground">
                        {{ t(`${K}notSet`) }}
                    </dd>
                    <dd v-else class="mt-1 flex flex-wrap gap-1.5">
                        <template v-for="row in detailRefRows" :key="row.key">
                            <EntityPeekTrigger
                                v-if="row.entity"
                                :ref-value="row.entity"
                                :projection="row.peek"
                                trigger-class="rounded border px-1.5 py-0.5 font-mono text-[11px] text-muted-foreground underline-offset-2 hover:bg-accent hover:underline focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                                :data-testid="`workspace-task-ref-${row.key}`"
                            >
                                {{ row.label }}
                            </EntityPeekTrigger>
                            <Badge v-else variant="secondary" class="font-mono" :title="row.label">
                                {{ row.label }}
                            </Badge>
                        </template>
                    </dd>
                </div>
                <div>
                    <dt class="text-xs text-muted-foreground">{{ t(`${K}executions`) }}</dt>
                    <dd v-if="selected.executions.length === 0" class="text-muted-foreground">
                        {{ t(`${K}noExecutions`) }}
                    </dd>
                    <ul v-else class="mt-1 divide-y rounded-md border">
                        <li
                            v-for="execution in executionRows"
                            :key="execution.linkId"
                            class="flex flex-wrap items-center gap-2 px-2 py-1.5 text-xs"
                        >
                            <EntityLink
                                v-if="execution.sessionEntity"
                                :ref-value="execution.sessionEntity"
                                class="inline-flex"
                                :data-testid="`workspace-task-execution-session-${execution.linkId}`"
                            >
                                <Badge variant="outline" class="font-mono">
                                    {{ t(`${K}session`) }}:{{ shortId(execution.sessionEntity.id) }}
                                </Badge>
                            </EntityLink>
                            <EntityLink
                                v-if="execution.runEntity"
                                :ref-value="execution.runEntity"
                                class="inline-flex"
                                :data-testid="`workspace-task-execution-run-${execution.linkId}`"
                            >
                                <Badge variant="outline" class="font-mono">
                                    {{ t(`${K}run`) }}:{{ shortId(execution.runEntity.id) }}
                                </Badge>
                            </EntityLink>
                            <Badge
                                v-else-if="execution.runId"
                                variant="outline"
                                class="font-mono"
                                :title="t(`${K}run`) + ':' + execution.runId"
                            >
                                {{ t(`${K}run`) }}:{{ shortId(execution.runId) }}
                            </Badge>
                            <Badge
                                v-if="execution.agentPrincipalId"
                                variant="outline"
                                class="font-mono"
                            >
                                {{ t(`${K}agent`) }}:{{ shortId(execution.agentPrincipalId) }}
                            </Badge>
                            <span class="text-muted-foreground">{{
                                formatDate(execution.createdAt)
                            }}</span>
                            <Badge v-if="execution.retired" variant="secondary">
                                {{ t(`${K}retired`) }}
                            </Badge>
                            <Button
                                v-else-if="canWrite"
                                size="sm"
                                variant="ghost"
                                :disabled="saving"
                                :aria-label="t(`${K}retireExecution`)"
                                @click="retireExecution(selected, execution.linkId)"
                            >
                                <Unlink class="size-3.5" aria-hidden="true" />
                            </Button>
                        </li>
                    </ul>
                </div>
            </dl>
        </SettingsSectionCard>

        <TeamBoardPanel
            v-if="isSession"
            :tasks="teamRows?.rows ?? []"
            :task-no-by-id="teamRows?.taskNoById ?? {}"
            :dropped="{
                malformed: teamRows?.droppedMalformed ?? 0,
                foreign: teamRows?.droppedForeign ?? 0,
                deleted: teamRows?.droppedDeleted ?? 0,
            }"
            :loading="teamLoading"
            :error="teamError"
            @retry="loadTeamBoard"
        />
    </div>
</template>
