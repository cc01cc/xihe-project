import { Readable } from "node:stream";
import { beforeEach, describe, expect, it } from "vitest";
import { mockApiPlugin } from "../../api-server";
import { MOCK_SESSION_WORKSPACE_ID } from "../sessions";
import { handleWorkspaceTaskResource, resetWorkspaceTaskFixture } from "../workspaceTasks";

const PATH = `/workspaces/${MOCK_SESSION_WORKSPACE_ID}/tasks`;

function call(method: string, path: string, body: Record<string, unknown> = {}, search = "") {
    return handleWorkspaceTaskResource({
        method,
        path,
        url: new URL(path + search, "http://mock.local"),
        readJsonBody: () => Promise.resolve(body),
    });
}

interface TaskPage {
    tasks: Array<Record<string, unknown>>;
}

type ApiHandler = (req: unknown, res: unknown) => void;

function mountApiHandler(): ApiHandler {
    let handler: ApiHandler | null = null;
    const plugin = mockApiPlugin();
    const server = {
        middlewares: {
            use: (first: unknown, second?: unknown) => {
                if (first === "/api/v1" && typeof second === "function") {
                    handler = second as ApiHandler;
                }
            },
        },
    };
    (plugin as unknown as { configureServer: (server: unknown) => void }).configureServer(server);
    if (handler === null) throw new Error("mock api middleware 未注册");
    return handler;
}

function callApi(handler: ApiHandler, url: string): Promise<{ status: number; body: unknown }> {
    return new Promise((resolve, reject) => {
        const req = Readable.from([]) as unknown as Record<string, unknown>;
        req.method = "GET";
        req.url = url;
        req.headers = {};
        const res = {
            statusCode: 200,
            setHeader() {},
            end(text?: string) {
                try {
                    resolve({
                        status: (this as unknown as { statusCode: number }).statusCode,
                        body: text ? JSON.parse(text) : null,
                    });
                } catch (cause) {
                    reject(cause);
                }
            },
        };
        handler(req, res);
    });
}

beforeEach(() => {
    resetWorkspaceTaskFixture();
});

describe("preview workspace task dispatch", () => {
    it("GET returns the real {tasks} envelope and hides tombstones", async () => {
        const answer = await call("GET", PATH);
        expect(answer?.status).toBe(200);
        const page = answer?.body as TaskPage;
        expect(page.tasks).toHaveLength(4);
        expect(page.tasks.map((row) => row.status)).toEqual([
            "pending",
            "in_progress",
            "pending",
            "completed",
        ]);
        expect(page.tasks[1]?.executions).toHaveLength(1);
        expect(page.tasks[2]?.blocked).toBe(true);
        expect(page.tasks.every((row) => Array.isArray(row.refs))).toBe(true);
    });

    it("POST creates a task with the next taskNo and GET then returns it", async () => {
        const created = await call("POST", PATH, {
            subject: "新建任务",
            description: null,
            acceptanceCriteria: "能出现在列表里",
            ownerKind: null,
            ownerPrincipalId: null,
            ownerName: null,
            blockedBy: [],
            refs: [{ kind: "spec", id: "spec/session/team-tasks.md" }],
        });
        expect(created?.status).toBe(201);
        expect(created?.body).toMatchObject({ taskNo: 6, subject: "新建任务", revision: 1 });

        const page = (await call("GET", PATH))?.body as TaskPage;
        expect(page.tasks).toHaveLength(5);
        expect(page.tasks.at(-1)).toMatchObject({ subject: "新建任务" });
    });

    it("PATCH start/complete publishes a completedEvent with the new revision", async () => {
        const taskId = "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000601";
        const started = await call("PATCH", `${PATH}/${taskId}`, {
            action: "start",
            expectedRevision: 1,
        });
        expect(started?.status).toBe(200);
        expect(started?.body).toMatchObject({ status: "in_progress", revision: 2 });

        const completed = await call("PATCH", `${PATH}/${taskId}`, {
            action: "complete",
            expectedRevision: 2,
        });
        expect(completed?.status).toBe(200);
        expect(completed?.body).toMatchObject({
            task: { status: "completed", revision: 3 },
            completedEvent: {
                eventType: "workspace_task.completed",
                taskId,
                revision: 3,
            },
        });
    });

    it("DELETE tombstones the task and removes it from the list", async () => {
        const taskId = "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000601";
        const deleted = await call("DELETE", `${PATH}/${taskId}`, {}, "?expectedRevision=1");
        expect(deleted?.status).toBe(200);
        expect(deleted?.body).toMatchObject({ status: "deleted", revision: 2 });

        const page = (await call("GET", PATH))?.body as TaskPage;
        expect(page.tasks).toHaveLength(3);
    });

    it("execution retire marks the link retired and bumps the task revision", async () => {
        const taskId = "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000602";
        const linkId = "f1a0c4d2-7b3e-4c55-8f10-5d2c9b000701";
        const answer = await call("DELETE", `${PATH}/${taskId}/executions/${linkId}`);
        expect(answer?.status).toBe(200);
        expect(answer?.body).toMatchObject({
            revision: 3,
            executions: [{ linkId, retired: true }],
        });
    });

    it("keeps unknown suffixes and unknown workspaces honest", async () => {
        expect(await call("GET", `${PATH}/unknown/suffix`)).toBeNull();

        const other = `/workspaces/00000000-0000-4000-8000-000000000000/tasks`;
        const answer = await call("GET", other);
        expect(answer?.status).toBe(200);
        expect((answer?.body ?? ({} as TaskPage)).tasks).toEqual([]);
    });

    it("api-server routes GET /workspaces/{id}/tasks to the dispatch", async () => {
        const answer = await callApi(mountApiHandler(), `/api/v1${PATH}`);
        expect(answer.status).toBe(200);
        expect((answer.body as TaskPage).tasks).toHaveLength(4);
    });
});
