import type { Page } from "@playwright/test";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS } from "../timeouts";
import { setupMockAuth } from "./helpers/auth";
import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";

/**
 * task-402 / D-1243 G2：智能体技能绑定。
 *
 * <p>入口已从独立实例智能体页迁到统一 `/members`：成员行 → 详情 → 智能体能力区 →
 * 技能绑定。接口仍是主体级 `/agent-principals/{id}/skills`，实例档不带 workspaceId。</p>
 */

const UNIT_ID = "ou-root";
const PRINCIPAL_ID = "agent-seed";
const INSTANCE_BOUND = "skill-instance-commit-msg";
const INSTANCE_FREE = "skill-instance-ui-review";
const WORKSPACE_PRIVATE = "skill-ws-repo-conventions";

function json(body: unknown, status = 200) {
    return { status, contentType: "application/json", body: JSON.stringify(body) };
}

const SEED_AGENT = {
    principalId: PRINCIPAL_ID,
    name: "存量助手",
    description: null,
    origin: "USER",
    templateId: null,
    templateName: null,
    defaultModelProvider: "anthropic",
    defaultModelName: "claude-sonnet-4-5",
    allowedModels: null,
    createdAt: "2026-11-14T00:00:00.000Z",
    disabled: false,
    hooks: null,
    contextPolicy: null,
    delegationPolicy: null,
    systemPrompt: null,
};

function bindingRow(overrides: Record<string, unknown> = {}) {
    return {
        bindingId: "binding-seed-instance",
        principalId: PRINCIPAL_ID,
        skillId: INSTANCE_BOUND,
        name: "commit-msg",
        description: null,
        sourceType: "instance",
        sourceName: "实例技能库",
        scopeType: "instance",
        scopeId: null,
        scopeName: null,
        tokenEstimate: 180,
        createdAt: "2026-11-13T09:00:00Z",
        ...overrides,
    };
}

const SEED_BINDINGS = [
    bindingRow(),
    bindingRow({
        bindingId: "binding-seed-workspace",
        skillId: WORKSPACE_PRIVATE,
        name: "repo-conventions",
        sourceType: "workspace",
        sourceName: "Ws 一号",
        scopeType: "workspace",
        scopeId: "ws-1",
        scopeName: "Ws 一号",
        tokenEstimate: 260,
    }),
];

async function stubMemberIA(page: Page): Promise<void> {
    await page.route(/\/api\/v1\/me\/permissions(?:\?.*)?$/, (route) =>
        route.fulfill(
            json({
                userId: "user-1",
                instanceCapabilities: ["isInstanceAdmin", "isInstanceSuper"],
                instancePermissions: [{ actionClass: "MANAGE_AGENT_PRINCIPALS", resource: "*" }],
                workspaces: [],
            }),
        ),
    );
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
        route.fulfill(
            json({
                members: [
                    {
                        memberKind: "agent_principal",
                        memberId: PRINCIPAL_ID,
                        orgUnitId: UNIT_ID,
                        displayName: SEED_AGENT.name,
                        origin: "USER",
                    },
                ],
            }),
        ),
    );
    await page.route("**/api/v1/bindings*", (route) =>
        route.fulfill(json({ scopeType: "instance", scopeId: null, bindings: [] })),
    );
    await page.route(/\/api\/v1\/presets(\?.*)?$/, (route) => route.fulfill(json([])));
    await page.route(/\/api\/v1\/agent-principals\/agent-seed(\?.*)?$/, (route) =>
        route.fulfill(json(SEED_AGENT)),
    );
    await page.route(/\/api\/v1\/skills(\?.*)?$/, (route) =>
        route.fulfill(
            json({
                items: [
                    {
                        skillId: INSTANCE_BOUND,
                        name: "commit-msg",
                        definitionScope: { type: "instance" },
                        description: "提交信息规范",
                        bodyTokensEst: 180,
                    },
                    {
                        skillId: INSTANCE_FREE,
                        name: "ui-review",
                        definitionScope: { type: "instance" },
                        description: "界面审阅",
                        bodyTokensEst: 240,
                    },
                    {
                        skillId: WORKSPACE_PRIVATE,
                        name: "repo-conventions",
                        definitionScope: { type: "workspace", workspaceId: "ws-1" },
                        description: "工作区私有",
                        bodyTokensEst: 260,
                    },
                ],
            }),
        ),
    );
}

