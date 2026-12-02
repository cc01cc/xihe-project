/**
 * 工作区任务面（`/api/v1/workspaces/{workspaceId}/tasks`）的预览夹具 + dispatch。
 *
 * <p>形状照 `WorkspaceTaskController`：列表是 `{tasks: TaskView[]}`，创建是 201 裸
 * `TaskView`，PATCH 的 start/complete 也是裸 `TaskView`（complete 额外带 completedEvent），
 * 删除保留墓碑后返回裸 `TaskView`。字段集与 `features/workspace/workspaceTasks.ts` 的
 * fail-closed 投影一致，不在这里发明第二套字段。</p>
 *
 * <p>写面是**可变**的：创建 / 开始 / 完成 / 删除 / 关联执行都会改同一份内存表，
 * 否则“点完列表不变”会被误读成产品缺陷。未知 workspace 返回合法空集（预览车道
 * 只建模当前工作区；合法空集不会像 404 那样在页面留下红条）。</p>
 */
import { randomUUID } from "node:crypto";
import { MOCK_SESSION_PRINCIPAL_ID, MOCK_SESSION_WORKSPACE_ID } from "./sessions";

export type MockWorkspaceTaskStatus = "pending" | "in_progress" | "completed" | "deleted";

export interface MockWorkspaceTaskRef {
    kind: string;
    id: string;
}

export interface MockWorkspaceTaskExecution {
    linkId: string;
    sessionId: string | null;
    runId: string | null;
    agentPrincipalId: string | null;
    retired: boolean;
    retiredAt: string | null;
    createdAt: string;
}

export interface MockWorkspaceTaskRow {
    taskId: string;
    workspaceId: string;
    taskNo: number;
    revision: number;
    subject: string;
    description: string | null;
    acceptanceCriteria: string | null;
    status: MockWorkspaceTaskStatus;
    blockedBy: string[];
    refs: MockWorkspaceTaskRef[];
    ownerKind: string | null;
    ownerPrincipalId: string | null;
    ownerName: string | null;
    createdByUserId: string | null;
    completedByUserId: string | null;
    completedAt: string | null;
    createdAt: string;
    updatedAt: string;
    executions: MockWorkspaceTaskExecution[];
}

export interface MockWorkspaceTaskDispatchResult {
    status: number;
    body: unknown;
}

export interface MockWorkspaceTaskRequest {
    method: string;
    path: string;
    url: URL;
    readJsonBody: () => Promise<Record<string, unknown>>;
}

const T0 = "2026-12-02T01:00:00.000Z";
const T1 = "2026-12-02T02:30:00.000Z";
const S1 = "c1f0c4d2-7b3e-4c55-8f10-5d2c9b000101";

const TASK_1 = "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000601";
const TASK_2 = "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000602";
const TASK_3 = "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000603";
const TASK_4 = "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000604";
const TASK_5 = "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000605";

function seed(workspaceId: string): MockWorkspaceTaskRow[] {
    return [
        {
            taskId: TASK_1,
            workspaceId,
            taskNo: 1,
            revision: 1,
            subject: "核对任务面板四态",
            description: "加载、错误、空数组、有数据必须互斥。",
            acceptanceCriteria: "错误态不出现空态，重试可恢复。",
            status: "pending",
            blockedBy: [],
            refs: [{ kind: "spec", id: "spec/session/team-tasks.md" }],
            ownerKind: "human",
            ownerPrincipalId: null,
            ownerName: "张安",
            createdByUserId: "mock-user",
            completedByUserId: null,
            completedAt: null,
            createdAt: T0,
            updatedAt: T0,
            executions: [],
        },
        {
            taskId: TASK_2,
            workspaceId,
            taskNo: 2,
            revision: 2,
            subject: "让 Agent 复跑任务板回归",
            description: "进行中的任务展示执行切片与会话关联。",
            acceptanceCriteria: "详情里能看到会话与 Agent。",
            status: "in_progress",
            blockedBy: [],
            refs: [{ kind: "task", id: "task-1649" }],
            ownerKind: "agent",
            ownerPrincipalId: MOCK_SESSION_PRINCIPAL_ID,
            ownerName: "巡检 Agent",
            createdByUserId: "mock-user",
            completedByUserId: null,
            completedAt: null,
            createdAt: T0,
            updatedAt: T1,
            executions: [
                {
                    linkId: "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000701",
                    sessionId: S1,
                    runId: "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000702",
                    agentPrincipalId: MOCK_SESSION_PRINCIPAL_ID,
                    retired: false,
                    retiredAt: null,
                    createdAt: T1,
                },
            ],
        },
        {
            taskId: TASK_3,
            workspaceId,
            taskNo: 3,
            revision: 1,
            subject: "补齐阻塞任务的依赖展示",
            description: null,
            acceptanceCriteria: null,
            status: "pending",
            blockedBy: [TASK_2],
            refs: [],
            ownerKind: null,
            ownerPrincipalId: null,
            ownerName: null,
            createdByUserId: "mock-user",
            completedByUserId: null,
            completedAt: null,
            createdAt: T0,
            updatedAt: T0,
            executions: [],
        },
        {
            taskId: TASK_4,
            workspaceId,
            taskNo: 4,
            revision: 3,
            subject: "固化任务完成事件口径",
            description: "只记录 CAS 成功的 completed 事实。",
            acceptanceCriteria: "完成事件带 taskId 与 revision。",
            status: "completed",
            blockedBy: [],
            refs: [{ kind: "decision", id: "D-1986" }],
            ownerKind: "human",
            ownerPrincipalId: null,
            ownerName: "张安",
            createdByUserId: "mock-user",
            completedByUserId: "mock-user",
            completedAt: T1,
            createdAt: T0,
            updatedAt: T1,
            executions: [],
        },
        {
            taskId: TASK_5,
            workspaceId,
            taskNo: 5,
            revision: 2,
            subject: "早期草案：任务面板独立工作流",
            description: "已作废，不进入列表。",
            acceptanceCriteria: null,
            status: "deleted",
            blockedBy: [],
            refs: [],
            ownerKind: null,
            ownerPrincipalId: null,
            ownerName: null,
            createdByUserId: "mock-user",
            completedByUserId: null,
            completedAt: null,
            createdAt: T0,
            updatedAt: T1,
            executions: [],
        },
    ];
}

