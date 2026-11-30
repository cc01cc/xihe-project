import { request } from "../../composables/api";
import {
    TEAM_TASK_STATUSES,
    countBoardTasks,
    teamTaskDisplayStatus,
    type TeamBoardDisplayStatus,
    type TeamTaskStatus,
} from "./chat/teamTasks";

export type WorkspaceTaskStatus = TeamTaskStatus;

export interface ApiWorkspaceTaskExecution {
    linkId: string;
    sessionId: string | null;
    runId: string | null;
    agentPrincipalId: string | null;
    retired: boolean;
    retiredAt: string | null;
    createdAt: string;
}

export interface ApiWorkspaceTaskRef {
    kind: string;
    id: string;
}

export interface ApiWorkspaceTask {
    taskId: string;
    workspaceId: string;
    taskNo: number;
    revision: number;
    subject: string;
    description: string | null;
    acceptanceCriteria: string | null;
    status: WorkspaceTaskStatus;
    blocked: boolean;
    ownerKind: string | null;
    ownerPrincipalId: string | null;
    ownerName: string | null;
    blockedBy: string[];
    refs: ApiWorkspaceTaskRef[];
    createdByUserId: string | null;
    completedByUserId: string | null;
    completedAt: string | null;
    createdAt: string;
    updatedAt: string;
    executions: ApiWorkspaceTaskExecution[];
}

export interface WorkspaceTaskView extends ApiWorkspaceTask {
    label: string;
    displayStatus: TeamBoardDisplayStatus;
}

export interface WorkspaceTaskProjection {
    rows: WorkspaceTaskView[];
    taskNoById: Record<string, number>;
    droppedMalformed: number;
    droppedDeleted: number;
}

export interface WorkspaceTaskInput {
    subject: string;
    description?: string | null;
    acceptanceCriteria?: string | null;
    ownerKind?: string | null;
    ownerPrincipalId?: string | null;
    ownerName?: string | null;
    blockedBy?: string[];
    refs?: ApiWorkspaceTaskRef[];
}

export interface WorkspaceTaskCompleteResponse {
    task: ApiWorkspaceTask;
    completedEvent: {
        eventType: string;
        eventKey: string;
        taskId: string;
        revision: number;
        workspaceId: string;
        completedBy: string;
        completedAt: string;
        ownerPrincipalId: string | null;
        refs: ApiWorkspaceTaskRef[];
    };
}

function isRecord(raw: unknown): raw is Record<string, unknown> {
    return typeof raw === "object" && raw !== null && !Array.isArray(raw);
}

function isNullableString(raw: unknown): raw is string | null {
    return raw === null || typeof raw === "string";
}

function isStringArray(raw: unknown): raw is string[] {
    return Array.isArray(raw) && raw.every((entry) => typeof entry === "string");
}

function isRef(raw: unknown): raw is ApiWorkspaceTaskRef {
    return isRecord(raw) && typeof raw.kind === "string" && typeof raw.id === "string";
}

function isExecution(raw: unknown): raw is ApiWorkspaceTaskExecution {
    return (
        isRecord(raw) &&
        typeof raw.linkId === "string" &&
        isNullableString(raw.sessionId) &&
        isNullableString(raw.runId) &&
        isNullableString(raw.agentPrincipalId) &&
        typeof raw.retired === "boolean" &&
        isNullableString(raw.retiredAt) &&
        typeof raw.createdAt === "string"
    );
}

