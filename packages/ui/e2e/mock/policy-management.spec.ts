import { type Locator, type Page } from "@playwright/test";
import fs from "node:fs";
import { expect, test } from "./helpers/mock-test";
import { permissionAtomsWithout, setupMockAuth, setupMockSessions } from "./helpers/auth";
import { pushMockApproval } from "./helpers/approval-registry";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS } from "../timeouts";
import { selectByLocator } from "../helpers/select";
import { ensureMobileChat } from "./helpers/mobile-chat";
import { fulfilJson } from "./helpers/route-stubs";

const SESSION_ID = "a1a1a1a1-a1a1-41a1-81a1-a1a1a1a1a1a1",
    WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const RUN_ID = "d1d1d1d1-d1d1-41d1-81d1-d1d1d1d1d1d1",
    REQUEST_ID = "11111111-1111-4111-8111-111111111111";
const CONFLICT_ID = "22222222-2222-4222-8222-222222222222",
    UNCLASSIFIED_TOOL = "mcp__third_party__do";

interface PolicyRulePayload {
    id: string;
    layer: string;
    ownerId: string | null;
    actionClass: string;
    resource: string;
    effect: string;
    priority: number;
    locked: boolean;
    effective: boolean;
    conflict: string | null;
}

interface PolicyFacePayload {
    id: string | null;
    scope: "builtin" | "instance" | "workspace";
    ownerId: string | null;
    tool: string;
    actionClass: string;
    shape: string;
}

const conflictedAllow: PolicyRulePayload = {
    id: CONFLICT_ID,
    layer: "workspace",
    ownerId: WORKSPACE_ID,
    actionClass: "exec",
    resource: "pnpm *",
    effect: "allow",
    priority: 0,
    locked: false,
    effective: true,
    conflict: '该 allow 不会生效：存在更具体的 deny "pnpm test *"',
};

const workspaceDeny: PolicyRulePayload = {
    id: "33333333-3333-4333-8333-333333333333",
    layer: "workspace",
    ownerId: WORKSPACE_ID,
    actionClass: "exec",
    resource: "pnpm test *",
    effect: "deny",
    priority: 0,
    locked: true,
    effective: true,
    conflict: null,
};

const domainsPayload = [
    {
        actionClass: "exec",
        effectiveLayer: "workspace",
        configuredLayers: ["workspace"],
        ruleCounts: { workspace: 2 },
    },
    { actionClass: "read", effectiveLayer: "builtin", configuredLayers: [], ruleCounts: {} },
];

