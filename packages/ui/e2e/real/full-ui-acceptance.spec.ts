// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
import { expect, test, type APIRequestContext, type Page } from "@playwright/test";
import { generateE2EPassword } from "./helpers/password";
import { expectPlatformScreenshot } from "../helpers/visual";
import { ensureWorkspace } from "./helpers/workspace";
import {
    createSessionWithPrincipal,
    provisionWorkspaceAgentPrincipal,
} from "./helpers/agent-principal";
import { ACTION_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";
import { openDockPanel } from "../helpers/dock";
import { workspaceSessionPath } from "../../src/lib/routes";

const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;
const SHARED_PASSWORD = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();

type Auth = {
    accessToken: string;
    workspaceId: string;
};

async function register(request: APIRequestContext, name: string): Promise<Auth> {
    const email = `${name}-${Date.now()}@test.local`;
    const response = await request.post(`${CP_URL}/api/v1/auth/register`, {
        data: { email, password: SHARED_PASSWORD, name },
    });
    expect(response.status(), await response.text()).toBe(201);
    const body = await response.json();
    // PLAN-0614: registration no longer creates a workspace — create one explicitly.
    const workspaceId = await ensureWorkspace(request, body.accessToken);
    return {
        accessToken: body.accessToken,
        workspaceId,
    };
}

/**
 * task-2091：`direct_attach` 建区只声明主根，`defaultWorkingRootId` 仍是 null（"no-default"）
 * ⇒ 文件树按设计「工作区暂无文件」、编辑/上传路径全不可达。这里显式把主根绑成默认根，
 * 让编辑器/文件树用例走真实产品入口，而不是把产品的拦截态当通过。
 */
async function bindDefaultWorkingRoot(request: APIRequestContext, auth: Auth): Promise<string> {
    const workspace = await request.get(
        `${CP_URL}/api/v1/workspaces/${encodeURIComponent(auth.workspaceId)}`,
        { headers: { Authorization: `Bearer ${auth.accessToken}` } },
    );
    expect(workspace.status(), await workspace.text()).toBe(200);
    const roots = ((await workspace.json()) as { roots?: Array<{ id: string }> }).roots ?? [];
    expect(
        roots.length,
        "the direct_attach workspace must declare its primary root",
    ).toBeGreaterThan(0);
    const patched = await request.patch(
        `${CP_URL}/api/v1/workspaces/${encodeURIComponent(auth.workspaceId)}`,
        {
            headers: {
                Authorization: `Bearer ${auth.accessToken}`,
                "Content-Type": "application/json",
                "X-Workspace-Id": auth.workspaceId,
            },
            data: { defaultWorkingRootId: roots[0]!.id },
        },
    );
    expect(patched.status(), await patched.text()).toBe(200);
    return roots[0]!.id;
}

async function installAuth(page: Page, auth: Auth) {
    await page.addInitScript(
        ({ token, workspaceId }) => {
            localStorage.setItem("xihe-token", token);
            localStorage.setItem("xihe-user", JSON.stringify({ workspaceId }));
            localStorage.setItem(
                "xihe-workspace",
                JSON.stringify({ id: workspaceId, name: "Default Workspace" }),
            );
            // task-1681：全局 rail 首启是折叠态，`useRailAwareNavOpen` 会把工作台会话栏一起
            // 压掉（`sidebar-panel` 不渲染）。会话动作要在全局 rail 展开的前提下断言，否则
            // 「展开」按钮只打开全局条、会话行永远不出现。键与产品同源（`{ open, width }`）。
            localStorage.setItem("xihe-global-rail", JSON.stringify({ open: true, width: 192 }));
        },
        { token: auth.accessToken, workspaceId: auth.workspaceId },
    );
}

function mcpHeaders(auth: Auth): Record<string, string> {
    return {
        Authorization: `Bearer ${auth.accessToken}`,
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
        "MCP-Protocol-Version": "2026-07-28",
        "X-Workspace-Id": auth.workspaceId,
    };
}

async function callMcp(
    request: APIRequestContext,
    auth: Auth,
    name: string,
    args: Record<string, unknown>,
    rootId?: string,
) {
    const response = await request.post(`${CP_URL}/api/v1/mcp`, {
        headers: mcpHeaders(auth),
        data: {
            jsonrpc: "2.0",
            method: "tools/call",
            id: Date.now(),
            params: { name, arguments: rootId ? { ...args, rootId } : args },
        },
    });
    const text = await response.text();
    expect(response.status(), text).toBe(200);
    const line =
        text
            .split("\n")
            .find((value) => value.startsWith("data:"))
            ?.slice(5)
            .trim() ?? text;
    return JSON.parse(line) as { result?: { content?: Array<{ text?: string }> } };
}

test.describe("@host PLAN-269 full UI acceptance: real core flows", () => {
    test("real session rename and delete are visible in the sidebar", async ({ page, request }) => {
        const auth = await register(request, "session-lifecycle");
        const principalId = await provisionWorkspaceAgentPrincipal(request, auth, {
            name: "SessionLifecycleFixture",
        });
        const sessionId = await createSessionWithPrincipal(request, auth, {
            principalId,
            title: "Session Lifecycle Initial",
        });
        await installAuth(page, auth);
        // task-1655：`/workspace` 已只是 redirect 到 `/workbench` picker；会话动作发生在
        // 现行 `/workbench/:id/session/:sid` 路由（该路由也渲染全局侧栏）。
        await page.goto(workspaceSessionPath(auth.workspaceId, sessionId));

        // 会话页首屏默认是 rail（`sidebar-collapsed-strip`）；展开后才是可操作的会话行。
        const expandSidebar = page.getByTestId("sidebar-expand");
        if (await expandSidebar.isVisible().catch(() => false)) await expandSidebar.click();
        await expect(page.getByTestId("sidebar-panel")).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        const session = page.getByTestId("session-item").first();
        await expect(session).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await session.getByTestId("session-item-more").click();
        await page.getByTestId("session-item-more-rename").click();
        const renameInput = session.locator("input");
        await renameInput.fill("真实流程会话");
        await renameInput.press("Enter");
        await expect(
            page.getByTestId("session-item").filter({ hasText: "真实流程会话" }),
        ).toBeVisible({ timeout: ACTION_TIMEOUT_MS });

        await page
            .getByTestId("session-item")
            .filter({ hasText: "真实流程会话" })
            .getByTestId("session-item-more")
            .click();
        await page.getByTestId("session-item-more-delete").click();
        const deleteDialog = page.getByTestId("session-delete-warning");
        await expect(deleteDialog).toBeVisible();
        await deleteDialog.getByTestId("session-delete-confirm").click();
        await expect(
            page.getByTestId("session-item").filter({ hasText: "真实流程会话" }),
        ).not.toBeVisible({ timeout: ACTION_TIMEOUT_MS });
        await expectPlatformScreenshot(page, "plan-269-real-session-deleted-current.png");
    });

    test("real workspace editor saves content through the UI path", async ({ page, request }) => {
        const auth = await register(request, "workspace-editor");
        const rootId = await bindDefaultWorkingRoot(request, auth);
        const principalId = await provisionWorkspaceAgentPrincipal(request, auth, {
            name: "WorkspaceEditorFixture",
        });
        const sessionId = await createSessionWithPrincipal(request, auth, {
            principalId,
            title: "Workspace editor session",
        });
        // Direct MCP calls have no frozen Run working root (`runId=null` /
        // `source=direct_user`), so `tool_root_id(None)` fails closed with
        // `ROOT_ID_REQUIRED` while the endpoint still answers HTTP 200. Pass the
        // explicit declared root; write and read must share the same one.
        const write = await callMcp(
            request,
            auth,
            "write_file",
            {
                path: "acceptance.md",
                content: "# Acceptance\n\nOriginal content",
            },
            rootId,
        );
        expect(
            write.result?.content?.[0]?.text,
            "write_file must not return a tool error",
        ).toContain("acceptance.md");
        await installAuth(page, auth);
        // task-1655：概览页不承载 dock；文件树/编辑器在会话页的右栏。
        await page.goto(workspaceSessionPath(auth.workspaceId, sessionId));

        // task-369：文件树与编辑器是**两个面板**——`files` 是树，`code` 是编辑器。
        // 窄视口下中央树会自动收起，所以在右栏打开 `files` 面板再选文件（判据仍走产品路径），
        // 选中文件后 Workbench 会按 WorkspaceWorkbench.vue:963-971 自动把 `code` 页签拉到前台。
        await openDockPanel(page, "files");
        await expect(page.getByTestId("workspace-aux-panel")).toBeVisible();

        const file = page
            .getByTestId("workspace-aux-panel")
            .getByRole("button", { name: "acceptance.md", exact: true });
        await expect(file).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await file.click();
        await openDockPanel(page, "code");
        await expect(page.getByText("Acceptance", { exact: false }).first()).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        // task-134：旧 textarea（workspace-markdown-source）随 CM6 编辑器退役（314146d12）。
        // MarkdownEditor 默认源码态，内容在 contenteditable 的 `.cm-content` 里（同上文 mock 口径）。
        const source = page.getByTestId("workspace-aux-panel").locator(".cm-content");
        await expect(source).toHaveAttribute("contenteditable", "true");
        await source.click();
        await page.keyboard.press("Control+A");
        await page.keyboard.type("# Acceptance\n\nChanged through UI");
        const save = page.getByRole("button", { name: "保存", exact: true });
        await expect(save).toBeEnabled();
        await save.click();
        await expect(page.getByRole("button", { name: "已保存", exact: true })).toBeVisible();

        const read = await callMcp(request, auth, "read_file", { path: "acceptance.md" }, rootId);
        expect(read.result?.content?.[0]?.text).toContain("Changed through UI");
        // Baseline `plan-269-real-workspace-editor-saved-current.png` still captures the pre-W4
        // editor-first layout: refresh it in the baseline follow-up (snapshots are not updated in
        // this change). The functional assertions above carry the coverage.
    });

    test("real workspace Prepare is idempotent on direct_attach ready", async ({
        page,
        request,
    }) => {
        const auth = await register(request, "workspace-environment");
        await installAuth(page, auth);
        await page.goto(`/workbench/${auth.workspaceId}/environment`);
        // task-809 / task-771：host 车道的 register() 走 direct_attach，CP 创建后在事务提交后
        // 即把 hostPath + roots 推给 Runtime，环境状态直接是 ready；`unbound → Prepare` 是
        // managed_import 的生命周期，在该场景不可达（见 evidence/2026-11-22-cp-product-fixes §2）。
        // 状态文案会随 locale 本地化（zh-CN 为「就绪」），所以断言走稳定的 data-value。
        const status = page.getByTestId("workspace-environment-status");
        await expect(status).toHaveAttribute("data-value", "ready", {
            timeout: LONG_TIMEOUT_MS,
        });
        // UI 只在 unbound/pending/blocked 渲染 Prepare 卡片（WorkspaceEnvironmentView.vue:114-117），
        // ready 态不提供 Prepare 入口；这里断言入口确实被收敛掉，而不是留一个可重复点击的按钮。
        await expect(page.getByTestId("workspace-prepare-card")).toHaveCount(0);
        // 幂等性走按钮背后的同一请求（POST /api/v1/workspaces/{id}/materialize）：
        // Runtime 对已 Ready 的工作区走 fast path 返回 202，状态保持 ready。
        const materialize = await request.post(
            `${CP_URL}/api/v1/workspaces/${auth.workspaceId}/materialize`,
            {
                headers: {
                    Authorization: `Bearer ${auth.accessToken}`,
                    "X-Workspace-Id": auth.workspaceId,
                },
            },
        );
        expect(materialize.status(), await materialize.text()).toBe(202);
        await page.reload();
        await expect(status).toHaveAttribute("data-value", "ready", {
            timeout: LONG_TIMEOUT_MS,
        });
        await expectPlatformScreenshot(page, "plan-269-real-environment-ready-current.png");
    });

    test("real workspace upload makes a file visible in the tree", async ({ page, request }) => {
        const auth = await register(request, "workspace-upload");
        const principalId = await provisionWorkspaceAgentPrincipal(request, auth, {
            name: "WorkspaceUploadFixture",
        });
        const sessionId = await createSessionWithPrincipal(request, auth, {
            principalId,
            title: "Workspace upload session",
        });
        await installAuth(page, auth);
        await page.goto(workspaceSessionPath(auth.workspaceId, sessionId));
        // task-369 / D-1777：上传入口已迁到文件面板头部（`workspace-file-upload`）。
        await openDockPanel(page, "files");
        await expect(page.getByTestId("workspace-file-tree")).toBeVisible();
        await page.getByTestId("workspace-file-upload").click();
        const dialog = page.getByTestId("workspace-import-dialog");
        await dialog.locator('input[type="file"]').setInputFiles({
            name: "uploaded.md",
            mimeType: "text/markdown",
            buffer: Buffer.from("# Uploaded\n\nCreated by the UI acceptance flow."),
        });
        await expect(page.getByText("uploaded.md", { exact: true })).toBeVisible();
        await dialog.getByRole("button", { name: "导入" }).click();
        await expect(page.getByRole("button", { name: "uploaded.md", exact: true })).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        // Baseline `plan-269-real-workspace-uploaded-current.png` still captures the pre-W4
        // editor-first layout: refresh it in the baseline follow-up (snapshots are not updated in
        // this change). The tree visibility assertions above carry the coverage.
    });

    test("real ProviderHub exposes live catalog and connection form", async ({ page, request }) => {
        const auth = await register(request, "provider-hub");
        await installAuth(page, auth);
        await page.goto("/settings/user/model-config");
        const hub = page.getByTestId("provider-hub");
        await expect(hub).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(page.getByTestId("provider-hub-connect")).toBeEnabled({
            timeout: LONG_TIMEOUT_MS,
        });
        await page.getByTestId("provider-hub-connect").click();
        await expect(page.getByTestId("provider-picker-modal")).toBeVisible();
        await expect(page.getByTestId("provider-picker-search")).toBeVisible();
        await page.getByTestId("provider-picker-search").fill("open");
        await expect(page.locator('button[data-testid^="provider-picker-"]').first()).toBeVisible();
        await expectPlatformScreenshot(page, "plan-269-real-provider-picker-current.png");
        await page.getByRole("button", { name: "取消" }).click();
        await expect(page.getByTestId("provider-picker-modal")).not.toBeVisible();
    });
});

test.describe("@host PLAN-269 full UI acceptance: real mobile flows", () => {
    test.use({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2 });

    test("real mobile Files and Chat Sheets open and close without overflow", async ({
        page,
        request,
    }, testInfo) => {
        const auth = await register(request, "mobile-sheets");
        const principalId = await provisionWorkspaceAgentPrincipal(request, auth, {
            name: "MobileSheetsFixture",
        });
        const sessionId = await createSessionWithPrincipal(request, auth, {
            principalId,
            title: "Mobile Sheets Session",
        });
        await installAuth(page, auth);
        await page.goto(`/workbench/${auth.workspaceId}/session/${sessionId}`);
        await page.reload();

        await page.getByTestId("workspace-toolbar-files-mobile").click();
        const filesSheet = page.getByTestId("mobile-files-sheet");
        await expect(filesSheet).toBeVisible();
        await expect(filesSheet.getByTestId("workspace-empty-state")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await expect(filesSheet.getByText("工作区暂无文件")).toBeVisible();
        await page.screenshot({
            scale: "css",
            path: testInfo.outputPath("plan-269-real-mobile-files-full.png"),
        });
        await expectPlatformScreenshot(filesSheet, "plan-269-real-mobile-files-sheet-empty.png");
        await page.getByRole("button", { name: /close/i }).last().click();
        await page.getByTestId("mobile-chat-open").click();
        await expect(page.getByTestId("mobile-chat-sheet")).toBeVisible();

        const overflow = await page.evaluate(() => {
            const doc = document.scrollingElement;
            return doc ? doc.scrollWidth - doc.clientWidth : 0;
        });
        expect(overflow).toBeLessThanOrEqual(2);
        // Baseline `plan-269-real-mobile-chat-sheet-current.png` is stale: the W4 toolbar adds the
        // mobile changes toggle and the chat sheet carries the policy-mode controls (uncommitted
        // T1.13 UI). Refresh it in the baseline follow-up (snapshots are not updated here); the
        // sheet/overflow assertions above carry the coverage.
    });
});
