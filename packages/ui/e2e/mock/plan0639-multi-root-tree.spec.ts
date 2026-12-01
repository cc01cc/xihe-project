// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
import type { Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { LONG_TIMEOUT_MS } from "../timeouts";
import { openDockPanel } from "../helpers/dock";

/**
 * PLAN-0639 M2 (design §5 candidate ①): the file tree renders one group per declared
 * root of a multi-root workspace. Group header = alias; selecting a root group
 * expands it and reveals its files. Single-root workspaces keep the flat rendering.
 *
 * The trees are seeded through the mock-only localStorage hooks
 * (`xihe-mock-filetree` / `xihe-mock-filetree-roots`) — no live CP+MCP chain, per the
 * mock profile's contract (host E2E covers the real chain).
 */

const ALPHA_FILE = "alpha-root-a.md",
    BETA_FILE = "beta-root-b.md",
    PRIMARY_ROOT_ID = "11111111-1111-4111-8111-111111111111",
    SECONDARY_ROOT_ID = "00000000-0000-4000-8000-0000000000b2",
    SECONDARY_ROOT_ALIAS = "beta";

function seedRootTrees(page: Page) {
    return page.addInitScript(
        ({ alpha, beta, secondaryRootId }) => {
            localStorage.setItem(
                "xihe-mock-filetree",
                JSON.stringify([{ name: alpha, path: alpha, type: "file", size: 5 }]),
            );
            localStorage.setItem(
                "xihe-mock-filetree-roots",
                JSON.stringify({
                    [secondaryRootId]: [{ name: beta, path: beta, type: "file", size: 5 }],
                }),
            );
        },
        { alpha: ALPHA_FILE, beta: BETA_FILE, secondaryRootId: SECONDARY_ROOT_ID },
    );
}

/**
 * task-59：多根数据必须**从 wire 来**。
 *
 * 之前 roots 是经 `setupMockAuth` 的 `workspace` 选项写进 localStorage / sessionStorage 的，
 * store 在首帧之前就已经有多根 ⇒ 把 `normalizeWorkspaceRoots` 整行注释掉，这三条用例照样绿。
 * 现在 seed 不带 roots（`rootsFromWire`），roots 由本 spec 自己 stub 的响应提供，
 * 必须经过 `normalizeWorkspace` —— 注释掉映射就会红。
 *
 * 注册顺序是关键：`setupMockAuth` **之后**注册 ⇒ Playwright 后注册优先，盖过夹具的兜底。
 */
function stubWorkspaceFromWire(
    page: Page,
    workspace: { hostPath: string | null; roots: unknown[] },
) {
    // 注意：`page.route` 的正则是**对完整 URL** 匹配的，不能加 `^` 锚点。
    return page.route(/\/api\/v1\/workspaces\/[^/?]+$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                workspace: { id: PRIMARY_ROOT_ID, name: "Mock Workspace", ...workspace },
            }),
        });
    });
}

test.describe("PLAN-0639 M2 multi-root file tree groups (mock)", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockSessions(page, {
            sessions: [{ id: "session-1", title: "Session 1" }],
            messages: { "session-1": [] },
        });
    });

    test("single-root workspace renders flat, without group headers", async ({ page }) => {
        await setupMockAuth(page);
        await seedRootTrees(page);
        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-1");
        await openDockPanel(page, "files");

        await expect(page.getByRole("button", { name: ALPHA_FILE, exact: true })).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        // No grouping chrome for the legacy single-root shape…
        await expect(page.getByTestId("workspace-tree-root-header")).toHaveCount(0);
        await expect(page.getByTestId("workspace-tree-grouped")).toHaveCount(0);
        // …and the seeded secondary tree stays unreachable (nothing selects it).
        await expect(page.getByRole("button", { name: BETA_FILE, exact: true })).toHaveCount(0);
    });

    test("multi-root: group headers render; a root's files appear only after selection", async ({
        page,
    }) => {
        await setupMockAuth(page, {
            rootsFromWire: true,
            workspace: { hostPath: "H:/mock/alpha" },
        });
        await stubWorkspaceFromWire(page, {
            hostPath: "H:/mock/alpha",
            roots: [
                { id: PRIMARY_ROOT_ID, alias: "alpha", position: 0 },
                { id: SECONDARY_ROOT_ID, alias: SECONDARY_ROOT_ALIAS, position: 1 },
            ],
        });
        await seedRootTrees(page);
        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-1");
        await openDockPanel(page, "files");

        const headers = page.getByTestId("workspace-tree-root-header");
        await expect(headers).toHaveCount(2);
        await expect(headers.nth(0)).toContainText("alpha");
        await expect(headers.nth(1)).toContainText(SECONDARY_ROOT_ALIAS);

        // The primary root group auto-expands (its tree loads with the panel head),
        // so the primary file is visible without any selection…
        await expect(page.getByRole("button", { name: ALPHA_FILE, exact: true })).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        // …while the unselected secondary root keeps its files hidden.
        await expect(headers.nth(1)).toHaveAttribute("aria-expanded", "false");
        await expect(page.getByRole("button", { name: BETA_FILE, exact: true })).toHaveCount(0);

        // Selection expands the group and lazily reveals its files.
        await headers.nth(1).click();
        await expect(headers.nth(1)).toHaveAttribute("aria-expanded", "true");
        await expect(page.getByRole("button", { name: BETA_FILE, exact: true })).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });

        // Collapsing the group hides them again.
        await headers.nth(1).click();
        await expect(headers.nth(1)).toHaveAttribute("aria-expanded", "false");
        await expect(page.getByRole("button", { name: BETA_FILE, exact: true })).toHaveCount(0);
    });

    test("multi-root: alias-less secondary root falls back to the ordinal label", async ({
        page,
    }) => {
        await setupMockAuth(page, { rootsFromWire: true });
        await stubWorkspaceFromWire(page, {
            hostPath: null,
            roots: [
                { id: PRIMARY_ROOT_ID, alias: null, position: 0 },
                { id: SECONDARY_ROOT_ID, alias: null, position: 1 },
            ],
        });
        await seedRootTrees(page);
        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-1");
        await openDockPanel(page, "files");

        const headers = page.getByTestId("workspace-tree-root-header");
        await expect(headers).toHaveCount(2);
        // Primary alias-less root falls back to the hostPath last segment — the mock
        // fixture has no hostPath, so both headers fall back to the ordinal label.
        await expect(headers.nth(0)).toContainText("1");
        await expect(headers.nth(1)).toContainText("2");
    });
});