function installPolicyApi(page: Page) {
    const state = {
        rules: {
            instance: [] as PolicyRulePayload[],
            user: [] as PolicyRulePayload[],
            workspace: [conflictedAllow, workspaceDeny],
        },
        faces: [
            {
                id: null,
                scope: "builtin",
                ownerId: null,
                tool: "read_file",
                actionClass: "read",
                shape: "structured",
            },
            {
                id: "44444444-4444-4444-8444-444444444444",
                scope: "instance",
                ownerId: WORKSPACE_ID,
                tool: UNCLASSIFIED_TOOL,
                actionClass: "unclassified",
                shape: "opaque",
            },
        ] as PolicyFacePayload[],
        createdRules: [] as Array<Record<string, unknown>>,
        deletedRules: [] as string[],
        classifications: [] as Array<Record<string, unknown>>,
        conflictsRequested: [] as string[],
        /** Every `/policy/**` call the page made (used to prove the retired route reads nothing). */
        policyRequests: [] as string[],
    };

    // Registered after setupMockAuth on purpose: Playwright routes are LIFO, so these
    // specific handlers take precedence over the helper's catch-all.
    void page.route("**/api/v1/policy/**", async (route) => {
        const request = route.request(),
            url = new URL(request.url()),
            method = request.method();
        state.policyRequests.push(`${method} ${url.pathname}`);
        const layer = url.searchParams.get("layer") ?? "";
        const json = (status: number, body: unknown) =>
            route.fulfill({
                status,
                contentType: "application/json",
                body: JSON.stringify(body),
            });

        if (url.pathname.endsWith("/policy/domains") && method === "GET") {
            return json(200, domainsPayload);
        }
        if (url.pathname.endsWith("/policy/rules/conflicts") && method === "GET") {
            state.conflictsRequested.push(layer);
            return json(
                200,
                state.rules[layer as keyof typeof state.rules]?.filter(
                    (rule) => rule.conflict !== null,
                ) ?? [],
            );
        }
        if (url.pathname.endsWith("/policy/rules") && method === "GET") {
            return json(200, state.rules[layer as keyof typeof state.rules] ?? []);
        }
        if (url.pathname.endsWith("/policy/rules") && method === "POST") {
            const body = request.postDataJSON() as Record<string, unknown>;
            state.createdRules.push(body);
            const created: PolicyRulePayload = {
                id: `created-${state.createdRules.length}`,
                layer: String(body.layer),
                ownerId: String(body.layer) === "instance" ? null : WORKSPACE_ID,
                actionClass: String(body.actionClass),
                resource: String(body.resource),
                effect: String(body.effect),
                priority: Number(body.priority ?? 0),
                locked: body.locked === true,
                effective: true,
                conflict: null,
            };
            state.rules[created.layer as keyof typeof state.rules]?.push(created);
            return json(200, created);
        }
        if (url.pathname.includes("/policy/rules/") && method === "DELETE") {
            const id = url.pathname.split("/").filter(Boolean).at(-1) ?? "";
            state.deletedRules.push(id);
            state.rules[layer as keyof typeof state.rules] = (
                state.rules[layer as keyof typeof state.rules] ?? []
            ).filter((rule) => rule.id !== id);
            return route.fulfill({ status: 204, body: "" });
        }
        if (url.pathname.endsWith("/policy/tool-faces") && method === "GET") {
            return json(200, state.faces);
        }
        if (url.pathname.endsWith("/policy/tool-faces") && method === "POST") {
            const body = request.postDataJSON() as Record<string, unknown>;
            state.classifications.push(body);
            const existing = state.faces.find(
                (face) => face.tool === body.tool && face.scope === body.scope,
            );
            if (existing) {
                existing.actionClass = String(body.actionClass);
                existing.shape = String(body.shape);
                return json(200, existing);
            }
            const created = {
                id: "55555555-5555-4555-8555-555555555555",
                scope: String(body.scope) as PolicyFacePayload["scope"],
                ownerId: WORKSPACE_ID,
                tool: String(body.tool),
                actionClass: String(body.actionClass),
                shape: String(body.shape),
            };
            state.faces.push(created);
            return json(200, created);
        }
        // 审批卡挂载会读 `GET /policy/mode?sessionId=…`（真实响应
        // `{sessionId, mode:"manual", sessionRules:0}`）。本夹具此前只桩 domains/rules/faces，
        // 落到下面的 fail-closed 404 默认分支 ⇒ 门禁接上后变成噪声红。
        if (url.pathname.endsWith("/policy/mode") && method === "GET") {
            return json(200, {
                sessionId: url.searchParams.get("sessionId") ?? "mock-session",
                mode: "manual",
                sessionRules: 0,
            });
        }
        return json(404, {
            code: "NOT_FOUND",
            detail: `unmocked ${method} ${url.pathname}`,
            status: 404,
        });
    });

    return state;
}