function normalizeWorkspaceTask(raw: unknown): ApiWorkspaceTask | null {
    if (
        !isRecord(raw) ||
        typeof raw.taskId !== "string" ||
        typeof raw.workspaceId !== "string" ||
        typeof raw.taskNo !== "number" ||
        !Number.isFinite(raw.taskNo) ||
        typeof raw.revision !== "number" ||
        !Number.isFinite(raw.revision) ||
        typeof raw.subject !== "string" ||
        !isNullableString(raw.description) ||
        !isNullableString(raw.acceptanceCriteria) ||
        typeof raw.status !== "string" ||
        !(TEAM_TASK_STATUSES as readonly string[]).includes(raw.status) ||
        typeof raw.blocked !== "boolean" ||
        !isNullableString(raw.ownerKind) ||
        !isNullableString(raw.ownerPrincipalId) ||
        !isNullableString(raw.ownerName) ||
        !isStringArray(raw.blockedBy) ||
        !Array.isArray(raw.refs) ||
        !raw.refs.every(isRef) ||
        !isNullableString(raw.createdByUserId) ||
        !isNullableString(raw.completedByUserId) ||
        !isNullableString(raw.completedAt) ||
        typeof raw.createdAt !== "string" ||
        typeof raw.updatedAt !== "string" ||
        !Array.isArray(raw.executions) ||
        !raw.executions.every(isExecution)
    ) {
        return null;
    }
    return raw as unknown as ApiWorkspaceTask;
}

/**
 * 工作区任务列表的 fail-closed 投影。展示态复用 teamTasks.ts，不复制第二套状态映射。
 */
export function normalizeWorkspaceTaskProjection(rawTasks: unknown[]): WorkspaceTaskProjection {
    const rows: WorkspaceTaskView[] = [];
    const taskNoById: Record<string, number> = {};
    let droppedMalformed = 0;
    let droppedDeleted = 0;
    for (const raw of rawTasks) {
        const task = normalizeWorkspaceTask(raw);
        if (task === null) {
            droppedMalformed += 1;
            continue;
        }
        taskNoById[task.taskId] = task.taskNo;
        if (task.status === "deleted") {
            droppedDeleted += 1;
            continue;
        }
        rows.push({
            ...task,
            label: "task-" + task.taskNo,
            displayStatus: teamTaskDisplayStatus(task.status, !task.blocked),
        });
    }
    rows.sort((a, b) => a.taskNo - b.taskNo);
    return { rows, taskNoById, droppedMalformed, droppedDeleted };
}

export function countWorkspaceTasks(rows: WorkspaceTaskView[]) {
    return countBoardTasks(rows);
}

async function taskList(path: string): Promise<unknown[]> {
    const payload = await request<{ tasks?: unknown[] }>(path);
    if (!Array.isArray(payload.tasks)) {
        throw new Error("workspace task response is missing a tasks array");
    }
    return payload.tasks;
}

async function taskOne(path: string): Promise<ApiWorkspaceTask> {
    const task = normalizeWorkspaceTask(await request<unknown>(path));
    if (task === null) throw new Error("workspace task response has an invalid shape");
    return task;
}

