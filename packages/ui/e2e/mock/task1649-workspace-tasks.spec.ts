import type { Page, Route } from "@playwright/test";
import { expect, test, DEFAULT_MOCK_ALLOW } from "./helpers/mock-test";
import { MOCK_WORKSPACE_ID, setupMockAuth, setupMockSessions } from "./helpers/auth";
import { EXPECT_TIMEOUT_MS } from "../timeouts";

/**
 * task-1649：工作区任务页的四态互斥。
 *
 * <p>根因不是 CP 缺路由（`WorkspaceTaskController` 已有），而是 mock 车道没有
 * `GET /workspaces/{id}/tasks`，页面兜底 404；同时面板把错误 Alert 与空态写成两条
 * 独立的 `v-if`，于是“加载失败 + 暂无任务”同时出现在屏幕上。本 spec 从网络层分别
 * 桩出 404 / 500 / 空数组 / 正常数据，钉住四态互斥与错误恢复。</p>
 */
const TASKS = /\/api\/v1\/workspaces\/[^/]+\/tasks(?:\?.*)?$/;

const TASK_1 = "aaaaaaaa-0000-4000-8000-000000000001";
const TASK_2 = "aaaaaaaa-0000-4000-8000-000000000002";

function wireTask(overrides: Record<string, unknown> = {}): Record<string, unknown> {
    return {
        taskId: TASK_1,
        workspaceId: MOCK_WORKSPACE_ID,
        taskNo: 1,
        revision: 1,
        subject: "补任务面板四态",
        description: "错误态不得和空态同屏。",
        acceptanceCriteria: "错误只显示错误，空数组只显示空态。",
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

async function stubTaskList(page: Page, handler: (route: Route) => Promise<void>): Promise<void> {
    await page.route(TASKS, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await handler(route);
    });
}

async function bootstrap(page: Page, options: Parameters<typeof setupMockAuth>[1] = {}) {
    await setupMockAuth(page, options);
    await setupMockSessions(page, { sessions: [] });
}

async function gotoTasks(page: Page): Promise<void> {
    await page.goto(`/workbench/${MOCK_WORKSPACE_ID}/tasks`);
}

test.describe("workspace task panel states", () => {
    test.use({
        mockAllow: [...DEFAULT_MOCK_ALLOW, String.raw`/api/v1/workspaces/[^/]+/tasks`],
    });

    for (const status of [403, 404, 500] as const) {
        test(`task-1649: ${status} shows only the error state and keeps technical detail`, async ({
            page,
        }) => {
            await bootstrap(page);
            const code =
                status === 403
                    ? "WORKSPACE_TASK_FORBIDDEN"
                    : status === 404
                      ? "MOCK_ENDPOINT_MISSING"
                      : "WORKSPACE_TASK_UNAVAILABLE";
            await stubTaskList(page, (route) =>
                route.fulfill({
                    status,
                    contentType: "application/problem+json",
                    body: JSON.stringify({
                        status,
                        code,
                        detail: "task list is unavailable",
                        requestId: "e2e-task-1649",
                    }),
                }),
            );
            await gotoTasks(page);

            await expect(page.getByTestId("workspace-task-error")).toBeVisible({
                timeout: EXPECT_TIMEOUT_MS,
            });
            await expect(page.getByTestId("workspace-task-empty")).toHaveCount(0);
            await expect(page.getByTestId("workspace-task-data")).toHaveCount(0);
            await expect(page.getByText("暂无工作区任务")).toHaveCount(0);

            await page.getByTestId("workspace-task-error").locator("summary").click();
            await expect(page.getByTestId("workspace-task-error-code")).toBeVisible();
            await expect(page.getByTestId("workspace-task-error-code")).toHaveText(code);
            await expect(page.getByTestId("workspace-task-error-detail")).toContainText(
                "task list is unavailable",
            );
        });
    }

    test("task-1649: a legal empty array shows only the empty state", async ({ page }) => {
        await bootstrap(page);
        await stubTaskList(page, (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ tasks: [] }),
            }),
        );
        await gotoTasks(page);

        await expect(page.getByTestId("workspace-task-empty")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("workspace-task-error")).toHaveCount(0);
        await expect(page.getByTestId("workspace-task-data")).toHaveCount(0);
        await expect(page.getByTestId("workspace-task-create")).toBeVisible();
    });

    test("task-1649: task rows render in the data state", async ({ page }) => {
        await bootstrap(page);
        await stubTaskList(page, (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    tasks: [
                        wireTask(),
                        wireTask({
                            taskId: TASK_2,
                            taskNo: 2,
                            revision: 2,
                            subject: "完成事件口径",
                            status: "completed",
                            completedAt: "2026-12-02T02:00:00Z",
                            completedByUserId: "user-1",
                        }),
                    ],
                }),
            }),
        );
        await gotoTasks(page);

        await expect(page.getByTestId("workspace-task-data")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByText("补任务面板四态")).toBeVisible();
        await expect(page.getByText("完成事件口径")).toBeVisible();
        await expect(page.getByTestId("workspace-task-empty")).toHaveCount(0);
        await expect(page.getByTestId("workspace-task-error")).toHaveCount(0);
    });

    test("task-1649: retry recovers from error to empty without overlapping states", async ({
        page,
    }) => {
        await bootstrap(page);
        await stubTaskList(page, (route) =>
            route.fulfill({
                status: 500,
                contentType: "application/problem+json",
                body: JSON.stringify({
                    status: 500,
                    code: "WORKSPACE_TASK_UNAVAILABLE",
                    detail: "task store offline",
                }),
            }),
        );
        await gotoTasks(page);
        await expect(page.getByTestId("workspace-task-error")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });

        await stubTaskList(page, (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ tasks: [] }),
            }),
        );
        await page.getByTestId("workspace-task-retry").click();

        await expect(page.getByTestId("workspace-task-empty")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("workspace-task-error")).toHaveCount(0);
    });

    test("task-1649: a read-only viewer gets no create affordance", async ({ page }) => {
        await bootstrap(page, {
            capabilitiesPreset: "viewer",
            workspace: {
                id: MOCK_WORKSPACE_ID,
                name: "Mock Workspace",
                ownerId: "user-1",
                workspaceRole: "VIEWER",
                canWrite: false,
            },
        });
        await stubTaskList(page, (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ tasks: [wireTask()] }),
            }),
        );
        await gotoTasks(page);

        await expect(page.getByTestId("workspace-task-data")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("workspace-task-create")).toHaveCount(0);
    });

    test("task-1649: an unauthenticated deep link never mounts the task panel", async ({
        page,
    }) => {
        await page.goto(`/workbench/${MOCK_WORKSPACE_ID}/tasks`);

        await expect(page).toHaveURL(/\/login(?:\?|$)/, { timeout: EXPECT_TIMEOUT_MS });
        await expect(page.getByTestId("workspace-task-panel")).toHaveCount(0);
    });
});
