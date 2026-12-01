import { type Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { mkdirSync } from "node:fs";
import { resolve } from "node:path";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";

/**
 * PLAN-0626 M3 (D26-05): Agent management moved from a modal into the dock's `agents`
 * tab. This spec pins the three things the move could silently break:
 *
 * 1. **Single mount** — the panel body exists exactly once. A stray second host (the old
 *    modal kept alongside the dock, or a `v-show`-hidden copy) makes every testid resolve
 *    twice: the 2026-11-02 incident produced strict-mode violations *and* long-lived false
 *    passes because assertions silently resolved to the hidden copy.
 * 2. **Deep links survive** — `/workspace/:id/session/:sessionId` still renders the real
 *    conversation route when entered directly; moving the panel into the dock must not
 *    replace the routed whole pages (that is exactly the rejected option B).
 * 3. **PLAN-0629 C's read-only memory section** is still inside the panel (the migration
 *    must not drop it), including the existing testids.
 *
 * Runs in the mock lane: `--config e2e/playwright.config.ts e2e/mock/agents-tab.spec.ts`
 * (`scripts/e2e-host.mjs` greps `@host`, which this lane does not carry).
 *
 * **task-206（2026-11-15）**：A1（`ab564bad0` / `D-1538`）把入口再迁一次 —— 工具栏 Bot 按钮与 dock
 * `agents` 标签都退役，改由「成员页 → 智能体页签」承载**同一个** `WorkspaceAgentsPanel`。本 spec 的
 * 三条初衷不变（单实例 / 深链不被替换 / 只读记忆段在），改的只是「怎么把面板打开」；其中
 * 「浮层不遮挡、URL 不变」语义随 dock 一起消失，处理见第二个用例末尾注释（不静默删）。
 */

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111",
    SESSION_ID = "session-1",
    AGENT_ID = "aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa",
    MEMORY_ID = "memory-1";

/** Screenshots are evidence, not fixtures: they go to the git-ignored evidence root. */
const SHOT_DIR = process.env.XIHE_SHOT_DIR
    ? resolve(process.env.XIHE_SHOT_DIR)
    : resolve(process.cwd(), "../../.local/xh-d28/shots");

async function capture(page: Page, name: string): Promise<string> {
    mkdirSync(SHOT_DIR, { recursive: true });
    const path = resolve(SHOT_DIR, `${name}.png`);
    await page.screenshot({ path });
    return path;
}

function agentBinding(): Record<string, unknown> {
    return {
        principalId: AGENT_ID,
        name: "Ops Agent",
        origin: "USER",
        templateId: null,
        templateName: "Ops",
        createdAt: "2026-11-02T00:00:00Z",
        permissionsSnapshot: [{ actionClass: "read", resource: "*" }],
        bound: true,
        disabled: false,
    };
}

async function setupAgentsLane(page: Page): Promise<void> {
    await setupMockAuth(page);
    await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title: "Session 1" }] });

    // CP capability projection: MANAGE_WORKSPACE_AGENTS for this workspace (+ instance
    // CREATE_ACCOUNT so the create form and management affordances are usable).
    await page.route("**/api/v1/me/permissions", async (route) => {
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                userId: "user-1",
                instanceCapabilities: ["CREATE_ACCOUNT"],
                instancePermissions: [{ actionClass: "CREATE_ACCOUNT", resource: "*" }],
                workspaces: [
                    {
                        workspaceId: WORKSPACE_ID,
                        workspaceAdmin: true,
                        permissions: [
                            {
                                actionClass: "MANAGE_WORKSPACE_AGENTS",
                                resource: WORKSPACE_ID,
                            },
                        ],
                    },
                ],
            }),
        });
    });

    await page.route("**/api/v1/agent-templates**", async (route) => {
        const layer = new URL(route.request().url()).searchParams.get("layer") ?? "user";
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ layer, workspaceId: null, templates: [] }),
        });
    });

    // Same pattern for the list (`{agents:[…]}`) and the 0629 memory envelope
    // (`{memories:[…]}`) — both hang off `/workspaces/{id}/agents`.
    await page.route(
        "**/api/v1/workspaces/11111111-1111-4111-8111-111111111111/agents**",
        async (route) => {
            const pathname = new URL(route.request().url()).pathname;
            if (pathname.endsWith("/memories")) {
                await route.fulfill({
                    status: 200,
                    contentType: "application/json",
                    body: JSON.stringify({
                        memories: [
                            {
                                id: MEMORY_ID,
                                type: "profile",
                                pinned: true,
                                updatedAt: "2026-11-02T10:00:00Z",
                                content: "偏好中文回答",
                            },
                        ],
                    }),
                });
                return;
            }
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ agents: [agentBinding()] }),
            });
        },
    );

    // The chat column behind the dock polls four session projections. The shared mock
    // helper answers them with 404 (its `sessions/**` route reads `derived-state` as a
    // session id), which would put real `console.error` lines in the 0-error gate for a
    // reason unrelated to this change — stub the documented envelopes instead.
    await page.route("**/api/v1/sessions/*/derived-state", async (route) => {
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                sessionId: SESSION_ID,
                activeChildren: [],
                terminalNotices: [],
            }),
        });
    });
    await page.route("**/api/v1/sessions/*/follow-ups", async (route) => {
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                sessionId: SESSION_ID,
                queueState: "empty",
                outstandingCount: 0,
                capacityLimit: 10,
                pauseReason: null,
                items: [],
            }),
        });
    });
    await page.route("**/api/v1/sessions/*/participants", async (route) => {
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                participants: [],
                capabilities: { view: true, manage: true, mention: true, speakAs: false },
            }),
        });
    });
    // PLAN-0635 M3 command registry: an empty registry is a valid projection.
    await page.route("**/api/v1/sessions/*/commands", async (route) => {
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ commands: [] }),
        });
    });
}

