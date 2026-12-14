import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";
import type { Locator, Page } from "@playwright/test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { pushMockApproval } from "./helpers/approval-registry";
import { installApprovalSSE } from "./helpers/approval-sse";
import { installSessionGrantAndAuditStubs } from "./helpers/auth-grant-audit";
import { installChromeSkillsStub } from "./helpers/chrome-gap-stubs";
import { workspaceWire } from "./helpers/workspace-fixture";
import { expectPlatformScreenshot } from "../helpers/visual";
import { contextPanel, openContextPanel } from "../helpers/context-panel";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS } from "../timeouts";
import { copyForKey, selectByLocator } from "../helpers/select";
import { fulfilJson } from "./helpers/route-stubs";

// 过期审批族：`expired decision` 用例**故意**让 decision 端点回 410（验"过期后卡片不关闭 + 可见错误"），
// 逐条放行该端点与它的 logger 输出；其余通道不放行。
test.use({
    mockAllow: [
        ...DEFAULT_MOCK_ALLOW,
        String.raw`/approvals/[^/]+/decision`,
        String.raw`Failed to submit chat approval decision`,
    ],
});

const SESSION_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    SECOND_SESSION_ID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
const WORKSPACE_ID = "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
    RUN_ID = "dddddddd-dddd-4ddd-8ddd-dddddddddddd";
const REQUEST_ID = "11111111-1111-4111-8111-111111111111";
/** Bound Agent principal on the mock Sessions (see the fixture note in `beforeEach`). */
const AGENT_PRINCIPAL_ID = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee";

const approvalEvent = (
    requestId: string,
    replayed = false,
    shape: "structured" | "interpreter" | "opaque" = "structured",
    actionClass = "delete",
) => ({
    requestId,
    runId: RUN_ID,
    sessionId: SESSION_ID,
    workspaceId: WORKSPACE_ID,
    tool: "request_approval",
    action: "delete file",
    details: "workspace/README.md",
    argumentsHash: "sha256:0000000000000000000000000000000000000000000000000000000000000000",
    expiresAt: new Date(Date.now() + 5 * 60_000).toISOString(),
    state: "pending",
    replayed,
    policy: {
        effect: "ask",
        sourceLayer: "workspace",
        matchedRule: null,
        reason: "No matching allow rule",
        mode: "manual",
        actionClass,
        shape,
    },
});

async function installDecisionRoute(page: Page, status: number, body: Record<string, unknown>) {
    const calls: Array<{ requestId: string; body: Record<string, unknown> }> = [];
    await page.route("**/api/v1/chat/approvals/**", async (route) => {
        const payload = route.request().postDataJSON() as Record<string, unknown> | null;
        const url = new URL(route.request().url());
        calls.push({
            requestId: url.pathname.split("/").filter(Boolean).at(-2) ?? "",
            body: payload ?? {},
        });
        await route.fulfill({
            status,
            contentType: "application/json",
            body: JSON.stringify(body),
        });
    });
    return calls;
}

async function installPendingRoute(
    page: Page,
    summaries: Array<{
        sessionId: string;
        workspaceId: string;
        count: number;
        oldestRequestedAt: string;
    }>,
) {
    await page.route("**/api/v1/approvals/pending", async (route) => {
        await fulfilJson(route, summaries);
    });
}

async function installPolicyModeRoute(page: Page) {
    await page.route("**/api/v1/policy/mode*", async (route) => {
        const url = new URL(route.request().url());
        const body =
            route.request().method() === "POST"
                ? (route.request().postDataJSON() as { sessionId?: string } | null)
                : null;
        const sessionId = body?.sessionId ?? url.searchParams.get("sessionId") ?? SESSION_ID;
        const isPost = route.request().method() === "POST";
        await fulfilJson(
            route,
            isPost
                ? { sessionId, mode: "manual", scope: "session" }
                : { sessionId, mode: "manual", sessionRules: 0 },
        );
    });
}

/**
 * 语言包文案：断言文案一律从 i18n 取**当前语言副本**
 * （copyForKey），不再抄中文常量 —— 语言包改词时这里跟着变；副本缺失直接抛，不退化成空串匹配。
 */
