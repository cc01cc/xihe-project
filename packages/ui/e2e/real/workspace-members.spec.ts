// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
import { generateE2EPassword } from "./helpers/password";
import { ensureWorkspace } from "./helpers/workspace";
import { expectPlatformScreenshot } from "../helpers/visual";

import { test, expect, type Page, type APIRequestContext } from "@playwright/test";
import { LONG_TIMEOUT_MS } from "../timeouts";

const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;
const SHARED_PASSWORD = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();

interface RegisteredUser {
    token: string;
    userId: string;
    username: string;
    email: string;
    workspaceId: string;
}

async function registerUser(
    request: APIRequestContext,
    label: string,
    username?: string,
): Promise<RegisteredUser> {
    const email = `${label}-${Date.now()}-${Math.floor(Math.random() * 10000)}@test.com`;
    const r = await request.post(`${CP_URL}/api/v1/auth/register`, {
        data: {
            email,
            password: SHARED_PASSWORD,
            name: label,
            ...(username ? { username } : {}),
        },
    });
    expect(r.status(), `register failed for ${label}: ${r.status()} ${await r.text()}`).toBe(201);
    const auth = (await r.json()) as {
        accessToken: string;
        workspaceId: string;
        user: { id: string; username?: string };
    };
    // PLAN-0614: registration no longer creates a workspace; create one explicitly.
    auth.workspaceId = await ensureWorkspace(request, auth.accessToken);
    // PLAN-0565 ruling #7: blank usernames derive from the email local part.
    const derived = auth.user.username ?? email.split("@")[0].replace(/[^a-z0-9]/g, "");
    return {
        token: auth.accessToken,
        userId: auth.user.id,
        username: derived,
        email,
        workspaceId: auth.workspaceId,
    };
}

function seedWorkspaceContext(page: Page, user: RegisteredUser, role: string): void {
    // Local-storage legacy shape + sessionStorage post-login shape (PLAN-0560);
    // role fields must live in sessionStorage (migrateLegacyWorkspace drops them).
    page.addInitScript(
        ({ token, ws, role: r }) => {
            localStorage.setItem("xihe-token", token);
            localStorage.setItem(
                "xihe-user",
                JSON.stringify({ id: "bootstrap", email: "bootstrap@test.com", name: "B" }),
            );
            localStorage.setItem(
                "xihe-workspace",
                JSON.stringify({ id: ws, name: "Default Workspace" }),
            );
            sessionStorage.setItem(
                "xihe-workspace",
                JSON.stringify({
                    id: ws,
                    name: "Default Workspace",
                    workspaceRole: r,
                    ownerId: "x",
                }),
            );
        },
        { token: user.token, ws: user.workspaceId, role },
    );
}