export const workspaceTasksApi = {
    listWorkspace(workspaceId: string): Promise<unknown[]> {
        return taskList(`/workspaces/${encodeURIComponent(workspaceId)}/tasks`);
    },

    listSession(sessionId: string): Promise<unknown[]> {
        return taskList(`/sessions/${encodeURIComponent(sessionId)}/workspace-tasks`);
    },

    get(workspaceId: string, taskId: string): Promise<ApiWorkspaceTask> {
        return taskOne(
            `/workspaces/${encodeURIComponent(workspaceId)}/tasks/${encodeURIComponent(taskId)}`,
        );
    },

    async createTask(workspaceId: string, input: WorkspaceTaskInput): Promise<ApiWorkspaceTask> {
        const task = normalizeWorkspaceTask(
            await request<unknown>(`/workspaces/${encodeURIComponent(workspaceId)}/tasks`, {
                method: "POST",
                body: JSON.stringify(input),
            }),
        );
        if (task === null) throw new Error("create workspace task returned an invalid shape");
        return task;
    },

    async updateDetails(input: {
        workspaceId: string;
        taskId: string;
        expectedRevision: number;
        task: WorkspaceTaskInput;
    }): Promise<ApiWorkspaceTask> {
        const task = normalizeWorkspaceTask(
            await request<unknown>(
                `/workspaces/${encodeURIComponent(input.workspaceId)}/tasks/` +
                    encodeURIComponent(input.taskId),
                {
                    method: "PATCH",
                    body: JSON.stringify({
                        action: "update",
                        expectedRevision: input.expectedRevision,
                        task: input.task,
                    }),
                },
            ),
        );
        if (task === null) throw new Error("update workspace task returned an invalid shape");
        return task;
    },

    async start(
        workspaceId: string,
        taskId: string,
        expectedRevision: number,
    ): Promise<ApiWorkspaceTask> {
        const task = normalizeWorkspaceTask(
            await request<unknown>(
                `/workspaces/${encodeURIComponent(workspaceId)}/tasks/${encodeURIComponent(taskId)}`,
                {
                    method: "PATCH",
                    body: JSON.stringify({ action: "start", expectedRevision }),
                },
            ),
        );
        if (task === null) throw new Error("start workspace task returned an invalid shape");
        return task;
    },

    async complete(
        workspaceId: string,
        taskId: string,
        expectedRevision: number,
    ): Promise<WorkspaceTaskCompleteResponse> {
        const payload = await request<unknown>(
            `/workspaces/${encodeURIComponent(workspaceId)}/tasks/${encodeURIComponent(taskId)}`,
            {
                method: "PATCH",
                body: JSON.stringify({ action: "complete", expectedRevision }),
            },
        );
        if (!isRecord(payload) || !isRecord(payload.task) || !isRecord(payload.completedEvent)) {
            throw new Error("complete workspace task returned an invalid shape");
        }
        const task = normalizeWorkspaceTask(payload.task);
        if (task === null) throw new Error("complete workspace task returned an invalid task");
        return {
            task,
            completedEvent:
                payload.completedEvent as unknown as WorkspaceTaskCompleteResponse["completedEvent"],
        };
    },

    async delete(workspaceId: string, taskId: string, expectedRevision: number): Promise<void> {
        await request(
            `/workspaces/${encodeURIComponent(workspaceId)}/tasks/${encodeURIComponent(taskId)}` +
                `?expectedRevision=${encodeURIComponent(String(expectedRevision))}`,
            { method: "DELETE" },
        );
    },

    addExecution(
        workspaceId: string,
        taskId: string,
        input: {
            sessionId?: string | null;
            runId?: string | null;
            agentPrincipalId?: string | null;
        },
    ): Promise<ApiWorkspaceTask> {
        return request<unknown>(
            `/workspaces/${encodeURIComponent(workspaceId)}/tasks/${encodeURIComponent(taskId)}/executions`,
            { method: "POST", body: JSON.stringify(input) },
        ).then((payload) => {
            const task = normalizeWorkspaceTask(payload);
            if (task === null) throw new Error("execution link returned an invalid task");
            return task;
        });
    },

    retireExecution(
        workspaceId: string,
        taskId: string,
        linkId: string,
    ): Promise<ApiWorkspaceTask> {
        return request<unknown>(
            `/workspaces/${encodeURIComponent(workspaceId)}/tasks/${encodeURIComponent(taskId)}` +
                `/executions/${encodeURIComponent(linkId)}`,
            { method: "DELETE" },
        ).then((payload) => {
            const task = normalizeWorkspaceTask(payload);
            if (task === null) throw new Error("execution retire returned an invalid task");
            return task;
        });
    },

    async getSessionTeamBoard(sessionId: string): Promise<{
        teamRootSessionId: string | null;
        tasks: unknown[];
    }> {
        const payload = await request<unknown>(
            `/sessions/${encodeURIComponent(sessionId)}/team-tasks`,
        );
        if (!isRecord(payload) || !Array.isArray(payload.tasks)) {
            throw new Error("team task response is missing a tasks array");
        }
        return {
            teamRootSessionId:
                typeof payload.teamRootSessionId === "string" ? payload.teamRootSessionId : null,
            tasks: payload.tasks,
        };
    },
};
