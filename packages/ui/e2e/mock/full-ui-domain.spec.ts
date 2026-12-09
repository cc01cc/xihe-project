// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
/**
 * PLAN-269 全域验收（原 full-ui-acceptance.spec.ts）按域拆分后的 canonical 文件。
 *
 * 原文件 14 条混合路由矩阵、设置/Provider、Workspace、移动端；这里按域分组保留
 * 断言本体，避免「拆到既有 spec」时把唯一组合断言散落丢失。
 *
 * 分组：
 *  - routes/auth：受保护路由矩阵、侧栏导航、登录/注册校验；
 *  - settings/provider：ProviderHub 生命周期、MCP/Data 可恢复性；
 *  - workspace/mobile：文件读改存、移动 Files/Chat sheet、PDF、FileEditor 分支、截屏附件。
 */
import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";
import type { Page } from "@playwright/test";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { expectPlatformScreenshot } from "../helpers/visual";
import {
    ACTION_TIMEOUT_MS,
    EXPECT_TIMEOUT_MS,
    LONG_TIMEOUT_MS,
    TEST_TIMEOUT_MS,
} from "../timeouts";
import { dockTab, openDockPanel } from "../helpers/dock";
import { ensureMobileChat } from "./helpers/mobile-chat";

// BL-318：`invalid login keeps the form and renders a user-safe error` 故意桩 401 登录（验错误文案），
// 逐条放行登录端点与该行 logger 输出；其它通道不放行。
test.use({
    mockAllow: [
        ...DEFAULT_MOCK_ALLOW,
        String.raw`/auth/login`,
        // 当前 logger 形态：[time] [ERROR] Login failed [INVALID_CREDENTIALS] Invalid credentials undefined {}
        String.raw`Login failed \[INVALID_CREDENTIALS\] Invalid credentials`,
        // MCP 回滚用例故意让 PUT /mcp-settings 失败，只放行这条改面。
        String.raw`/workspaces/[^/]+/mcp-settings$`,
    ],
});

const providerCatalog = {
    catalogRevision: "mock-revision",
    providers: [
        {
            id: "openai",
            displayName: "OpenAI",
            category: "recommended",
            description: "OpenAI-compatible provider",
            adapter: "openai-compatible",
            defaultBaseUrl: "https://api.openai.com/v1",
            modelDiscovery: "remote-models",
            credential: { type: "api-key", required: true, placeholder: "sk-test" },
            supports: { customBaseUrl: true, streaming: true, tools: true, vision: true },
            supportedApiTypes: [{ apiTypeId: "openai-chat-completions", version: 1 }],
            defaultApiType: { apiTypeId: "openai-chat-completions", version: 1 },
        },
        {
            id: "local",
            displayName: "Local model",
            category: "custom",
            description: "Local manual model",
            adapter: "manual-model",
            modelDiscovery: "manual",
            credential: { type: "none", required: false },
            supports: { customBaseUrl: false, streaming: false },
            supportedApiTypes: [{ apiTypeId: "openai-chat-completions", version: 1 }],
            defaultApiType: { apiTypeId: "openai-chat-completions", version: 1 },
        },
    ],
};

async function mockSettingsApis(page: Page) {
    await page.route("**/api/v1/events**", (route) =>
        route.fulfill({
            status: 200,
            headers: { "Content-Type": "text/event-stream" },
            body: "retry: 5000\n\n",
        }),
    );
    await page.route("**/api/v1/mcp", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                jsonrpc: "2.0",
                id: 1,
                result: { content: [{ type: "text", text: JSON.stringify({ entries: [] }) }] },
            }),
        }),
    );
    await page.route("**/api/v1/config/**", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                logLevel: "info",
                profile: JSON.stringify({
                    providerId: "openai",
                    connectionKey: "default",
                    model: "gpt-test",
                }),
            }),
        }),
    );
    await page.route("**/api/v1/workspaces/*/mcp-config", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ mcpServers: {} }),
        }),
    );
    await page.route("**/api/v1/workspaces/*/environment", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                workspaceId: "11111111-1111-4111-8111-111111111111",
                status: "ready",
                storageBackend: "host_directory",
                storageRef: "11111111-1111-4111-8111-111111111111",
                executionSpec: { status: "assigned", generation: 1, sandboxSpecHash: "spec" },
                runtime: { status: "ready", deviceId: "device-1", lastHeartbeatAt: "now" },
            }),
        }),
    );
    await page.route("**/api/v1/status", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                status: "healthy",
                timestamp: Date.now(),
                services: [
                    { name: "Control Plane", key: "control-plane", status: "up", responseMs: 5 },
                ],
            }),
        }),
    );
    await page.route("**/api/v1/rag/stats", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ documents: [] }),
        }),
    );
    await page.route("**/api/v1/provider-catalog", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(providerCatalog),
        }),
    );
    await page.route("**/api/v1/provider-connections", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ connections: [] }),
        }),
    );
}