const stores = new Map<string, MockWorkspaceTaskRow[]>();

function rowsFor(workspaceId: string): MockWorkspaceTaskRow[] {
    let rows = stores.get(workspaceId);
    if (rows === undefined) {
        rows = workspaceId === MOCK_SESSION_WORKSPACE_ID ? seed(workspaceId) : [];
        stores.set(workspaceId, rows);
    }
    return rows;
}

export function resetWorkspaceTaskFixture(): void {
    stores.clear();
}

function problem(status: number, code: string, detail: string): MockWorkspaceTaskDispatchResult {
    return {
        status,
        body: { type: "about:blank", title: code, status, code, detail, requestId: "mock-request" },
    };
}

function cloneRefs(refs: MockWorkspaceTaskRef[]): MockWorkspaceTaskRef[] {
    return refs.map((ref) => ({ ...ref }));
}

function cloneExecutions(rows: MockWorkspaceTaskExecution[]): MockWorkspaceTaskExecution[] {
    return rows.map((row) => ({ ...row }));
}

function isBlocked(task: MockWorkspaceTaskRow, rows: MockWorkspaceTaskRow[]): boolean {
    return task.blockedBy.some((id) => {
        const dependency = rows.find((row) => row.taskId === id);
        return dependency === undefined || dependency.status !== "completed";
    });
}

function view(task: MockWorkspaceTaskRow, rows: MockWorkspaceTaskRow[]): Record<string, unknown> {
    return {
        taskId: task.taskId,
        workspaceId: task.workspaceId,
        taskNo: task.taskNo,
        revision: task.revision,
        subject: task.subject,
        description: task.description,
        acceptanceCriteria: task.acceptanceCriteria,
        status: task.status,
        blocked: isBlocked(task, rows),
        ownerKind: task.ownerKind,
        ownerPrincipalId: task.ownerPrincipalId,
        ownerName: task.ownerName,
        blockedBy: [...task.blockedBy],
        refs: cloneRefs(task.refs),
        createdByUserId: task.createdByUserId,
        completedByUserId: task.completedByUserId,
        completedAt: task.completedAt,
        createdAt: task.createdAt,
        updatedAt: task.updatedAt,
        executions: cloneExecutions(task.executions),
    };
}

function listView(rows: MockWorkspaceTaskRow[]): MockWorkspaceTaskRow[] {
    return rows.filter((row) => row.status !== "deleted").sort((a, b) => a.taskNo - b.taskNo);
}

function nullableString(value: unknown): string | null | undefined {
    if (value === null || value === undefined) return null;
    return typeof value === "string" ? value : undefined;
}

function stringList(value: unknown): string[] | null {
    if (value === undefined) return [];
    if (!Array.isArray(value) || !value.every((entry) => typeof entry === "string")) return null;
    return value;
}

