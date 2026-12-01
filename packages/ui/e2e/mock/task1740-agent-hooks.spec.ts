import type { Page } from "@playwright/test";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS } from "../timeouts";
import { setupMockAuth } from "./helpers/auth";
import { expect, test } from "./helpers/mock-test";

/**
 * task-1740：智能体详情的 hooks 主路径只呈现平台固定组合
 * 「审批请求 → 生成建议」。notify_human 属于另一条 automation 通道，
 * 当前 hooks 文档不能写入它；未知 kind/on 只能回退为未知文案。
 */
const UNIT_ID = "ou-hooks";
const PRINCIPAL_ID = "agent-hooks";

type HooksDocument = {
    advisors: Array<{ kind: string; on: string[] }>;
} | null;

function seedAgent(hooks: HooksDocument): Record<string, unknown> {
    return {
        principalId: PRINCIPAL_ID,
        name: "Hook 助手",
        description: null,
        origin: "USER",
        templateId: null,
        templateName: null,
        defaultModelProvider: null,
        defaultModelName: null,
        allowedModels: null,
        createdAt: "2026-12-02T00:00:00.000Z",
        disabled: false,
        hooks,
        contextPolicy: null,
        delegationPolicy: null,
        systemPrompt: null,
    };
}

async function stubMemberDetail(page: Page, hooks: HooksDocument): Promise<void> {
    await page.route(/\/api\/v1\/org-units(\?.*)?$/, (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                nodes: [
                    {
                        id: UNIT_ID,
                        name: "研发部",
                        parentId: null,
                        depth: 0,
                        hasChildren: false,
                    },
                ],
            }),
        }),
    );
    await page.route(/\/api\/v1\/org-units\/[^/]+\/members(\?.*)?$/, (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                members: [
                    {
                        memberKind: "agent_principal",
                        memberId: PRINCIPAL_ID,
                        orgUnitId: UNIT_ID,
                        displayName: "Hook 助手",
                        origin: "USER",
                    },
                ],
            }),
        }),
    );
    await page.route("**/api/v1/bindings*", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ scopeType: "instance", scopeId: null, bindings: [] }),
        }),
    );
    await page.route(/\/api\/v1\/presets(\?.*)?$/, (route) =>
        route.fulfill({ status: 200, contentType: "application/json", body: "[]" }),
    );
    await page.route(new RegExp(`/api/v1/agent-principals/${PRINCIPAL_ID}$`), (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(seedAgent(hooks)),
        }),
    );
    await page.route(
        new RegExp(`/api/v1/agent-principals/${PRINCIPAL_ID}/(skills|presets)(\\?.*)?$`),
        (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify(
                    route.request().url().includes("/skills") ? { items: [] } : { bindings: [] },
                ),
            }),
    );
}

async function openAgentDetail(page: Page, hooks: HooksDocument): Promise<void> {
    await setupMockAuth(page);
    await stubMemberDetail(page, hooks);
    await page.goto("/members");
    await page.getByTestId(`org-member-open-${PRINCIPAL_ID}`).click({ timeout: ACTION_TIMEOUT_MS });
    await expect(page.getByTestId("org-member-detail-instance-agent")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    await page
        .getByTestId("org-member-detail-instance-agent-detail")
        .click({ timeout: ACTION_TIMEOUT_MS });
    await expect(page.getByTestId("agent-principal-detail-drawer")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(page.getByTestId("apd-hooks")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
}

test.describe("task-1740 fixed hook pair", () => {
    test("shows the fixed event/action preview and keeps notify_human read-only", async ({
        page,
    }) => {
        await openAgentDetail(page, null);

        const preview = page.getByTestId("apd-hooks-fixed-preview");
        await expect(preview).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(preview).toContainText(/审批请求|approval request/i);
        await expect(preview).toContainText(/生成建议|Generate advice/i);

        const notify = page.getByTestId("apd-hooks-notify-unavailable");
        await expect(notify).toContainText(/通知人类|Notify a person/i);
        await expect(notify).toContainText(/暂不可添加|not expose this action/i);
        await expect(page.getByRole("button", { name: /通知人类|Notify a person/i })).toHaveCount(
            0,
        );
        await expect(
            page.getByTestId("apd-hooks").locator('[role="combobox"], select'),
        ).toHaveCount(0);
        await expect(page.getByTestId("apd-hooks-kind")).toHaveCount(0);
    });

    test("falls back unknown kind/on without inventing a capability", async ({ page }) => {
        await openAgentDetail(page, {
            advisors: [{ kind: "future-guard", on: ["future.event"] }],
        });

        const sentence = page.getByTestId("apd-hooks-sentence-0");
        await expect(sentence).toContainText(/未知事件|unknown event/i);
        await expect(sentence).toContainText(/未知动作|Unknown action/i);
        await expect(sentence).not.toContainText("future-guard");
        await expect(sentence).not.toContainText("future.event");

        await page.getByTestId("apd-hooks-advanced-toggle-0").click({
            timeout: ACTION_TIMEOUT_MS,
        });
        const raw = page.getByTestId("apd-hooks-raw-0");
        await expect(raw).toContainText("future-guard");
        await expect(raw).toContainText("future.event");
        await expect(
            page.getByTestId("apd-hooks").locator('[role="combobox"], select'),
        ).toHaveCount(0);
    });
});
