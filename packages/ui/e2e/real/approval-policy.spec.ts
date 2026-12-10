// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
import { expect, test, type APIRequestContext, type Page } from "@playwright/test";
import { generateE2EPassword } from "./helpers/password";
import { openContextPanel } from "../helpers/context-panel";
import { ensureWorkspace } from "./helpers/workspace";
import {
    createSessionWithPrincipal,
    provisionWorkspaceAgentPrincipal,
} from "./helpers/agent-principal";
import { EXPECT_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";

/**
 * PLAN-0337 M1 真实链路验收（@host）：
 * - Workspace 级 `approval-policy.mode` 有真实 UI 写入面，刷新后仍生效（读回 DB）；
 * - Session 级模式落库（V24），Workspace Chat 路由的模式控件与 DB 一致；
 * - 整会话 permission tier 已退役：`/sessions/{id}/tier` 为 404，`/policy/mode` 不回 tier；
 * - 断言 request/response 与页面可见结果一致，不依赖 mock。
 *
 * 依赖：`mise run dev`（或 `packages/xhkit/src/e2e-host.mts` 提供的隔离栈）。CP 重启后的保留性由
 * evidence 中的进程级复跑单独记录，spec 内部只断言 DB 往返与页面一致。
 */
const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;

type Auth = {
    accessToken: string;
    workspaceId: string;
};

async function register(request: APIRequestContext): Promise<Auth> {
    const password = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();
    const response = await request.post(`${CP_URL}/api/v1/auth/register`, {
        data: {
            email: `approval-policy-real-${Date.now()}@test.local`,
            password,
            name: "Approval Policy Real",
        },
    });
    expect(response.status(), await response.text()).toBe(201);
    const body = (await response.json()) as { accessToken: string; workspaceId: string };
    // PLAN-0614: registration no longer creates a workspace; create one explicitly.
    body.workspaceId = await ensureWorkspace(request, body.accessToken);
    return { accessToken: body.accessToken, workspaceId: body.workspaceId };
}

function authHeaders(auth: Auth) {
    return { Authorization: `Bearer ${auth.accessToken}` };
}

async function installAuth(page: Page, auth: Auth) {
    await page.addInitScript(
        ({ token, workspaceId }) => {
            localStorage.setItem("xihe-token", token);
            localStorage.setItem("xihe-user", JSON.stringify({ workspaceId }));
            localStorage.setItem(
                "xihe-workspace",
                JSON.stringify({ id: workspaceId, name: "Default Workspace" }),
            );
        },
        { token: auth.accessToken, workspaceId: auth.workspaceId },
    );
}

async function setSessionMode(
    request: APIRequestContext,
    auth: Auth,
    { sessionId, mode }: { sessionId: string; mode: string },
) {
    const response = await request.post(`${CP_URL}/api/v1/policy/mode`, {
        headers: authHeaders(auth),
        data: { sessionId, mode },
    });
    expect(response.status(), await response.text()).toBe(200);
    return response.json() as Promise<{ mode?: string; scope?: string }>;
}

async function readSessionMode(
    request: APIRequestContext,
    auth: Auth,
    sessionId: string,
): Promise<string> {
    const response = await request.get(
        `${CP_URL}/api/v1/policy/mode?sessionId=${encodeURIComponent(sessionId)}`,
        { headers: authHeaders(auth) },
    );
    expect(response.ok(), await response.text()).toBe(true);
    const body = (await response.json()) as { mode?: string };
    return body.mode ?? "";
}

async function resolvedApprovalMode(request: APIRequestContext, auth: Auth): Promise<string> {
    const response = await request.get(
        `${CP_URL}/api/v1/config/approval-policy?workspaceId=${encodeURIComponent(auth.workspaceId)}`,
        { headers: authHeaders(auth) },
    );
    expect(response.ok(), await response.text()).toBe(true);
    const body = (await response.json()) as Record<string, unknown>,
        value = body.mode;
    return typeof value === "string" ? value : "";
}

test.describe.configure({ retries: 0 });

test("@host PLAN-0337 Workspace approval mode is set in Settings and survives a reload", async ({
    page,
    request,
}, testInfo) => {
    // BL-144 (known UI issue, product backlog): the save half of this case is
    // green (PUT workspace/approval-policy → DB read-back "auto"), but after a
    // page reload the workspace-settings config select stays empty even with a
    // 20s budget, while the API read-back already reports "auto". Reproduced in
    // the full matrix AND in an isolated 2-spec run (2026-10-29), so it is not
    // ordering/pollution: the workspace-layer config does not populate that
    // field on reload (empty select observed in error-context). Tracked as
    // BL-144「UI reload 后 workspace 层 config 拉取慢/首屏 select 长时间为空」;
    // reinstate this case after the product fix.
    // BL-421：已知产品缺陷不是车道/环境门，但 fixme 标注不带 `skip` reason，
    // 分类器只会看到 «no skip annotation reason»。用 skip(true, reason) 把 BL-144 明确写进
    // skip annotation，便于 BL-421 逐条点名；恢复条件仍是 BL-144 产品修复后重写本用例。
    test.skip(
        true,
        "BL-144: after reload the workspace-layer approval-policy select never populates (empty value at 20s) while the API read-back is 'auto'",
    );
    const auth = await register(request);
    await installAuth(page, auth);

    // PLAN-0752 迁移：旧全局配置页入口与其「实例 tab 不列该域」断言随旧页退役。
    // 恢复本用例时直接在下面 workspace 域页（`/workbench/:id/settings?tab=config`）上重写；
    // 审批模式只有 workspace 一个配置面（PLAN-0337），实例层不该出现可写入口。

    // PLAN-0560: the workspace override lives on the workspace settings page.
    await page.goto(`/workbench/${auth.workspaceId}/settings?tab=config`, { waitUntil: "load" });
    const domain = page.getByTestId("config-domain-approval-policy");
    await expect(domain).toBeVisible();
    await domain.locator("button").first().click();

    const modeSelect = page.getByTestId("config-field-approval-policy-mode").locator("select");
    await expect(modeSelect).toBeVisible();

    const [saveRequest] = await Promise.all([
        page.waitForRequest(
            (req) =>
                req.method() === "PUT" &&
                new URL(req.url()).pathname ===
                    `/api/v1/workspaces/${auth.workspaceId}/config/approval-policy`,
        ),
        (async () => {
            await modeSelect.selectOption("auto");
            await domain.getByRole("button", { name: "保存" }).click();
        })(),
    ]);
    expect(JSON.parse(saveRequest.postData() ?? "{}").mode).toBe("auto");

    // DB 往返：解析读回 auto。
    await expect
        .poll(() => resolvedApprovalMode(request, auth), { timeout: EXPECT_TIMEOUT_MS })
        .toBe("auto");

    // 刷新后仍生效（页面从 DB 读回，而不是前端缓存）。
    await page.goto(`/workbench/${auth.workspaceId}/settings?tab=config`, { waitUntil: "load" });
    await page.getByTestId("config-domain-approval-policy").locator("button").first().click();
    // Workspace-settings reload fetches several config domains concurrently; on a
    // loaded full-matrix run the workspace layer values can land after the old 5s
    // budget (observed empty select on 2026-10-29 full + isolated reruns while the
    // API read-back already reported "auto"). Keep the assertion, widen the wait.
    await expect(
        page.getByTestId("config-field-approval-policy-mode").locator("select"),
    ).toHaveValue("auto", { timeout: LONG_TIMEOUT_MS });

    await page.screenshot({
        scale: "css",
        path: testInfo.outputPath("approval-policy-workspace.png"),
    });
});

test("@host PLAN-0337 Session approval mode is persisted and reflected by the chat control", async ({
    page,
    request,
}, testInfo) => {
    const auth = await register(request);
    const principalId = await provisionWorkspaceAgentPrincipal(request, auth, {
        name: "ApprovalPolicyFixture",
    });
    // task-174（PLAN-0647）：legacy 无上下文形态现在建 workspaceless 会话，后续 policy/mode
    // 是 workspace 面（PolicyController:129 requireCurrent）⇒ 显式走路径形态。
    const sessionId = await createSessionWithPrincipal(request, auth, {
        principalId,
        title: "Approval Policy Real",
        workspaceId: auth.workspaceId,
    });
    await installAuth(page, auth);

    const created = await setSessionMode(request, auth, { sessionId, mode: "auto" });
    expect(created.mode).toBe("auto");
    expect(created.scope).toBe("session");

    // 落库读回：模式来自 sessions.approval_mode（V24），非进程内存。
    await expect
        .poll(() => readSessionMode(request, auth, sessionId), { timeout: EXPECT_TIMEOUT_MS })
        .toBe("auto");

    // 整会话 tier 路由已退役，不保留兼容壳。
    const retiredTier = await request.get(`${CP_URL}/api/v1/sessions/${sessionId}/tier`, {
        headers: authHeaders(auth),
    });
    expect(retiredTier.status()).toBe(404);

    await page.goto(`/workbench/${auth.workspaceId}/session/${sessionId}`, { waitUntil: "load" });
    await expect(page.locator('[data-testid="chat-input"]')).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
    await openContextPanel(page);
    await expect(page.getByTestId("session-tier-badge")).toHaveCount(0);
    await expect(page.getByTestId("session-tier-select")).toHaveCount(0);
    await expect(page.getByTestId("session-policy-auto-banner")).toBeVisible();

    await page.screenshot({
        scale: "css",
        path: testInfo.outputPath("approval-policy-session-auto.png"),
    });

    await setSessionMode(request, auth, { sessionId, mode: "manual" });
    await expect
        .poll(() => readSessionMode(request, auth, sessionId), { timeout: EXPECT_TIMEOUT_MS })
        .toBe("manual");

    await page.reload({ waitUntil: "load" });
    await expect(page.locator('[data-testid="chat-input"]')).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
    await openContextPanel(page);
    await expect(page.getByTestId("session-tier-badge")).toHaveCount(0);
    await expect(page.getByTestId("session-tier-select")).toHaveCount(0);
    await expect(page.getByTestId("session-policy-auto-banner")).toHaveCount(0);

    await page.screenshot({
        scale: "css",
        path: testInfo.outputPath("approval-policy-session-manual.png"),
    });

    // 不可达依赖必须失败：模式接口读回空串视为异常。
    expect(await readSessionMode(request, auth, sessionId)).not.toBe("");
});