async function stubBindingFace(
    page: Page,
    seed: Array<Record<string, unknown>> = SEED_BINDINGS,
): Promise<void> {
    const rows: Array<Record<string, unknown>> = seed.map((row) => ({ ...row }));
    let counter = 0;
    const base = `/api/v1/agent-principals/${PRINCIPAL_ID}/skills`;
    await page.route(
        (url) => url.pathname.startsWith(base + "/"),
        async (route) => {
            if (route.request().method() !== "DELETE") {
                return route.fulfill(json({ code: "METHOD_NOT_ALLOWED" }, 405));
            }
            const bindingId = decodeURIComponent(
                new URL(route.request().url()).pathname.split("/").pop()!,
            );
            const index = rows.findIndex((row) => row.bindingId === bindingId);
            if (index < 0) return route.fulfill(json({ code: "SKILL_BINDING_NOT_FOUND" }, 404));
            rows.splice(index, 1);
            return route.fulfill({ status: 204, body: "" });
        },
    );
    await page.route(
        (url) => url.pathname === base,
        async (route) => {
            const method = route.request().method();
            if (method === "GET") return route.fulfill(json({ items: rows }));
            if (method !== "POST") return route.fulfill(json({ code: "METHOD_NOT_ALLOWED" }, 405));
            const body = route.request().postDataJSON() as Record<string, unknown>;
            counter += 1;
            const row = bindingRow({
                bindingId: `binding-new-${counter}`,
                skillId: body.skillId,
                name: body.skillId === INSTANCE_FREE ? "ui-review" : String(body.skillId),
                tokenEstimate: 240,
                createdAt: "2026-12-02T00:00:00Z",
            });
            rows.push(row);
            return route.fulfill(json(row, 201));
        },
    );
}

