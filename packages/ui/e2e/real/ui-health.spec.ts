// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
import { generateE2EPassword } from "./helpers/password";
import { startRequestTracker, waitForPageErrorWindow } from "./helpers/ui-stability";
import { ensureWorkspace } from "./helpers/workspace";
import { ensureUserDefaultFakeConnection } from "./helpers/agent-principal";
import { ACTION_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";
import { test, expect } from "@playwright/test";

const SHARED_PASSWORD = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();

const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;

interface HealthPage {
    path: string;
    name: string;
    requiresAuth: boolean;
    keySelector: string | null;
    benign: string[];
    hostOnly?: boolean;
}

const pages: HealthPage[] = [
    {
        path: "/workspace",
        // task-1655：`/workspace` 已是 legacy 入口，redirect 到 `/workbench` 的 picker；
        // 不再落 composer（那是旧模块页的假设），锚点改用 picker 根节点。
        name: "workspace-picker-legacy-entry",
        requiresAuth: true,
        keySelector: '[data-testid="workspace-picker"]',
        benign: [] as string[],
    },
    {
        path: "/settings/user/model-config",
        name: "settings-user-llm-provider",
        requiresAuth: true,
        // task-1435：model-config 域刻意不渲染重复的 `settings-domain-title`（由左栏承担），
        // 域页根节点才是稳定的“已加载”锚点。
        keySelector: '[data-testid="settings-domain-view"]',
        benign: [] as string[],
    },
    {
        // PLAN-0772 M2：知识库没有可管理实体（G3 缺口）⇒ 资源区留缺口页。
        // task-209（D-1019）：原先的承载面「工作区设置 → knowledge 页签」已撤，
        // 这里改扫资源区的缺口页（页面本身不依赖工作区上下文，无上下文也渲染）。
        path: "/resources/knowledge?layer=WORKSPACE",
        name: "resources-knowledge-gap",
        requiresAuth: true,
        keySelector: '[data-testid="resources-knowledge-gap"]',
        benign: ["status of 502"],
    },
    {
        path: "/settings/data",
        name: "settings-data",
        requiresAuth: true,
        keySelector: '[data-testid="settings-data-heading"]',
        benign: [] as string[],
    },
    {
        path: "/settings/monitoring",
        name: "settings-monitoring",
        requiresAuth: true,
        keySelector: '[data-testid="settings-monitoring-heading"]',
        benign: [] as string[],
    },
    // PLAN-0369: use the freshly registered user's own workspace id (resolved in the
    // test body). task-1655：旧 `/workspace/:workspaceId/**` 已不存在，会落 404 但 SPA
    // 文档仍是 200 ⇒ 旧写法是“假绿”；工作区容器现在在 `/workbench/:workspaceId`。
    {
        path: "/workbench/{workspaceId}",
        name: "workbench-workspace-root",
        requiresAuth: true,
        keySelector: '[data-testid="workspace-root-page"]',
        benign: [] as string[],
        hostOnly: true,
    },
    {
        path: "/login",
        name: "login",
        requiresAuth: false,
        keySelector: 'input[type="password"]',
        benign: [] as string[],
    },
    {
        path: "/register",
        name: "register",
        requiresAuth: false,
        keySelector: 'input[type="password"]',
        benign: [] as string[],
    },
];

test.describe("UI Health — Console, Overflow, Hit-Test", () => {
    let authToken = "",
        workspaceId = "",
        sessionId = "";

    test.beforeAll(async ({ request }) => {
        const r = await request.post(`${CP_URL}/api/v1/auth/register`, {
            data: {
                email: `health-${Date.now()}@test.com`,
                password: SHARED_PASSWORD,
                name: "Health",
            },
        });
        const auth = await r.json();
        authToken = auth.accessToken;
        // PLAN-0614: registration no longer creates a workspace — create one explicitly.
        workspaceId = await ensureWorkspace(request, authToken);
        // Workspace-first landing never auto-creates a Session (PLAN-0328 M3 T3.7);
        // seed one so the chat hit-test has a real session route to open.
        //
        // 首启 seed 的默认 Agent（Lead）指向 deepseek，而 e2e-host 的 fake LLM 是 openai；
        // 空 body 建会话会按默认 Agent 解析而 400 PROVIDER_REQUIRED。这里先补当前用户自己的
        // openai fake 连接，再把连接/模型三件套显式传给建会话请求。
        const connectionId = await ensureUserDefaultFakeConnection(request, {
            accessToken: authToken,
            workspaceId,
        });
        const sessionResp = await request.post(`${CP_URL}/api/v1/sessions`, {
            headers: { Authorization: `Bearer ${authToken}`, "X-Workspace-Id": workspaceId },
            data: {
                providerConnectionId: connectionId,
                modelProvider: "openai",
                modelName: "fake-openai",
            },
        });
        expect(sessionResp.status(), await sessionResp.text()).toBe(201);
        sessionId = ((await sessionResp.json()) as { id?: string }).id ?? "";
        expect(sessionId, "beforeAll must create a session for the chat route").toBeTruthy();
    });

    for (const p of pages) {
        test(`${p.hostOnly ? "@host " : ""}${p.name}: zero console errors, zero pageerrors, no horizontal overflow`, async ({
            page,
        }) => {
            const path = p.path.replace("{workspaceId}", workspaceId),
                consoleErrors: string[] = [];
            const pageErrors: string[] = [],
                failedResponses: string[] = [];
            page.on("console", (msg) => {
                if (msg.type() === "error") consoleErrors.push(msg.text());
            });
            page.on("pageerror", (err) => pageErrors.push(String(err)));
            page.on("response", (res) => {
                if (res.status() >= 400) failedResponses.push(`${res.status()} ${res.url()}`);
            });

            if (p.requiresAuth) {
                await page.addInitScript(
                    ({ token, wsId }) => {
                        localStorage.setItem("xihe-token", token);
                        localStorage.setItem("xihe-user", JSON.stringify({ workspaceId: wsId }));
                        sessionStorage.setItem(
                            "xihe-workspace",
                            JSON.stringify({ id: wsId, name: "Default Workspace" }),
                        );
                    },
                    { token: authToken, wsId: workspaceId },
                );
            }
            // PLAN-0586 (round-2 P1): attach the request tracker BEFORE navigation so
            // requests already in flight during `goto` are tracked; dispose afterwards.
            const requestTracker = startRequestTracker(page);
            try {
                const resp = await page.goto(path, { waitUntil: "load", timeout: LONG_TIMEOUT_MS });
                expect(resp?.status()).toBe(200);
                if (p.keySelector) {
                    await page
                        .locator(p.keySelector)
                        .first()
                        .waitFor({ state: "visible", timeout: ACTION_TIMEOUT_MS });
                }
                await requestTracker.waitForQuiescence();
                // Evidence for review round-2 P1: the tracker must have observed the
                // navigation-time requests (attaching after goto would report 0).
                console.log(
                    `[ui-health] ${path} trackedRequests=${requestTracker.observedCount()}`,
                );
                // Delayed pageerror observation window (event-driven): resolves immediately
                // on an error and otherwise expires after 1.5 s — same guarantee as the
                // previous fixed wait, proven by the negative probe (review round-1 #2).
                await waitForPageErrorWindow(page);
            } finally {
                requestTracker.dispose();
            }

            expect(pageErrors, `pageerrors on ${path}: ${pageErrors.join("; ")}`).toHaveLength(0);

            const benign = consoleErrors.filter(
                (e) =>
                    !e.includes("favicon") &&
                    !e.includes("net::ERR_ABORTED") &&
                    !e.includes("404") &&
                    !p.benign.some((b) => e.includes(b)),
            );
            expect(
                benign,
                `console errors on ${path}: ${benign.join("; ")} | failed responses: ${failedResponses.join("; ")}`,
            ).toHaveLength(0);

            const overflow = await page.evaluate(() => {
                const doc = document.scrollingElement;
                return doc ? doc.scrollWidth - doc.clientWidth : 0;
            });
            expect(overflow, `horizontal overflow on ${path}: ${overflow}px`).toBeLessThanOrEqual(
                2,
            );
        });
    }

    test("chat key controls are clickable via elementFromPoint hit-test", async ({ page }) => {
        await page.addInitScript(
            ({ token, wsId }) => {
                localStorage.setItem("xihe-token", token);
                localStorage.setItem("xihe-user", JSON.stringify({ workspaceId: wsId }));
                // workspace 上下文在 sessionStorage（lib/workspaceContext.ts），不是 localStorage。
                sessionStorage.setItem(
                    "xihe-workspace",
                    JSON.stringify({ id: wsId, name: "Default Workspace" }),
                );
            },
            { token: authToken, wsId: workspaceId },
        );
        await page.goto(`/workbench/${workspaceId}/session/${sessionId}`, { waitUntil: "load" });
        await page
            .locator('[data-testid="chat-input"]')
            .waitFor({ state: "visible", timeout: LONG_TIMEOUT_MS });

        const targets = [
            { name: "send textarea", locator: page.locator('[data-testid="chat-input"]') },
            {
                name: "new session button",
                locator: page
                    .locator("button")
                    .filter({ hasText: /new|新建/i })
                    .first(),
            },
        ];
        for (const t of targets) {
            if ((await t.locator.count()) === 0) continue;
            const hit = await t.locator.evaluate((el) => {
                const r = el.getBoundingClientRect();
                const top = document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2);
                return top === el || el.contains(top);
            });
            expect(hit, `${t.name} is covered by another element`).toBe(true);
        }
    });
});