test.describe("PLAN-0626 M3: workspace Agent management in the dock `agents` tab", () => {
    test.use({ viewport: { width: 1920, height: 1080 } });

    test("opens the tab, mounts the panel once, keeps the read-only memory block, and logs no errors", async ({
        page,
    }) => {
        // BL-318：三条"失败信号"通道的收集与断言已收敛到公共门禁（`helpers/mock-test.ts` 的
        // auto fixture，带逐条 allow 清单）。这里不再自建第二份收集器 —— 之前每个 spec 抄一遍，
        // 一旦夹具补桩就要逐份改，且 allow 清单会各自漂移。
        await setupAgentsLane(page);
        // task-206（Lead 裁定 A，2026-11-15）：入口已随 **ab564bad0 / D-1538** 从「工具栏 Bot 按钮 + dock 浮层」
        // 迁到「成员页 → 智能体页签」——`WorkspaceMembersView.vue:87-90` 渲染**同一个** WorkspaceAgentsPanel
        //（「同一组件、同一逻辑：不复制智能体状态」）。所以这里是**入口替换**，面板内断言原样保留。
        //
        // 两条断言**删掉并写明理由**（不换壳留着）：
        //   ① `dock-tab-agents` aria-selected —— 断言目标已不存在（WorkspaceDock.vue 的 tab 集合里没有 agents）；
        //   ② `modal-backdrop` count=0 —— 成员页是**路由页**、不是浮层，该断言在此**恒真**（D-1281 要消灭的
        //      正是「看着还在、其实什么都没验」的绿）。页签选中态由 `task174-a1-judges.spec.ts:52-57` 承担。
        await page.goto(`/workbench/${WORKSPACE_ID}/members`);
        // task-1410：成员页是一份合并列表，`WorkspaceAgentsPanel` 恒挂载 ⇒ 不再有「智能体」页签要点。

        const panel = page.getByTestId("workspace-agent-management-dialog");
        await expect(panel).toBeVisible();
        // ── the normalisation gate: exactly one panel, one create entry, one row ──────
        await expect(panel).toHaveCount(1);
        // task-91：智能体主体创建已迁到实例设置 `/settings/instance/agent-principals`，
        // 本面板只留入口链接（不再内嵌创建表单）。
        await expect(page.getByTestId("agent-principals-page-link")).toHaveCount(1);
        await expect(page.getByTestId(`workspace-agent-${AGENT_ID}`)).toHaveCount(1);

        // ── PLAN-0629 C: the read-only memory section survived the migration ─────────
        // task-1561：智能体行现在与人类成员共用一张表，记忆区在行内展开后挂载。
        await page.getByTestId(`workspace-agent-expand-${AGENT_ID}`).click();
        await expect(page.getByTestId("agent-memory-section")).toHaveCount(1);
        await page.getByTestId(`agent-memory-toggle-${AGENT_ID}`).click();
        await expect(page.getByTestId("agent-memory-readonly-hint")).toBeVisible();
        await expect(page.getByTestId("agent-memory-list")).toHaveCount(1);
        await expect(page.getByTestId(`agent-memory-content-${MEMORY_ID}`)).toContainText(
            "偏好中文回答",
        );

        // ── **意图消失（task-206，不静默删）**：原 D26-01 断言「`agents` 必须落进既有的
        //    `xihe-layout-ws:<id>.dockTabs` / `activeDockTab`，不许另起第二份 store」。
        //    该意图的前提是「agents 是 dock 的一个 tab」，而 A1（ab564bad0 / D-1538）把入口退役、
        //    面板搬到成员页 ⇒ **dock 里不再有 agents tab，也没有任何东西需要持久化**（成员页的
        //    `activeTab` 是页内 ref，刻意不入 localStorage）。在新面上复刻这条断言只能造出
        //    一个恒假的 poll，或去断言一个不存在的键 —— 两者都是假证据，故删除。
        //    承接面：dock 布局「单一 SSOT 持久化」这一通用性质仍由
        //    `mock/task174-container-tabs.spec.ts:112`（activeDockTab: "monitor"）与
        //    `mock/pl0756-dockview.spec.ts:88` 钉住；agents 专属持久化**随入口一起失效**。

        // 失败信号断言由 `helpers/mock-test.ts` 的 auto fixture 在用例结束时统一执行。

        // Evidence only (all assertions are done): the workbench row renders 36px taller
        // than a 1080px viewport on develop as well, so the last line of the 0629 C memory
        // block is clipped there. One taller shot shows the whole dock panel at once —
        // form, bound row and the read-only memory block — instead of two near-duplicates.
        await page.setViewportSize({ width: 1920, height: 1400 });
        await page.getByTestId("workspace-agent-management-dialog").evaluate((element) => {
            element.scrollTop = element.scrollHeight;
        });
        const shot = await capture(page, "agents-tab-opened-1920");
        test.info().annotations.push({ type: "evidence", description: shot });
    });
});

