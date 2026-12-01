import type { Page } from "@playwright/test";
import { EXPECT_TIMEOUT_MS, ACTION_TIMEOUT_MS } from "../timeouts";
import { setupMockAuth } from "./helpers/auth";
import { expect, test } from "./helpers/mock-test";

/**
 * task-401 / D-1248：智能体创建时的模型意图真指针链路。
 *
 * <p>当前 IA 已把智能体创建并入组织成员表的表内创建行。模型仍是
 * provider → 连接 → 模型 三段，但 wire 只保留 provider + model；允许模型白名单
 * 已退役，不再出现在创建载荷里。</p>
 */

const UNIT_ID = "ou-root";
const UNIT_URL = `/api/v1/org-units/${UNIT_ID}/members`;

function json(body: unknown, status = 200) {
    return { status, contentType: "application/json", body: JSON.stringify(body) };
}

const CHAT_CONNECTION = {
    id: "conn-claude-primary",
    providerId: "anthropic",
    connectionKey: "conn-claude-primary",
    apiTypeId: "anthropic-messages",
    apiTypeVersion: 1,
    operation: "chat",
    label: "Claude 主连接",
    scope: "INSTANCE",
    modelDiscovery: "curated",
    manualModels: [],
    hasKey: true,
    enabled: true,
    status: "READY",
    revision: 1,
};

interface AgentRow {
    principalId: string;
    name: string;
    description?: string | null;
    origin?: "USER";
    templateId?: string | null;
    templateName?: string | null;
    defaultModelProvider?: string | null;
    defaultModelName?: string | null;
    allowedModels?: unknown;
    createdAt?: string;
    disabled?: boolean;
}

let agents: AgentRow[] = [];
let members: Array<Record<string, unknown>> = [];

async function stubAgentCreation(page: Page): Promise<void> {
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
    await page.route(
        (url) => url.pathname === UNIT_URL,
        (route) => {
            if (route.request().method() !== "GET") return route.fallback();
            return route.fulfill(json({ members }));
        },
    );
    await page.route(
        (url) => url.pathname.startsWith(UNIT_URL + "/"),
        async (route) => {
            if (route.request().method() !== "PUT") return route.fallback();
            const id = new URL(route.request().url()).pathname.split("/").pop();
            const agent = agents.find((row) => row.principalId === id);
            if (agent) {
                members = [
                    ...members.filter((row) => row.memberId !== agent.principalId),
                    {
                        memberKind: "agent_principal",
                        memberId: agent.principalId,
                        orgUnitId: UNIT_ID,
                        displayName: agent.name,
                        origin: "USER",
                    },
                ];
            }
            return route.fulfill(
                json({
                    memberId: id,
                    fromOrgUnitId: null,
                    toOrgUnitId: UNIT_ID,
                    affectedWorkspaceIds: [],
                    auditEvent: "org_membership_moved",
                }),
            );
        },
    );
    await page.route("**/api/v1/bindings*", (route) =>
        route.fulfill(json({ scopeType: "instance", scopeId: null, bindings: [] })),
    );
    await page.route("**/api/v1/presets", (route) => route.fulfill(json([])));
    await page.route("**/api/v1/provider-catalog", (route) =>
        route.fulfill(
            json({
                catalogRevision: "mock-1",
                providers: [{ id: "anthropic", displayName: "Anthropic" }],
            }),
        ),
    );
    await page.route("**/api/v1/provider-connections", (route) =>
        route.fulfill(json({ connections: [CHAT_CONNECTION] })),
    );
    await page.route("**/api/v1/models", (route) =>
        route.fulfill(
            json({
                providers: {
                    [CHAT_CONNECTION.id]: {
                        providerId: "anthropic",
                        connectionId: CHAT_CONNECTION.id,
                        status: "ready",
                        models: [
                            { name: "claude-sonnet-4-5", capabilities: { chat: true } },
                            { name: "claude-haiku-4-5", capabilities: { chat: true } },
                        ],
                    },
                },
            }),
        ),
    );
    await page.route(/\/api\/v1\/agent-principals(\?.*)?$/, async (route) => {
        const method = route.request().method();
        if (method === "GET") return route.fulfill(json({ principals: agents }));
        if (method !== "POST") return route.fallback();
        const body = route.request().postDataJSON() as Record<string, unknown>;
        const row: AgentRow = {
            principalId: `agent-${agents.length + 1}`,
            name: String(body.name),
            description: null,
            origin: "USER",
            templateId: (body.templateId as string | undefined) ?? null,
            templateName: null,
            defaultModelProvider: (body.defaultModelProvider as string | undefined) ?? null,
            defaultModelName: (body.defaultModelName as string | undefined) ?? null,
            allowedModels: body.allowedModels ?? null,
            createdAt: "2026-12-02T00:00:00Z",
            disabled: false,
        };
        agents.push(row);
        return route.fulfill(json(row, 201));
    });
    await page.route(/\/api\/v1\/agent-principals\/[^/?]+(\?.*)?$/, (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const id = new URL(route.request().url()).pathname.split("/").pop();
        const row = agents.find((agent) => agent.principalId === id);
        return row ? route.fulfill(json(row)) : route.fulfill(json({ code: "NOT_FOUND" }, 404));
    });
}