test.describe("@host PLAN-0565 workspace members", () => {
    let owner: RegisteredUser;
    let editorTarget: RegisteredUser;

    test.beforeAll(async ({ request }) => {
        // All accounts derive usernames from the email local part (ruling #7
        // default path) — the register response's user view does not carry the
        // username field, so explicit usernames would not be assertable here.
        // task-827: only the UI journey shares these two accounts. The matrix
        // test below registers its own set so the cases cannot leak state into
        // each other (a UI journey that failed before removing the editor used
        // to turn the matrix add into a 409 MEMBER_ALREADY_EXISTS).
        owner = await registerUser(request, "member-owner");
        editorTarget = await registerUser(request, "member-editor");
    });

    test("owner manages members through the settings UI over the real chain", async ({ page }) => {
        const consoleErrors: string[] = [];
        page.on("console", (msg) => {
            if (msg.type() === "error") consoleErrors.push(msg.text());
        });
        seedWorkspaceContext(page, owner, "OWNER");
        // task-236（M4-3）：成员是一级页了 —— 直达 /members（旧 ?tab=members 深链重定向到此）。
        await page.goto(`/workbench/${owner.workspaceId}/members`, {
            waitUntil: "load",
        });

        await expect(page.getByTestId("workspace-members-page")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await expect(page.getByTestId("ws-members-row").first()).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await expect(page.getByTestId("ws-members-row")).toHaveCount(1);
        // task-1561：`ws-members-panel` 现在只是加人表单区域；成员名在合并后的成员表里。
        await expect(page.getByTestId("workspace-members-list")).toContainText(owner.username);

        // No horizontal collapse at mobile width (DEV-011 responsive rule).
        await page.setViewportSize({ width: 390, height: 844 });
        const overflow = await page.evaluate(() => {
            const doc = document.documentElement;
            return doc.scrollWidth > doc.clientWidth + 1;
        });
        expect(overflow).toBe(false);
        await page.setViewportSize({ width: 1920, height: 1080 });

        // Add the editor target by username (ruling #7) — real POST + reload.
        await page.getByTestId("ws-members-add-input").fill(editorTarget.username);
        // 就绪等待（BL-344 残留；证据 `.local/evidence/bl344-members-residual.md` §2）：
        // 桌面/移动视口切换后成员面板容器会被**替换一次**——旧容器里的输入随之清空、按钮回到 disabled。
        // 2026-11-06 捕获实证：fill 之后按钮 6 s 不可点、`inputValue` 被清空，而 MutationObserver 在
        // 被替换的容器内记录到**零 childList** 变更 ⇒ 是**容器节点被换掉**，不是原地重渲染。
        // 这属于"还没就绪"：等 `toBeEnabled()` 是标准 readiness 纪律（无重试循环、无 waitForTimeout、
        // 不吞断言）。
        const addButton = page.getByTestId("ws-members-add-btn");
        await expect(addButton).toBeEnabled({ timeout: LONG_TIMEOUT_MS });
        await addButton.click();
        await expect(page.getByTestId("ws-members-row")).toHaveCount(2, {
            timeout: LONG_TIMEOUT_MS,
        });
        await expect(page.getByTestId("workspace-members-list")).toContainText(
            editorTarget.username,
        );

        // Ruling #6 copy over the real 404 USER_NOT_FOUND.
        await page.getByTestId("ws-members-add-input").fill(`ghost${Date.now()}`);
        await page.getByTestId("ws-members-add-btn").click();
        await expect(page.getByTestId("ws-members-panel")).toContainText(
            "该用户不存在，请对方先注册",
        );

        // task-769：OWNER 行按设计**不再渲染**角色 Select（WorkspaceMembersPanel.vue:330-338，
        // 锁定行只保留角色 chip），旧断言「disabled select」对象已不存在。改为钉「OWNER 行保留且无角色选择器」。
        const ownerRow = page.getByTestId("ws-members-row").filter({ hasText: owner.username });
        await expect(ownerRow).toBeVisible();
        await expect(ownerRow.locator('[data-testid^="ws-members-role-"]')).toHaveCount(0);

        await page.screenshot({
            scale: "css",
            path: "test-results/members-owner-list.png",
            fullPage: true,
        });
        await expectPlatformScreenshot(page, "plan-0565-members-owner.png");

        // Member removal through the confirm dialog (real DELETE + reload).
        const editorRow = page
            .getByTestId("ws-members-row")
            .filter({ hasText: editorTarget.username });
        await editorRow.locator('[data-testid^="ws-members-remove-"]').click();
        await expect(page.getByTestId("ws-members-remove-confirm")).toBeVisible();
        await page.getByTestId("ws-members-remove-btn").click();
        await expect(page.getByTestId("ws-members-row")).toHaveCount(1, {
            timeout: LONG_TIMEOUT_MS,
        });

        // Browser consumer evidence: no JS errors across the whole journey.
        // "Failed to load resource" entries are the browser's automatic logs
        // for deliberately provoked 4xx responses (ruling-6 probe), not defects.
        const jsErrors = consoleErrors.filter((m) => !m.includes("Failed to load resource"));
        expect(jsErrors, `console errors: ${jsErrors.join(" || ")}`).toEqual([]);
    });

    test("member matrix holds on the real API chain", async ({ request }) => {
        // task-827: fresh accounts per test (and per retry) — this case must not
        // depend on the UI journey above having cleaned up after itself, or on a
        // previous run leaving the editor behind. A leftover member is exactly
        // what produced `409 MEMBER_ALREADY_EXISTS` at the add below.
        const matrixOwner = await registerUser(request, "matrix-owner");
        const matrixEditor = await registerUser(request, "matrix-editor");
        const matrixOutsider = await registerUser(request, "matrix-outsider");

        // Owner adds matrixEditor (EDITOR) and keeps matrixOutsider out.
        const add = await request.post(
            `${CP_URL}/api/v1/workspaces/${matrixOwner.workspaceId}/members`,
            {
                headers: {
                    Authorization: `Bearer ${matrixOwner.token}`,
                    "Content-Type": "application/json",
                    "X-Workspace-Id": matrixOwner.workspaceId,
                },
                data: { username: matrixEditor.username, role: "EDITOR" },
            },
        );
        expect(add.status(), `add failed: ${add.status()} ${await add.text()}`).toBe(201);
        const added = (await add.json()) as { userId: string; username: string };
        expect(added.username).toBe(matrixEditor.username);

        // Explicit reverse case with a stated precondition: matrixEditor is a
        // member right now (the 201 above), so a genuine duplicate must 409.
        // This keeps "duplicate is rejected" covered instead of hiding it behind
        // the isolation fix.
        const duplicate = await request.post(
            `${CP_URL}/api/v1/workspaces/${matrixOwner.workspaceId}/members`,
            {
                headers: {
                    Authorization: `Bearer ${matrixOwner.token}`,
                    "Content-Type": "application/json",
                    "X-Workspace-Id": matrixOwner.workspaceId,
                },
                data: { username: matrixEditor.username, role: "EDITOR" },
            },
        );
        expect(duplicate.status()).toBe(409);
        expect(((await duplicate.json()) as { code: string }).code).toBe("MEMBER_ALREADY_EXISTS");

        // EDITOR: list visible, write forbidden (ruling #2).
        const list = await request.get(
            `${CP_URL}/api/v1/workspaces/${matrixOwner.workspaceId}/members`,
            {
                headers: {
                    Authorization: `Bearer ${matrixEditor.token}`,
                    "X-Workspace-Id": matrixOwner.workspaceId,
                },
            },
        );
        expect(list.status()).toBe(200);
        const editorAdd = await request.post(
            `${CP_URL}/api/v1/workspaces/${matrixOwner.workspaceId}/members`,
            {
                headers: {
                    Authorization: `Bearer ${matrixEditor.token}`,
                    "Content-Type": "application/json",
                    "X-Workspace-Id": matrixOwner.workspaceId,
                },
                data: { username: matrixOutsider.username, role: "VIEWER" },
            },
        );
        expect(editorAdd.status()).toBe(403);
        const editorProblem = (await editorAdd.json()) as { code: string };
        expect(editorProblem.code).toBe("WORKSPACE_FORBIDDEN");

        // Outsider (non-member): hidden on both header and headerless paths.
        const outsiderHeader = await request.get(
            `${CP_URL}/api/v1/workspaces/${matrixOwner.workspaceId}/members`,
            {
                headers: {
                    Authorization: `Bearer ${matrixOutsider.token}`,
                    "X-Workspace-Id": matrixOwner.workspaceId,
                },
            },
        );
        expect(outsiderHeader.status()).toBe(403);
        const outsiderHeaderless = await request.get(
            `${CP_URL}/api/v1/workspaces/${matrixOwner.workspaceId}/members`,
            { headers: { Authorization: `Bearer ${matrixOutsider.token}` } },
        );
        expect(outsiderHeaderless.status()).toBe(403);

        // Owner removes the editor again; the unique owner stays protected.
        const remove = await request.delete(
            `${CP_URL}/api/v1/workspaces/${matrixOwner.workspaceId}/members/${added.userId}`,
            {
                headers: {
                    Authorization: `Bearer ${matrixOwner.token}`,
                    "X-Workspace-Id": matrixOwner.workspaceId,
                },
            },
        );
        expect(remove.status()).toBe(204);
        const selfRemove = await request.delete(
            `${CP_URL}/api/v1/workspaces/${matrixOwner.workspaceId}/members/${matrixOwner.userId}`,
            {
                headers: {
                    Authorization: `Bearer ${matrixOwner.token}`,
                    "X-Workspace-Id": matrixOwner.workspaceId,
                },
            },
        );
        expect(selfRemove.status()).toBe(409);
        const selfProblem = (await selfRemove.json()) as { code: string };
        expect(selfProblem.code).toBe("LAST_OWNER");
    });
});
