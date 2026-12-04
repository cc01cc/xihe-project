import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../../i18n";
import { useAuthStore } from "../../../../stores/auth";
import WorkspaceTaskPanel from "../WorkspaceTaskPanel.vue";
import type { ApiWorkspaceTask } from "../../workspaceTasks";
import type * as WorkspaceTaskModule from "../../workspaceTasks";

const api = vi.hoisted(() => ({
    listWorkspace: vi.fn<() => Promise<unknown>>(),
    listSession: vi.fn<() => Promise<unknown>>(),
    get: vi.fn<() => Promise<unknown>>(),
    createTask: vi.fn<() => Promise<unknown>>(),
    updateDetails: vi.fn<() => Promise<unknown>>(),
    start: vi.fn<() => Promise<unknown>>(),
    complete: vi.fn<() => Promise<unknown>>(),
    delete: vi.fn<() => Promise<unknown>>(),
    addExecution: vi.fn<() => Promise<unknown>>(),
    retireExecution: vi.fn<() => Promise<unknown>>(),
    getSessionTeamBoard: vi.fn<() => Promise<unknown>>(),
}));

vi.mock("../../workspaceTasks", async (importOriginal) => {
    const actual = await importOriginal<typeof WorkspaceTaskModule>();
    return { ...actual, workspaceTasksApi: api };
});

const WORKSPACE = "11111111-1111-4111-8111-111111111111";
const TASK_1 = "aaaaaaaa-0000-4000-8000-000000000001";
const TASK_2 = "aaaaaaaa-0000-4000-8000-000000000002";
const DECISION = "bbbbbbbb-0000-4000-8000-000000000001";
const SESSION = "cccccccc-0000-4000-8000-000000000001";
const RUN = "dddddddd-0000-4000-8000-000000000001";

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
        createdAt: "2026-12-02T00:00:00Z",
        updatedAt: "2026-12-02T00:00:00Z",
        executions: [],
        ...overrides,
    };
}

async function mountPanel(
    options: {
        tasks?: ApiWorkspaceTask[];
        canWrite?: boolean;
        taskId?: string | null;
        reject?: unknown;
    } = {},
) {
    if (options.reject !== undefined) {
        api.listWorkspace.mockRejectedValue(options.reject);
    } else {
        api.listWorkspace.mockResolvedValue(options.tasks ?? []);
    }
    const pinia = createPinia();
    setActivePinia(pinia);
    const auth = useAuthStore();
    auth.workspace = {
        id: WORKSPACE,
        name: "Test Workspace",
        canWrite: options.canWrite ?? true,
        workspaceRole: (options.canWrite ?? true) ? "OWNER" : "VIEWER",
    } as never;
    const wrapper = mount(WorkspaceTaskPanel, {
        props: {
            workspaceId: WORKSPACE,
            mode: "workspace",
            taskId: options.taskId ?? null,
        },
        global: {
            plugins: [i18n, pinia],
            stubs: { AlertDialog: true },
        },
    });
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    localStorage.clear();
    for (const fn of Object.values(api)) fn.mockReset();
});

describe("WorkspaceTaskPanel four states", () => {
    it("workspace mode has exactly one page h1 and uses the task ledger title", async () => {
        const wrapper = await mountPanel({ tasks: [wireTask()] });
        const headings = wrapper.findAll("h1");
        expect(headings).toHaveLength(1);
        expect(headings[0]?.text()).toBe("工作区任务");
        expect(wrapper.find('[data-testid="workspace-task-list-section"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("renders only the data state when tasks exist", async () => {
        const wrapper = await mountPanel({ tasks: [wireTask()] });
        expect(wrapper.find('[data-testid="workspace-task-data"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-task-empty"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-task-error"]').exists()).toBe(false);
        expect(wrapper.text()).toContain("ship the task panel");
        wrapper.unmount();
    });

    it("renders only the empty state for a legal empty array", async () => {
        const wrapper = await mountPanel({ tasks: [] });
        expect(wrapper.find('[data-testid="workspace-task-empty"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-task-error"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-task-data"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("renders only the error state for a 404 and keeps the technical details", async () => {
        const wrapper = await mountPanel({
            reject: {
                problem: { code: "MOCK_ENDPOINT_MISSING", detail: "GET /workspaces/x/tasks" },
            },
        });
        expect(wrapper.find('[data-testid="workspace-task-error"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-task-empty"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-task-data"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-task-error-code"]').text()).toBe(
            "MOCK_ENDPOINT_MISSING",
        );
        expect(wrapper.find('[data-testid="workspace-task-error-detail"]').text()).toContain(
            "GET /workspaces/x/tasks",
        );
        wrapper.unmount();
    });

    it("recovers from the error state through retry", async () => {
        api.listWorkspace.mockRejectedValueOnce({
            problem: { code: "WORKSPACE_TASK_UNAVAILABLE", detail: "task store offline" },
        });
        const wrapper = await mountPanel();
        expect(wrapper.find('[data-testid="workspace-task-error"]').exists()).toBe(true);

        api.listWorkspace.mockResolvedValueOnce([]);
        await wrapper.get('[data-testid="workspace-task-retry"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-task-error"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-task-empty"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("hides every write affordance for a read-only viewer", async () => {
        const wrapper = await mountPanel({
            tasks: [wireTask()],
            canWrite: false,
            taskId: TASK_1,
        });
        expect(wrapper.find('[data-testid="workspace-task-create"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-task-start"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-task-edit"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-task-delete"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-task-detail"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("marks the task addressed by the route focus target", async () => {
        const wrapper = await mountPanel({ tasks: [wireTask()], taskId: TASK_1 });
        expect(wrapper.get(`[data-task-id="${TASK_1}"]`).attributes("data-focused")).toBe("true");
        expect(wrapper.find('[data-testid="workspace-task-detail"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("turns detail refs, blockedBy and execution ids into entity links", async () => {
        const wrapper = await mountPanel({
            tasks: [
                wireTask({
                    blockedBy: [TASK_2],
                    refs: [
                        { kind: "decision", id: DECISION },
                        { kind: "mystery", id: "opaque" },
                    ],
                    executions: [
                        {
                            linkId: "link-1",
                            sessionId: SESSION,
                            runId: RUN,
                            agentPrincipalId: null,
                            retired: false,
                            retiredAt: null,
                            createdAt: "2026-12-02T00:00:00Z",
                        },
                    ],
                }),
            ],
            taskId: TASK_1,
        });

        expect(
            wrapper.get(`[data-testid="workspace-task-blocked-${TASK_2}"]`).attributes("href"),
        ).toBe(`/workbench/${WORKSPACE}/tasks?focus=task:${TASK_2}`);
        expect(
            wrapper
                .get(`[data-testid="workspace-task-ref-decision:${DECISION}"]`)
                .attributes("href"),
        ).toBe(`/workbench/${WORKSPACE}/decisions?focus=decision:${DECISION}`);
        expect(wrapper.text()).toContain("mystery:opaque");
        expect(wrapper.find(`[data-testid="workspace-task-ref-mystery:opaque"]`).exists()).toBe(
            false,
        );
        expect(
            wrapper
                .get(`[data-testid="workspace-task-execution-session-link-1"]`)
                .attributes("href"),
        ).toBe(`/workbench/${WORKSPACE}/session/${SESSION}?focus=session:${SESSION}`);
        expect(
            wrapper.get(`[data-testid="workspace-task-execution-run-link-1"]`).attributes("href"),
        ).toBe(`/workbench/${WORKSPACE}/session/${SESSION}?focus=run:${RUN}`);
        wrapper.unmount();
    });
});
