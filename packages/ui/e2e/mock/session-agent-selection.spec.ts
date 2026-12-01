import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";
import type { Page } from "@playwright/test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS } from "../timeouts";
import { selectByIndex } from "../helpers/select";

// BL-318：`a failed agent list resets the loading state…` 故意桩 500（验失败态 + 重试恢复），
// 逐条放行 `/workspaces/*/agents` 的失败信号。
// task-1134：无默认智能体时 CP 用 400 `agentPrincipalId is required` 表示「回退到选择框」，
// 本文件第一条用例就是验这条回退 ⇒ 该 400 是**预期信号**，不是夹具故障。
test.use({
    mockAllow: [
        ...DEFAULT_MOCK_ALLOW,
        String.raw`/workspaces/[^/]+/agents`,
        String.raw`/workspaces/[^/]+/sessions`,
    ],
});

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const SESSION_CREATE_PATTERN = /^\/api\/v1\/(?:sessions|workspaces\/[^/]+\/sessions)$/;

/**
 * task-1134：task-928 之后前端**不再**在本地判空后回退，而是把空主体交给 CP 解析默认链
 * （`env > 管理员锁定 > workspace-default-binding > …`）。因此「没有默认智能体」在 wire 上的
 * 事实是 `POST /sessions` 带空 `agentPrincipalId` ⇒ CP `400` + `agentPrincipalId is required …`，
 * 不是前端短路。
 *
 * <p>`setupMockSessions({ createSession: true })` 的默认桩对**任何** POST 都回 201，于是
 * `?newChat=1` 在无默认值时也会直接把会话建出来，选择框永远不出现 —— 这不是产品缺入口，
 * 是夹具替 CP 放宽了契约。这里只补「空主体 ⇒ 400」这一条；带主体的 POST 仍 fallback 回
 * 原桩，避免另造一份会话创建实现。</p>
 */
async function mockMissingDefaultAgent(page: Page): Promise<void> {
    await page.route(
        (url) => SESSION_CREATE_PATTERN.test(url.pathname),
        async (route) => {
            if (route.request().method() !== "POST") {
                await route.fallback();
                return;
            }
            const body = route.request().postDataJSON() as {
                agentPrincipalId?: string | null;
            } | null;
            if (body?.agentPrincipalId) {
                await route.fallback();
                return;
            }
            await route.fulfill({
                status: 400,
                contentType: "application/problem+json",
                body: JSON.stringify({
                    type: "about:blank",
                    title: "Bad Request",
                    status: 400,
                    code: "INVALID_REQUEST",
                    detail: "agentPrincipalId is required: no usable default agent",
                }),
            });
        },
    );
}

/**
 * task-206（Lead 裁定 A，2026-11-15）：智能体面板的**唯一入口**。
 *
 * <p>入口已随 **ab564bad0 / D-1538** 从「工作台 dock 浮层」迁到「成员页 → 智能体页签」：
 * `WorkspaceToolbar.vue` 现条目里**没有** agents（`workspace-toolbar-agents` 与 `-mobile` 变体均已退役），
 * 成员页 `WorkspaceMembersView.vue:87-90` 渲染**同一个** `WorkspaceAgentsPanel`（「不复制智能体状态」），
 * 面板内 testid（`workspace-agent-management-dialog` / `agent-principal-*` / `workspace-agent-*`）不变。</p>
 *
 * <p>task-1410：成员页是一份合并列表（人类 + 智能体），`WorkspaceAgentsPanel` 恒挂载 ⇒
 * 不再有「智能体」页签要点；成员页是路由页，移动端同样直达。</p>
 *
 * <p>就绪门沿用原文的 `heading「已绑定智能体」`：点页签后才挂载面板 ⇒ 这个门仍然必要。</p>
 */
async function openAgentsPanel(page: Page): Promise<void> {
    await page.goto("/workbench/11111111-1111-4111-8111-111111111111/members");
    // task-1719: the "bound agents" section heading was retired with the merged member
    // table (task-1561); the panel host testid is the stable readiness gate.
    await expect(page.getByTestId("workspace-agent-management-dialog")).toBeVisible({
        timeout: ACTION_TIMEOUT_MS,
    });
}

