// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { contextPanel, openContextPanel } from "../helpers/context-panel";
import { copyForKey } from "../helpers/select";
import { expectPlatformScreenshot } from "../helpers/visual";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";

function markdownResponseTokens(): string[] {
    return [
        "Here ",
        "is ",
        "a ",
        "list:\n\n",
        "- ",
        "first item\n",
        "- ",
        "second item\n\n",
        "And ",
        "some ",
        "code:\n\n",
        "```ts\n",
        "const x = 1\n",
        "const y = 2\n",
        "```",
    ];
}

test.describe("Chat", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
        // task-352（`D-1206`）：左栏改「工作区分组 + 会话项」后，会话行只渲染在分组里，
        // 分组清单来自 `GET /api/v1/workspaces`。本 spec 原先只桩 sessions ⇒ 分组落到
        // 「加载失败」态、会话行整块不渲染（两条用例实测红在这里：`aside >> text=TypeScript Help`
        // 找不到）。补一条**列表**桩：`api.listWorkspaces()` 直接吃数组（不是 `{workspaces:[…]}`）。
        await page.route(
            (url) => url.pathname === "/api/v1/workspaces",
            async (route) => {
                await route.fulfill({
                    status: 200,
                    contentType: "application/json",
                    body: JSON.stringify([
                        {
                            id: "11111111-1111-4111-8111-111111111111",
                            name: "Workspace 1",
                            workspaceRole: "WS_OWNER",
                        },
                    ]),
                });
            },
        );
        await page.addInitScript((workspaceId) => {
            localStorage.setItem(
                "xihe-workspace",
                JSON.stringify({
                    id: workspaceId,
                    name: "Workspace 1",
                    workspaceRole: "WS_OWNER",
                }),
            );
        }, "11111111-1111-4111-8111-111111111111");
    });

    test("empty chat page renders correctly", async ({ page }) => {
        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/test-session");
        // Explicit lane budget: the composer mounts after the session/branch projections resolve,
        // and the default 5 s expect timeout loses that race when the lane runs many browsers.
        await expect(page.locator("textarea")).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expectPlatformScreenshot(page, "chat-empty.png");
    });

    test("renders pre-existing messages from the server projection", async ({ page }) => {
        await setupMockSessions(page, {
            sessions: [{ id: "test-session", title: "Chat about TS" }],
            messages: {
                "test-session": [
                    {
                        id: "msg-1",
                        sessionId: "test-session",
                        role: "USER",
                        content: "What is TypeScript?",
                        createdAt: new Date(Date.now() - 60000).toISOString(),
                    },
                    {
                        id: "msg-2",
                        sessionId: "test-session",
                        role: "ASSISTANT",
                        content:
                            "TypeScript is a typed superset of JavaScript that compiles to plain JavaScript.",
                        createdAt: new Date().toISOString(),
                    },
                ],
            },
        });

        // Readiness by event, not by clock: the panel renders the projection only after the
        // branch-scoped `GET …/messages` has answered, and that load competes with every other
        // browser in a full-lane run. Waiting for the response (armed before `goto`) removes the
        // "assert 5 s after navigation and hope the lane is not busy" assumption.
        const messagesLoaded = page.waitForResponse(
            (response) =>
                response.url().includes("/api/v1/sessions/test-session/messages") &&
                response.status() === 200,
        );

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/test-session");
        await messagesLoaded;
        await expect(page.locator("text=What is TypeScript?")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.locator("text=TypeScript is a typed superset of JavaScript")).toBeVisible(
            { timeout: ACTION_TIMEOUT_MS },
        );
        await expectPlatformScreenshot(page, "chat-with-messages.png");
    });

    test("shows session in sidebar after creating new chat", async ({ page }) => {
        await setupMockSessions(page, { createSession: true });
        await page.goto("/workspace");
        await page
            .getByTestId("workspace-picker-item-11111111-1111-4111-8111-111111111111")
            .click();
        await expect(page).toHaveURL(
            (url) => url.pathname === "/workbench/11111111-1111-4111-8111-111111111111",
        );

        const groupToggle = page.getByTestId(
            "sidebar-workspace-group-toggle-11111111-1111-4111-8111-111111111111",
        );
        await expect(groupToggle).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await groupToggle.click();

        // task-1441：工作区行「＋新建会话」是常显、一步直达的入口；搜索行旧菜单已退场。
        await page
            .getByTestId("sidebar-workspace-group-new-11111111-1111-4111-8111-111111111111")
            .click();

        await expect(page).toHaveURL(
            (url) =>
                url.pathname === "/workbench/11111111-1111-4111-8111-111111111111" ||
                /\/(workbench\/11111111-1111-4111-8111-111111111111\/session\/|chat\/)/.test(
                    url.pathname,
                ),
            { timeout: EXPECT_TIMEOUT_MS },
        );
        await expect(
            page.getByTestId("sidebar-session-list").getByTestId("session-item"),
        ).toHaveCount(1, { timeout: EXPECT_TIMEOUT_MS });
    });

    test("shows sidebar with server sessions", async ({ page }) => {
        await setupMockSessions(page, {
            sessions: [
                { id: "sid-1", title: "TypeScript Help" },
                { id: "sid-2", title: "Rust Borrow Checker" },
            ],
        });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/sid-1");

        await expect(page.locator("aside >> text=TypeScript Help")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.locator("aside >> text=Rust Borrow Checker")).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        await expectPlatformScreenshot(page, "chat-with-sessions.png");
    });

    test("empty state in sidebar when no sessions", async ({ page }) => {
        await setupMockSessions(page);

        await page.goto("/workspace");
        await page
            .getByTestId("workspace-picker-item-11111111-1111-4111-8111-111111111111")
            .click();
        await expect(page).toHaveURL(
            (url) => url.pathname === "/workbench/11111111-1111-4111-8111-111111111111",
        );
        const groupToggle = page.getByTestId(
            "sidebar-workspace-group-toggle-11111111-1111-4111-8111-111111111111",
        );
        await expect(groupToggle).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await groupToggle.click();
        // task-352：空态文案已从「暂无会话」改成「这个工作区暂无会话」，且判据应钉 testid
        // （`sidebar-empty-no-session` = 分组展开但该组无会话），不再钉文案 —— 文案改一次就红一次。
        await expect(page.getByTestId("sidebar-empty-no-session")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expectPlatformScreenshot(page, "chat-sidebar-empty.png");
    });

    test("sends message and streams markdown response", async ({ page }) => {
        await setupMockAuth(page, { sse: { tokens: markdownResponseTokens() } });
        await setupMockSessions(page, {
            sessions: [{ id: "stream-session", title: "Stream Test" }],
        });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/stream-session");

        const textarea = page.locator("textarea");
        await textarea.fill("Show me markdown");
        await textarea.press("Enter");

        await expect(page.locator("text=Show me markdown")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });

        await expect(page.locator("text=Here is a list:")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.locator("text=first item")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(page.locator("text=second item")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(page.locator("text=const x = 1")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(page.locator("text=const y = 2")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });

        const codeBlock = page.locator('pre:has-text("const x = 1")').first();
        await expect(codeBlock).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });

        await expectPlatformScreenshot(page, "chat-streaming-markdown.png");
    });

    test("renders context source metadata without exposing the source body", async ({ page }) => {
        await setupMockAuth(page, { sse: { tokens: ["Mock response"] } });
        await setupMockSessions(page, {
            sessions: [{ id: "context-session", title: "Context sources" }],
        });
        await page.route("**/api/v1/context/context-session/sources", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    sourceKey: "AGENTS.md",
                    status: "updated",
                    hashPrefix: "abc12345",
                }),
            }),
        );

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/context-session");
        // PLAN-0626 M2: the context-sources block lives in the dock `context` tab
        // (`SessionContextPanel` → `SessionSettingsPanel` → `ContextSourcesU1`) and is not mounted
        // in the chat column, so the panel has to be opened before the block exists at all.
        // Asserting visibility is the user-visible behaviour; "exists but hidden" would not be.
        await openContextPanel(page);
        const panel = contextPanel(page);
        const toggle = panel.getByTestId("u1-toggle");
        await expect(toggle).toHaveCount(1);
        await expect(toggle).toBeVisible();
        await toggle.click();
        await expect(panel.getByTestId("u1-source-line")).toContainText("AGENTS.md");
        await expect(panel.getByTestId("u1-source-line")).toContainText("abc12345");
        await expect(panel.getByTestId("u1-body")).not.toContainText("Be concise.");
    });

    test("renders usage tokens, cost, and source from a deterministic SSE event", async ({
        page,
    }) => {
        await setupMockAuth(page, {
            sse: {
                tokens: ["Usage response"],
                usage: { inputTokens: 120, outputTokens: 30, cost: 0.012, source: "real" },
            },
        });
        await setupMockSessions(page, { sessions: [{ id: "usage-session", title: "Usage line" }] });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/usage-session");
        await page.getByTestId("chat-input").fill("show usage");
        await page.getByTestId("chat-input").press("Enter");
        // task-941（收 task-936 的 blocker）：用量读数自 task-936 起**只在底部状态栏**渲染 ——
        // 会话头的 `workspace-usage-cost/source` 与 in/out 已整段移除（`check-session-shell` SS4
        // 钉着「头部不得回潮」）。旧的 `workspace-conversation` 定位因此在 develop 上是空的
        // （改前基线红在这里）。断言口径不变（「一轮 run 后能看到 tokens · cost · 来源」），
        // 只把搜索面换到状态栏节点；wire 原值仍留在 `data-*` 上供排障。
        const statusBar = page.getByTestId("workspace-status-bar");
        await expect(statusBar.getByText("in 120 · out 30")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(statusBar.getByTestId("workspace-status-usage-cost")).toHaveText("$0.012");
        // 来源徽标渲染的是 **i18n 文案**，不是 wire 原值（task-16 跟改；映射表现在在
        // `stores/workspaceConnection.ts` 的 `USAGE_SOURCE_I18N_KEYS`）。两个方向都不放松：
        // `data-source` 仍是 wire 原值（real），可见文本从语言包取
        // （`copyForKey`，不抄副本 —— 见 `e2e/helpers/select.ts` 头注释 task-210）。
        const sourceBadge = statusBar.getByTestId("workspace-status-usage-source");
        await expect(sourceBadge).toHaveAttribute("data-source", "real");
        const realCopy = copyForKey("workspace.usageSourceReal");
        expect(
            realCopy,
            "语言包必须提供 workspace.usageSourceReal（i18n 键缺了要红）",
        ).not.toBeNull();
        await expect(sourceBadge).toContainText(realCopy!);
    });

    test("stops streaming on user request", async ({ page }) => {
        await setupMockAuth(page, {
            sse: {
                tokens: ["first ", "second ", "third ", "fourth ", "fifth"],
                delayMs: 200,
            },
        });
        await setupMockSessions(page, { sessions: [{ id: "stop-session", title: "Stop Test" }] });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/stop-session");

        const textarea = page.locator("textarea");
        await textarea.fill("Keep going");
        await textarea.press("Enter");

        const stopButton = page.locator(
            'button[aria-label="chat.stop"], button[aria-label="停止生成"]',
        );
        await expect(stopButton).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });

        await stopButton.click();

        await expect(
            page.locator('button[aria-label="chat.send"], button[aria-label="发送"]'),
        ).toBeVisible({ timeout: ACTION_TIMEOUT_MS });
    });

    test("shows a retryable stream error and recovers through retry", async ({ page }) => {
        await setupMockAuth(page, {
            sse: {
                tokens: ["partial response"],
                retryTokens: ["recovered response"],
                errorAfterTokens: {
                    code: "PROVIDER_TEMPORARY",
                    detail: "Provider temporarily unavailable",
                    retryable: true,
                },
                delayMs: 50,
            },
        });
        await setupMockSessions(page, { sessions: [{ id: "retry-session", title: "Retry Test" }] });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/retry-session");
        const textarea = page.locator("textarea");
        await textarea.fill("Try again");
        await textarea.press("Enter");

        await expect(page.getByText("partial response")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("message-error")).toContainText("PROVIDER_TEMPORARY");
        const retry = page.getByTestId("message-retry-button");
        await expect(retry).toBeVisible();
        await retry.click();
        await expect(page.getByText("recovered response")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expectPlatformScreenshot(page, "chat-retry-recovered.png");
    });

    test("voice input appends a final transcript to the composer", async ({ page }) => {
        await page.addInitScript(() => {
            class MockSpeechRecognition {
                static instance: MockSpeechRecognition | null = null;
                onresult: ((event: unknown) => void) | null = null;
                onend: (() => void) | null = null;
                onerror: ((event: unknown) => void) | null = null;

                constructor() {
                    MockSpeechRecognition.instance = this;
                }

                start() {}
                stop() {
                    this.onend?.();
                }
            }
            Object.defineProperty(window, "SpeechRecognition", {
                configurable: true,
                value: MockSpeechRecognition,
            });
        });
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: "voice-session", title: "Voice Test" }] });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/voice-session");
        const voiceButton = page.getByTitle("语音输入");
        await expect(voiceButton).toBeVisible();
        await voiceButton.click();
        await page.evaluate(() => {
            const recognition = (
                window as typeof window & {
                    SpeechRecognition: { instance?: { onresult?: (event: unknown) => void } };
                }
            ).SpeechRecognition.instance;
            recognition?.onresult?.({
                resultIndex: 0,
                results: [{ isFinal: true, 0: { transcript: "来自语音" } }],
            });
        });
        await expect(page.getByTestId("chat-input")).toHaveValue("来自语音");
        await expectPlatformScreenshot(page, "chat-voice-transcript.png");
    });

    // 这条用例**故意**桩出 500（验的就是上传失败后的草稿保留 + toast），所以它的失败信号
    // 要逐条放行 attachments 端点 —— 用 allow 正则而不是整体跳过判据（BL-318 §allow 纪律）。
    test.describe("attachment failure path", () => {
        test.use({
            // 两条通道都要放行：①响应本身 500（`/attachments`）；②UI 用 logger.error 记录
            // `Attachment upload failed`（loggern 走 console.error，行内不带请求 URL）。
            mockAllow: [
                ...DEFAULT_MOCK_ALLOW,
                String.raw`/attachments($|\?)`,
                String.raw`Attachment upload failed`,
            ],
        });

        test("attachment upload failure keeps the draft and shows a toast", async ({
            page,
        }, testInfo) => {
            await setupMockAuth(page);
            await setupMockSessions(page, {
                sessions: [{ id: "upload-failure-session", title: "Upload Failure" }],
            });
            await page.route("**/api/v1/sessions/upload-failure-session/attachments", (route) =>
                route.fulfill({
                    status: 500,
                    contentType: "application/problem+json",
                    body: JSON.stringify({
                        code: "ATTACHMENT_UPLOAD_FAILED",
                        detail: "Attachment service unavailable",
                    }),
                }),
            );

            await page.goto(
                "/workbench/11111111-1111-4111-8111-111111111111/session/upload-failure-session",
            );
            await page.getByTestId("file-upload-input").setInputFiles({
                name: "notes.md",
                mimeType: "text/markdown",
                buffer: Buffer.from("# Notes"),
            });
            await page.getByTestId("chat-input").fill("Keep this draft");
            await page.getByTestId("chat-input").press("Enter");
            await expect(page.getByTestId("chat-input")).toHaveValue("Keep this draft");
            await expect(page.getByTestId("attachment-upload-error")).toBeVisible();
            await expect(page.getByTestId("attachment-retry-button")).toBeVisible();
            await expect(page.getByTestId("attachment-error-remove-button")).toBeVisible();
            await expect(page.locator("[data-sonner-toast]")).toContainText(
                "Attachment service unavailable",
            );
            await page.screenshot({
                path: testInfo.outputPath("plan-269-attachment-failure-full.png"),
            });
            await expectPlatformScreenshot(page, "chat-attachment-upload-failure.png");
        });
    });

    test("new user message is marked as scroll anchor", async ({ page }) => {
        await setupMockAuth(page, {
            sse: { tokens: ["reply "] },
        });
        await setupMockSessions(page, {
            sessions: [{ id: "anchor-session", title: "Anchor Test" }],
        });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/anchor-session");

        const textarea = page.locator("textarea");
        await textarea.fill("Anchor me");
        await textarea.press("Enter");

        await expect(
            page.locator('[data-slot="message-scroller-item"][data-scroll-anchor="true"]'),
        ).toBeVisible({ timeout: ACTION_TIMEOUT_MS });
    });
});
