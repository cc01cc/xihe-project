import { expect, type Page, type Route } from "@playwright/test";
import { setupMockAuth, setupMockSessions } from "../mock/helpers/auth";

export const WALKTHROUGH_WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
export const WALKTHROUGH_SESSION_ID = "session-1";

type Json = Record<string, unknown> | unknown[];

const configValues: Record<string, Record<string, string>> = {
    "model-config": {
        providerId: "deepseek",
        model: "deepseek-chat",
        templates: "[]",
    },
    embedding: {
        model: "text-embedding-3-small",
        dimensions: "768",
        "profile.providerId": "openai",
        "profile.connectionKey": "conn-embed-primary",
        "profile.model": "text-embedding-3-small",
    },
    rag: { chunkSize: "512", chunkOverlap: "64", topK: "6", minScore: "0.35" },
    "agent-config": { defaultMaxTurns: "25" },
    "agent-profile": { userName: "xihe-operator" },
    "user-preference": { theme: "light", language: "zh-CN" },
    logging: {
        logLevel: "INFO",
        levelCp: "INFO",
        levelAgent: "INFO",
        levelRuntime: "INFO",
        levelUi: "INFO",
    },
    "approval-policy": {
        mode: "manual",
        askActionClasses: '["file.write","shell.exec","network.egress"]',
    },
    "job-policy": { defaultTimeoutSecs: "3600", maxTimeoutSecs: "86400" },
};

function json(body: Json, status = 200): Parameters<Route["fulfill"]>[0] {
    return {
        status,
        contentType: "application/json",
        body: JSON.stringify(body),
    };
}

function emptyTask(): Record<string, unknown> {
    return {
        taskId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        workspaceId: WALKTHROUGH_WORKSPACE_ID,
        taskNo: 1,
        revision: 1,
        subject: "新手走查任务",
        description: "用于验证任务面板的创建与列表。",
        acceptanceCriteria: "能看到任务卡片。",
        status: "pending",
        blocked: false,
        ownerKind: null,
        ownerPrincipalId: null,
        ownerName: null,
        blockedBy: [],
        refs: [],
        createdByUserId: null,
        completedByUserId: null,
        completedAt: null,
        createdAt: "2026-12-01T00:00:00Z",
        updatedAt: "2026-12-01T00:00:00Z",
        executions: [],
    };
}

const decision = {
    id: "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
    title: "新手走查决策",
    summary: "验证决策面板能显示已生效条目。",
    status: "effective",
    visibility: "workspace",
    projectKey: "XH-WALKTHROUGH",
    refs: [],
    unfulfilled: false,
    reviewDue: false,
    effectiveAt: "2026-12-01T00:00:00Z",
    revision: 1,
};

const calendarEvent = {
    id: "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
    title: "新手走查日程",
    description: null,
    startsAt: "2026-12-03T02:00:00Z",
    endsAt: "2026-12-03T03:00:00Z",
    timezone: "Asia/Singapore",
    status: "proposed",
    revision: 1,
    workspaceId: null,
    source: "schedule",
};

const announcement = {
    id: "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
    title: "新手走查公告",
    body: "验证消息页能显示公告。",
    publishedAt: "2026-12-01T00:00:00Z",
    readAt: null,
};

const mcpCatalog = {
    generatedAt: "2026-12-01T00:00:00Z",
    entries: [
        {
            id: "playwright",
            name: "Playwright MCP",
            description: "浏览器自动化参考服务",
            transport: "stdio",
            availability: "ready",
            risk: "medium",
            sideEffect: "browser",
            toolAllowlist: [],
        },
        {
            id: "context7",
            name: "Context7",
            description: "库文档检索",
            transport: "http",
            availability: "ready",
            risk: "low",
            sideEffect: "read",
            toolAllowlist: [],
        },
    ],
};

const skillItem = {
    skillId: "skill-walkthrough",
    name: "新手走查技能",
    description: "验证技能库读面。",
    definitionScope: { type: "instance", workspaceId: null },
};

const toolFace = {
    tool: "execute_command",
    actionClass: "shell.exec",
    shape: "structured",
    source: "instance",
    unclassified: false,
};

async function stubConfig(page: Page): Promise<void> {
    await page.route(/\/api\/v1\/config\/(?:[^/]+)(?:\/meta)?(?:\?.*)?$/, async (route) => {
        const pathname = new URL(route.request().url()).pathname;
        const parts = pathname.split("/").filter(Boolean);
        const domain = parts[3] ?? "";
        if (parts[4] === "meta") {
            await route.fulfill(json({ keys: [], domain }));
            return;
        }
        const entries = configValues[domain] ?? {};
        await route.fulfill(
            json({
                domain,
                entries,
                envOverridden: {},
                source: "instance",
            }),
        );
    });
    await page.route(
        /\/api\/v1\/config\/(?:instance|user|workspace-default)\/[^/]+(?:\/.*)?$/,
        async (route) => {
            const method = route.request().method();
            if (method === "PUT" || method === "DELETE") {
                await route.fulfill(json({ status: "ok" }));
                return;
            }
            await route.fulfill(json({ domain: "default", entries: {}, envOverridden: {} }));
        },
    );
}

