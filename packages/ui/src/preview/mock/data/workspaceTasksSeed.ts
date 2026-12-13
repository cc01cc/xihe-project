/**
 * 工作区任务种子夹具：5 条固定任务（含 blockedBy / 完成态 / 归属会话）。
 *
 * <p>与 dispatch 逻辑分开：种子只是数据，`workspaceTasks.ts` 才持有内存 store 与请求处理。</p>
 */
import { MOCK_SESSION_PRINCIPAL_ID } from "./sessions";
import type { MockWorkspaceTaskRow } from "./workspaceTasks";

const T0 = "2026-12-02T01:00:00.000Z";
const T1 = "2026-12-02T02:30:00.000Z";
const S1 = "c1f0c4d2-7b3e-4c55-8f10-5d2c9b000101";

const TASK_1 = "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000601";
const TASK_2 = "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000602";
const TASK_3 = "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000603";
const TASK_4 = "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000604";
const TASK_5 = "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000605";

export function seed(workspaceId: string): MockWorkspaceTaskRow[] {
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