test.describe("PLAN-0626 M3: deep links keep reaching the whole-page routes", () => {
    test.use({ viewport: { width: 1440, height: 900 } });

    /**
     * The routed chat page is addressed **only** by its URL: the session below is not in
     * the workspace's session list, so the page can reach it just by reading the route and
     * loading it by id. That makes the deep link observable in the DOM (the header shows the
     * routed session's title). If the route were replaced by side panels, the guard would
     * bounce to `/workspace/:id` and the title would fall back to the generic header.
     */
    const DEEP_SESSION_ID = "deep-session-77";

    // task-206：标题里原来的「…and the agents tab opens there」已随 A1 失效（打开面板必然离开会话页，
    // 详见用例末尾注释）⇒ 标题同步收窄到**仍然成立**的那半句，避免标题承诺一个不存在的断言。
    test("a direct /workbench/:id/session/:sessionId load still renders that session", async ({
        page,
    }) => {
        const pageErrors: string[] = [];
        page.on("pageerror", (error) => pageErrors.push(error.message));

        await setupAgentsLane(page);
        await page.route(`**/api/v1/sessions/${DEEP_SESSION_ID}`, async (route) => {
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    id: DEEP_SESSION_ID,
                    title: "Deep Session",
                    workspaceId: WORKSPACE_ID,
                    agentPrincipalId: AGENT_ID,
                    createdAt: "2026-11-02T00:00:00Z",
                    updatedAt: "2026-11-02T00:00:00Z",
                    modelProvider: null,
                    modelName: null,
                    archived: false,
                }),
            });
        });

        // Direct entry (no in-app navigation) — the deep-link contract from D26-05.
        await page.goto(`/workbench/${WORKSPACE_ID}/session/${DEEP_SESSION_ID}`);

        await expect(page.getByTestId("workspace-conversation")).toBeVisible();
        // The routed session id was actually used (not the workspace fallback).
        await expect(page.getByTestId("workspace-session-title")).toContainText("Deep Session");
        await expect(page.getByTestId("chat-input")).toBeVisible();
        await expect(page).toHaveURL(
            new RegExp(`/workbench/${WORKSPACE_ID}/session/${DEEP_SESSION_ID}$`),
        );

        // task-206（Lead 裁定 A，2026-11-15）：**意图二在这里消失，且不是删掉了事**。
        //
        // 原意图：「**不离开会话页**的前提下，浮层打开 agents 面板」——dock tab 选中、无 backdrop、
        // conversation 仍在挂载、URL 不变。该语义由 A1（ab564bad0 / D-1538）在产品层**取消**：
        // 入口迁到「成员页路由页」后，打开面板必然离开会话页 ⇒ 这四条断言在新面上**没有对应物**。
        // 不复刻到新面（那会造出「断言着不存在东西」的测试），改为：
        //   ① 本 spec 末尾只保留**可迁移的深链意图**（上面 :288-296 段：会话页渲染、标题、输入框、URL）；
        //   ② 「面板能在新入口打开、且仍是同一个单实例面板」由上一个用例（⑤）承担；
        //   ③ 「工具栏 agents 入口零残留 + 成员页页签可切换」由 task174-a1-judges.spec.ts 反向钉住。
        // 证据：WorkspaceToolbar.vue 现条目无 agents；DOCKVIEW tab 集合无 agents（grep 'dock-tab' 仅测试文件）。

        expect(pageErrors, `pageErrors=${JSON.stringify(pageErrors)}`).toEqual([]);

        const shot = await capture(page, "agents-tab-deeplink-1440");
        test.info().annotations.push({ type: "evidence", description: shot });
    });
});
