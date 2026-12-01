// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { LONG_TIMEOUT_MS } from "../timeouts";
import { expectTriggerLabel } from "../helpers/select";
import { dockTab, openDockPanel } from "../helpers/dock";
import type { Page } from "@playwright/test";
import { i18n } from "../../src/i18n";

const zh = i18n.global.getLocaleMessage("zh-Hans") as Record<string, unknown>;
function copy(path: string): string {
    const value = path.split(".").reduce<unknown>((node, key) => {
        return node && typeof node === "object"
            ? (node as Record<string, unknown>)[key]
            : undefined;
    }, zh);
    if (typeof value !== "string") throw new Error("zh-CN 文案缺失：" + path);
    return value;
}

/**
 * task-202 裁定 A（Lead 2026-11-15）：环境状态 pill 的**三重**判据。
 *
 * <p>原来只钉英文文本（`toContainText("ready")` / `"blocked"` / `"materializing"`）。产品默认渲染中文
 * （`就绪` / `已阻塞`），于是这三处**恒红**；而且就算把期望改成中文，**翻译写错也不会红**
 * —— 那是把「文案」当「状态」。现在三条一起钉，状态与文案各归各的判据：</p>
 *
 * <p>① `data-value` = 状态 SSOT（`WorkspaceEnvironmentView.vue:637` `:data-value="environment.status"`）；
 * ② `title` = 语言无关机器键（同一元素 `:636`）；
 * ③ 可见文本 = **i18n 资源里该键的值**（从语言包取，不硬编码中文/英文）⇒ 翻译错了仍会红。</p>
 */
async function expectEnvironmentStatus(
    page: Page,
    status: string,
    options: { timeout?: number } = {},
): Promise<void> {
    const pill = page.getByTestId("workspace-environment-status");
    await expect(pill).toHaveAttribute("data-value", status, options);
    await expect(pill).toHaveAttribute("title", status, options);
    const summaryStatus = await pill.getAttribute("data-summary-status");
    if (!summaryStatus) throw new Error("environment pill is missing data-summary-status");
    await expect(pill).toHaveText(copy("workspace.environmentStatus." + summaryStatus), options);
}

const TREE_ENTRIES = [
    { name: "src", type: "directory" },
    { name: "notes.md", type: "file", size: 12 },
    { name: "Makefile", type: "file", size: 40 },
];