test("new Workspace Session is created only after selecting a bound Agent", async ({ page }) => {
    await setupMockAuth(page);
    await setupMockSessions(page, { sessions: [], createSession: true });
    await mockMissingDefaultAgent(page);

    await page.route(`**/api/v1/workspaces/${WORKSPACE_ID}/agents`, async (route) => {
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            // PLAN-0622 M1.2 contract: the list is `{agents:[…]}` and each row carries `bound`
            // (visible but not yet bound to this workspace) / `disabled` (D26/D27). A bare array
            // with no `bound` made `api.getWorkspaceAgents` throw on `raw.agents.map` and left
            // `boundWorkspaceAgents` empty, so the picker could never offer this Agent.
            body: JSON.stringify({
                agents: [
                    {
                        principalId: "agent-1",
                        name: "ResearchAgent",
                        templateId: null,
                        templateName: "Research",
                        createdAt: new Date().toISOString(),
                        bound: true,
                        disabled: false,
                        origin: "USER",
                        permissions: [{ actionClass: "read" }],
                        permissionsSnapshot: [{ actionClass: "read" }],
                        hooks: null,
                        contextPolicy: null,
                    },
                ],
            }),
        });
    });

    await page.goto(`/workbench/${WORKSPACE_ID}?newChat=1`);
    const selector = page.getByTestId("workspace-agent-principal-select");
    await expect(selector).toBeVisible();
    await expect(page.getByTestId("workspace-create-agent-session")).toBeDisabled();

    await selectByIndex(selector, 1);
    const createRequestPromise = page.waitForRequest(
        // PLAN-0608 C′: UI now posts to /api/v1/workspaces/{id}/sessions, so match
        // both surfaces by pathname instead of a legacy suffix.
        (request) =>
            request.method() === "POST" &&
            /^\/api\/v1\/(workspaces\/[^/]+\/)?sessions$/.test(new URL(request.url()).pathname),
    );
    await page.getByTestId("workspace-create-agent-session").click();

    const createRequest = await createRequestPromise;
    await expect(page).toHaveURL(
        /\/workbench\/11111111-1111-4111-8111-111111111111\/session\/mock-session-/,
    );
    await expect(page.getByTestId("modal-backdrop")).toHaveCount(0);
    // D-1167 ④（task-365 F）：工具栏 chip 删除。会话身份仍由创建请求钉住；
    // 这里钉「chip 不再出现在 workbench chrome 里」。
    await expect(page.getByTestId("workspace-active-agent")).toHaveCount(0);
    if ((page.viewportSize()?.width ?? 1920) < 768) {
        await page.getByTestId("mobile-chat-open").click();
        const sheet = page.getByTestId("mobile-chat-sheet");
        await expect(sheet).toBeVisible();
        await expect(page.getByTestId("mobile-session-agent")).toContainText("agent-1");
        await sheet.evaluate(async (element) => {
            await Promise.all(
                element.getAnimations({ subtree: true }).map((animation) => animation.finished),
            );
        });
    }
    const chatInput = page.getByTestId("chat-input");
    await expect(chatInput).toBeVisible();
    if ((page.viewportSize()?.width ?? 1920) < 768) {
        const hitTest = await chatInput.evaluate((element) => {
            const rect = element.getBoundingClientRect();
            const target = document.elementFromPoint(
                rect.left + rect.width / 2,
                rect.top + rect.height / 2,
            );
            return {
                targetIsInput: target === element || element.contains(target),
                sheetBackground: getComputedStyle(
                    element.closest('[data-testid="mobile-chat-sheet"]')!,
                ).backgroundColor,
                sheetOpacity: getComputedStyle(
                    element.closest('[data-testid="mobile-chat-sheet"]')!,
                ).opacity,
            };
        });
        expect(hitTest.targetIsInput, JSON.stringify(hitTest)).toBe(true);
        expect(hitTest.sheetOpacity, JSON.stringify(hitTest)).toBe("1");
    }
    // task-52 / batch-02 ②：默认标题不再是前端硬编码的英文 `New Chat`，而是 i18n 键
    // `workspace.sessionDefaultTitle`（本 spec 未覆盖 `xihe-language` ⇒ 默认 zh-CN ⇒「未命名会话」）。
    // 钉**请求体**而不是渲染文案：这条要证明的是「发出去的 title 已本地化」，
    // 光看侧栏显示会被任何一层 fallback 蒙过去。
    expect(createRequest.postDataJSON()).toEqual({
        title: "未命名会话",
        agentPrincipalId: "agent-1",
    });
    await page.screenshot({
        path: test
            .info()
            .outputPath(
                `session-agent-selected-${process.env.XIHE_E2E_VIEWPORT ?? "1920x1080"}.png`,
            ),
    });
});

/**
 * task-116（方案 A UI 侧）：工作区设了默认智能体时，`?newChat=1` **不再经过选择框**。
 *
 * <p>与上一条用例是同一功能的两分支：没有默认值（`isDefault` 缺失）⇒ 弹选择框；有默认值 ⇒
 * 直接以它建会话。这里桩的列表行只多一个 `isDefault: true`，其余字段与上一条同形，证明判据落在
 * 「服务端给的默认标记」而不是前端另存的选中态。</p>
 */