function taskRefs(value: unknown): MockWorkspaceTaskRef[] | null {
    if (value === undefined) return [];
    if (!Array.isArray(value)) return null;
    const refs: MockWorkspaceTaskRef[] = [];
    for (const raw of value) {
        if (typeof raw !== "object" || raw === null) return null;
        const record = raw as Record<string, unknown>;
        if (typeof record.kind !== "string" || typeof record.id !== "string") return null;
        refs.push({ kind: record.kind, id: record.id });
    }
    return refs;
}

interface TaskFields {
    subject: string;
    description: string | null;
    acceptanceCriteria: string | null;
    ownerKind: string | null;
    ownerPrincipalId: string | null;
    ownerName: string | null;
    blockedBy: string[];
    refs: MockWorkspaceTaskRef[];
}

function fields(raw: Record<string, unknown>): TaskFields | null {
    const subject = typeof raw.subject === "string" ? raw.subject.trim() : "";
    if (subject.length === 0 || subject.length > 200) return null;
    const description = nullableString(raw.description);
    const acceptanceCriteria = nullableString(raw.acceptanceCriteria);
    const ownerKind = nullableString(raw.ownerKind);
    const ownerPrincipalId = nullableString(raw.ownerPrincipalId);
    const ownerName = nullableString(raw.ownerName);
    const blockedBy = stringList(raw.blockedBy);
    const refs = taskRefs(raw.refs);
    if (
        description === undefined ||
        acceptanceCriteria === undefined ||
        ownerKind === undefined ||
        ownerPrincipalId === undefined ||
        ownerName === undefined ||
        blockedBy === null ||
        refs === null
    ) {
        return null;
    }
    return {
        subject,
        description,
        acceptanceCriteria,
        ownerKind,
        ownerPrincipalId,
        ownerName,
        blockedBy,
        refs,
    };
}

function applyFields(task: MockWorkspaceTaskRow, input: TaskFields): void {
    task.subject = input.subject;
    task.description = input.description;
    task.acceptanceCriteria = input.acceptanceCriteria;
    task.ownerKind = input.ownerKind;
    task.ownerPrincipalId = input.ownerPrincipalId;
    task.ownerName = input.ownerName;
    task.blockedBy = [...input.blockedBy];
    task.refs = cloneRefs(input.refs);
}

function createTask(
    workspaceId: string,
    rows: MockWorkspaceTaskRow[],
    body: Record<string, unknown>,
): MockWorkspaceTaskDispatchResult {
    const input = fields(body);
    if (input === null) {
        return problem(400, "INVALID_REQUEST", "subject is required (max 200 characters)");
    }
    const now = new Date().toISOString();
    const task: MockWorkspaceTaskRow = {
        taskId: randomUUID(),
        workspaceId,
        taskNo: rows.reduce((max, row) => Math.max(max, row.taskNo), 0) + 1,
        revision: 1,
        subject: input.subject,
        description: input.description,
        acceptanceCriteria: input.acceptanceCriteria,
        status: "pending",
        blockedBy: [...input.blockedBy],
        refs: cloneRefs(input.refs),
        ownerKind: input.ownerKind,
        ownerPrincipalId: input.ownerPrincipalId,
        ownerName: input.ownerName,
        createdByUserId: "mock-user",
        completedByUserId: null,
        completedAt: null,
        createdAt: now,
        updatedAt: now,
        executions: [],
    };
    rows.push(task);
    return { status: 201, body: view(task, rows) };
}

function patchTask(
    task: MockWorkspaceTaskRow,
    rows: MockWorkspaceTaskRow[],
    body: Record<string, unknown>,
): MockWorkspaceTaskDispatchResult {
    const expectedRevision =
        typeof body.expectedRevision === "number" ? body.expectedRevision : null;
    if (expectedRevision === null) {
        return problem(400, "INVALID_REQUEST", "expectedRevision is required");
    }
    if (expectedRevision !== task.revision) {
        return problem(409, "REVISION_CONFLICT", "task revision changed");
    }
    const action = typeof body.action === "string" ? body.action : "";
    if (action === "update") {
        const raw = body.task;
        if (typeof raw !== "object" || raw === null) {
            return problem(400, "INVALID_REQUEST", "task is required for update");
        }
        const input = fields(raw as Record<string, unknown>);
        if (input === null) {
            return problem(400, "INVALID_REQUEST", "subject is required (max 200 characters)");
        }
        applyFields(task, input);
    } else if (action === "start") {
        if (task.status !== "pending") {
            return problem(409, "INVALID_TRANSITION", "only pending tasks can start");
        }
        task.status = "in_progress";
    } else if (action === "complete") {
        if (task.status !== "in_progress") {
            return problem(409, "INVALID_TRANSITION", "only in-progress tasks can complete");
        }
        task.status = "completed";
        task.completedAt = new Date().toISOString();
        task.completedByUserId = "mock-user";
    } else {
        return problem(400, "INVALID_REQUEST", "action must be update, start, or complete");
    }
    task.revision += 1;
    task.updatedAt = new Date().toISOString();
    if (action !== "complete") return { status: 200, body: view(task, rows) };
    return {
        status: 200,
        body: {
            task: view(task, rows),
            completedEvent: {
                eventType: "workspace_task.completed",
                eventKey: `workspace_task.completed:${task.taskId}:${task.revision}`,
                taskId: task.taskId,
                revision: task.revision,
                workspaceId: task.workspaceId,
                completedBy: task.completedByUserId,
                completedAt: task.completedAt,
                ownerPrincipalId: task.ownerPrincipalId,
                refs: cloneRefs(task.refs),
            },
        },
    };
}

