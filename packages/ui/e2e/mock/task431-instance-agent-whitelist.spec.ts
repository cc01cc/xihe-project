import type { Page } from "@playwright/test";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS } from "../timeouts";
import { setupMockAuth } from "./helpers/auth";
import { expect, test } from "./helpers/mock-test";

/**
 * task-431：智能体详情模型意图的 dirty-check。
 *
 * <p>原卡的“允许模型白名单”已退役。当前抽屉只保留 provider + model 意图；
 * 本节保留原卡真正的防白写判据：预填即基线，原样保存不能发 PATCH；改了模型才发，
 * 且只发变化的键，绝不携带 allowedModels。</p>
 */

const UNIT_ID = "ou-root";
const PRINCIPAL_ID = "agent-seed";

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

let agent: Record<string, unknown> = {};

function seedAgent(): Record<string, unknown> {
    return {
        principalId: PRINCIPAL_ID,
        name: "存量助手",
        description: null,
        origin: "USER",
        templateId: null,
        templateName: null,
        defaultModelProvider: "anthropic",
        defaultModelName: "claude-sonnet-4-5",
        allowedModels: [{ provider: "anthropic", model: "claude-sonnet-4-5" }],
        createdAt: "2026-11-14T00:00:00.000Z",
        disabled: false,
        hooks: null,
        contextPolicy: null,
        delegationPolicy: null,
        systemPrompt: null,
    };
}

async function stubMemberIA(page: Page): Promise<void> {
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
                        displayName: "存量助手",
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
}

async function stubModelFaces(page: Page): Promise<void> {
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
}

async function stubAgentFace(page: Page): Promise<void> {
    await page.route(new RegExp(`/api/v1/agent-principals/${PRINCIPAL_ID}$`), async (route) => {
        if (route.request().method() === "GET") return route.fulfill(json(agent));
        if (route.request().method() !== "PATCH") return route.fallback();
        const patch = route.request().postDataJSON() as Record<string, unknown>;
        agent = { ...agent, ...patch };
        return route.fulfill(
            json({
                principalId: PRINCIPAL_ID,
                defaultModelProvider: agent.defaultModelProvider ?? null,
                defaultModelName: agent.defaultModelName ?? null,
                allowedModels: agent.allowedModels ?? null,
                hooks: agent.hooks ?? null,
                contextPolicy: agent.contextPolicy ?? null,
                delegationPolicy: agent.delegationPolicy ?? null,
                disabled: agent.disabled ?? false,
            }),
        );
    });
    await page.route(
        new RegExp(`/api/v1/agent-principals/${PRINCIPAL_ID}/(skills|presets)(\\?.*)?$`),
        (route) =>
            route.fulfill(
                json(route.request().url().includes("/skills") ? { items: [] } : { bindings: [] }),
            ),
    );
}

async function openModelDetail(page: Page): Promise<void> {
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
    await expect(page.getByTestId("apd-model-binding-model-name")).toContainText(
        "claude-sonnet-4-5",
        { timeout: EXPECT_TIMEOUT_MS },
    );
}

function capturePatch(page: Page) {
    return page.waitForRequest(
        (request) =>
            request.method() === "PATCH" &&
            new URL(request.url()).pathname === `/api/v1/agent-principals/${PRINCIPAL_ID}`,
        { timeout: EXPECT_TIMEOUT_MS },
    );
}

test.describe("agent model intent dirty-check (task-431)", () => {
    test.beforeEach(async ({ page }) => {
        agent = seedAgent();
        await setupMockAuth(page);
        await stubMemberIA(page);
        await stubModelFaces(page);
        await stubAgentFace(page);
    });

    test("prefilled intent is the baseline; unchanged save stays disabled", async ({ page }) => {
        await openModelDetail(page);
        await expect(page.getByTestId("apd-save-all")).toBeDisabled();
        await expect(page.getByTestId("apd-model-unsaved")).toHaveCount(0);
        await expect(page.getByTestId("apd-model-binding-restrict")).toHaveCount(0);
    });

    test("changing only the model sends only that key and never allowedModels", async ({
        page,
    }) => {
        await openModelDetail(page);
        await page.getByTestId("apd-model-binding-model-name").click({
            timeout: ACTION_TIMEOUT_MS,
        });
        await page
            .getByRole("option", { name: "claude-haiku-4-5", exact: true })
            .click({ timeout: ACTION_TIMEOUT_MS });
        await expect(page.getByTestId("apd-model-unsaved")).toBeVisible();
        await expect(page.getByTestId("apd-save-all")).toBeEnabled();

        const patched = capturePatch(page);
        await page.getByTestId("apd-save-all").click({ timeout: ACTION_TIMEOUT_MS });
        const body = (await patched).postDataJSON() as Record<string, unknown>;
        expect(body).toEqual({ defaultModelName: "claude-haiku-4-5" });
        expect(body).not.toHaveProperty("allowedModels");
        await expect(page.getByTestId("apd-model-binding-model-name")).toContainText(
            "claude-haiku-4-5",
            { timeout: EXPECT_TIMEOUT_MS },
        );
        await expect(page.getByTestId("apd-save-all")).toBeDisabled();
    });

    test.describe("mobile viewport", () => {
        test.use({ viewport: { width: 390, height: 844 } });

        test("390×844 keeps the same no-white-write baseline", async ({ page }) => {
            await openModelDetail(page);
            await expect(page.getByTestId("apd-save-all")).toBeDisabled();
        });
    });
});