async function openCreateAgent(page: Page, name: string): Promise<void> {
    await page.goto("/members");
    await expect(page.getByTestId("org-member-add-new")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    await page.getByTestId("org-member-add-new").click();
    await page.getByTestId("org-member-create-kind-agent").click({
        timeout: ACTION_TIMEOUT_MS,
    });
    await page.getByTestId("org-member-create-agent-name").fill(name);
}

async function pickOption(page: Page, trigger: string, label: string): Promise<void> {
    await page.getByTestId(trigger).click({ timeout: ACTION_TIMEOUT_MS });
    await page
        .getByRole("option", { name: label, exact: true })
        .click({ timeout: ACTION_TIMEOUT_MS });
}

async function selectModel(page: Page): Promise<void> {
    await pickOption(page, "org-member-create-model-provider", "Anthropic");
    await pickOption(page, "org-member-create-model-connection", "Claude 主连接");
    await pickOption(page, "org-member-create-model-model-name", "claude-sonnet-4-5");
}

function captureCreate(page: Page) {
    return page.waitForRequest(
        (request) =>
            request.method() === "POST" &&
            new URL(request.url()).pathname === "/api/v1/agent-principals",
        { timeout: EXPECT_TIMEOUT_MS },
    );
}

async function expectCreatedAgentModel(
    page: Page,
    name: string,
    expectedModel: string | null,
): Promise<void> {
    const row = page.locator('[data-testid^="org-member-open-"]').filter({ hasText: name });
    await expect(row).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await row.click();
    await expect(page.getByTestId("org-member-detail-instance-agent-model")).toHaveText(
        expectedModel ?? "未设置",
        { timeout: EXPECT_TIMEOUT_MS },
    );
}

test.describe("instance agent model intent on create (task-401)", () => {
    test.beforeEach(async ({ page }) => {
        agents = [];
        members = [];
        await setupMockAuth(page, { capabilities: { isInstanceAdmin: true } });
        await stubAgentCreation(page);
    });

    test("full model intent is sent and rendered from the member detail", async ({ page }) => {
        await openCreateAgent(page, "E2E模型甲");
        await selectModel(page);

        const created = captureCreate(page);
        await page.getByTestId("org-member-create-submit").click({
            timeout: ACTION_TIMEOUT_MS,
        });
        expect((await created).postDataJSON()).toEqual({
            name: "E2E模型甲",
            defaultModelProvider: "anthropic",
            defaultModelName: "claude-sonnet-4-5",
        });
        await expectCreatedAgentModel(page, "E2E模型甲", "anthropic / claude-sonnet-4-5");
    });

    test("half selection blocks submit until the model tuple is complete", async ({ page }) => {
        await openCreateAgent(page, "E2E半组");
        await pickOption(page, "org-member-create-model-provider", "Anthropic");

        await expect(page.getByTestId("org-member-create-model-hint-incomplete")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("org-member-create-submit")).toBeDisabled();

        await pickOption(page, "org-member-create-model-connection", "Claude 主连接");
        await pickOption(page, "org-member-create-model-model-name", "claude-sonnet-4-5");
        await expect(page.getByTestId("org-member-create-model-hint-incomplete")).toHaveCount(0);
        await expect(page.getByTestId("org-member-create-submit")).toBeEnabled();
    });

    test("empty model tuple sends only the name and renders the platform-default marker", async ({
        page,
    }) => {
        await openCreateAgent(page, "E2E无模型");
        const created = captureCreate(page);
        await page.getByTestId("org-member-create-submit").click({
            timeout: ACTION_TIMEOUT_MS,
        });
        expect((await created).postDataJSON()).toEqual({ name: "E2E无模型" });
        await expectCreatedAgentModel(page, "E2E无模型", null);
    });
});

test.describe("instance agent model intent · mobile (task-401)", () => {
    test.use({ viewport: { width: 390, height: 844 } });

    test.beforeEach(async ({ page }) => {
        agents = [];
        members = [];
        await setupMockAuth(page, { capabilities: { isInstanceAdmin: true } });
        await stubAgentCreation(page);
    });

    test("390×844: the three fields stay usable and create the same wire shape", async ({
        page,
    }) => {
        await openCreateAgent(page, "E2E移动模型");
        await expect(page.getByTestId("org-member-create-model-provider")).toBeVisible();
        await expect(page.getByTestId("org-member-create-model-connection")).toBeVisible();
        await expect(page.getByTestId("org-member-create-model-model-name")).toBeVisible();

        await selectModel(page);
        const created = captureCreate(page);
        await page.getByTestId("org-member-create-submit").click({
            timeout: ACTION_TIMEOUT_MS,
        });
        expect((await created).postDataJSON()).toEqual({
            name: "E2E移动模型",
            defaultModelProvider: "anthropic",
            defaultModelName: "claude-sonnet-4-5",
        });
    });
});