/**
 * 任务面 dispatch。未知 suffix/方法返回 `null`，上层继续走
 * `MOCK_ENDPOINT_MISSING` 404，不做通配 200。
 */
export async function handleWorkspaceTaskResource({
    method,
    path,
    url,
    readJsonBody,
}: MockWorkspaceTaskRequest): Promise<MockWorkspaceTaskDispatchResult | null> {
    const listMatch = path.match(/^\/workspaces\/([^/]+)\/tasks$/);
    const itemMatch = path.match(/^\/workspaces\/([^/]+)\/tasks\/([^/]+)$/);
    const executionMatch = path.match(
        /^\/workspaces\/([^/]+)\/tasks\/([^/]+)\/executions\/([^/]+)$/,
    );
    const executionsMatch = path.match(/^\/workspaces\/([^/]+)\/tasks\/([^/]+)\/executions$/);
    if (!listMatch && !itemMatch && !executionMatch && !executionsMatch) return null;

    const match = listMatch ?? itemMatch ?? executionsMatch ?? executionMatch!;
    const workspaceId = decodeURIComponent(match[1]!);
    const rows = rowsFor(workspaceId);

    if (listMatch) {
        if (method === "GET") {
            return { status: 200, body: { tasks: listView(rows).map((row) => view(row, rows)) } };
        }
        if (method === "POST") return createTask(workspaceId, rows, await readJsonBody());
        return null;
    }

    const taskId = decodeURIComponent(match[2]!);
    const task = rows.find((row) => row.taskId === taskId);
    if (task === undefined) {
        return problem(404, "WORKSPACE_TASK_NOT_FOUND", "Workspace task not found");
    }

    if (executionMatch) {
        if (method !== "DELETE") return null;
        const linkId = decodeURIComponent(executionMatch[3]!);
        const link = task.executions.find((row) => row.linkId === linkId);
        if (link === undefined) {
            return problem(404, "TASK_EXECUTION_NOT_FOUND", "Task execution link not found");
        }
        link.retired = true;
        link.retiredAt = new Date().toISOString();
        task.revision += 1;
        task.updatedAt = link.retiredAt;
        return { status: 200, body: view(task, rows) };
    }

    if (executionsMatch) {
        if (method !== "POST") return null;
        const body = await readJsonBody();
        const link: MockWorkspaceTaskExecution = {
            linkId: randomUUID(),
            sessionId: nullableString(body.sessionId) ?? null,
            runId: nullableString(body.runId) ?? null,
            agentPrincipalId: nullableString(body.agentPrincipalId) ?? null,
            retired: false,
            retiredAt: null,
            createdAt: new Date().toISOString(),
        };
        if (link.sessionId === null && link.runId === null && link.agentPrincipalId === null) {
            return problem(
                400,
                "INVALID_REQUEST",
                "one of sessionId, runId, or agentPrincipalId is required",
            );
        }
        task.executions.push(link);
        task.revision += 1;
        task.updatedAt = link.createdAt;
        return { status: 200, body: view(task, rows) };
    }

    if (method === "GET") return { status: 200, body: view(task, rows) };
    if (method === "PATCH") return patchTask(task, rows, await readJsonBody());
    if (method === "DELETE") {
        const expected = Number(url.searchParams.get("expectedRevision"));
        if (!Number.isFinite(expected)) {
            return problem(400, "INVALID_REQUEST", "expectedRevision is required");
        }
        if (expected !== task.revision) {
            return problem(409, "REVISION_CONFLICT", "task revision changed");
        }
        task.status = "deleted";
        task.revision += 1;
        task.updatedAt = new Date().toISOString();
        return { status: 200, body: view(task, rows) };
    }
    return null;
}