async function stubWorkspaceAndSession(page: Page): Promise<void> {
    await page.route(/\/api\/v1\/workspaces\/([^/]+)\/tasks(?:\/.*)?(?:\?.*)?$/, async (route) => {
        const task = emptyTask();
        if (route.request().method() === "POST") {
            await route.fulfill(json({ ...task, subject: "新建任务" }, 201));
            return;
        }
        await route.fulfill(json({ tasks: [task] }));
    });
    await page.route(
        /\/api\/v1\/workspaces\/([^/]+)\/decisions(?:\/.*)?(?:\?.*)?$/,
        async (route) => {
            if (route.request().method() === "POST") {
                await route.fulfill(json({ ...decision, revision: 2 }, 201));
                return;
            }
            await route.fulfill(json([decision]));
        },
    );
    await page.route(
        /\/api\/v1\/workspaces\/([^/]+)\/calendar\/availability(?:\?.*)?$/,
        async (route) => {
            await route.fulfill(json({ blocks: [] }));
        },
    );
    await page.route(/\/api\/v1\/calendar\/events(?:\/.*)?(?:\?.*)?$/, async (route) => {
        if (route.request().method() === "POST") {
            await route.fulfill(json({ ...calendarEvent, revision: 2 }, 201));
            return;
        }
        await route.fulfill(json({ events: [calendarEvent] }));
    });
    await page.route(
        /\/api\/v1\/workspaces\/([^/]+)\/scheduled-tasks(?:\/.*)?(?:\?.*)?$/,
        async (route) => {
            await route.fulfill(json({ tasks: [], jobs: [] }));
        },
    );
    await page.route(/\/api\/v1\/scheduled-tasks(?:\/.*)?(?:\?.*)?$/, async (route) => {
        await route.fulfill(json({ tasks: [] }));
    });
    await page.route(/\/api\/v1\/sessions\/[^/]+\/team-tasks(?:\?.*)?$/, async (route) => {
        await route.fulfill(json({ teamRootSessionId: null, tasks: [] }));
    });
}

async function stubResources(page: Page): Promise<void> {
    await page.route(
        /\/api\/v1\/instance\/mcp(?:\/catalog|\/servers)?(?:\?.*)?$/,
        async (route) => {
            if (route.request().url().includes("/catalog")) {
                await route.fulfill(json(mcpCatalog));
                return;
            }
            await route.fulfill(json({ servers: [] }));
        },
    );
    await page.route(/\/api\/v1\/instance\/mcp\/runtimes\/node(?:\/.*)?$/, async (route) => {
        await route.fulfill(
            json({
                state: "installed",
                version: "22.0.0",
                probedVersion: "22.0.0",
                platform: "win32-x64",
            }),
        );
    });
    await page.route(/\/api\/v1\/skills(?:\/.*)?$/, async (route) => {
        if (route.request().method() === "POST") {
            await route.fulfill(json({ skillId: skillItem.skillId, name: skillItem.name }, 201));
            return;
        }
        await route.fulfill(json({ items: [skillItem] }));
    });
    await page.route(/\/api\/v1\/policy\/tool-faces(?:\?.*)?$/, async (route) => {
        await route.fulfill(json({ faces: [toolFace], scope: "instance" }));
    });
    await page.route(/\/api\/v1\/browser-tools\/allowlist(?:\?.*)?$/, async (route) => {
        if (route.request().method() === "PUT" || route.request().method() === "POST") {
            await route.fulfill(json({ allowed: [], status: "ok" }));
            return;
        }
        await route.fulfill(json({ allowed: ["https://example.com"], source: "instance" }));
    });
}

async function stubNotificationsAndAudit(page: Page): Promise<void> {
    await page.route(/\/api\/v1\/announcements(?:\/.*)?(?:\?.*)?$/, async (route) => {
        const path = new URL(route.request().url()).pathname;
        if (path.includes("/subscriptions")) {
            await route.fulfill(json([]));
            return;
        }
        if (route.request().method() === "POST") {
            await route.fulfill(json({ ...announcement, status: "ok" }, 201));
            return;
        }
        await route.fulfill(json([announcement]));
    });
    await page.route(/\/api\/v1\/audit\/entries(?:\/.*)?(?:\?.*)?$/, async (route) => {
        await route.fulfill(json({ items: [], entries: [], total: 0 }));
    });
}