test("creates a Workspace Session straight from the default Agent without the picker", async ({
    page,
}) => {
    await setupMockAuth(page);
    await setupMockSessions(page, { sessions: [], createSession: true });
    await page.route(
        "**/api/v1/workspaces/11111111-1111-4111-8111-111111111111/agents",
        async (route) => {
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                // CP task-106（V177）：`GET /agents` 每行带 `isDefault`；缺省 = 不是默认。
                body: JSON.stringify({
                    agents: [
                        {
                            principalId: "agent-default",
                            name: "ResearchAgent",
                            templateId: null,
                            templateName: "Research",
                            createdAt: new Date().toISOString(),
                            bound: true,
                            disabled: false,
                            isDefault: true,
                            origin: "USER",
                            permissionsSnapshot: [{ actionClass: "read" }],
                            hooks: null,
                            contextPolicy: null,
                        },
                    ],
                }),
            });
        },
    );

    // `?newChat=1` 一落地就建会话 ⇒ 请求监听必须在 `goto` 之前挂上。
    const createRequestPromise = page.waitForRequest(
        (request) =>
            request.method() === "POST" &&
            /^\/api\/v1\/(workspaces\/[^/]+\/)?sessions$/.test(new URL(request.url()).pathname),
    );
    await page.goto("/workbench/11111111-1111-4111-8111-111111111111?newChat=1");

    const createRequest = await createRequestPromise;
    await expect(page).toHaveURL(
        /\/workbench\/11111111-1111-4111-8111-111111111111\/session\/mock-session-/,
        { timeout: EXPECT_TIMEOUT_MS },
    );
    // 选择框一次都不渲染：默认值路径不给人多余的一步。
    await expect(page.getByTestId("workspace-agent-principal-select")).toHaveCount(0);
    expect(createRequest.postDataJSON()).toEqual({
        title: "未命名会话",
        agentPrincipalId: "agent-default",
    });
});

/**
 * task-1134：task-928（用户裁定 2026-11-24）之后工作区面板**只绑不建** ——
 * 主体创建的唯一入口在「设置 → 平台智能体」，本面板只从
 * `GET /agents?includeBindable=true` 的候选里绑定。旧用例的 `agent-principal-create` /
 * `agent-principal-name` / `agent-cap-read` 等 testid 已不存在，这里改为当前形态：
 * 候选行绑定（PUT 省略 permissions ⇒ capSource=baseline）+ 解绑二次确认。
 */
async function stubWorkspacePanelSupport(page: Page): Promise<void> {
    // 面板挂载时并行读 MCP 配置；不桩会走未认领 URL 的 404 兜底，被 page-failures 判红。
    await page.route(`**/api/v1/workspaces/${WORKSPACE_ID}/mcp-config`, (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ mcpServers: {} }),
        }),
    );
    // 候选读面：默认空列表；需要候选的用例在本 helper 之后注册更具体的 route 覆盖。
    await page.route(`**/api/v1/workspaces/${WORKSPACE_ID}/agents?includeBindable=true`, (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ bindableCandidates: [] }),
        }),
    );
}