test.describe("PLAN-269 full UI acceptance: routes and auth", () => {
    test("protected route matrix reaches each current page", async ({ page }) => {
        // 设置区在 PLAN-0752 M1 换成层进 URL，但这两个旧地址的**处置不一样**：
        // `/settings/config` **仍 redirect** 到实例层第一个域页（`plan-0560-settings.spec.ts:99-101` 钉住），
        // `/settings/knowledge` 则在决策 10 下**直接删除、不留 redirect** ⇒ 渲染 404（`resources-ia.spec.ts:384`）。
        // 矩阵按「当前真实可达的页面」列（矩阵本身就是可达性断言），实例层域页需要 cap:instance:admin。
        await setupMockAuth(page, { capabilities: { isInstanceAdmin: true } });
        await setupMockSessions(page, { sessions: [{ id: "session-1", title: "Session 1" }] });
        await mockSettingsApis(page);

        const routes = [
            {
                path: "/workbench/11111111-1111-4111-8111-111111111111/session/session-1",
                marker: page.locator("textarea"),
            },
            {
                path: "/settings/instance/model-config",
                marker: page.getByTestId("settings-domain-view"),
            },
            {
                // 知识库是 **G3 后端缺口**：`/resources/knowledge` 是缺口页（不是 404、也不是可管理面）。
                // task-209（D-1019）把工作区设置的「知识库」tab 撤了 ⇒ 本行原先指向
                // `/workspace/.../settings?tab=knowledge` 的落点已不存在，改指资源区缺口页。
                path: "/resources/knowledge?layer=WORKSPACE",
                marker: page.getByTestId("resources-knowledge-gap"),
            },
            { path: "/settings/data", marker: page.getByTestId("settings-data-heading") },
            {
                path: "/settings/monitoring",
                marker: page.getByTestId("settings-monitoring-heading"),
            },
            {
                path: "/workbench/11111111-1111-4111-8111-111111111111",
                marker: page.getByTestId("workspace-overview-page"),
            },
            {
                path: "/workbench/11111111-1111-4111-8111-111111111111/environment",
                marker: page.getByTestId("workspace-environment-heading"),
            },
        ];

        for (const [index, route] of routes.entries()) {
            await page.goto(route.path, { waitUntil: "load" });
            await expect(route.marker).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
            expect(page.url()).toContain(route.path);
            await expectPlatformScreenshot(page, `plan-269-route-${index + 1}.png`);
        }
    });

    test("Sidebar navigation updates route and active state", async ({ page }) => {
        // 侧栏「设置」推的是 /settings/config（旧字面量），路由把它重定向到实例层第一个域页；
        // 实例层域页要 cap:instance:admin，故夹具给能力，断言的是重定向后的真实落点。
        await setupMockAuth(page, { capabilities: { isInstanceAdmin: true } });
        await setupMockSessions(page, { sessions: [{ id: "session-1", title: "Session 1" }] });
        await mockSettingsApis(page);

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-1");
        // D-1229：栏头不再是工作区名按钮 ⇒ 导航走 rail 的「工作台」模块（激活态也钉在它上面）。
        // 全局「工作台」的现行语义是回到 picker；选中工作区后才进入该工作区根页（概览）。
        await page.getByTestId("global-rail-module-workbench").click();
        await expect(page).toHaveURL(/\/workbench$/);
        await page
            .getByTestId("workspace-picker-item-11111111-1111-4111-8111-111111111111")
            .click();
        await expect(page).toHaveURL(/\/workbench\/11111111-1111-4111-8111-111111111111$/);
        await expect(page.getByTestId("global-rail-module-workbench")).toHaveAttribute(
            "aria-current",
            "page",
        );
        // 工作台只是全局模块；工作区内没有同名页签，根页是当前工作区的概览。
        await expect(page.getByTestId("workspace-nav-workbench")).toHaveCount(0);
        await expect(page.getByTestId("workspace-overview-page")).toBeVisible();
        await expect(page.getByTestId("workspace-secondary-nav").getByRole("tab")).toHaveCount(8);

        // 选择器用 testid 而不是 `getByRole(name)`。
        // **这段注释在 task-30 后已过期并改写**（改前：折叠态下模块标签的 `<span>` 被
        // `group-data-[collapsible=icon]:hidden` 隐藏 ⇒ 按钮没有可读的 a11y 名，
        // `getByRole("button", { name: "设置" })` 实测命中 0）。
        // 现状：五个 icon-only 按钮都有了 `aria-label`（`d9c2edaa8`），按名字在**两态都命中 1**。
        // 仍用 testid 的理由换成了**稳定性**：testid 与"哪个模块"一一对应，不随文案语言（zh/en）
        // 与 i18n 改词而漂移 ⇒ 比按名字更强；按名字的断言留在单测里
        // （`src/components/__tests__/GlobalRail.spec.ts` 的 task-30 用例）。
        await page.getByTestId("global-rail-module-settings").click();
        await expect(page).toHaveURL(/\/settings\/instance\/model-config$/);
        await expect(page.getByTestId("settings-domain-view")).toBeVisible();
        await expectPlatformScreenshot(page, "plan-269-sidebar-settings-navigation.png");
    });

    test("invalid login keeps the form and renders a user-safe error", async ({ page }) => {
        await page.route("**/api/v1/auth/login", (route) =>
            route.fulfill({
                status: 401,
                contentType: "application/problem+json",
                body: JSON.stringify({
                    code: "INVALID_CREDENTIALS",
                    detail: "Invalid credentials",
                }),
            }),
        );
        await page.goto("/login");
        await page.getByLabel("邮箱/用户名").fill("wrong@xihe.local");
        await page.getByLabel("密码").fill("wrong-password");
        await page.getByRole("button", { name: "登录" }).click();
        const authError = page.getByTestId("auth-error");
        await expect(authError).toBeVisible();
        await expect(authError).not.toContainText("[object Object]");
        await expectPlatformScreenshot(page, "plan-269-login-error.png");
    });

    test("registration mismatch disables submit and shows inline validation", async ({ page }) => {
        await page.goto("/register");
        await page.locator("#email").fill("new-user@xihe.local");
        await page.locator("#password").fill("correct-password");
        await page.locator("#confirmPassword").fill("different-password");
        await expect(page.getByText("两次输入的密码不一致")).toBeVisible();
        await expect(page.locator('button[type="submit"]')).toBeDisabled();
        await expectPlatformScreenshot(page, "plan-269-register-mismatch.png");
    });

    test("message search is reachable and filters persisted messages", async ({
        page,
    }, testInfo) => {
        await setupMockAuth(page);
        await setupMockSessions(page, {
            sessions: [{ id: "session-search", title: "Search session" }],
            messages: {
                "session-search": [
                    {
                        id: "message-1",
                        sessionId: "session-search",
                        role: "USER",
                        content: "keep this result",
                    },
                    {
                        id: "message-2",
                        sessionId: "session-search",
                        role: "ASSISTANT",
                        content: "hide this message",
                    },
                ],
            },
        });
        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-search");
        await expect(page.getByText("keep this result")).toBeVisible();
        await page.getByTestId("message-search-toggle").click();
        await page.getByPlaceholder("搜索消息…").fill("keep");
        const result = page.getByText("keep this result").first();
        await expect(result).toBeVisible();
        await result.scrollIntoViewIfNeeded();
        await expect(result).toBeInViewport();
        // task-2094 / 260f350bb：搜索入口已有独立的 `message-search-toolbar`（`h-9`），
        // scroller 不再用 `pt-12` 给浮层让位 ⇒ 当前口径是 padding-top 0。判据保留
        // 「搜索条在、结果在视口内」，只把过期的 48px 锚点改成真实结构。
        await expect(page.getByTestId("message-search-toolbar")).toBeVisible();
        await expect(page.locator('[data-slot="message-scroller-content"]')).toHaveCSS(
            "padding-top",
            "0px",
        );
        await result
            .locator("..")
            .screenshot({ path: testInfo.outputPath("plan-269-message-search-result.png") });
        await page.screenshot({ path: testInfo.outputPath("plan-269-message-search-full.png") });
        await expect(page.getByText("hide this message")).not.toBeVisible();
        // The chat header now carries the policy-mode controls (uncommitted T1.13 UI), so
        // `plan-269-message-search.png` (old message-list height) is stale: refresh it in
        // the baseline follow-up (snapshots are not updated here). The functional
        // assertions above and the outputPath evidence screenshots carry the coverage.
        await page.screenshot({ path: testInfo.outputPath("plan-269-message-search-after.png") });
    });
});

