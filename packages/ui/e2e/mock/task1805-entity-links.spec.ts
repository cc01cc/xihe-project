import type { Page } from "@playwright/test";

import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { setupMockParticipants } from "./helpers/session-matrix";
import { EXPECT_TIMEOUT_MS } from "../timeouts";

const WORKSPACE = "11111111-1111-4111-8111-111111111111";
const PARENT = "22222222-2222-4222-8222-222222222222";
const CHILD = "33333333-3333-4333-8333-333333333333";
const RUN_ID = "44444444-4444-4444-8444-444444444444";

async function stubRunAnchorSessions(page: Page): Promise<void> {
    const now = "2026-12-03T10:00:00.000Z";
    await page.route(/\/api\/v1\/sessions(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") {
            await route.fallback();
            return;
        }
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                sessions: [
                    {
                        id: PARENT,
                        title: "父会话",
                        createdAt: now,
                        updatedAt: now,
                        workspaceId: WORKSPACE,
                        kind: null,
                        spawnedFromSessionId: null,
                        spawnedAt: null,
                        agentPrincipalId: "00000000-0000-4000-8000-0000000000a1",
                        archived: false,
                    },
                    {
                        id: CHILD,
                        title: "子任务",
                        createdAt: now,
                        updatedAt: now,
                        workspaceId: WORKSPACE,
                        kind: "SPAWN",
                        spawnedFromSessionId: PARENT,
                        spawnedAt: "2026-12-03T10:01:00.000Z",
                        agentPrincipalId: "00000000-0000-4000-8000-0000000000a1",
                        archived: false,
                    },
                ],
            }),
        });
    });
}

async function stubRunAnchorProjection(page: Page): Promise<void> {
    await page.route(`**/api/v1/sessions/${PARENT}/derived-state`, async (route) => {
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                sessionId: PARENT,
                activeChildren: [
                    {
                        childSessionId: CHILD,
                        runId: RUN_ID,
                        name: "子任务",
                        status: "running",
                    },
                ],
                terminalNotices: [],
            }),
        });
    });
}

async function stubDelegationUsage(page: Page): Promise<void> {
    await page.route("**/api/v1/sessions/*/delegation-usage", async (route) => {
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                rootSessionId: PARENT,
                usedSessions: 1,
                maxCount: 5,
                currentDepth: 0,
                maxDepth: 3,
                principalId: null,
                principalName: "Agent Alpha",
                policySource: "subject",
                disabled: false,
            }),
        });
    });
}

async function openParent(page: Page, query: string): Promise<void> {
    await page.goto(`/workbench/${WORKSPACE}/session/${PARENT}?${query}`);
    await expect(page.getByTestId("chat-input")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
}

test.beforeEach(async ({ page }) => {
    await setupMockAuth(page);
    await setupMockSessions(page, {
        sessions: [
            { id: PARENT, title: "父会话" },
            { id: CHILD, title: "子任务" },
        ],
        messages: {
            [PARENT]: [
                {
                    id: "parent-user-message",
                    sessionId: PARENT,
                    role: "USER",
                    content: "记录这个子任务",
                    createdAt: "2026-12-03T10:00:00.000Z",
                },
            ],
        },
    });
    await stubRunAnchorSessions(page);
    await stubRunAnchorProjection(page);
    await stubDelegationUsage(page);
    await setupMockParticipants(page, PARENT, { participants: [] });
});

test("session focus lands on the persistent session row and expires", async ({ page }) => {
    await openParent(page, `focus=session:${PARENT}`);
    const item = page
        .locator(`[data-session-id="${PARENT}"] > [data-testid="session-item"]`)
        .first();

    await expect(item).toHaveAttribute("data-route-focus-highlight", "true", {
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(item).toBeFocused();
    await expect
        .poll(() => item.getAttribute("data-route-focus-highlight"), {
            timeout: EXPECT_TIMEOUT_MS,
        })
        .toBeNull();
});

test("run deep link focuses a real copyable anchor and navigates without a page reload", async ({
    page,
}) => {
    await openParent(page, `focus=run:${RUN_ID}`);
    const anchor = page.getByTestId("run-anchor-open");
    const expectedHref = `/workbench/${WORKSPACE}/session/${CHILD}?focus=run:${RUN_ID}`;

    await expect(anchor).toHaveAttribute("href", expectedHref, {
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(page.getByTestId("run-anchor")).toHaveAttribute("data-focused", "true");
    await expect
        .poll(() => page.getByTestId("run-anchor").getAttribute("data-focused"), {
            timeout: EXPECT_TIMEOUT_MS,
        })
        .toBeNull();

    await page.evaluate(() => {
        (window as Window & { __xhSpaSentinel?: string }).__xhSpaSentinel = "kept";
    });
    await anchor.click();
    await expect(page).toHaveURL(new RegExp(`/session/${CHILD}\\?focus=run:${RUN_ID}$`), {
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect
        .poll(
            () =>
                page.evaluate(
                    () => (window as Window & { __xhSpaSentinel?: string }).__xhSpaSentinel ?? null,
                ),
            { timeout: EXPECT_TIMEOUT_MS },
        )
        .toBe("kept");
});