test("binds an existing candidate and confirms unbinding", async ({ page }) => {
    await setupMockAuth(page);
    await setupMockSessions(page, { sessions: [] });
    await stubOwnerPermissions(page);
    await stubWorkspacePanelSupport(page);

    const bindings: Array<Record<string, unknown>> = [];
    const writes: Array<{ method: string; path: string; body: unknown }> = [];
    await page.route(`**/api/v1/workspaces/${WORKSPACE_ID}/agents**`, async (route) => {
        const request = route.request();
        const url = new URL(request.url());
        if (request.method() === "GET") {
            if (url.searchParams.get("includeBindable") === "true") {
                await route.fulfill({
                    status: 200,
                    contentType: "application/json",
                    body: JSON.stringify({
                        bindableCandidates:
                            bindings.length > 0
                                ? []
                                : [
                                      {
                                          principalId: "agent-1",
                                          name: "ResearchAgent",
                                          ownership: "USER",
                                          origin: "USER",
                                          bound: false,
                                          disabled: false,
                                          isDefault: false,
                                          bindable: true,
                                          unbindableReason: null,
                                      },
                                  ],
                    }),
                });
                return;
            }
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ agents: bindings }),
            });
            return;
        }
        writes.push({
            method: request.method(),
            path: url.pathname,
            body: request.postDataJSON(),
        });
        if (request.method() === "PUT") {
            bindings.splice(0, bindings.length, agentViewRow({ permissionsSnapshot: [] }));
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    principalId: "agent-1",
                    workspaceId: WORKSPACE_ID,
                    permissions: [],
                }),
            });
            return;
        }
        if (request.method() === "DELETE") {
            bindings.splice(0, bindings.length);
            await route.fulfill({ status: 204 });
            return;
        }
        await route.fallback();
    });

    await openAgentsPanel(page);
    await expect(page.getByTestId("agent-candidate-agent-1")).toContainText("ResearchAgent");
    await page.getByTestId("agent-candidate-bind-agent-1").click();

    const binding = page.getByTestId("workspace-agent-agent-1");
    await expect(binding).toContainText("ResearchAgent");
    expect(writes).toHaveLength(1);
    expect(writes[0]!.method).toBe("PUT");
    expect(writes[0]!.path).toBe(`/api/v1/workspaces/${WORKSPACE_ID}/agents/agent-1`);
    // 绑定 = 继承角色基线：PUT body 必须是 `{}`，不是带 permissions 的显式上限。
    expect(writes[0]!.body).toEqual({});

    const unbind = page.getByTestId("workspace-agent-unbind-agent-1");
    await unbind.click();
    await expect(unbind).toHaveText("再次点击确认解绑");
    await unbind.click();
    await expect(page.getByText("此工作区尚未绑定智能体")).toBeVisible();
    expect(writes.map((write) => write.method)).toEqual(["PUT", "DELETE"]);
});

/**
 * task-1134：缺 `MANAGE_WORKSPACE_AGENTS` 时，候选读面本身就是 403（`agent-candidates-forbidden`），
 * 页面不会渲染任何绑定按钮，也不会发出 PUT。旧的 `agent-principal-name` 创建表单已随
 * task-928 移除，判据改落在「候选读面 + 零写请求」上。
 */
test("a caller without MANAGE_WORKSPACE_AGENTS cannot bind", async ({ page }) => {
    await setupMockAuth(page);
    await setupMockSessions(page, { sessions: [] });
    await stubWorkspacePanelSupport(page);
    await page.route("**/api/v1/me/permissions", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                userId: "user-1",
                instanceCapabilities: [],
                instancePermissions: [{ actionClass: "MEMORY_WRITE_SELF", resource: "*" }],
                workspaces: [
                    {
                        workspaceId: "11111111-1111-4111-8111-111111111111",
                        workspaceRole: "EDITOR",
                        workspaceAdmin: false,
                        permissions: [],
                    },
                ],
            }),
        }),
    );

    const writes: string[] = [];
    await page.route(
        "**/api/v1/workspaces/11111111-1111-4111-8111-111111111111/agents**",
        async (route) => {
            const request = route.request();
            const url = new URL(request.url());
            if (request.method() === "GET" && url.searchParams.get("includeBindable") === "true") {
                await route.fulfill({
                    status: 403,
                    contentType: "application/problem+json",
                    body: JSON.stringify({
                        type: "about:blank",
                        title: "Forbidden",
                        status: 403,
                        code: "FORBIDDEN",
                        detail: "MANAGE_WORKSPACE_AGENTS permission is required",
                    }),
                });
                return;
            }
            if (request.method() === "GET") {
                await route.fulfill({
                    status: 200,
                    contentType: "application/json",
                    body: JSON.stringify({ agents: [] }),
                });
                return;
            }
            writes.push(request.method());
            await route.fulfill({
                status: 403,
                contentType: "application/problem+json",
                body: JSON.stringify({
                    type: "about:blank",
                    title: "Forbidden",
                    status: 403,
                    code: "FORBIDDEN",
                    detail: "MANAGE_WORKSPACE_AGENTS permission is required",
                }),
            });
        },
    );

    await openAgentsPanel(page);

    await expect(page.getByTestId("agent-candidates-forbidden")).toBeVisible();
    await expect(page.getByTestId("agent-candidates-list")).toHaveCount(0);
    await expect(page.locator('[data-testid^="agent-candidate-bind-"]')).toHaveCount(0);
    await expect(page.getByText("此工作区尚未绑定智能体")).toBeVisible();
    expect(writes).toEqual([]);
});

/** OWNER projection, so the panel opens in its normal (writable) shape. */
async function stubOwnerPermissions(page: Page): Promise<void> {
    await page.route("**/api/v1/me/permissions", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                userId: "user-1",
                instanceCapabilities: [],
                instancePermissions: [],
                workspaces: [
                    {
                        workspaceId: "11111111-1111-4111-8111-111111111111",
                        workspaceRole: "OWNER",
                        workspaceAdmin: true,
                        permissions: [
                            {
                                actionClass: "MANAGE_WORKSPACE_AGENTS",
                                resource: "11111111-1111-4111-8111-111111111111",
                            },
                        ],
                    },
                ],
            }),
        }),
    );
}