test.describe("Workspace file operations (PLAN-262 M3)", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
        await setupMockSessions(page, {
            sessions: [{ id: "session-1", title: "Session 1" }],
            messages: { "session-1": [] },
        });
        await page.route("**/mcp", async (route) => {
            const body = route.request().postDataJSON() as {
                method?: string;
                params?: { name?: string; arguments?: Record<string, unknown> };
            };
            const tool = body?.params?.name ?? "";
            if (body?.method !== "tools/call") {
                await route.fallback();
                return;
            }
            if (tool === "list_directory") {
                await route.fulfill({
                    status: 200,
                    contentType: "application/json",
                    body: JSON.stringify({
                        jsonrpc: "2.0",
                        id: 1,
                        result: { entries: TREE_ENTRIES },
                    }),
                });
                return;
            }
            if (tool === "read_file") {
                await route.fulfill({
                    status: 200,
                    contentType: "application/json",
                    body: JSON.stringify({ jsonrpc: "2.0", id: 1, result: { content: "hello" } }),
                });
                return;
            }
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ jsonrpc: "2.0", id: 1, result: { message: "ok" } }),
            });
        });
        // Environment endpoint for the five-state view
        await page.route("**/api/v1/workspaces/*/environment", async (route) => {
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    workspaceId: "11111111-1111-4111-8111-111111111111",
                    status: "ready",
                    storageBackend: "host_directory",
                    storageRef: "11111111-1111-4111-8111-111111111111",
                    executionSpec: { status: "assigned", generation: 1, sandboxSpecHash: "abc" },
                    runtime: { status: "observed", deviceId: "dev-1", lastHeartbeatAt: "now" },
                }),
            });
        });
    });

    test("tree search filters and highlights (mock tree entries)", async ({ page }) => {
        // Seed the file tree directly: the real list_directory chain goes through
        // CP+MCP and is covered by host E2E; here we verify search/filter/highlight.
        await page.addInitScript(() => {
            const tree = [
                { name: "src", path: "src", type: "directory", children: [] },
                { name: "notes.md", path: "notes.md", type: "file", size: 12 },
                { name: "Makefile", path: "Makefile", type: "file", size: 40 },
            ];
            localStorage.setItem("xihe-mock-filetree", JSON.stringify(tree));
        });
        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-1");
        await openDockPanel(page, "files");
        await expect(page.getByText("notes.md")).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        const search = page.getByPlaceholder("过滤文件树");
        await search.fill("note");
        await expect(page.getByText("notes.md")).toBeVisible();
        await expect(page.getByText("Makefile")).not.toBeVisible();

        await search.fill("");
        await expect(page.getByText("Makefile")).toBeVisible();
    });

    test("delete confirmation keeps the destructive action visible and clickable", async ({
        page,
    }) => {
        await page.addInitScript(() => {
            localStorage.setItem(
                "xihe-mock-filetree",
                JSON.stringify([{ name: "notes.md", path: "notes.md", type: "file", size: 12 }]),
            );
        });
        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-1");
        await openDockPanel(page, "files");
        const fileEntry = page.getByRole("button", { name: "notes.md", exact: true });
        await expect(fileEntry).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await fileEntry.click({ button: "right" });
        const deleteItem = page
            .getByRole("menuitem", { name: /^Delete…$|^Delete$|^删除…$|^删除$/ })
            .first();
        await expect(deleteItem).toBeVisible();
        await deleteItem.click();
        const dialog = page.locator('[data-testid="modal-backdrop"]').first();
        await expect(dialog).toBeVisible();
        const destructive = dialog
            .locator("button")
            .filter({ hasText: /delete|删除|confirm|确认/i })
            .first();
        await expect(destructive).toBeVisible();
        await expect(destructive).toHaveCSS("pointer-events", "auto");
    });

    /**
     * task-365 E：文件路径归文件级容器 —— 打开文件后路径出现在**文件树面板头**，
     * 且 workbench 顶部工具栏里不再复述它（负例用「工具栏文本不含文件名」表达，
     * 不用「某个不存在的 testid 计数为 0」—— 后者恒真、等于没验）。
     */
    test("active file path lives in the file-tree panel head, not in the toolbar", async ({
        page,
    }) => {
        await page.addInitScript(() => {
            localStorage.setItem(
                "xihe-mock-filetree",
                JSON.stringify([
                    {
                        name: "src",
                        path: "src",
                        type: "directory",
                        children: [
                            { name: "notes.md", path: "src/notes.md", type: "file", size: 12 },
                        ],
                    },
                ]),
            );
        });
        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-1");
        await openDockPanel(page, "files");
        // 目录行的可访问名带展开箭头（实测「▶ src」）⇒ 用正则而不是 exact。
        const dirEntry = page.getByRole("treeitem", { name: /src/ });
        await expect(dirEntry).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await dirEntry.click();
        const fileEntry = page.getByRole("button", { name: /notes\.md/ });
        await expect(fileEntry).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await fileEntry.click();

        // `openFile` switches the dock from `files` to `code` (the editor owns the
        // active file); the tree panel head is inspected after selecting `files` again.
        await expect(dockTab(page, "code")).toHaveAttribute("aria-selected", "true");
        await dockTab(page, "files").click();
        const pathRow = page.getByTestId("workspace-tree-active-file");
        await expect(pathRow).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(pathRow).toHaveAttribute("title", "src/notes.md");
        await expect(page.getByTestId("workspace-tree-active-file-name")).toHaveText("notes.md");
        await expect(page.getByTestId("workspace-tree-active-file-dir")).toContainText("src");
        // 旧位置（workbench 顶部工具栏）不再承载文件级状态。
        await expect(page.getByTestId("workspace-toolbar")).not.toContainText("notes.md");
    });

    test("empty file tree renders an explicit empty state", async ({ page }) => {
        await page.addInitScript(() => {
            localStorage.setItem("xihe-mock-filetree", JSON.stringify([]));
        });
        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-1");
        await openDockPanel(page, "files");
        await expect(page.getByText(/暂无|empty|no files/i).first()).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
    });

    test("environment page shows the ready pill, the direct-attach storage binding and refresh", async ({
        page,
    }) => {
        // The retired copy「系统文件操作直访」no longer exists in `src/`: the page now renders the
        // execution-configuration projection (`storageMode` / `executionMode` / disclosed host
        // path). Fixture carries that projection so the assertions below describe what a user
        // actually sees on a direct-attach workspace.
        let environmentCalls = 0;
        await page.route("**/api/v1/workspaces/*/environment", async (route) => {
            environmentCalls += 1;
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    workspaceId: "11111111-1111-4111-8111-111111111111",
                    status: "ready",
                    storageBackend: "host_directory",
                    storageMode: "direct_attach",
                    storageRef: "11111111-1111-4111-8111-111111111111",
                    hostPath: "H:/mock/11111111-1111-4111-8111-111111111111",
                    executionMode: "windows-mxc",
                    executionSpec: { status: "assigned", generation: 1, sandboxSpecHash: "abc" },
                    runtime: { status: "ready", deviceId: "dev-1", lastHeartbeatAt: "now" },
                }),
            });
        });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/environment");
        await expect(page.getByTestId("workspace-environment-heading")).toBeVisible();
        await expectEnvironmentStatus(page, "ready");
        await expect(page.getByTestId("workspace-environment-recovery")).toHaveCount(0);
        // Storage access, as the current page expresses it: the disclosed host directory.
        await expect(page.getByTestId("workspace-host-path")).toContainText(
            "/mock/11111111-1111-4111-8111-111111111111",
        );
        // Execution configuration is switchable for direct-attach and explains what the switch does.
        await expectTriggerLabel(page, "workspace-execution-mode", "windows-mxc");
        await expect(page.getByTestId("workspace-execution-mode-hint")).not.toBeEmpty();

        // Refresh re-reads the projection (user-visible: same pill, one more request).
        const before = environmentCalls;
        await page.getByRole("button", { name: "刷新" }).click();
        await expect.poll(() => environmentCalls).toBeGreaterThan(before);
        // 刷新后仍是同一状态：三重判据再来一遍（不是「等它变绿」）。
        await expectEnvironmentStatus(page, "ready");
    });

    test("blocked environment shows recovery guidance and prepare card states", async ({
        page,
    }) => {
        // First load reports blocked; every later read reports materializing, so the post-POST poll
        // can observe progress instead of re-reading `blocked` forever.
        let environmentCalls = 0;
        await page.route("**/api/v1/workspaces/*/environment", async (route) => {
            environmentCalls += 1;
            const status = environmentCalls === 1 ? "blocked" : "materializing";
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    workspaceId: "11111111-1111-4111-8111-111111111111",
                    status,
                    storageBackend: "host_directory",
                    storageRef: "11111111-1111-4111-8111-111111111111",
                    executionSpec: { status: "assigned", generation: 1, sandboxSpecHash: "abc" },
                    runtime: {
                        status: environmentCalls === 1 ? "blocked" : "ready",
                        deviceId: "dev-1",
                        lastHeartbeatAt: "now",
                    },
                }),
            });
        });
        // The in-flight label (`Preparing…`) lives exactly as long as the POST is in flight:
        // `handlePrepare` clears `preparing` through `startPolling() → stopPolling()` the moment the
        // 202 lands. Asserting the label after a plain click therefore races the response — the
        // flake was the assertion losing that race, not a missing UI state. Hold the response,
        // observe the in-flight state, then release and let the poll move the pill.
        const materializeGate: { release: (() => void) | null } = { release: null };
        await page.route("**/api/v1/workspaces/*/materialize", async (route) => {
            await new Promise<void>((resolve) => {
                materializeGate.release = resolve;
            });
            await route.fulfill({
                status: 202,
                contentType: "application/json",
                body: JSON.stringify({ status: "materializing" }),
            });
        });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/environment");
        await expectEnvironmentStatus(page, "blocked");
        await expect(page.getByTestId("workspace-prepare-card")).toBeVisible();
        const prepareButton = page.getByTestId("workspace-prepare-button");
        await prepareButton.click();
        // 同族（task-202 裁定 A ③ 的延伸）：文案从语言包取，不硬编码中文 —— 否则改文案时这里静默过期。
        await expect(prepareButton).toContainText(copy("workspace.environmentPreparePreparing"));
        await expect(prepareButton).toBeDisabled();

        await expect.poll(() => typeof materializeGate.release).toBe("function");
        materializeGate.release?.();

        // Readiness by poll, not by clock: the 3 s poll re-reads the projection and the pill leaves
        // `blocked` on its own (the prepare card disappears with it).
        await expectEnvironmentStatus(page, "materializing", { timeout: LONG_TIMEOUT_MS });
        expect(environmentCalls).toBeGreaterThan(1);
    });
});