async function stubShell(page: Page): Promise<void> {
    await page.route(/\/api\/v1\/events(?:\?.*)?$/, async (route) => {
        await route.fulfill({
            status: 200,
            headers: { "Content-Type": "text/event-stream" },
            body: "retry: 5000\n\n",
        });
    });
    await page.route(/\/api\/v1\/status(?:\?.*)?$/, async (route) => {
        await route.fulfill(
            json({
                status: "healthy",
                timestamp: Date.now(),
                services: [
                    {
                        name: "Control Plane",
                        key: "control-plane",
                        status: "up",
                        responseMs: 5,
                    },
                ],
            }),
        );
    });
    await page.route(/\/api\/v1\/provider-catalog(?:\?.*)?$/, async (route) => {
        await route.fulfill(
            json({
                catalogRevision: "walkthrough",
                providers: [
                    {
                        id: "deepseek",
                        displayName: "DeepSeek",
                        category: "recommended",
                        description: "DeepSeek API",
                        adapter: "openai-compatible",
                        defaultBaseUrl: "https://api.deepseek.com/v1",
                        modelDiscovery: "manual",
                        credential: { type: "api-key", required: true, placeholder: "sk-..." },
                        supports: {
                            customBaseUrl: false,
                            streaming: true,
                            tools: true,
                            vision: false,
                        },
                        supportedApiTypes: [{ apiTypeId: "openai-chat-completions", version: 1 }],
                        defaultApiType: { apiTypeId: "openai-chat-completions", version: 1 },
                    },
                ],
            }),
        );
    });
    await page.route(/\/api\/v1\/provider-connections(?:\?.*)?$/, async (route) => {
        await route.fulfill(json({ connections: [] }));
    });
    await page.route(/\/api\/v1\/raga?\/stats(?:\?.*)?$/, async (route) => {
        await route.fulfill(json({ documents: 0 }));
    });
}

export async function installWalkthroughFixtures(page: Page): Promise<void> {
    await setupMockAuth(page, { capabilitiesPreset: "instanceAdmin" });
    await setupMockSessions(page, {
        sessions: [
            {
                id: WALKTHROUGH_SESSION_ID,
                title: "新手会话",
                workspaceId: WALKTHROUGH_WORKSPACE_ID,
                providerConnectionId: "conn-mock-default",
                agentPrincipalId: "00000000-0000-4000-8000-0000000000a1",
            },
        ],
    });
    await stubShell(page);
    await stubConfig(page);
    await stubWorkspaceAndSession(page);
    await stubResources(page);
    await stubNotificationsAndAudit(page);
}

export type ClickLogEntry = {
    label: string;
    result: "ok" | "fail";
    url: string;
    consoleErrors: string[];
    detail?: string;
};

export type ClickRecorder = {
    clicks: ClickLogEntry[];
};

export async function withClickLog(
    page: Page,
    recorder: ClickRecorder,
    label: string,
    action: () => Promise<void>,
): Promise<void> {
    const entry: ClickLogEntry = {
        label,
        result: "ok",
        url: "",
        consoleErrors: [],
    };
    const onConsole = (message: { type: () => string; text: () => string }) => {
        if (message.type() === "error") entry.consoleErrors.push(message.text());
    };
    page.on("console", onConsole);
    try {
        await action();
    } catch (cause) {
        entry.result = "fail";
        entry.detail = cause instanceof Error ? cause.message : String(cause);
        throw cause;
    } finally {
        page.off("console", onConsole);
        entry.url = page.url();
        recorder.clicks.push(entry);
    }
}

/**
 * One click = one observable assertion. The walkthrough log is the evidence;
 * failures must stay visible in `click-log.json` instead of being reduced to a test pass.
 */
export async function recordClick(
    page: Page,
    label: string,
    action: () => Promise<void>,
    entry: ClickLogEntry,
): Promise<void> {
    await withClickLog(page, { clicks: [entry] }, label, action);
}

export async function expectSurfaceContent(
    page: Page,
    name: string,
    expected: readonly string[],
): Promise<void> {
    const main = page.locator("#main-content");
    await expect(main, `${name}: main-content must exist`).toBeVisible();
    const text = ((await main.textContent()) ?? "").replace(/\s+/g, " ").trim();
    expect(text.length, `${name}: main-content must not be blank`).toBeGreaterThan(0);
    expect(text, `${name}: main-content must not show a fixture failure`).not.toContain(
        "no mock route claimed",
    );
    expect(text, `${name}: main-content must not show a fixture failure`).not.toContain(
        "请求失败，请稍后重试",
    );
    expect(text, `${name}: raw i18n key leaked`).not.toMatch(
        /(?:settings\.browserToolsTitle|workspaceNav\.calendarPage\.)/,
    );
    for (const needle of expected) {
        expect(text, `${name}: expected content ${JSON.stringify(needle)}`).toContain(needle);
    }
}

export async function expectEntryContent(
    page: Page,
    name: string,
    expected: readonly string[],
): Promise<void> {
    const root = page.locator("main");
    await expect(root, `${name}: page root must exist`).toBeVisible();
    const text = ((await root.textContent()) ?? "").replace(/\s+/g, " ").trim();
    expect(text.length, `${name}: page must not be blank`).toBeGreaterThan(0);
    for (const needle of expected) {
        expect(text, `${name}: expected entry content ${JSON.stringify(needle)}`).toContain(needle);
    }
}
