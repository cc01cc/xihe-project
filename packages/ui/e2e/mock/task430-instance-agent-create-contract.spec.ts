import type { Page } from "@playwright/test";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS } from "../timeouts";
import { setupMockAuth } from "./helpers/auth";
import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";

/**
 * task-430：智能体创建面照契约收紧。
 *
 * <p>当前入口是组织成员表的表内创建行。名称文法与 CP 同为字母 / 汉字 / 数字，
 * 不得以数字开头；创建请求不携带已退役的 description，也不携带模型白名单。</p>
 */

const UNIT_ID = "ou-root";

function json(body: unknown, status = 200) {
    return { status, contentType: "application/json", body: JSON.stringify(body) };
}

let members: Array<Record<string, unknown>> = [];

async function stubMemberIA(
    page: Page,
    onCreate?: (body: Record<string, unknown>) => { status: number; body: unknown },
): Promise<void> {
    await page.route(/\/api\/v1\/org-units(\?.*)?$/, (route) =>
        route.fulfill(
            json({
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
        ),
    );
    await page.route(/\/api\/v1\/org-units\/[^/]+\/members(\?.*)?$/, (route) =>
        route.fulfill(json({ members })),
    );
    await page.route(/\/api\/v1\/org-units\/[^/]+\/members\/[^/]+(\?.*)?$/, async (route) => {
        if (route.request().method() !== "PUT") return route.fallback();
        const memberId = new URL(route.request().url()).pathname.split("/").pop();
        members = [
            {
                memberKind: "agent_principal",
                memberId,
                orgUnitId: UNIT_ID,
                displayName: "评审助手",
                origin: "USER",
            },
        ];
        return route.fulfill(
            json({
                memberId,
                fromOrgUnitId: null,
                toOrgUnitId: UNIT_ID,
                affectedWorkspaceIds: [],
                auditEvent: "org_membership_moved",
            }),
        );
    });
    await page.route("**/api/v1/bindings*", (route) =>
        route.fulfill(json({ scopeType: "instance", scopeId: null, bindings: [] })),
    );
    await page.route(/\/api\/v1\/presets(\?.*)?$/, (route) => route.fulfill(json([])));
    await page.route(/\/api\/v1\/agent-templates(\?.*)?$/, (route) =>
        route.fulfill(json({ templates: [] })),
    );
    await page.route(/\/api\/v1\/agent-principals(\?.*)?$/, async (route) => {
        const method = route.request().method();
        if (method !== "POST") {
            return route.fulfill(json({ principals: [] }));
        }
        const body = route.request().postDataJSON() as Record<string, unknown>;
        if (onCreate) {
            const answer = onCreate(body);
            return route.fulfill(json(answer.body, answer.status));
        }
        return route.fulfill(
            json(
                {
                    principalId: "agent-1",
                    name: body.name,
                    origin: "USER",
                    templateId: null,
                    templateName: null,
                    defaultModelProvider: null,
                    defaultModelName: null,
                    allowedModels: null,
                    createdAt: "2026-12-02T00:00:00Z",
                    disabled: false,
                },
                201,
            ),
        );
    });
}

async function openCreateAgent(page: Page): Promise<void> {
    await page.goto("/members");
    await expect(page.getByTestId("org-member-add-new")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    await page.getByTestId("org-member-add-new").click();
    await page.getByTestId("org-member-create-kind-agent").click({
        timeout: ACTION_TIMEOUT_MS,
    });
    await expect(page.getByTestId("org-member-create-agent-name")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
}

function captureCreate(page: Page) {
    return page.waitForRequest(
        (request) =>
            request.method() === "POST" &&
            new URL(request.url()).pathname === "/api/v1/agent-principals",
        { timeout: EXPECT_TIMEOUT_MS },
    );
}

test.describe("instance agent create contract (task-430)", () => {
    test.beforeEach(async ({ page }) => {
        members = [];
        await setupMockAuth(page);
        await stubMemberIA(page);
    });

    test("description is retired; a valid name sends only name", async ({ page }) => {
        await openCreateAgent(page);
        await expect(page.getByTestId("org-member-create-agent-description")).toHaveCount(0);
        await page.getByTestId("org-member-create-agent-name").fill("评审助手");
        const posted = captureCreate(page);
        await page.getByTestId("org-member-create-submit").click({
            timeout: ACTION_TIMEOUT_MS,
        });
        expect(Object.keys((await posted).postDataJSON() as Record<string, unknown>)).toEqual([
            "name",
        ]);
        await expect(page.getByTestId("org-member-create-row")).toHaveCount(0, {
            timeout: EXPECT_TIMEOUT_MS,
        });
    });

    test("invalid name disables submit and turns the shared format hint destructive", async ({
        page,
    }) => {
        await openCreateAgent(page);
        const hint = page.getByTestId("org-member-create-agent-name-hint");
        const submit = page.getByTestId("org-member-create-submit");
        await expect(hint).toBeVisible();
        await expect(hint).toHaveClass(/text-muted-foreground/);
        await expect(submit).toBeDisabled();

        for (const bad of ["task-402-probe", "评审 助手", "1号助手"]) {
            await page.getByTestId("org-member-create-agent-name").fill(bad);
            await expect(submit).toBeDisabled();
            await expect(hint).toHaveClass(/text-destructive/);
            await expect(hint).toContainText("名称格式不正确");
        }

        await page.getByTestId("org-member-create-agent-name").fill("评审助手2");
        await expect(submit).toBeEnabled();
        await expect(hint).toHaveClass(/text-muted-foreground/);
    });

    test("empty name is required, not mislabeled as a format error", async ({ page }) => {
        await openCreateAgent(page);
        await expect(page.getByTestId("org-member-create-submit")).toBeDisabled();
        await expect(page.getByTestId("org-member-create-agent-name-hint")).toHaveClass(
            /text-muted-foreground/,
        );
    });

    test.describe("server-side name rejection", () => {
        test.use({
            mockAllow: [...DEFAULT_MOCK_ALLOW, String.raw`400.*agent-principals`],
        });

        test("INVALID_NAME_FORMAT is localized, keeps the row open, and hides English detail", async ({
            page,
        }) => {
            await stubMemberIA(page, () => ({
                status: 400,
                body: { code: "INVALID_NAME_FORMAT", detail: "name format rejected by server" },
            }));
            await openCreateAgent(page);
            await page.getByTestId("org-member-create-agent-name").fill("评审助手");
            await page.getByTestId("org-member-create-submit").click({
                timeout: ACTION_TIMEOUT_MS,
            });
            const error = page.getByTestId("org-member-create-problem");
            await expect(error).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
            await expect(error).toContainText("名称格式不正确");
            await expect(error).not.toContainText("name format rejected by server");
            await expect(page.getByTestId("org-member-create-row")).toBeVisible();
        });
    });

    test.describe("mobile viewport", () => {
        test.use({ viewport: { width: 390, height: 844 } });

        test("format validation and submission hold on mobile", async ({ page }) => {
            await openCreateAgent(page);
            await page.getByTestId("org-member-create-agent-name").fill("bad-name");
            await expect(page.getByTestId("org-member-create-submit")).toBeDisabled();
            await expect(page.getByTestId("org-member-create-agent-name-hint")).toHaveClass(
                /text-destructive/,
            );
            await page.getByTestId("org-member-create-agent-name").fill("移动端助手");
            const posted = captureCreate(page);
            await page.getByTestId("org-member-create-submit").click({
                timeout: ACTION_TIMEOUT_MS,
            });
            expect(Object.keys((await posted).postDataJSON() as Record<string, unknown>)).toEqual([
                "name",
            ]);
        });
    });
});