/** `GET /agent-templates` per layer; the `{}` catch-all breaks `result.templates.map`. */
async function stubAgentTemplates(page: Page): Promise<void> {
    await page.route("**/api/v1/agent-templates**", (route) => {
        const layer = new URL(route.request().url()).searchParams.get("layer") ?? "user";
        return route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ layer, workspaceId: null, templates: [] }),
        });
    });
}

/** `WorkspaceAgentView` row (PLAN-0622 M1.2 shape, `permissionsSnapshot` required). */
function agentViewRow(overrides: Record<string, unknown> = {}): Record<string, unknown> {
    return {
        principalId: "agent-1",
        name: "ResearchAgent",
        templateId: null,
        templateName: null,
        createdAt: new Date().toISOString(),
        bound: true,
        disabled: false,
        origin: "USER",
        permissionsSnapshot: [{ actionClass: "read", resource: "src/*" }],
        hooks: null,
        contextPolicy: null,
        ...overrides,
    };
}

test("a failed agent list resets the loading state, names the failure, and retry recovers", async ({
    page,
}) => {
    await setupMockAuth(page);
    await setupMockSessions(page, { sessions: [] });
    await stubOwnerPermissions(page);
    await stubAgentTemplates(page);
    await stubWorkspacePanelSupport(page);

    let failing = true;
    await page.route(
        "**/api/v1/workspaces/11111111-1111-4111-8111-111111111111/agents",
        async (route) => {
            if (failing) {
                await route.fulfill({
                    status: 500,
                    contentType: "application/problem+json",
                    body: JSON.stringify({
                        type: "about:blank",
                        title: "Internal Server Error",
                        status: 500,
                        code: "INTERNAL_ERROR",
                        detail: "agents unavailable",
                        requestId: "req-agents-500",
                    }),
                });
                return;
            }
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ agents: [agentViewRow()] }),
            });
        },
    );

    await openAgentsPanel(page);

    // Failure is a terminal state: the spinner must not survive it, and the reason must be visible
    // (a stuck "正在加载智能体…" is exactly what hid this outcome before).
    await expect(page.getByTestId("agent-error")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    // task-846：用户面不再直出 CP 的英文 detail；稳定码随本地化文案一起上屏。
    await expect(page.getByTestId("agent-error")).toContainText("加载工作区智能体失败");
    await expect(page.getByTestId("agent-error")).toContainText("INTERNAL_ERROR");
    await expect(page.getByText("正在加载智能体…")).toHaveCount(0);
    await expect(page.getByTestId("workspace-agent-refresh")).toBeEnabled();

    failing = false;
    await page.getByTestId("workspace-agent-refresh").click();
    await expect(page.getByTestId("workspace-agent-agent-1")).toContainText("ResearchAgent");
    await expect(page.getByTestId("agent-error")).toHaveCount(0);
});

test("one contract-violating row degrades instead of freezing the whole list", async ({ page }) => {
    const pageErrors: string[] = [];
    page.on("pageerror", (error) => pageErrors.push(error.message));

    await setupMockAuth(page);
    await setupMockSessions(page, { sessions: [] });
    await stubOwnerPermissions(page);
    await stubAgentTemplates(page);
    await stubWorkspacePanelSupport(page);
    await page.route("**/api/v1/workspaces/11111111-1111-4111-8111-111111111111/agents", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                // `permissionsSnapshot` is required by `WorkspaceAgentView`; a row that lost it must
                // not abort the render (the cap list reads `.length`), otherwise the panel keeps the
                // previous "loading" frame forever and the next click reads as a dead button.
                agents: [{ ...agentViewRow(), permissionsSnapshot: undefined }],
            }),
        }),
    );

    await openAgentsPanel(page);

    const row = page.getByTestId("workspace-agent-agent-1");
    await expect(row).toContainText("ResearchAgent");
    // The capability snapshot lives in the row's expanded section since the merged
    // members table (task-1561). DataTable renders that section as its own <tr>,
    // so assert against the expanded host rather than the original row.
    await row.getByTestId("workspace-agent-expand-toggle-agent-1").click();
    const expanded = page.getByTestId("workspace-agent-expanded-agent-1");
    await expect(expanded.getByTestId("workspace-agent-cap-empty")).toHaveText("无工具权限");
    await expect(page.getByText("正在加载智能体…")).toHaveCount(0);
    expect(pageErrors).toEqual([]);
});