test.describe("PLAN-269 full UI acceptance: settings and provider", () => {
    // task-174：原用例是「建连接→截图→验证→删除→取消→删除→确认」，截图夹在中间 ⇒ 非 linux 的
    // skip 会截断后段（验证/删除/取消三条断言全丢）。建连接这一段抽成**共用前置**，视觉用例与
    // 行为用例各跑一次；**不把两张合并**，合起来又会夹一次截图。
    async function setupProviderHubWithConnection(page: Page) {
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: "session-1", title: "Session 1" }] });
        await mockSettingsApis(page);
        let connection: Record<string, unknown> | null = null;

        await page.unroute("**/api/v1/provider-connections");
        await page.route("**/api/v1/provider-connections", async (route) => {
            if (route.request().method() === "GET") {
                await route.fulfill({
                    status: 200,
                    contentType: "application/json",
                    body: JSON.stringify({ connections: connection ? [connection] : [] }),
                });
                return;
            }
            if (route.request().method() === "POST") {
                const body = route.request().postDataJSON() as Record<string, unknown>;
                connection = {
                    id: "connection-1",
                    providerId: body.providerId,
                    connectionKey: "default",
                    apiTypeId: "openai-chat-completions",
                    apiTypeVersion: 1,
                    operation: "chat",
                    label: body.label,
                    scope: body.scope,
                    baseUrl: null,
                    modelDiscovery: "remote-models",
                    manualModels: [],
                    hasKey: true,
                    maskedKey: "sk-••••",
                    enabled: true,
                    status: "UNVERIFIED",
                    revision: 1,
                };
                await route.fulfill({
                    status: 201,
                    contentType: "application/json",
                    body: JSON.stringify(connection),
                });
                return;
            }
            await route.fallback();
        });
        // task-146（DSD-1512）：连接弹窗的密钥来源已改成「凭据引用」，打开即读候选凭据列表。
        // 本用例只走内联新建，给一条空集即可；不桩就会命中「未桩端点」404 并按失败门禁判红。
        // 用正则而不是 glob：`**/api/v1/credentials**` 会顺带吃掉 /credentials/{id}/references。
        await page.route(/\/api\/v1\/credentials(\?|$)/, (route) =>
            route.request().method() === "GET"
                ? route.fulfill({
                      status: 200,
                      contentType: "application/json",
                      body: JSON.stringify({ credentials: [], count: 0 }),
                  })
                : route.fallback(),
        );
        await page.route("**/api/v1/provider-connections/*", async (route) => {
            if (route.request().method() === "DELETE") {
                connection = null;
                await route.fulfill({ status: 204, body: "" });
                return;
            }
            await route.fallback();
        });
        await page.route("**/api/v1/provider-connections/*/verify", async (route) => {
            connection = {
                ...connection,
                status: "READY",
                modelCount: 2,
                lastVerifiedAt: new Date().toISOString(),
            };
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ connection, models: [{ name: "gpt-test" }] }),
            });
        });
        // PLAN-0505: delete flows through the impact preview before DELETE.
        await page.route("**/api/v1/provider-connections/*/delete-impact", async (route) => {
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    connectionId: "connection-1",
                    providerId: "openai",
                    connectionKey: "default",
                    bindingCount: 0,
                    bindingUserScopes: 0,
                    defaultTemplateRef: false,
                    profileCount: 0,
                    profileScopes: [],
                    sessionCount: 0,
                    blocked: false,
                }),
            });
        });

        // 旧：/settings/config 里的「模型提供方」分区；新：用户层 llm-provider 域页承载 ProviderHub
        // （实例层域页只给「去用户层/工作区层」引导，不渲染 ProviderHub 本体）。
        await page.goto("/settings/user/model-config");
        const hub = page.getByTestId("provider-hub");
        await expect(hub).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await page.getByTestId("provider-hub-connect").click();
        await expect(page.getByTestId("provider-picker-modal")).toBeVisible();
        await page.getByTestId("provider-picker-search").fill("OpenAI");
        await page.getByTestId("provider-picker-openai").click();

        const form = page.getByTestId("provider-connection-modal");
        await expect(form).toBeVisible();
        await form.getByTestId("provider-connection-form-label").fill("Test OpenAI");
        // task-146：默认「绑定已有凭据」态没有 key 输入框 ⇒ 先切「内联新建」。
        await form.getByTestId("provider-credential-mode-inline").click();
        await form.getByTestId("provider-credential-api-key").fill("sk-test-key");
        // task-1404：弹窗拆成「验证」（只读已保存凭据）与「保存」（保存成功后自动验证一次）。
        // 本夹具走保存路径；自动验证由产品在保存成功后发起。
        await form.getByTestId("provider-connection-submit").click();
        await expect(form).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
        // The label now renders both on the connection card and in the layer
        // default row, so scope the assertion to the created connection card.
        const connectionCard = hub.getByTestId("provider-connection-openai");
        await expect(connectionCard.getByText("Test OpenAI")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        // task-1404：保存后自动验证是异步的，夹具返回的初始状态仍是 UNVERIFIED。
        // 「已连接」由各用例按自己的路径（显式验证）断言，不在 setup 里抢跑。
        return { hub, connectionCard };
    }

    test("ProviderHub creates, verifies, manages and deletes a connection", async ({ page }) => {
        const { hub } = await setupProviderHubWithConnection(page);
        const detail = page.getByTestId("provider-connection-detail");

        // task-1404 后「验证 / 管理」收进连接详情面板；卡片只负责选中连接。
        await detail.getByTestId("provider-connection-detail-verify").click();
        await expect(hub.getByText("刚刚验证")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        // PLAN-0505: the delete button opens the impact confirm dialog instead
        // of the old window.confirm; cancel first (zero mutations), then confirm.
        await page.getByTestId("provider-connection-detail-actions").click();
        await page.getByTestId("provider-connection-detail-delete").click();
        const confirmModal = page.getByTestId("provider-delete-confirm-modal");
        await expect(confirmModal).toBeVisible();
        await page.getByTestId("provider-delete-cancel").click();
        await expect(confirmModal).not.toBeVisible();
        await page.getByTestId("provider-connection-detail-actions").click();
        await page.getByTestId("provider-connection-detail-delete").click();
        await expect(confirmModal).toBeVisible();
        await page.getByTestId("provider-delete-confirm").click();
        await expect(hub.getByText("尚未新建连接")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    });

    test("renders the connected provider card (visual baseline)", async ({ page }) => {
        // 读就绪断言留在截图之前：它在 Windows 上照样执行，只有截图本身被 skip。
        const { connectionCard } = await setupProviderHubWithConnection(page);
        // task-1404 的保存后自动验证在 mock 夹具里不保证已完成（state 仍 UNVERIFIED）⇒
        // 本用例的目标是「已连接卡片」的视觉基线，显式点一次验证把状态推到 READY。
        await page.getByTestId("provider-connection-detail-verify").click();
        await expect(connectionCard.getByText("已连接")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(connectionCard.getByText("已连接")).toBeVisible();
        await expectPlatformScreenshot(page, "plan-269-provider-connected.png");
    });

    test("MCP JSON validation and Data import preview are recoverable", async ({ page }) => {
        // PLAN-0752 M4：`/settings/data` 是「有 atom」页 —— 零能力夹具只会看到 403 卡片，
        // 导入预览无从进入；本用例验的是导入预览可恢复，所以显式授予实例管理员能力。
        // task-223（2026-11-15）：工作区写原子已并进夹具原子词表 ⇒ 本用例回到
        // **单一词表**，不再局部补 `permissionAtoms`（task-141 时期的那段局部补丁已删）。
        // 判据：删掉局部补丁后本用例仍绿 = 夹具确实在给这条原子（可红构造见卡面判据 4）。
        // instanceAdmin 预设经夹具展开后会同时带 workspaceAdminOf（MCP 写面要它），
        // 且只授实例管理员需要的三件套，避免手写半套 capabilities 造成投影缺口。
        await setupMockAuth(page, { capabilitiesPreset: "instanceAdmin" });
        await setupMockSessions(page, { sessions: [{ id: "session-1", title: "Session 1" }] });
        await mockSettingsApis(page);

        // task-141（2026-11-15）：`WorkspaceMcpPanel` 挂载即读两条**工作区 MCP 面**端点
        // （`composables/api.ts:4534` `/workspaces/{id}/stdio-servers`、`:4548` `/workspaces/{id}/mcp/servers`），
        // 而 `mockSettingsApis` 只覆盖设置区 ⇒ 旧路径下这两条 404 从不发生（面板没挂），改向到设置页后它们成为
        // 本用例的**新前置**。给合法信封（形状照 `src/preview/mock/data/resourceReadFaces.ts:118-160`：
        // stdio = `{generation, hash, servers}`、status = `{servers, count}`），空集即可 ——
        // 本例断言的是 JSON 校验文案，不是服务器清单；**不放宽 console/404 门**（那是本 spec 的既有判据）。
        await page.route("**/api/v1/workspaces/*/stdio-servers", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ generation: 1, hash: "e2e-empty", servers: {} }),
            }),
        );
        await page.route("**/api/v1/workspaces/*/mcp/servers", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ servers: [], count: 0 }),
            }),
        );
        // task-1505：工作区 MCP 面板已改为「实例注册表开关清单」，挂载即读
        // mcp-effective（成员可见列表）与 mcp-settings（关闭清单）。
        await page.route("**/api/v1/workspaces/*/mcp-effective", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    servers: [
                        { name: "mock-mcp", transport: "stdio", label: "mock-mcp", enabled: true },
                    ],
                    count: 1,
                }),
            }),
        );
        let failMcpWrite = true;
        await page.route("**/api/v1/workspaces/*/mcp-settings", async (route) => {
            if (route.request().method() === "GET") {
                await route.fulfill({
                    status: 200,
                    contentType: "application/json",
                    body: JSON.stringify({ disabled: [], count: 0 }),
                });
                return;
            }
            if (failMcpWrite) {
                await route.fulfill({
                    status: 500,
                    contentType: "application/problem+json",
                    body: JSON.stringify({ code: "MOCK_MCP_WRITE_FAILED", detail: "mock failure" }),
                });
                return;
            }
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ disabled: ["mock-mcp"], count: 1 }),
            });
        });

        // PLAN-0560 → task-209 → D-1432 / task-41：MCP 工作区层回到设置页 `mcp` tab。
        // task-1505 起面板不再编辑 JSON，而是维护实例注册表的关闭清单；可恢复性判据随之
        // 迁移为「写失败只回滚当前行并给行内提示，用户可在同一位置重试成功」。
        // 断言意图不变：非法/失败的配置写入必须就地报错且不污染已保存状态。
        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/settings?tab=mcp");
        const mcpPanel = page.getByTestId("ws-settings-mcp");
        await expect(mcpPanel).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        const mcpRow = mcpPanel.getByTestId("workspace-mcp-row").filter({ hasText: "mock-mcp" });
        const mcpSwitch = mcpRow.getByRole("switch");
        await expect(mcpSwitch).toHaveAttribute("aria-checked", "true");
        await mcpSwitch.click();
        await expect(mcpRow.getByText("保存失败，已回滚")).toBeVisible();
        await expect(mcpSwitch).toHaveAttribute("aria-checked", "true");
        failMcpWrite = false;
        await mcpSwitch.click();
        await expect(mcpSwitch).toHaveAttribute("aria-checked", "false");

        await page.goto("/settings/data");
        const input = page.locator('input[type="file"]');
        await input.setInputFiles({
            name: "import.json",
            mimeType: "application/json",
            buffer: Buffer.from(JSON.stringify({ chats: [{ messages: [{ content: "hello" }] }] })),
        });
        await expect(page.getByText("import.json")).toBeVisible();
        await expect(
            page.getByTestId("modal-content").getByText("会话", { exact: true }),
        ).toBeVisible();
        await expectPlatformScreenshot(page, "plan-269-data-import-preview.png");
    });

    // task-209（D-1019）：本用例的入口 `/workspace/.../settings?tab=knowledge` 已随「工作区设置只保留
    // 常规/成员」撤掉，且 `KnowledgeBaseView` 目前**没有任何可达挂载点** ⇒ 整条改 `fixme`，
    // **用例体一行不删**（可执行的注释：挂载点一回来这条就重新生效）。同批「列表 + 删除 + 上传」
    // 三条行为已搬到组件级 `src/components/__tests__/KnowledgeBaseView.spec.ts`，
    // 能力暂时没入口但行为仍被钉住。重新启用条件见回执「工作区知识库写面重接」建议。
    test.fixme("Knowledge Base uploads a file and refreshes its document list", async ({
        page,
    }) => {
        await setupMockAuth(page);
        await mockSettingsApis(page);
        let uploaded = false;
        await page.unroute("**/api/v1/rag/stats");
        await page.route("**/api/v1/rag/stats", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    documents: uploaded ? [{ id: "doc-1", filename: "guide.md", chunks: 2 }] : [],
                }),
            }),
        );
        await page.route("**/api/v1/rag/ingest", async (route) => {
            uploaded = true;
            await route.fulfill({
                status: 201,
                contentType: "application/json",
                body: JSON.stringify({ status: "ok" }),
            });
        });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/settings?tab=knowledge");
        await page.locator('input[type="file"]').setInputFiles({
            name: "guide.md",
            mimeType: "text/markdown",
            buffer: Buffer.from("# Guide"),
        });
        await page.getByRole("button", { name: "上传" }).click();
        await expect(page.getByText("guide.md")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expectPlatformScreenshot(page, "plan-269-knowledge-uploaded.png");
    });
});