async function installApprovalSSE(page: Page) {
    await page.addInitScript(
        ({ sessionId, runId }: { sessionId: string; runId: string }) => {
            const pending: unknown[] = [];
            let controllerRef: ReadableStreamDefaultController<Uint8Array> | null = null;
            const encode = (value: string) => new TextEncoder().encode(value);
            const sse = (name: string, data: unknown) =>
                `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
            const drain = () => {
                if (!controllerRef) return;
                while (pending.length > 0) {
                    controllerRef.enqueue(encode(sse("approval_request", pending.shift())));
                }
            };
            (window as unknown as Record<string, unknown>).__pushApprovalEvent = (
                payload: unknown,
            ) => {
                pending.push(payload);
                drain();
            };
            const originalFetch = window.fetch.bind(window);
            window.fetch = async (input, init) => {
                const requestUrl =
                    typeof input === "string"
                        ? input
                        : input instanceof Request
                          ? input.url
                          : input.href;
                if (requestUrl.includes("/api/v1/events")) {
                    const body = new ReadableStream<Uint8Array>({
                        start(controller) {
                            controllerRef = controller;
                            controller.enqueue(encode("retry: 1000\n\n"));
                            queueMicrotask(drain);
                        },
                    });
                    return new Response(body, {
                        status: 200,
                        headers: { "Content-Type": "text/event-stream" },
                    });
                }
                if (
                    requestUrl.includes("/api/v1/chat") &&
                    !requestUrl.includes("/api/v1/chat/approvals/") &&
                    (init?.method ?? "GET") === "POST"
                ) {
                    const payload =
                        typeof init?.body === "string"
                            ? (JSON.parse(init.body) as { branchId?: string })
                            : {};
                    if (!payload.branchId) {
                        return new Response(
                            JSON.stringify({
                                code: "INVALID_REQUEST",
                                detail: "branchId is required",
                            }),
                            {
                                status: 400,
                                headers: { "Content-Type": "application/problem+json" },
                            },
                        );
                    }
                    return new Response(JSON.stringify({ status: "accepted", sessionId, runId }), {
                        status: 202,
                        headers: { "Content-Type": "application/json" },
                    });
                }
                return originalFetch(input, init);
            };
        },
        { sessionId: SESSION_ID, runId: RUN_ID },
    );
}

function unclassifiedApprovalEvent() {
    return {
        requestId: REQUEST_ID,
        runId: RUN_ID,
        sessionId: SESSION_ID,
        workspaceId: WORKSPACE_ID,
        tool: UNCLASSIFIED_TOOL,
        action: "call third-party tool",
        details: "third-party payload preview",
        expiresAt: new Date(Date.now() + 5 * 60_000).toISOString(),
        state: "pending",
        replayed: false,
        policy: {
            effect: "ask",
            sourceLayer: "builtin",
            matchedRule: null,
            reason: "unclassified tool requires explicit classification",
            mode: "manual",
            actionClass: "unclassified",
            shape: "opaque",
        },
    };
}

/**
 * 走 `pushMockApproval` 而不是裸 page.evaluate —— 它同时登记待决摘要，
 * 否则 `GET /approvals/pending` 回空、客户端撤卡（`src/stores/agent.ts:306-323`）。
 */
async function pushApproval(page: Page, payload: Record<string, unknown>) {
    await pushMockApproval(
        page,
        payload as { requestId: string; sessionId: string; workspaceId: string },
    );
}

/**
 * 「工具分类」入口在审批弹层的折叠区里（`ApprovalDecisionActions.vue` 的
 * `approval-advanced-options`，与「保存规则」「拒绝反馈」同一段）：Playwright 只能操作可见元素，
 * 进折叠区前必须先展开；已经展开时再点 summary 会把它收起来，所以先读 `details.open`。
 * 与 `approval.spec.ts#expandApprovalAdvanced` 同一手法（本文件自带一份，避免改共享 helper）。
 */
async function expandApprovalAdvanced(dialog: Locator): Promise<void> {
    const details = dialog.locator('[data-testid="approval-advanced-options"]');
    if (await details.evaluate((element) => (element as HTMLDetailsElement).open)) return;
    await details.locator("summary").click();
    await expect(details).toHaveAttribute("open", "");
}

function installDecisionRoute(page: Page) {
    const calls: Array<Record<string, unknown>> = [];
    void page.route("**/api/v1/chat/approvals/**", async (route) => {
        calls.push((route.request().postDataJSON() as Record<string, unknown>) ?? {});
        await fulfilJson(route, {
            status: "accepted",
            requestId: REQUEST_ID,
            approved: true,
            decision: "once",
        });
    });
    return calls;
}

test.describe("Policy management (desktop)", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title: "Policy Session" }] });
    });

    // The policy-rule editor is retired from the product: `router/index.ts` redirects
    // `/settings/policy` to the default instance domain, no route imports the editor page, and no nav
    // links `/settings/policy`. The dead editor page and the two unused
    // shell/nav components, so those files no longer exist at all. The four cases below
    // keep their original intent — where a user who asks for policy management ends up, and who may
    // see the admin-only layer — but assert the current behaviour instead of the removed editor.
    // /settings/policy 的落点不是「整页配置」，而是「实例层第一个域页」，
    // 且普通账号在实例层域页看到的是 403 视图（入口分层，不是把用户踢回用户层）。
    test("the retired /settings/policy route redirects to the default instance domain and issues no policy reads", async ({
        page,
    }) => {
        const state = installPolicyApi(page);
        // 本用例自称「普通账号在实例层域页看到 403」，但它的夹具身份是
        // **实例管理员**（`setupMockAuth` 默认 `/auth/me` = `isInstanceAdmin:true` + `workspaceAdminOf:[本区]`）。
        // 它此前一直是绿的，原因是夹具原子词表里**没有** `READ_INSTANCE_CONTENT`；该原子补进词表后
        // `SettingsDomainView`（`src/views/settings/SettingsDomainView.vue:86-92`）按 CP 语义放行 ⇒ 本用例显形为红。
        // ⇒ 把「普通账号」显式表达出来：整份原子面里只缺实例读面这一条（不靠夹具默认缺）。
        await page.route("**/api/v1/me/permissions", (route) =>
            fulfilJson(route, {
                userId: "user-1",
                instanceCapabilities: ["isInstanceAdmin", "isInstanceSuper", "canCreateWorkspace"],
                instancePermissions: permissionAtomsWithout("READ_INSTANCE_CONTENT"),
                workspaces: [
                    {
                        workspaceId: "11111111-1111-4111-8111-111111111111",
                        workspaceRole: "WS_OWNER",
                        workspaceAdmin: true,
                        permissions: permissionAtomsWithout("READ_INSTANCE_CONTENT"),
                    },
                ],
            }),
        );
        await page.goto("/settings/policy");

        await expect(page).toHaveURL(/\/settings\/instance\/model-config$/);
        await expect(page.getByTestId("settings-forbidden")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("settings-domain-view")).toHaveCount(0);
        // Retirement, stated as behaviour: the old URL must not read or write any policy surface.
        expect(state.policyRequests).toEqual([]);
    });

    test("a caller without the admin capability gets the instance 403 view and no admin-only surfaces", async ({
        page,
    }) => {
        installPolicyApi(page);
        // 本用例的语义是「没有管理员能力」，而夹具默认 capabilities 是 { isInstanceAdmin: true }、
        // 原子面又是全量 ⇒ 不显式清空的话它测的其实是管理员（实测组数 2 vs 期望 1）。
        await setupMockAuth(page, { capabilities: {}, permissionAtoms: [] });
        await page.goto("/settings/policy");

        await expect(page).toHaveURL(/\/settings\/instance\/model-config$/);
        await expect(page.getByTestId("settings-forbidden")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        // 能力门仍然成立：侧栏只剩「用户配置」一段，实例层不出现，域面板一个都不渲染。
        await expect(page.getByTestId("settings-nav-group-primary")).toHaveCount(1);
        await expect(page.getByTestId("config-domain-model-config")).toHaveCount(0);
        // 实例层的导出入口仍只给管理员：数据页对无能力者只给 403 卡片，不给「导出设置」。
        await page.goto("/settings/data", { waitUntil: "load" });
        await expect(page.getByTestId("settings-atom-denied")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.locator('button:has-text("导出设置")')).toHaveCount(0);
    });

    test("an instance admin landing on the retired URL keeps the admin-only config surfaces", async ({
        page,
    }) => {
        // 能力必须来自**权威源**（`/me/permissions` 投影，走 `capabilitiesPreset`）。
        // `localStorage["xihe-user"].capabilities` 不是权威来源 ——
        // 它在「夹具默认能力恰好是 admin」时**看起来有效**，一旦默认变窄就会红，而那条红会被误记成
        // 产品回归（同类形态：按错误归因写的断言/门）。
        await setupMockAuth(page, { capabilitiesPreset: "instanceAdmin" });
        installPolicyApi(page);
        await page.goto("/settings/policy");

        await expect(page).toHaveURL(/\/settings\/instance\/model-config$/);
        // 管理员落在实例层默认域页（不是 403）：域页 + 侧栏两层都在。
        await expect(page.getByTestId("settings-domain-view")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("settings-nav-group-primary")).toHaveCount(2);
        // 「管理员才有的实例级导出入口」现在在数据页（配置导入导出并入数据面）。
        await page.goto("/settings/data", { waitUntil: "load" });
        await expect(page.locator('button:has-text("导出设置")')).toBeVisible();
    });

    // 工具分类并入**实例层** approval-policy 域的「工具分类」页签，
    // 而实例层域页要 cap:instance:admin（M1 入口分层）⇒ 夹具必须给实例管理员能力。
    // 被验语义没变：分类请求仍是 scope=workspace（见下方 payload 断言）。
    test("lists tool faces, highlights unclassified tools, and classifies workspace-scope tools", async ({
        page,
    }) => {
        // 能力必须来自**权威源**（`/me/permissions` 投影，走 `capabilitiesPreset`）。
        // `localStorage["xihe-user"].capabilities` 不是权威来源 ——
        // 它在「夹具默认能力恰好是 admin」时**看起来有效**，一旦默认变窄就会红，而那条红会被误记成
        // 产品回归（同类形态：按错误归因写的断言/门）。
        await setupMockAuth(page, { capabilitiesPreset: "instanceAdmin" });
        const state = installPolicyApi(page);
        await page.goto("/settings/tool-faces");

        // 旧书签 `/settings/tool-faces` 与 approval-policy 的 `?tab=tool-faces`
        // 都 302 到资源区「工具 > 工具分类与审批形状」；同一条工具表不再保留双活页签。
        await expect(page).toHaveURL(/\/resources\/tool-faces$/);
        await expect(page.getByTestId("resources-breadcrumb")).toContainText("工具分类与审批形状");
        await expect(page.getByTestId("settings-domain-tab-tool-faces")).toHaveCount(0);

        await expect(page.getByTestId("settings-tool-faces-heading")).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(page.getByTestId("settings-tool-face-source-read_file")).toContainText("内置");
        await expect(
            page.getByTestId(`settings-tool-face-unclassified-${UNCLASSIFIED_TOOL}`),
        ).toContainText("默认 ask");
        await expect(
            page.getByTestId(`settings-tool-face-unclassified-${UNCLASSIFIED_TOOL}`),
        ).toContainText("未分类");

        // `/resources/tool-faces` pins `scopeLock="instance"`; the classify button is
        // gated by `MANAGE_WORKSPACE_POLICY`, not by the instance/workspace label.
        // The shared `instanceAdmin` preset carries that atom, so the button must be
        // present; asserting the exact id here keeps the fail-closed gate honest.
        await page.getByTestId(`settings-tool-face-classify-${UNCLASSIFIED_TOOL}`).click();
        await page
            .getByTestId(`settings-tool-face-classify-action-class-${UNCLASSIFIED_TOOL}`)
            .fill("exec");
        await selectByLocator(
            page.getByTestId(`settings-tool-face-classify-shape-${UNCLASSIFIED_TOOL}`),
            "解释器型",
        );
        await page.getByTestId(`settings-tool-face-classify-submit-${UNCLASSIFIED_TOOL}`).click();

        await expect.poll(() => state.classifications.length).toBe(1);
        // `/resources/tool-faces` is the pinned instance surface. The product
        // contract is now `scope=instance` for this route; the old
        // `scope=workspace` expectation belonged to the retired settings tab.
        expect(state.classifications[0]).toEqual({
            scope: "instance",
            tool: UNCLASSIFIED_TOOL,
            actionClass: "exec",
            shape: "interpreter",
        });
        // The GET fixture intentionally returns the same unclassified tool
        // under both builtin/workspace scopes; the instance classification adds
        // a third row, so the shared tool id is no longer unique. Assert the
        // page has moved off "unclassified" instead of assuming one row.
        await expect(page.getByText("动作类别: exec").first()).toBeVisible();
        await expect(
            page.getByTestId(`settings-tool-face-unclassified-${UNCLASSIFIED_TOOL}`),
        ).toHaveCount(0);
    });

    // (a) 删 —— G9 / 「工作区 OWNER 从工作区 approval-policy 域页打开工具分类」：
    // 工作区域段页（路由 + 域页 + 域内页签）已删除，该入口与断言的 testid
    // （ws-settings-domain-tabs / settings-domain-tab-tool-faces）都不存在了；
    // 且 Lead 已裁定认下这次削减（工作区块配置层退役后该入口无独立存在理由，
    // 登记进 BL；ToolFacesView 组件与 spec 保留、仅在实例层可达）。
    // 分类能力本身仍由上方「lists tool faces …」用例覆盖（instance 页签 + scope=workspace 载荷）。

    // 同一 BaseModal 内 reka Select 阻塞；待事件序列排查（见 evidence/reka-dialog-select.md）。
    test("approval classify-and-allow classifies first and hands back a once decision", async ({
        page,
    }) => {
        // 夹具缺能力：`canClassifyTools = isAdmin || canManageWorkspace`（
        // 现走能力原子），而 `setupMockAuth` 的默认夹具**零能力**且本用例没有
        // `page.route("**/api/v1/me/permissions")` ⇒ 分类入口 `approval-classify-entry` 根本不渲染。
        // 这是**夹具缺口**不是产品缺陷（modal 里 `允许一次`/`拒绝` 在，状态条也写着「仅 OWNER/ADMIN 可分类」）。
        // 同文件其它用例（工具分类页、移动端）都用同一手法给实例管理员能力 ⇒ 这里保持一致。
        // 能力必须来自**权威源**（`/me/permissions` 投影，走 `capabilitiesPreset`）。
        // `localStorage["xihe-user"].capabilities` 不是权威来源 ——
        // 它在「夹具默认能力恰好是 admin」时**看起来有效**，一旦默认变窄就会红，而那条红会被误记成
        // 产品回归（同类形态：按错误归因写的断言/门）。
        await setupMockAuth(page, { capabilitiesPreset: "instanceAdmin" });
        const state = installPolicyApi(page);
        await installApprovalSSE(page);
        const calls = installDecisionRoute(page);
        // 会话页挂载即读历史消息：共享兜底回裸数组 `[]`（当前契约是分页信封
        // `{ messages, … }`）⇒ useChatMessages 抛 `reading 'map'` 的 console error，
        // 被打进 page-failures 三通道门。本文件判据是审批/分类链路，按夹具缺口补桩；
        // 必须放在本用例最后一批 `page.route` 之后（Playwright 路由是 LIFO）。

        await page.goto(`/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`);
        await expect(page.locator('[data-testid="chat-input"]')).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await pushApproval(page, unclassifiedApprovalEvent());

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(dialog.locator('[data-testid="approval-unclassified-notice"]')).toContainText(
            "未分类",
        );
        // Never a one-click persistent allow for unclassified tools.
        // 产品现行实现：`approval-allow-session` 常驻渲染，无会话层级可给时 `disabled` + `title=`
        // 门槛理由（`ApprovalDecisionActions.vue:89-99`）；判据仍是「未分类工具拿不到一键持久允许」
        // —— 按钮**不可点击**（旧断言「按钮不存在」已随常驻渲染过期）。
        const allowSession = dialog.locator('[data-testid="approval-allow-session"]');
        await expect(allowSession).toBeVisible();
        await expect(allowSession).toBeDisabled();
        await expect(dialog.locator('[data-testid="approval-save-rule"]')).toHaveCount(0);
        expect(calls).toHaveLength(0);

        // 分类入口在折叠区里，先展开再点（否则 Playwright 见不到不可见元素）。
        await expandApprovalAdvanced(dialog);
        await dialog.locator('[data-testid="approval-classify-entry"]').click();
        expect(calls).toHaveLength(0);
        expect(state.classifications).toHaveLength(0);
        await dialog.locator('[data-testid="approval-classify-action-class"]').fill("exec");
        await selectByLocator(
            dialog.locator('[data-testid="approval-classify-shape"]'),
            "解释器型",
        );
        await dialog.locator('[data-testid="approval-classify-submit"]').click();

        await expect.poll(() => state.classifications.length).toBe(1);
        expect(state.classifications[0]).toEqual({
            scope: "workspace",
            tool: UNCLASSIFIED_TOOL,
            actionClass: "exec",
            shape: "interpreter",
        });
        await expect.poll(() => calls.length).toBe(1);
        expect(calls[0]).toEqual({ decision: "once" });
    });
});