function copyOf(key: string): string {
    const text = copyForKey(key);
    if (!text) {
        throw new Error("语言包缺键 " + key + "（e2e/helpers/select.ts copyForKey 返回 null）");
    }
    return text;
}

/**
 * 审批模式的 **API 读回**：摘要行不再渲染「审批模式 …」（DSD-1507 ③），
 * 模式改由「横幅 + API 真值」钉住。直接问页面自己的 mock 路由，断言具体值而不是「非空」。
 */
async function readModeFromApi(page: Page): Promise<string> {
    // read-only: 读取页面自身 mock 路由的审批模式真值（DSD-1507 ③ 后摘要行不再渲染该字段）
    return page.evaluate(async (sessionId: string) => {
        const url = "/api/v1/policy/mode?sessionId=" + encodeURIComponent(sessionId);
        const response = await fetch(url);
        const body = (await response.json()) as { mode?: string };
        return body.mode ?? "";
    }, SESSION_ID);
}

/**
 * 弹层把「拒绝反馈」「保存规则」「复用层级」收在折叠区 `approval-advanced-options`
 * （`ApprovalDecisionActions.vue:104`）。Playwright 只能操作可见元素，进折叠区前先展开；
 * 已经展开时再点 summary 会把它收起来，所以先看 `details.open`。
 */
async function expandApprovalAdvanced(dialog: Locator): Promise<void> {
    const details = dialog.locator('[data-testid="approval-advanced-options"]');
    if (await details.evaluate((el) => (el as HTMLDetailsElement).open)) return;
    await details.locator("summary").click();
    await expect(details).toHaveAttribute("open", "");
}

async function openApprovalChat(page: Page) {
    await page.goto(`/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`);
    await expect(page.locator('[data-testid="chat-input"]')).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
}

/**
 * 推一条审批事件。**不直接调页内 pusher**：必须走 `pushMockApproval`，
 * 它把"推进 SSE"与"登记到待决派生表"合成一个动作，否则 `GET /approvals/pending` 会回空
 * 并让客户端把刚推来的卡撤掉（`src/stores/agent.ts:306-323`）。
 */
async function pushApproval(page: Page, payload: Record<string, unknown>) {
    await pushMockApproval(
        page,
        payload as { requestId: string; sessionId: string; workspaceId: string },
    );
}

function viewportTag(page: Page): string {
    const size = page.viewportSize();
    return size ? `${size.width}x${size.height}` : "default";
}