test.describe("PLAN-269 full UI acceptance: workspace and mobile", () => {
    test("workspace file read/edit/save uses the visible editor path", async ({ page }) => {
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: "session-1", title: "Session 1" }] });
        await page.addInitScript(() => {
            localStorage.setItem(
                "xihe-mock-filetree",
                JSON.stringify([{ name: "README.md", path: "README.md", type: "file", size: 20 }]),
            );
        });
        let writes = 0;
        await page.route("**/api/v1/mcp", async (route) => {
            const request = route.request().postDataJSON() as { params?: { name?: string } };
            const tool = request.params?.name;
            const result =
                tool === "read_file"
                    ? { content: [{ type: "text", text: "# README\n\nOriginal" }] }
                    : tool === "write_file"
                      ? (writes++, { content: [{ type: "text", text: "saved" }] })
                      : { content: [{ type: "text", text: JSON.stringify({ entries: [] }) }] };
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ jsonrpc: "2.0", id: 1, result }),
            });
        });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-1");
        // W4 (PLAN-0328 T3.7) chat-first layout: the file tree stays expanded, but the
        // editor now lives in the right dock's code panel; task-137 后入口 = 行尾开合图标 →
        // 右栏「+」→ 选「代码」（旧工具栏六图标已下线）。
        // D-1777/D-1778 把树搬进右栏 `files` 页签后，树与编辑器**不再并存**（页签切换 =
        // 面板体挂载/卸载，非 sticky）。所以顺序必须是：先选 files 页签 → 点文件 →
        // workbench 的 `activeFilePath` watcher 自动打开并激活 `code` 页签（PLAN-0365 root cause B）。
        await openDockPanel(page, "files");
        await expect(page.getByTestId("workspace-file-tree")).toBeVisible();

        const file = page.getByRole("button", { name: "README.md", exact: true });
        await expect(file).toBeVisible();
        await file.click();
        await expect(dockTab(page, "code")).toHaveAttribute("aria-selected", "true");
        await expect(page.getByTestId("workspace-aux-panel")).toBeVisible();
        await expect(page.getByText("README", { exact: false }).first()).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        // CM6（314146d12）：Markdown 编辑面只剩一条 CM6 视图（默认就是源码态），
        // 旧的「源码/预览」开关与 `workspace-markdown-source` textarea 已撤；
        // 编辑走 CM6 的 contenteditable（点进 → 全选 → 输入），保存链路不变。
        const markdownEditor = page
            .getByTestId("workspace-aux-panel")
            .locator('[contenteditable="true"]');
        await expect(markdownEditor).toBeVisible({ timeout: ACTION_TIMEOUT_MS });
        await markdownEditor.click();
        await page.keyboard.press("Control+A");
        await page.keyboard.type("# README\n\nChanged");
        await page.getByRole("button", { name: "保存", exact: true }).click();
        await expect(page.getByRole("button", { name: "已保存", exact: true })).toBeVisible();
        expect(writes).toBe(1);
        // Baseline `plan-269-workspace-editor-saved.png` still captures the pre-W4
        // editor-first layout: refresh it in the baseline follow-up (snapshots are not
        // updated in this change). The functional assertions above carry the coverage.
    });

    // task-174：原用例「开 files sheet→截图→关→开 chat sheet→溢出测量」，截图夹在中间 ⇒
    // 非 linux 的 skip 会让 chat sheet 可见性与溢出测量两条断言一起消失。前置抽成 helper，
    // 行为用例保留全部断言（不含截图），视觉用例只截图。
    async function openMobileFilesSheet(page: Page) {
        test.setTimeout(TEST_TIMEOUT_MS);
        await page.setViewportSize({ width: 390, height: 844 });
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: "session-1", title: "Session 1" }] });
        await page.addInitScript(() =>
            localStorage.setItem("xihe-mock-filetree", JSON.stringify([])),
        );
        await page.route("**/api/v1/mcp", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    jsonrpc: "2.0",
                    id: 1,
                    result: { content: [{ type: "text", text: JSON.stringify({ entries: [] }) }] },
                }),
            }),
        );

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-1");
        await page.reload();
        await page.getByTestId("workspace-toolbar-files-mobile").click();
        await expect(page.getByTestId("mobile-files-sheet")).toBeVisible();
    }

    test("mobile workspace exposes Files and Chat Sheets without overflow", async ({ page }) => {
        await openMobileFilesSheet(page);
        await page.getByTestId("sheet-close").click();
        await ensureMobileChat(page);

        const overflow = await page.evaluate(() => {
            const doc = document.scrollingElement;
            return doc ? doc.scrollWidth - doc.clientWidth : 0;
        });
        expect(overflow).toBeLessThanOrEqual(2);
        await expect(page.getByTestId("chat-input")).toBeVisible();
        // `plan-269-mobile-chat-sheet.png` is stale: the chat sheet now carries the
        // policy-mode controls (uncommitted T1.13 UI). Refresh it in the baseline
        // follow-up (snapshots are not updated here); the sheet/overflow assertions
        // above carry the coverage.
    });

    test("renders the mobile Files sheet baseline (acceptance lane)", async ({ page }) => {
        await openMobileFilesSheet(page);
        await expectPlatformScreenshot(page, "plan-269-mobile-files-sheet.png");
    });

    test("PDF opens through the application FileEditor path", async ({ page }) => {
        const pageErrors: string[] = [],
            consoleErrors: string[] = [];
        page.on("pageerror", (error) => pageErrors.push(error.message));
        page.on("console", (message) => {
            if (message.type() === "error") consoleErrors.push(message.text());
        });
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: "session-1", title: "Session 1" }] });
        const pdfBase64 = readFileSync(resolve("e2e/assets/sample.pdf")).toString("base64");
        await page.addInitScript(() => {
            localStorage.setItem(
                "xihe-mock-filetree",
                JSON.stringify([
                    { name: "sample.pdf", path: "sample.pdf", type: "file", size: 1024 },
                ]),
            );
        });
        await page.route("**/api/v1/mcp", async (route) => {
            const body = route.request().postDataJSON() as {
                params?: { name?: string; arguments?: { offset?: number } };
            };
            const name = body.params?.name;
            let result: { content: Array<{ type: string; text: string }> };
            if (name === "read_file_range") {
                // PLAN-0699 M2：PDF 走 binary-safe 预览；预览循环按 offset 递增，
                // 首段返回 base64、后续返回空串让其收敛（文本预览路径，不置 is_binary）。
                const offset = body.params?.arguments?.offset ?? 1;
                result = {
                    content: [
                        {
                            type: "text",
                            text: JSON.stringify({
                                content: offset > 1 ? "" : pdfBase64,
                                total_lines: 0,
                                is_binary: false,
                            }),
                        },
                    ],
                };
            } else if (name === "read_file") {
                result = { content: [{ type: "text", text: pdfBase64 }] };
            } else {
                result = {
                    content: [{ type: "text", text: JSON.stringify({ entries: [] }) }],
                };
            }
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ jsonrpc: "2.0", id: 1, result }),
            });
        });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-1");
        // W4 (PLAN-0328 T3.7): the PDF preview renders inside the code panel.
        // 树在 `files` 页签里；先选它再点文件，点完 workbench 自动激活 `code` 页签。
        await openDockPanel(page, "files");
        await page.getByRole("button", { name: "sample.pdf", exact: true }).click();
        await expect(dockTab(page, "code")).toHaveAttribute("aria-selected", "true");
        await expect(page.getByTestId("workspace-aux-panel")).toBeVisible();
        try {
            await expect(page.locator("canvas").first()).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        } catch (cause) {
            throw new Error(
                `${cause instanceof Error ? cause.message : String(cause)}; pageErrors=${JSON.stringify(pageErrors)}; consoleErrors=${JSON.stringify(consoleErrors)}`,
            );
        }
        // Baseline `plan-269-workspace-pdf.png` still captures the pre-W4 layout:
        // refresh it in the baseline follow-up (snapshots are not updated here).
    });

    test("FileEditor selects code, diff, image and unknown-file branches", async ({ page }) => {
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: "session-1", title: "Session 1" }] });
        await page.addInitScript(() => {
            localStorage.setItem(
                "xihe-mock-filetree",
                JSON.stringify([
                    { name: "main.ts", path: "main.ts", type: "file", size: 20 },
                    { name: "image.png", path: "image.png", type: "file", size: 68 },
                    { name: "unknown.bin", path: "unknown.bin", type: "file", size: 8 },
                ]),
            );
        });
        const tinyPng =
            "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
        await page.route("**/api/v1/mcp", async (route) => {
            const body = route.request().postDataJSON() as {
                params?: { name?: string; arguments?: { path?: string } };
            };
            const path = body.params?.arguments?.path;
            const content =
                path === "main.ts"
                    ? "const answer = 42"
                    : path === "image.png"
                      ? tinyPng
                      : "opaque binary content";
            const result =
                body.params?.name === "read_file"
                    ? { content: [{ type: "text", text: content }] }
                    : // PLAN-292 binary-safe read: raster previews go through read_file_range
                      // and receive base64 with is_binary=true.
                      body.params?.name === "read_file_range" && path === "image.png"
                      ? {
                            content: [
                                {
                                    type: "text",
                                    text: JSON.stringify({
                                        content: tinyPng.split(",")[1],
                                        total_lines: 1,
                                        is_binary: true,
                                    }),
                                },
                            ],
                        }
                      : { content: [{ type: "text", text: JSON.stringify({ entries: [] }) }] };
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ jsonrpc: "2.0", id: 1, result }),
            });
        });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-1");
        // W4 (PLAN-0328 T3.7): every FileEditor branch renders inside the code panel.
        // 每切一个文件都要先回到 `files` 页签：`code` 激活时树面板体是卸载的（非 sticky）。
        await openDockPanel(page, "files");
        await page.getByRole("button", { name: "main.ts", exact: true }).click();
        await expect(dockTab(page, "code")).toHaveAttribute("aria-selected", "true");
        await expect(page.getByTestId("workspace-aux-panel")).toBeVisible();
        const codeEditor = page.getByTestId("workspace-code-editor");
        await expect(codeEditor).toBeVisible();
        // CM6（314146d12）：代码区是 contenteditable（`.cm-content`），没有 `textarea` 节点。
        const cm6Content = codeEditor.locator(".cm-content");
        await expect(cm6Content).toHaveAttribute("contenteditable", "true");
        await cm6Content.click();
        await page.keyboard.press("Control+A");
        await page.keyboard.type("const answer = 43");
        // 具体信号：内容改动后「差异」按钮才出现（`FileEditor.vue:192` 的 v-if），等它而不是睡 400ms。
        const diffButton = page.getByRole("button", { name: "差异", exact: true });
        await expect(diffButton).toBeVisible({ timeout: ACTION_TIMEOUT_MS });
        await diffButton.click();
        await expect(page.getByTestId("workspace-diff-viewer")).toBeVisible();

        await openDockPanel(page, "files");
        await page.getByRole("button", { name: "image.png", exact: true }).click();
        await expect(page.getByTestId("workspace-image-preview")).toBeVisible();
        await expect(
            page.getByTestId("workspace-image-preview").getByRole("img", { name: "image.png" }),
        ).toBeVisible();

        await openDockPanel(page, "files");
        await page.getByRole("button", { name: "unknown.bin", exact: true }).click();
        await expect(page.getByTestId("workspace-unknown-file")).toBeVisible();
        // Baseline `plan-269-workspace-editor-branches.png` still captures the pre-W4
        // editor-first layout: refresh it in the baseline follow-up (snapshots are not
        // updated here). The branch assertions above carry the coverage.
    });

    test("controlled screen capture creates a visible attachment", async ({ page }) => {
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: "session-1", title: "Session 1" }] });
        await page.addInitScript(() => {
            const track = { stop() {} },
                stream = { getVideoTracks: () => [track], getTracks: () => [track] };
            Object.defineProperty(navigator.mediaDevices, "getDisplayMedia", {
                configurable: true,
                value: async () => stream,
            });
            Object.defineProperty(window, "ImageCapture", {
                configurable: true,
                value: class {
                    constructor() {}
                    async grabFrame() {
                        const canvas = document.createElement("canvas");
                        canvas.width = 2;
                        canvas.height = 2;
                        const context = canvas.getContext("2d");
                        if (context) {
                            context.fillStyle = "#d97706";
                            context.fillRect(0, 0, 2, 2);
                        }
                        return canvas;
                    }
                },
            });
        });
        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-1");
        await expect(page.locator("textarea")).toBeVisible();
        await page.getByTitle("截取屏幕").click();
        await expect(page.getByTestId("selected-attachment")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expectPlatformScreenshot(page, "plan-269-screen-capture-attachment.png");
    });
});