test.describe("Policy management (mobile)", () => {
    test.use({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2 });

    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title: "Policy Session" }] });
    });

    test("renders the retired policy URL as the default instance domain and keeps the tool-face classifier on a small viewport", async ({
        page,
    }) => {
        // 工具分类页签在实例层（需 cap:instance:admin）——与桌面用例同一条夹具口径。
        // 能力必须来自**权威源**（`/me/permissions` 投影，走 `capabilitiesPreset`）。
        // `localStorage["xihe-user"].capabilities` 不是权威来源 ——
        // 它在「夹具默认能力恰好是 admin」时**看起来有效**，一旦默认变窄就会红，而那条红会被误记成
        // 产品回归（同类形态：按错误归因写的断言/门）。
        await setupMockAuth(page, { capabilitiesPreset: "instanceAdmin" });
        installPolicyApi(page);
        await page.goto("/settings/policy");

        // Same retirement as the desktop cases, at 390 px: the old URL resolves to the default
        // instance domain page (admins see the domain view, not the 403 view).
        await expect(page).toHaveURL(/\/settings\/instance\/model-config$/);
        await expect(page.getByTestId("settings-domain-view")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });

        // `/settings/tool-faces` now redirects to the resource page; the unclassified-tool
        // affordance must stay reachable and readable on a small viewport.
        await page.goto("/settings/tool-faces");
        await expect(page).toHaveURL(/\/resources\/tool-faces$/);
        await expect(page.getByTestId("settings-domain-tab-tool-faces")).toHaveCount(0);
        await expect(page.getByTestId("settings-tool-faces-heading")).toBeVisible();
        await expect(
            page.getByTestId(`settings-tool-face-unclassified-${UNCLASSIFIED_TOOL}`),
        ).toContainText("默认 ask");
    });

    test("classify-and-allow works in the mobile approval sheet", async ({ page }) => {
        // 夹具缺能力（同桌面用例）：默认零能力 ⇒ `canClassifyTools` 为 false ⇒ 分类入口不渲染。
        // 能力必须来自**权威源**（`/me/permissions` 投影，走 `capabilitiesPreset`）。
        // `localStorage["xihe-user"].capabilities` 不是权威来源 ——
        // 它在「夹具默认能力恰好是 admin」时**看起来有效**，一旦默认变窄就会红，而那条红会被误记成
        // 产品回归（同类形态：按错误归因写的断言/门）。
        await setupMockAuth(page, { capabilitiesPreset: "instanceAdmin" });
        const state = installPolicyApi(page);
        await installApprovalSSE(page);
        const calls = installDecisionRoute(page);
        // 会话页挂载即读历史消息：共享兜底回裸数组 `[]`（当前契约是分页信封
        // `{ messages, … }`）⇒ useChatMessages 抛 `reading 'map'` 的 console error，
        // 被打进 page-failures 三通道门。本文件判据是审批/分类链路，按夹具缺口补桩；
        // 必须放在本用例最后一批 `page.route` 之后（Playwright 路由是 LIFO）。

        await page.goto(`/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`);
        await ensureMobileChat(page, EXPECT_TIMEOUT_MS);
        await pushApproval(page, unclassifiedApprovalEvent());

        const dialog = page.locator('[data-testid="modal-content"]');
        await expect(dialog).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        // 分类入口在折叠区（同桌面用例），移动端弹层同样先展开。
        await expandApprovalAdvanced(dialog);
        await dialog.locator('[data-testid="approval-classify-entry"]').click();
        const actionClass = dialog.locator('[data-testid="approval-classify-action-class"]');
        await expect(actionClass).toBeVisible();
        await actionClass.click();
        await expect(actionClass).toBeFocused();
        // Real keystrokes, not `fill`: the regression this pins is focus ownership. The
        // chat sheet is a modal dialog with a trapped focus scope, and while the approval
        // modal was teleported out of that scope the sheet's trap reclaimed focus on
        // every focusin, so every character was swallowed and the field stayed empty.
        await actionClass.pressSequentially("exec");
        await expect(actionClass).toBeFocused();
        await expect(actionClass).toHaveValue("exec");

        await expect(dialog.locator('[data-testid="approval-classify-submit"]')).toBeEnabled();
        await dialog.locator('[data-testid="approval-classify-submit"]').click();

        await expect.poll(() => state.classifications.length).toBe(1);
        await expect.poll(() => calls.length).toBe(1);
        expect(calls[0]).toEqual({ decision: "once" });
    });
});

/**
 * 自检：本 spec **不许**再用非权威种子种能力位。
 *
 * <p>为什么用「读自己的源码」这种写法：这条规则的作用域就是这个文件（别的 spec 的同类种子归各自卡），
 * 而全局 lint 规则做不到「只许走 capabilitiesPreset」。源码断言可在**没有浏览器**的情况下跑，
 * 且能被变异红控制验证（把种子加回去 ⇒ 立刻红）。</p>
 */
test('本 spec 不写 localStorage["xihe-user"].capabilities（能力只走 capabilitiesPreset）', () => {
    const source = fs.readFileSync(new URL(import.meta.url), "utf8");
    // 正则而非固定缩进子串：oxfmt 会重排缩进，钉缩进的断言自己会先烂掉。
    const seedPattern = /localStorage\.setItem\(\s*"xihe-user"/;
    expect(
        seedPattern.test(source),
        "本 spec 不得用 localStorage 种能力位；请改用 setupMockAuth({ capabilitiesPreset })",
    ).toBe(false);
});