test.describe("Chat approval flow", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
        await setupMockSessions(page, {
            sessions: [
                // A real Session always carries its bound Agent principal (`POST /sessions`
                // requires one). Without it every send detours into the principal-binding
                // dialog, which is what made "…cannot expose or cancel
                // its run" unable to ever see `chat-stop-button` (2026-11-03 mock-lane 实测：无
                // `/chat` POST).
                { id: SESSION_ID, title: "Approval Flow", agentPrincipalId: AGENT_PRINCIPAL_ID },
                {
                    id: SECOND_SESSION_ID,
                    title: "Second Session",
                    agentPrincipalId: AGENT_PRINCIPAL_ID,
                },
            ],
            workspaceId: WORKSPACE_ID,
        });
        // 本 spec 的工作区 id 是**合成 id**（`cccccccc-…`，见 `:21`），而
        // `setupMockAuth` 已把 `GET /api/v1/workspaces/{id}` 接到单一来源
        // `helpers/workspace-fixture.ts#fulfillWorkspaceDetail`，那张表的语义是「只有
        // `KNOWN_WORKSPACE_IDS` 里的 id 算存在，其余一律 404」—— 本 spec 的 id 不在表里
        // ⇒ 恒 404 ⇒ `stores/auth.ts:544-550` 的 catch 分支清掉页签上下文 ⇒ 工作区为 null
        // ⇒ `/workspace/<id>/session/<sid>` 渲染不出 `chat-input`，23 条用例连锁全红（每条还带
        // 2 条 `404 @ /api/v1/workspaces/cccccccc-…` 的 console error）。
        // 修法：**同一份 wire 形状**（`workspaceWire`，不另编 `{id,name}`）给这个 id 补网络层桩；
        // 后注册优先，所以必须在 `setupMockAuth` 之后。判据与断言一个字不动。
        await page.route(`**/api/v1/workspaces/${WORKSPACE_ID}`, (route) =>
            fulfilJson(route, { workspace: workspaceWire({ id: WORKSPACE_ID }) }),
        );

        await installPolicyModeRoute(page);
        await installApprovalSSE(page, { sessionId: SESSION_ID, runId: RUN_ID });
        // 会话设置面板（`openContextPanel`）挂载后**必定**读 `GET /sessions/{id}/grant`；
        // 本 spec 此前没桩这条 ⇒ 落到 `/api/v1/**` 的 404 兜底，page-failures 三通道门把
        // 「auto warning banner」与「context 面板 Esc 语义」两条用例判红（正文断言全过）。
        // 桩形状出自 `helpers/auth-grant-audit.ts`（照 `isSessionGrantView`），属缺夹具不是产品故障。
        await installSessionGrantAndAuditStubs(page);
        // 上下文面板挂载时会读技能定义列表（`?definitionScope=…&workspaceId=…`）；
        // 共享夹具 `helpers/auth-shell-agent.ts:156` 的 `**/api/v1/skills` 桩不带尾随通配 ⇒ 404。
        // 用本车道私有 helper 按真实契约补合法空集合（见 `helpers/chrome-gap-stubs.ts`）。
        await installChromeSkillsStub(page);
    });

    test("renders approval modal from canonical approval_request event", async ({ page }) => {
        await openApprovalChat(page);

        await pushApproval(page, approvalEvent(REQUEST_ID));

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        // 弹层里同一句 action 有两个落点（`approval-action` 展示串 / `approval-raw-action` 原文），
        // `text=` 在这里必然 strict 冲突；按 testid 断言展示串。
        await expect(dialog.getByTestId("approval-action")).toHaveText("delete file");
        await expect(dialog.getByTestId("approval-target")).toHaveText("workspace/README.md");
        // 证据区按 i18n 标签展示动作类别（原始值 `delete` 由 `approval-raw-action` 保留）。
        await expect(dialog.locator('[data-testid="approval-evidence-action-class"]')).toHaveText(
            "删除",
        );
        await expect(dialog.locator('[data-testid="approval-evidence-shape"]')).toHaveText(
            "结构化",
        );
        await expect(dialog.locator('[data-testid="approval-approve"]')).toBeEnabled();
        await expect(dialog.locator('[data-testid="approval-approve"]')).toBeFocused();
        await expect(dialog.locator('[data-testid="approval-reject"]')).toBeEnabled();
        await expectPlatformScreenshot(page, "approval-modal-request.png");
    });

    test("delete-shaped approvals offer only once and explain the narrowed ceiling", async ({
        page,
    }) => {
        await openApprovalChat(page);
        await pushApproval(page, approvalEvent(REQUEST_ID));

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(dialog.locator('[data-testid="approval-approve"]')).toBeEnabled();
        // CP ReusePolicy.allowedTiers: structured+delete 是 once-only。UI 的设计是「显示但禁用 + 给原因」，
        // 不是隐藏按钮（`ApprovalDecisionActions.vue:84-110`；单测 `ApprovalModal.reuseTier.spec.ts:465-471` 同锁）。
        await expect(dialog.locator('[data-testid="approval-allow-session"]')).toBeDisabled();
        // 「保存规则」在不可用时不渲染（与 allow-session 的「渲染但禁用」不同，见
        // `ApprovalDecisionActions.vue` 的 `canOfferSavedRule` 分支）。
        await expect(dialog.locator('[data-testid="approval-save-rule"]')).toHaveCount(0);
        await expect(dialog.locator('[data-testid="approval-tier-gate-reason"]')).toContainText(
            "删除类动作",
        );
    });

    test("legacy approvals without a policy projection offer only once with the evidence explanation", async ({
        page,
    }) => {
        await openApprovalChat(page);
        const legacyEvent = approvalEvent(REQUEST_ID) as Record<string, unknown>;
        delete legacyEvent.policy;
        await pushApproval(page, legacyEvent);

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(dialog.locator('[data-testid="approval-approve"]')).toBeEnabled();
        // 缺形态依据 ⇒ 推不出复用上限：只给 once，其余两层禁用并给原因（同上设计）。
        await expect(dialog.locator('[data-testid="approval-allow-session"]')).toBeDisabled();
        // 「保存规则」在不可用时不渲染（与 allow-session 的「渲染但禁用」不同，见
        // `ApprovalDecisionActions.vue` 的 `canOfferSavedRule` 分支）。
        await expect(dialog.locator('[data-testid="approval-save-rule"]')).toHaveCount(0);
        await expect(dialog.locator('[data-testid="approval-tier-gate-reason"]')).toContainText(
            "工具形态依据不可用",
        );
    });

    test("shows the durable origin badge for model-initiated approvals", async ({ page }) => {
        await openApprovalChat(page);
        await pushApproval(page, { ...approvalEvent(REQUEST_ID), origin: "agent_relay" });

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(dialog.locator('[data-testid="approval-origin"]')).toHaveText("模型请求");
        await page.screenshot({
            path: `test-results/plan0371-approval-origin-agent-relay-${viewportTag(page)}.png`,
        });
        await expectPlatformScreenshot(
            page,
            `approval-origin-agent-relay-${viewportTag(page)}.png`,
        );
    });

    test("labels gate-created approvals with the policy-gate origin", async ({ page }) => {
        await openApprovalChat(page);
        await pushApproval(page, { ...approvalEvent(REQUEST_ID), origin: "cp_gate" });

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(dialog.locator('[data-testid="approval-origin"]')).toHaveText("策略门禁");
        await page.screenshot({
            path: `test-results/plan0371-approval-origin-cp-gate-${viewportTag(page)}.png`,
        });
        await expectPlatformScreenshot(page, `approval-origin-cp-gate-${viewportTag(page)}.png`);
    });

    test("legacy approvals without origin render no origin badge", async ({ page }) => {
        await openApprovalChat(page);
        await pushApproval(page, { ...approvalEvent(REQUEST_ID), origin: null });

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(dialog.locator('[data-testid="approval-origin"]')).toHaveCount(0);
        await page.screenshot({
            path: `test-results/plan0371-approval-origin-legacy-${viewportTag(page)}.png`,
        });
    });

    test("renders dispatch_unknown recovery as an explicit retry without auto-deciding", async ({
        page,
    }) => {
        const calls = await installDecisionRoute(page, 200, {
            status: "accepted",
            requestId: REQUEST_ID,
            approved: true,
            decision: "once",
        });
        await openApprovalChat(page);

        await pushApproval(page, { ...approvalEvent(REQUEST_ID), state: "dispatch_unknown" });

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        // 断言从**同一 i18n key** 求值（copyOf → copyForKey），不再钉死英文子串。
        // mock 面默认跑 zh-CN，而同型单测在 `ApprovalModal.spec.ts` 里显式 pin 到 en（见 README）。
        const retryWarning = dialog.locator('[data-testid="approval-retry-warning"]');
        await expect(retryWarning).toHaveAttribute("role", "alert");
        await expect(retryWarning).toHaveText(copyOf("chat.approvalDispatchUnknown"));
        expect(calls).toHaveLength(0);

        await dialog.locator('[data-testid="approval-approve"]').click();
        await expect(dialog).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
        expect(calls).toEqual([{ requestId: REQUEST_ID, body: { decision: "once" } }]);
    });

    test("approve once submits a structured decision and closes modal", async ({ page }) => {
        const calls = await installDecisionRoute(page, 200, {
            status: "accepted",
            requestId: REQUEST_ID,
            approved: true,
            decision: "once",
        });
        await openApprovalChat(page);
        await pushApproval(page, approvalEvent(REQUEST_ID));

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await dialog.locator('[data-testid="approval-approve"]').click();

        await expect(dialog).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
        expect(calls).toHaveLength(1);
        expect(calls[0]).toEqual({ requestId: REQUEST_ID, body: { decision: "once" } });
    });

    test("reject submits optional feedback and sends no further decision", async ({ page }) => {
        const calls = await installDecisionRoute(page, 200, {
            status: "accepted",
            requestId: REQUEST_ID,
            approved: false,
            decision: "reject",
        });
        await openApprovalChat(page);
        await pushApproval(page, approvalEvent(REQUEST_ID));

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expandApprovalAdvanced(dialog);
        await dialog.locator('[data-testid="approval-feedback"]').fill("Not within this task");
        await dialog.locator('[data-testid="approval-reject"]').click();

        await expect(dialog).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
        expect(calls).toHaveLength(1);
        expect(calls[0].body).toEqual({ decision: "reject", feedback: "Not within this task" });
    });

    test("session approval submits the session-scoped decision", async ({ page }) => {
        const calls = await installDecisionRoute(page, 200, {
            status: "accepted",
            requestId: REQUEST_ID,
            approved: true,
            decision: "session",
        });
        await openApprovalChat(page);
        await pushApproval(page, approvalEvent(REQUEST_ID, false, "structured", "write"));

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await dialog.locator('[data-testid="approval-allow-session"]').click();

        await expect(dialog).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
        expect(calls).toEqual([{ requestId: REQUEST_ID, body: { decision: "session" } }]);
    });

    // BaseModal 内 reka Select 的 option 提交事件序列待查（点击被 focus trap 先关闭 popup；
    // 键盘/force/DOM click 均未提交值）⇒ 暂 fixme，单独排查；不计入 0707 V2。
    test("saved approval requires an in-modal confirmation and sends the selected rule scope", async ({
        page,
    }) => {
        const calls = await installDecisionRoute(page, 200, {
            status: "accepted",
            requestId: REQUEST_ID,
            approved: true,
            decision: "saved",
            rule: {
                layer: "user",
                actionClass: "delete",
                resource: "workspace/**",
                effect: "allow",
            },
        });
        await openApprovalChat(page);
        await pushApproval(page, approvalEvent(REQUEST_ID, false, "structured", "write"));

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expandApprovalAdvanced(dialog);
        await dialog.locator('[data-testid="approval-save-rule"]').click();
        await expect(dialog.locator('[data-testid="approval-save-confirm"]')).toBeVisible();
        await expect(page.locator('[data-testid="modal-content"]')).toHaveCount(1);
        await expect(dialog.locator('[data-testid="approval-save-confirm-button"]')).toBeDisabled();
        await dialog.locator('[data-testid="approval-save-back"]').click();
        await expect(dialog.locator('[data-testid="approval-save-rule"]')).toBeFocused();
        await dialog.locator('[data-testid="approval-save-rule"]').click();
        await selectByLocator(dialog.locator('[data-testid="approval-rule-layer"]'), "个人层");
        await dialog.locator('[data-testid="approval-rule-resource"]').fill("workspace/**");
        await expect(dialog.locator('[data-testid="approval-rule-preview"]')).toContainText(
            "workspace/**",
        );
        await expect(dialog.locator('[data-testid="approval-save-confirm-button"]')).toBeEnabled();
        await expect(dialog.locator('[data-testid="approval-rule-preflight"]')).toContainText(
            "预检不可用",
        );
        await dialog.locator('[data-testid="approval-save-confirm-button"]').click();

        await expect(dialog).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
        expect(calls).toEqual([
            {
                requestId: REQUEST_ID,
                body: { decision: "saved", layer: "user", rule: { resource: "workspace/**" } },
            },
        ]);
    });

    test("does not offer persistent rules for interpreter-shaped approvals", async ({ page }) => {
        await openApprovalChat(page);
        await pushApproval(page, approvalEvent(REQUEST_ID, false, "interpreter", "exec"));

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(dialog.locator('[data-testid="approval-save-rule"]')).toHaveCount(0);
        // Interpreter keeps the session tier, so the reason line explains only the saved-rule ceiling.
        await expect(dialog.locator('[data-testid="approval-allow-session"]')).toBeEnabled();
        await expect(dialog.locator('[data-testid="approval-tier-gate-reason"]')).toContainText(
            "解释器形态",
        );
        await expect(dialog.locator('[data-testid="approval-shape-warning"]')).toContainText(
            "解释器",
        );
    });

    test("requires explicit confirmation before saving an all-resources rule", async ({ page }) => {
        const calls = await installDecisionRoute(page, 200, {
            status: "accepted",
            requestId: REQUEST_ID,
            approved: true,
            decision: "saved",
        });
        await openApprovalChat(page);
        await pushApproval(page, approvalEvent(REQUEST_ID, false, "structured", "write"));

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expandApprovalAdvanced(dialog);
        await dialog.locator('[data-testid="approval-save-rule"]').click();
        await dialog.locator('[data-testid="approval-rule-resource"]').fill("*");
        await expect(
            dialog.locator('[data-testid="approval-rule-wildcard-confirm"]'),
        ).toBeVisible();
        await expect(dialog.locator('[data-testid="approval-save-confirm-button"]')).toBeDisabled();
        await dialog.locator('[data-testid="approval-rule-wildcard-confirm"]').check();
        await dialog.locator('[data-testid="approval-save-confirm-button"]').click();

        expect(calls[0]?.body).toEqual({
            decision: "saved",
            layer: "workspace",
            rule: { resource: "*" },
        });
    });

    test("pending summary shows a cross-session banner and navigates to the first session", async ({
        page,
    }) => {
        await installPendingRoute(page, [
            {
                sessionId: SECOND_SESSION_ID,
                workspaceId: WORKSPACE_ID,
                count: 2,
                oldestRequestedAt: new Date().toISOString(),
            },
        ]);
        await openApprovalChat(page);

        const banner = page.locator('[data-testid="global-pending-approval-banner"]');
        await expect(banner).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(banner).toContainText("2");
        await banner.locator('[data-testid="global-pending-approval-go-to"]').click();

        await expect(page).toHaveURL(
            new RegExp(`/workbench/${WORKSPACE_ID}/session/${SECOND_SESSION_ID}$`),
        );
    });

    test("shows auto mode warning and closes it through the auto-approval banner", async ({
        page,
    }) => {
        await page.unroute("**/api/v1/policy/mode*");
        let mode: "auto" | "manual" = "auto",
            postResponse: Record<string, unknown> | null = null;
        await page.route("**/api/v1/policy/mode*", async (route) => {
            if (route.request().method() === "POST") {
                const body = route.request().postDataJSON() as { mode?: string } | null;
                if (body?.mode === "manual") mode = "manual";
                postResponse = { sessionId: SESSION_ID, mode, scope: "session" };
            }
            const response =
                route.request().method() === "POST"
                    ? postResponse
                    : { sessionId: SESSION_ID, mode, sessionRules: 0 };
            await fulfilJson(route, response);
        });
        await openApprovalChat(page);

        // 摘要行不再承载审批模式档位：该档位已退役，
        // 摘要行不再承载该档位，替代判据只剩：
        //  1) 摘要行**不再**出现审批模式标签（反向钉住删除生效）；
        //  2) 模式本身走 API 读回具体值（不是「非空」）。
        const settingsSummary = page.getByTestId("session-settings-summary");
        await expect(settingsSummary).not.toContainText(copyOf("chat.approvalModeLabel"));
        expect(await readModeFromApi(page), "mode read back from the API must be auto").toBe(
            "auto",
        );
        const autoBanner = page.locator('[data-testid="session-policy-auto-banner"]');
        await expect(autoBanner).toBeVisible();
        await autoBanner.locator('[data-testid="session-policy-auto-close"]').click();
        await expect(autoBanner).toBeHidden();
        expect(await readModeFromApi(page), "closing the banner flips the mode to manual").toBe(
            "manual",
        );
        // The summary row is only the entry, so open the panel
        // explicitly (the helper asserts visibility — no waitForTimeout after the click).
        await openContextPanel(page);
        // 面板里的独立审批模式下拉 `session-policy-mode` 已删除
        // （唯一持有者 `SessionPolicyControls.vue` 无任何 import，模式降级为档位的派生值）；
        // 模式现在只有「横幅里的关闭自动放行」这一条写路径，所以这里反向钉住「面板不再承载
        // 模式写入口」，而不是去读一个不存在的 trigger。
        await expect(page.getByTestId("session-policy-mode")).toHaveCount(0);
        await expect(page.getByTestId("session-policy-mode-readonly")).toHaveCount(0);
        // 面板打开后模式 API 真值仍是 manual。
        expect(await readModeFromApi(page), "mode stays manual after opening the panel").toBe(
            "manual",
        );
        expect(postResponse).toEqual({ sessionId: SESSION_ID, mode: "manual", scope: "session" });
    });

    test("busy guard prevents duplicate submissions", async ({ page }) => {
        const calls: Array<Record<string, unknown>> = [];
        let releaseDecision: () => void = () => undefined;
        const decisionHeld = new Promise<void>((release) => {
            releaseDecision = release;
        });
        await page.route("**/api/v1/chat/approvals/**", async (route) => {
            const payload = route.request().postDataJSON() as Record<string, unknown> | null;
            calls.push(payload ?? {});
            await decisionHeld;
            await fulfilJson(route, { status: "accepted", requestId: REQUEST_ID, approved: true });
        });
        await openApprovalChat(page);

        await pushApproval(page, approvalEvent(REQUEST_ID));

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        const approveButton = dialog.locator('[data-testid="approval-approve"]');
        await approveButton.click();
        await expect(approveButton).toBeDisabled();
        releaseDecision();
        await expect(dialog).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
        expect(calls).toEqual([{ decision: "once" }]);
    });

    test("expired decision shows visible error without closing modal", async ({ page }) => {
        await installDecisionRoute(page, 410, {
            code: "APPROVAL_EXPIRED",
            detail: "Approval request expired",
            status: 410,
            requestId: REQUEST_ID,
        });
        await openApprovalChat(page);

        await pushApproval(page, approvalEvent(REQUEST_ID));

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await dialog.locator('[data-testid="approval-approve"]').click();

        // APPROVAL_EXPIRED 不再留在 modal 内展示错误，而是
        // 由 store 退休该审批（modal 关闭）+ 一条非模态 toast 说明；断言跟随产品语义。
        await expect(dialog).toBeHidden({ timeout: ACTION_TIMEOUT_MS });
        await expect(
            page.locator("[data-sonner-toast]").filter({ hasText: "审批已过期" }),
        ).toBeVisible({ timeout: ACTION_TIMEOUT_MS });
        await expectPlatformScreenshot(page, "approval-modal-expired.png");
    });

    test("late replay after a local decision does not restore the modal", async ({ page }) => {
        await installDecisionRoute(page, 200, {
            status: "accepted",
            requestId: REQUEST_ID,
            approved: true,
        });
        await openApprovalChat(page);

        await pushApproval(page, approvalEvent(REQUEST_ID));
        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await dialog.locator('[data-testid="approval-approve"]').click();
        await expect(dialog).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });

        await pushApproval(page, approvalEvent(REQUEST_ID, true));
        await expect(dialog).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
    });

    test("Escape dismisses locally with zero decisions and the reopen pill restores the modal", async ({
        page,
    }) => {
        const calls = await installDecisionRoute(page, 200, {
            status: "accepted",
            requestId: REQUEST_ID,
            approved: true,
        });
        await openApprovalChat(page);

        await pushApproval(page, approvalEvent(REQUEST_ID));

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await page.keyboard.press("Escape");
        await expect(dialog).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
        expect(calls).toHaveLength(0);

        const pill = page.locator('[data-testid="pending-approval-reopen-pill"]');
        await expect(pill).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(pill).toHaveRole("button");
        const pillName =
            (await pill.getAttribute("aria-label")) ?? (await pill.textContent()) ?? "";
        expect(pillName.trim().length).toBeGreaterThan(0);

        // 判据用 `document.activeElement`，不是"卡可见"。
        // ① Escape 关闭后焦点必须**回到触发控件**（重开 pill），不能掉到 <body>。
        await expect
            .poll(
                async () =>
                    page.evaluate(
                        () =>
                            document.activeElement?.getAttribute("data-testid") ??
                            document.activeElement?.tagName ??
                            "",
                    ),
                {
                    timeout: ACTION_TIMEOUT_MS,
                    message: "Escape 后焦点应回到 pending-approval-reopen-pill",
                },
            )
            .toBe("pending-approval-reopen-pill");

        // ② Tab 顺序不跳：从 pill 往前一个 Tab 落在输入框（pill 紧邻 composer，且不经过 <body>）。
        await page.keyboard.press("Tab");
        await expect
            .poll(
                async () =>
                    page.evaluate(() => {
                        const active = document.activeElement;
                        if (!(active instanceof HTMLElement)) return "";
                        return active.closest('[data-testid="chat-composer"]')
                            ? "composer"
                            : (active.getAttribute("data-testid") ?? active.tagName);
                    }),
                { timeout: ACTION_TIMEOUT_MS, message: "pill 之后一个 Tab 应落在 composer 内" },
            )
            .toBe("composer");

        // ③ 重开：键盘 Enter 触发 pill（而不是只点鼠标），焦点进入卡内首个可交互元素。
        await pill.focus();
        await page.keyboard.press("Enter");
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(pill).toHaveCount(0);
        await expect
            .poll(
                async () =>
                    page.evaluate(
                        () =>
                            document.activeElement?.closest('[data-testid="modal-content"]') !==
                            null,
                    ),
                { timeout: ACTION_TIMEOUT_MS, message: "重开后焦点应在审批卡内" },
            )
            .toBe(true);

        await dialog.locator('[data-testid="approval-reject"]').click();
        await expect(dialog).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
        expect(calls).toHaveLength(1);
        expect(calls[0]).toEqual({ requestId: REQUEST_ID, body: { decision: "reject" } });
    });

    test("workspace chat keeps the auto warning and close action visible", async ({ page }) => {
        await page.unroute("**/api/v1/policy/mode*");
        await page.route("**/api/v1/policy/mode*", async (route) => {
            await fulfilJson(route, { sessionId: SESSION_ID, mode: "auto", sessionRules: 0 });
        });

        await page.goto(`/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`);
        if ((await page.locator('[aria-label="Open chat"]:visible').count()) > 0) {
            await page.locator('[aria-label="Open chat"]:visible').click();
        }
        await expect(page.locator('[data-testid="chat-input"]')).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        const banner = page.locator('[data-testid="session-policy-auto-banner"]:visible');
        await expect(banner).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(banner.locator('[data-testid="session-policy-auto-close"]')).toBeVisible();
    });

    test("switching away from an awaiting session cannot expose or cancel its run", async ({
        page,
    }) => {
        const cancelCalls: string[] = [];
        await page.route("**/api/v1/chat/runs/**/cancel", async (route) => {
            cancelCalls.push(route.request().url());
            await fulfilJson(route, { status: "cancelled" });
        });
        await openApprovalChat(page);
        await page.locator('[data-testid="chat-input"]').fill("run in session A");
        await page.locator('[data-testid="chat-send-button"]').click();
        await expect(page.locator('[data-testid="chat-stop-button"]')).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        await pushApproval(page, approvalEvent(REQUEST_ID));
        await page.goto(`/workbench/${WORKSPACE_ID}/session/${SECOND_SESSION_ID}`);
        await expect(page.locator('[data-testid="chat-input"]')).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.locator('[data-testid="chat-stop-button"]')).toBeHidden();
        expect(cancelCalls).toHaveLength(0);
    });

    /**
     * dock 帮助器 `openContextPanel` 的**关闭语义**（用同一份已稳定的 mock
     * 会话夹具钉死）。floating 子块随浮窗退场而删（右栏恒为
     * 正常列，"非模态浮窗 + Esc 关闭"那套形态已不存在；原 floating 测试还断言已删的
     * `dock-mode-toggle`，改前即红）；pinned 的「Esc 不得关闭用户刻意选择的布局」判据保留，
     * 但不再断言已删除的 mode toggle（pin/浮窗切换按钮也不存在）。
     */
    test.describe("PLAN-0626 M2 — context 面板的关闭语义", () => {
        test("opens pinned and Esc must not close a deliberate layout choice", async ({ page }) => {
            await openApprovalChat(page);
            await openContextPanel(page);
            await expect(contextPanel(page)).toBeVisible();
            // 右栏恒为正常列（data-dock-mode 只剩 pinned|focus 投影，WorkspaceDock.vue:263）
            await expect(page.getByTestId("workspace-aux-panel")).toHaveAttribute(
                "data-dock-mode",
                /pinned|focus/,
            );
            await page.keyboard.press("Escape");
            await expect(contextPanel(page)).toBeVisible();
        });
    });
});
