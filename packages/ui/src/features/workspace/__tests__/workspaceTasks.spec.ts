import { describe, expect, it } from "vitest";
import {
    countWorkspaceTasks,
    normalizeWorkspaceTaskProjection,
    type ApiWorkspaceTask,
} from "../workspaceTasks";

const WORKSPACE = "11111111-1111-4111-8111-111111111111";
const TASK_1 = "aaaaaaaa-0000-4000-8000-000000000001";
const TASK_2 = "aaaaaaaa-0000-4000-8000-000000000002";
const TASK_3 = "aaaaaaaa-0000-4000-8000-000000000003";

function wireTask(overrides: Partial<ApiWorkspaceTask> = {}): ApiWorkspaceTask {
    return {
        taskId: TASK_1,
        workspaceId: WORKSPACE,
        taskNo: 1,
        revision: 1,
        subject: "ship the task panel",
        description: null,
        acceptanceCriteria: null,
        status: "pending",
        blocked: false,
        ownerKind: null,
        ownerPrincipalId: null,
        ownerName: null,
        blockedBy: [],
        refs: [],
        createdByUserId: null,
        completedByUserId: null,
        completedAt: null,
        createdAt: "2026-12-01T00:00:00Z",
        updatedAt: "2026-12-01T00:00:00Z",
        executions: [],
        ...overrides,
    };
}

describe("normalizeWorkspaceTaskProjection", () => {
    it("reuses the team task display mapping and drops tombstones", () => {
        const projection = normalizeWorkspaceTaskProjection([
            wireTask(),
            wireTask({ taskId: TASK_2, taskNo: 2, blocked: true }),
            wireTask({ taskId: TASK_3, taskNo: 3, status: "completed" }),
            wireTask({ taskId: "deleted", taskNo: 4, status: "deleted" }),
            { taskId: "broken" },
        ]);

        expect(projection.rows.map((row) => row.displayStatus)).toEqual([
            "pending",
            "blocked",
            "completed",
        ]);
        expect(projection.rows.map((row) => row.label)).toEqual(["task-1", "task-2", "task-3"]);
        expect(projection.droppedDeleted).toBe(1);
        expect(projection.droppedMalformed).toBe(1);
        expect(countWorkspaceTasks(projection.rows)).toEqual({
            completed: 1,
            inProgress: 0,
            pending: 2,
        });
    });
});
