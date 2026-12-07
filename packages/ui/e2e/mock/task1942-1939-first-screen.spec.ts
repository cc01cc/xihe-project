import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions, MOCK_DEFAULT_WORKSPACE_ID } from "./helpers/auth";
import type { Page } from "@playwright/test";

/**
 * task-1942 P1-01 + task-1939 P1-02 的真实布局回归。
 *
 * <p>组件测试只能钉 DOM 归属；这里在真实浏览器布局下量首屏：成员页空输入态的输入/添加/
 * 原因必须在 390×844 内，provider-required 通知必须在 1440×900 与 390×844 内与新建会话
 * 动作同屏。修前两种形态的前者 y=1408.5、后者 y=856/888，均越过视口。</p>
 */
const WORKSPACE_ID = MOCK_DEFAULT_WORKSPACE_ID;
const AGENT_ID = "aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa";
const DESKTOP = { width: 1440, height: 900 };
const MOBILE = { width: 390, height: 844 };

// 两条用例都故意让真实失败路径返回 400，逐条放行该请求及浏览器资源错误。
test.use({ mockAllow: [...DEFAULT_MOCK_ALLOW, String.raw`/workspaces/[^/]+/sessions`] });

/**
 * 壳层在每个受保护页面都会读安全收件箱；缺桩会以 404 触发公共 page-failures 门。
 * 这里给契约要求的空信封（items/unreadCount/nextCursor 三字段齐全），不是放宽断言。
 */
async function stubSecurityInbox(page: Page) {
    await page.route(/\/api\/v1\/user-notifications\/security-access(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ items: [], unreadCount: 0, nextCursor: null }),
        });
    });
}

function member(index: number) {
    return {
        userId: `member-${index}`,
        username: `member${index}`,
        email: `member${index}@test.local`,
        name: `Member ${index}`,
        role: index === 1 ? "OWNER" : "EDITOR",
        createdAt: "2026-01-01T00:00:00Z",
    };
}

test.describe("task-1942 成员页 390 首屏可发现", () => {
    test.use({ viewport: MOBILE, deviceScaleFactor: 2 });

    test("空输入态：输入、添加按钮与必填原因完整落在首屏", async ({ page }) => {
        await setupMockAuth(page);
        await stubSecurityInbox(page);
        // 覆盖默认单成员：长表放在表单之后也不能再把新增动作推到首屏外。
        await page.route(
            new RegExp(`/api/v1/workspaces/${WORKSPACE_ID}/members(?:\\?.*)?$`),
            async (route) => {
                if (route.request().method() !== "GET") return route.fallback();
                await route.fulfill({
                    status: 200,
                    contentType: "application/json",
                    body: JSON.stringify(
                        Array.from({ length: 18 }, (_, index) => member(index + 1)),
                    ),
                });
            },
        );

        await page.goto(`/workbench/${WORKSPACE_ID}/members`, { waitUntil: "load" });
        await expect(page.getByTestId("workspace-members-page")).toBeVisible();
        await expect(page.getByTestId("workspace-members-table")).toBeVisible();

        const input = page.getByTestId("ws-members-add-input");
        const addButton = page.getByTestId("ws-members-add-btn");
        const emptyHint = page.getByTestId("ws-members-add-empty-hint");
        await expect(input).toBeVisible();
        await expect(addButton).toBeVisible();
        await expect(emptyHint).toBeVisible();
        await expect(input).toBeInViewport({ ratio: 1 });
        await expect(addButton).toBeInViewport({ ratio: 1 });
        await expect(emptyHint).toBeInViewport({ ratio: 1 });
        // 空输入仍不可提交，但原因与可执行控件都在首屏；不是靠先输入才让入口出现。
        await expect(addButton).toBeDisabled();
    });
});

for (const [name, viewport] of [
    ["1440×900", DESKTOP],
    ["390×844", MOBILE],
] as const) {
    test.describe(`task-1939 provider-required 首屏反馈 ${name}`, () => {
        test.use({ viewport, deviceScaleFactor: 2 });

        test("失败通知与新建会话动作同屏且完整在视口内", async ({ page }) => {
            await setupMockAuth(page);
            await stubSecurityInbox(page);
            await setupMockSessions(page, { sessions: [] });
            await page.route(
                new RegExp(`/api/v1/workspaces/${WORKSPACE_ID}/agents(?:\\?.*)?$`),
                async (route) => {
                    if (route.request().method() !== "GET") return route.fallback();
                    await route.fulfill({
                        status: 200,
                        contentType: "application/json",
                        body: JSON.stringify({
                            agents: [
                                {
                                    principalId: AGENT_ID,
                                    name: "Lead",
                                    templateId: null,
                                    templateName: null,
                                    createdAt: "2026-01-01T00:00:00Z",
                                    origin: "USER",
                                    permissionsSnapshot: [],
                                    bound: true,
                                    disabled: false,
                                    isDefault: true,
                                },
                            ],
                        }),
                    });
                },
            );
            // 后注册优先：真实前置条件缺失时工作区建会话就是 400 PROVIDER_REQUIRED。
            await page.route(
                new RegExp(`/api/v1/workspaces/${WORKSPACE_ID}/sessions$`),
                async (route) => {
                    if (route.request().method() !== "POST") return route.fallback();
                    await route.fulfill({
                        status: 400,
                        contentType: "application/problem+json",
                        body: JSON.stringify({
                            type: "https://xihe.dev/problems/provider_required",
                            title: "Bad Request",
                            status: 400,
                            code: "PROVIDER_REQUIRED",
                            detail: "No provider binding: set an agent default model or an effective model-config profile before creating a session",
                            requestId: "req-provider-required",
                        }),
                    });
                },
            );

            await page.goto(`/workbench/${WORKSPACE_ID}`, { waitUntil: "load" });
            const createAction = page.getByTestId("workspace-overview-open-sessions");
            await expect(createAction).toBeVisible();
            await expect(createAction).toBeInViewport({ ratio: 1 });

            const failed = page.waitForResponse(
                (response) =>
                    response.request().method() === "POST" &&
                    /\/api\/v1\/workspaces\/[^/]+\/sessions$/.test(
                        new URL(response.url()).pathname,
                    ) &&
                    response.status() === 400,
            );
            await createAction.click();
            await failed;

            const notice = page.getByTestId("workspace-agent-session-notice");
            await expect(notice).toBeVisible();
            await expect(notice).toContainText("没有可用的模型连接");
            await expect(notice).toBeInViewport({ ratio: 1 });
            await expect(page.getByTestId("workspace-overview-primary-notice")).toContainText(
                "没有可用的模型连接",
            );
        });
    });
}
