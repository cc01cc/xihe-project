/**
 * UI 健康度：布局稳定性与该文件专用的采样夹具（原 `ui-stability.ts` 合入）。
 *
 * `sampleLayout()` / `waitForLayoutSettle()` 只服务这里的抖动判据，没有第二消费方；
 * 留在 helpers 里反而让人以为它是公共能力。
 */
import { expect, test } from "@playwright/test";
import type { Page, Request } from "@playwright/test";
import { generateE2EPassword } from "./helpers/password";
import { ensureWorkspace } from "./helpers/workspace";
import { ensureUserDefaultFakeConnection } from "./helpers/agent-principal";
import { ACTION_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";

/**
 * Helpers for the ui-health guard.
 *
 * Background (review round-1 #2 / round-2 P1): the previous fixed 1.5 s wait after
 * `goto(... load)` was a *delayed pageerror observation window*, not a rendering wait.
 * Replacing it with `waitForLoadState("load")` was a no-op; and attaching request
 * listeners after `goto` meant already in-flight requests never entered the pending set
 * (the quiescence poll returned 0 on the first tick). The tracker therefore must be
 * created BEFORE navigation: start it, call `goto`, `waitForQuiescence()`,
 * `waitForPageErrorWindow()`, and dispose it in a `finally`.
 *
 * `waitForPageErrorWindow` stays a bounded `page.waitForEvent("pageerror")` observation
 * window (not a fixed sleep): a delayed error resolves it immediately and is still
 * asserted by `expect(pageErrors).toHaveLength(0)`.
 *
 * The window guarantee is proven by the negative probe in
 * the pageerror probe under `e2e/real/helpers/probes/` (copied into testDir only
 * when run; see the probe header for the exact commands).
 */

/**
 * SSE / long-lived streams keep a connection open and must not block quiescence.
 *
 * `\/(events|sse)(\?|$)` can never match `/api/v1/user-events` (the segment is
 * `-events`, not `/events`), and the user channel is opened with `fetch` rather than
 * `EventSource` (`src/features/workspace/chat/useUserChannelSSE.ts:110-111`), so Playwright
 * reports `resourceType=fetch` and the `eventsource` branch does not catch it either. The
 * long poll therefore stayed in the pending set and `waitForQuiescence` timed out on an idle
 * page. Listed explicitly, per endpoint, so an ordinary request still has to drain.
 * Regression guard: the quiescence probe under `e2e/real/helpers/probes/`.
 */
const LONG_LIVED_URL = /\/(events|sse)(\?|$)|\/user-events(\?|$)|heartbeat|stream|long-poll/i;

export function isLongLivedRequest(resourceType: string, url: string): boolean {
    return resourceType === "eventsource" || LONG_LIVED_URL.test(url);
}

export interface RequestTracker {
    /** Resolves once no tracked (non-stream) request is in flight. */
    waitForQuiescence(timeoutMs?: number): Promise<void>;
    /** Number of tracked requests observed since the tracker was created (evidence). */
    observedCount(): number;
    /** Detaches the listeners; safe to call more than once. */
    dispose(): void;
}

export function startRequestTracker(page: Page): RequestTracker {
    const pending = new Set<Request>();
    let observed = 0;
    const onRequest = (request: Request): void => {
        if (isLongLivedRequest(request.resourceType(), request.url())) return;
        pending.add(request);
        observed += 1;
    };
    const onDone = (request: Request): void => {
        pending.delete(request);
    };
    page.on("request", onRequest);
    page.on("requestfinished", onDone);
    page.on("requestfailed", onDone);
    let disposed = false;
    return {
        async waitForQuiescence(timeoutMs = 5000): Promise<void> {
            // `expect.poll` is the project's standard event-driven wait (explicit timeout,
            // no fixed sleep); it returns as soon as the tracked set drains.
            try {
                await expect
                    .poll(() => pending.size, {
                        timeout: timeoutMs,
                        intervals: [100, 100, 200, 300, 500],
                    })
                    .toBe(0);
            } catch (error) {
                // a bare "pending=3" made the flaky ui-health failure
                // unattributable. Name every still-open request (method + URL +
                // resource type) so the next red run identifies the endpoint.
                const pendingRequests = [...pending]
                    .map(
                        (request) =>
                            `${request.method()} ${request.url()} (${request.resourceType()})`,
                    )
                    .sort();
                const detail =
                    pendingRequests.length > 0
                        ? `\n  ${pendingRequests.join("\n  ")}`
                        : "\n  (the pending set emptied while building this message)";
                throw new Error(
                    `waitForQuiescence timed out after ${timeoutMs}ms with ` +
                        `${pendingRequests.length} pending request(s):${detail}`,
                    { cause: error },
                );
            }
        },
        observedCount(): number {
            return observed;
        },
        dispose(): void {
            if (disposed) return;
            disposed = true;
            page.off("request", onRequest);
            page.off("requestfinished", onDone);
            page.off("requestfailed", onDone);
        },
    };
}

/**
 * Bounded, event-driven delayed-error window. Resolves immediately when a page error
 * arrives (the caller then fails on it); otherwise it expires after `windowMs`.
 */
export async function waitForPageErrorWindow(page: Page, windowMs = 1500): Promise<void> {
    try {
        await page.waitForEvent("pageerror", { timeout: windowMs });
    } catch (error) {
        // Only a timeout means "no delayed error observed"; any other failure (page
        // closed/crashed) must surface instead of silently passing the later assertion.
        const isTimeout = error instanceof Error && error.name === "TimeoutError";
        if (!isTimeout) throw error;
    }
}

// timeout-exempt: long E2E step(s) run at LONG_TIMEOUT_MS (default 30 s)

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
        // `/workspace` 是 picker 入口，redirect 到 `/workbench`；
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
        // model-config 域刻意不渲染重复的 `settings-domain-title`（由左栏承担），
        // 域页根节点才是稳定的“已加载”锚点。
        keySelector: '[data-testid="settings-domain-view"]',
        benign: [] as string[],
    },
    {
        // 知识库没有可管理实体（G3 缺口）⇒ 资源区留缺口页。
        // 原先的承载面「工作区设置 → knowledge 页签」已撤，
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
    // use the freshly registered user's own workspace id (resolved in the
    // test body). `/workspace/:workspaceId/**` 不存在，会落 404 但 SPA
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
        // registration no longer creates a workspace — create one explicitly.
        workspaceId = await ensureWorkspace(request, authToken);
        // Workspace-first landing never auto-creates a Session ;
        // seed one so the chat hit-test has a real session route to open.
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
            // attach the request tracker BEFORE navigation so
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