async function openSkills(page: Page): Promise<void> {
    await page.goto("/members");
    await page.getByTestId(`org-member-open-${PRINCIPAL_ID}`).click({ timeout: ACTION_TIMEOUT_MS });
    await expect(page.getByTestId("org-member-detail-instance-agent")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(page.getByTestId("org-member-detail-instance-agent-skills")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    await page
        .getByTestId("org-member-detail-instance-agent-skills")
        .click({ timeout: ACTION_TIMEOUT_MS });
    await expect(page.getByTestId("instance-agent-skills-dialog")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
}

function captureBind(page: Page) {
    return page.waitForRequest(
        (request) =>
            request.method() === "POST" &&
            new URL(request.url()).pathname === `/api/v1/agent-principals/${PRINCIPAL_ID}/skills`,
        { timeout: EXPECT_TIMEOUT_MS },
    );
}

function captureUnbind(page: Page) {
    return page.waitForRequest(
        (request) =>
            request.method() === "DELETE" &&
            new URL(request.url()).pathname.startsWith(
                `/api/v1/agent-principals/${PRINCIPAL_ID}/skills/`,
            ),
        { timeout: EXPECT_TIMEOUT_MS },
    );
}

async function bindFreeSkill(page: Page): Promise<void> {
    await page.getByTestId("instance-agent-skills-select").click({
        timeout: ACTION_TIMEOUT_MS,
    });
    await page
        .getByRole("option", { name: "ui-review", exact: true })
        .click({ timeout: ACTION_TIMEOUT_MS });
    const posted = captureBind(page);
    await page.getByTestId("instance-agent-skills-bind").click({
        timeout: ACTION_TIMEOUT_MS,
    });
    const request = await posted;
    expect(new URL(request.url()).searchParams.has("workspaceId")).toBe(false);
    expect(Object.keys(request.postDataJSON() as Record<string, unknown>)).toEqual(["skillId"]);
}

test.describe("instance agent skills face (task-402)", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
        await stubMemberIA(page);
        await stubBindingFace(page);
    });

    test("shows existing bindings and filters instance-only candidates", async ({ page }) => {
        await openSkills(page);
        await expect(
            page.getByTestId("instance-agent-skill-item-binding-seed-instance"),
        ).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(page.getByTestId("instance-agent-skill-scope-instance")).toContainText(
            "实例级",
        );
        await expect(page.getByTestId("instance-agent-skill-scope-workspace")).toContainText(
            "工作区级",
        );

        await page.getByTestId("instance-agent-skills-select").click({
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(page.getByRole("option", { name: "ui-review", exact: true })).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByRole("option", { name: "commit-msg", exact: true })).toHaveCount(0);
        await expect(
            page.getByRole("option", { name: "repo-conventions", exact: true }),
        ).toHaveCount(0);
        await page.keyboard.press("Escape");
    });

    test("binds without workspaceId and renders the new row", async ({ page }) => {
        await openSkills(page);
        await bindFreeSkill(page);
        await expect(page.getByTestId("instance-agent-skill-item-binding-new-1")).toContainText(
            "ui-review",
        );
    });

    test("unbinds without workspaceId and removes the row", async ({ page }) => {
        await openSkills(page);
        const deleted = captureUnbind(page);
        await page
            .getByTestId("instance-agent-skill-unbind-binding-seed-workspace")
            .click({ timeout: ACTION_TIMEOUT_MS });
        const request = await deleted;
        expect(new URL(request.url()).searchParams.has("workspaceId")).toBe(false);
        await expect(
            page.getByTestId("instance-agent-skill-item-binding-seed-workspace"),
        ).toHaveCount(0);
        await expect(
            page.getByTestId("instance-agent-skill-item-binding-seed-instance"),
        ).toBeVisible();
    });

    test.describe("degraded read", () => {
        test.use({
            mockAllow: [...DEFAULT_MOCK_ALLOW, String.raw`500.*agent-principals/agent-seed/skills`],
        });

        test("read failure exposes retry and never renders as an empty list", async ({ page }) => {
            let fail = true;
            await page.route(
                (url) => url.pathname === `/api/v1/agent-principals/${PRINCIPAL_ID}/skills`,
                async (route) => {
                    if (route.request().method() !== "GET") return route.fallback();
                    if (!fail) return route.fulfill(json({ items: SEED_BINDINGS }));
                    fail = false;
                    return route.fulfill(json({ code: "INTERNAL", detail: "boom" }, 500));
                },
            );
            await openSkills(page);
            await expect(page.getByTestId("instance-agent-skills-load-failed")).toBeVisible({
                timeout: EXPECT_TIMEOUT_MS,
            });
            await expect(page.getByTestId("instance-agent-skills-empty")).toHaveCount(0);
            await page.getByTestId("instance-agent-skills-retry").click({
                timeout: ACTION_TIMEOUT_MS,
            });
            await expect(
                page.getByTestId("instance-agent-skill-item-binding-seed-instance"),
            ).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        });
    });

    test.describe("mobile viewport", () => {
        test.use({ viewport: { width: 390, height: 844 } });

        test("binds and unbinds on a representative mobile viewport", async ({ page }) => {
            await openSkills(page);
            await bindFreeSkill(page);
            const deleted = captureUnbind(page);
            await page.getByTestId("instance-agent-skill-unbind-binding-new-1").click({
                timeout: ACTION_TIMEOUT_MS,
            });
            await deleted;
            await expect(page.getByTestId("instance-agent-skill-item-binding-new-1")).toHaveCount(
                0,
            );
        });
    });
});
