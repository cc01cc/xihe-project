// timeout-exempt: long E2E step(s) run at LONG_TIMEOUT_MS (default 30 s)
import { expect, test, type APIRequestContext, type Page } from "@playwright/test";
import { generateE2EPassword } from "./helpers/password";
import { ensureWorkspace } from "./helpers/workspace";
import { LONG_TIMEOUT_MS } from "../timeouts";

/**
 * 设置信息架构：redirect 与矩阵外组合的真链路收口。
 *
 * <p>覆盖范围：全局旧路径 redirect 与「层×域矩阵外组合 404 + 零工作区层请求」。
 * `/settings/*` 下工作区 Sidebar count 0、工作区域段深链与移动端判据由 `settings-ia.spec.ts`
 * 覆盖，判据不重叠；重复断言只会拉长真栈窗口，不增加覆盖面。</p>
 *
 * <p>工作区配置 tab：`?tab=config` 与 `ws-settings-tab-config` / `ws-settings-config`
 * 两个 testid 都存在（配置 tab 按 **per-workspace 层**提供）；`ws-settings-domain-` 系列
 * 域段页不存在。真栈对这条 tab 的覆盖在 `approval-policy.spec.ts:128,155`（走到该 tab 上再做
 * 审批断言），「`?tab=config` 能进、落点正确」由 mock 车道钉住。</p>
 *
 * <p>判据：
 * `/settings/config`、`/settings/policy` 两条全局旧路径都能到达实例层默认域（断言最终 URL 与落点）。
 * 矩阵不存在的组合（此处 `/settings/user/logging`，logging 只在实例层）⇒ 404 视图，
 *   且不请求该组合的配置。</p>
 *
 * <p>「零请求」口径**收窄到工作区层**，原因不是放宽而是避免误判：
 * /settings 壳内其它组件会拉 user/instance 层域配置，它们与本页 404 判定无关；字面
 * 「零 /config/ 请求」在真栈必然红。</p>
 *
 * <p>收窄方式比 mock 更精确：mock 只比较 pathname 的 `/config/workspace/` 前缀，而工作区层
 * 的**读**路径是 `GET /api/v1/config/<domain>?layer=workspace`（stores/config.ts:277）——层在
 * query 里，pathname 永远不含 `/config/workspace/`。若照抄该写法，这条断言对真实读请求恒真
 * （假绿）。本文件因此同时接受两种形态：显式 `/config/workspace/<domain>` 写路径与
 * `?layer=workspace` 读路径。另加一条更精确的「不得请求矩阵外的 `/config/logging` 本身」。</p>
 *
 * <p>依赖：`scripts/e2e-host.mjs`（`mise run test:e2e:host`）提供的真实 CP + UI。
 * 只有实例层用例需要管理员（凭据由 e2e-host 以 `XIHE_E2E_ADMIN_PASSWORD` 注入）；
 * 工作区页与 404 用例用新注册账号自带的工作区，
 * 避免「管理员不是首个工作区成员」这类与判据无关的耦合（同 approval-policy.spec.ts）。</p>
 *
 * <p>本文件在 mock 车道不运行（mock 侧同判据由 mock 车道的 settings-ia spec 承担）。</p>
 */
const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;
const ADMIN_EMAIL = "admin@xihe.local";

/** 实例层默认域页 = 矩阵第一个域（settingsIa.ts#defaultLayerPath ⇒ INSTANCE_DOMAINS[0]）。 */
const DEFAULT_INSTANCE_DOMAIN_PATH = "/settings/instance/model-config";

/**
 * 实例层用例**不需要工作区**（/settings/* 走 SettingsLayout，不经 AppLayout）：只要 token + CP
 * 投影的 `user`。刻意**不调 ensureWorkspace** —— 管理员列 /workspaces 会拿到**别人**的第一个
 * 工作区，把与判据无关的成员关系/工作区上下文拉进来只会制造无关红点。
 */
type AdminAuth = {
    accessToken: string;
    user: Record<string, unknown>;
    workspaceId?: string;
};
type OwnerAuth = { accessToken: string; workspaceId: string };

async function loginAsAdmin(request: APIRequestContext): Promise<AdminAuth> {
    const password = process.env.XIHE_E2E_ADMIN_PASSWORD ?? "";
    expect(password, "XIHE_E2E_ADMIN_PASSWORD must be provided by e2e-host").not.toBe("");
    const login = await request.post(`${CP_URL}/api/v1/auth/login`, {
        data: { identifier: ADMIN_EMAIL, password },
    });
    expect(login.ok(), await login.text()).toBe(true);
    const body = (await login.json()) as {
        accessToken: string;
        user: Record<string, unknown>;
        workspaceId?: string | null;
    };
    return {
        accessToken: body.accessToken,
        user: body.user,
        workspaceId: body.workspaceId ?? undefined,
    };
}

/** 新注册账号 + 它自己的工作区：工作区页/成员判据不依赖「管理员是否是成员」。 */
async function registerOwner(request: APIRequestContext): Promise<OwnerAuth> {
    const password = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();
    const response = await request.post(`${CP_URL}/api/v1/auth/register`, {
        data: {
            email: `settings-ia-redirects-${Date.now()}@test.local`,
            password,
            name: "Settings IA Redirects",
        },
    });
    expect(response.status(), await response.text()).toBe(201);
    const body = (await response.json()) as { accessToken: string };
    // Registration does not create a workspace; create one explicitly.
    const workspaceId = await ensureWorkspace(request, body.accessToken);
    return { accessToken: body.accessToken, workspaceId };
}

/**
 * 注入登录态。实例层页需要管理员能力位，所以管理员用例必须带 login 响应里的 `user`
 * （capabilities 由 CP 投影，不在前端自造）；普通账号只需要 token + 当前工作区。
 */
async function installAdminAuth(page: Page, admin: AdminAuth): Promise<void> {
    await page.addInitScript(
        ({ token, user, workspaceId }) => {
            localStorage.setItem("xihe-token", token);
            localStorage.setItem("xihe-user", JSON.stringify(user));
            // 登录响应没带工作区时**不写**这个键：塞个假 id 只会让壳去拉一个不存在的工作区。
            if (workspaceId) {
                localStorage.setItem(
                    "xihe-workspace",
                    JSON.stringify({ id: workspaceId, name: "E2E" }),
                );
            }
        },
        { token: admin.accessToken, user: admin.user, workspaceId: admin.workspaceId },
    );
}

async function installOwnerAuth(page: Page, owner: OwnerAuth): Promise<void> {
    await page.addInitScript(
        ({ token, workspaceId }) => {
            localStorage.setItem("xihe-token", token);
            localStorage.setItem("xihe-user", JSON.stringify({ workspaceId }));
            localStorage.setItem(
                "xihe-workspace",
                JSON.stringify({ id: workspaceId, name: "Default Workspace" }),
            );
        },
        { token: owner.accessToken, workspaceId: owner.workspaceId },
    );
}

test.describe.configure({ retries: 0 });

test("@host PLAN-0752 V2 两条旧设置路径重定向到实例层默认域", async ({ page, request }) => {
    const admin = await loginAsAdmin(request);
    await installAdminAuth(page, admin);

    for (const legacyPath of ["/settings/config", "/settings/policy"]) {
        await page.goto(legacyPath);
        // 判据本体：最终 URL = 实例层默认域（不是旧页、不是 404 兜底）。
        await expect(page, `${legacyPath} must redirect to the layer-in-URL form`).toHaveURL(
            new RegExp(`${DEFAULT_INSTANCE_DOMAIN_PATH}$`),
            { timeout: LONG_TIMEOUT_MS },
        );
        await expect(page.getByTestId("settings-layer-header")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await expect(page.getByTestId("settings-layer-title")).toBeVisible();
        // 落点不是 404：redirect 目标必须在矩阵里。
        await expect(page.getByTestId("settings-not-found")).toHaveCount(0);
        // 旧路径不得作为可点入口回流到左栏（mock 车道同判据）。
        await expect(page.locator(`a[href="${legacyPath}"]`)).toHaveCount(0);
    }
});

// 工作区配置 tab：`ws-settings-tab-config` 与 `ws-settings-config` 两个 testid 存在，
// 现存页签是 `general|config`；`ws-settings-domain-` 系列域段页不存在。
// 现状判据在 mock 车道：
//   - mock 车道的 settings-ia spec —— 两个 testid 的存在/不挂载 + 防复活守卫
//   - `config-settings.spec.ts:225,236` —— `?tab=config` 的直接进入与高亮
// 真栈侧对这条 tab 不再加用例：`approval-policy.spec.ts:128,155` 已走到 `?tab=config`（当审批
// 断言的前置），「`?tab=config` 落点 = 配置页签且高亮」由 mock 车道判据覆盖（见文件头）。

test("@host PLAN-0752 V3 用户层矩阵外组合 404 且不发工作区层配置请求", async ({
    page,
    request,
}) => {
    const owner = await registerOwner(request);
    await installOwnerAuth(page, owner);

    // 在导航之前挂监听，确保把首个请求也收进来。
    // 收 **full URL** 而不是 pathname：工作区层的**读**形态是
    // `GET /api/v1/config/<domain>?layer=workspace`（stores/config.ts:277），层在 query 里；
    // 只比较 pathname 会让「零工作区层请求」永远恒真 —— 那是假绿，不是判据。
    const configRequestUrls: string[] = [];
    page.on("request", (outgoing) => {
        const url = outgoing.url();
        if (!url.includes("/api/v1/config/")) return;
        configRequestUrls.push(url);
    });

    // logging 在 INSTANCE_DOMAINS 里但不在 LAYER_DOMAINS.user（stores/config.ts:31-44 / 87-99）
    // ⇒ 该「层×域」组合根本不注册路由，落到 /settings 的 404 兜底（router/index.ts:181-188）。
    await page.goto("/settings/user/logging");
    await expect(page.getByTestId("settings-not-found")).toBeVisible({ timeout: LONG_TIMEOUT_MS });

    // 仍是设置区壳（左栏在），只是内容区是 404 —— 区别于白屏/静默空页。
    await expect(page.getByTestId("settings-sidebar")).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    // 用户层左栏的模型配置组 id 是 `model-config`
    // （SettingsSidebar.vue:530 生成 `settings-nav-domain-user-${item.id}`；组 id 见
    // src/lib/settingsIa.ts:186；单测 SettingsSidebar.spec.ts:164 亦断言 `…-user-model-config`）。
    await expect(page.getByTestId("settings-nav-domain-user-model-config")).toBeVisible();
    // 矩阵外的条目不得出现在左栏（附带判据；左栏快照是另一条）。
    await expect(page.getByTestId("settings-nav-domain-user-logging")).toHaveCount(0);
    // 零工作区层配置请求（口径收窄见文件头：排除 user/instance 层，壳内其它组件会拉）。
    // 两种形态都算：显式路径 `/config/workspace/<domain>`（写路径，stores/config.ts:321）
    // 与读路径的 `?layer=workspace` query。只认前者会漏掉本页最可能出现的读请求。
    expect(
        configRequestUrls.filter(
            (requestUrl) =>
                requestUrl.includes("/config/workspace/") ||
                /[?&]layer=workspace(&|$)/.test(requestUrl),
        ),
        "404 域段不得发工作区层 /config 请求",
    ).toEqual([]);
    // 更精确的一条：不得请求这个矩阵外的域本身（`/config/logging` 与 `/config/logging/meta` 都算）。
    expect(
        configRequestUrls.filter((requestUrl) => requestUrl.includes("/config/logging")),
        "矩阵外组合不得请求该域配置",
    ).toEqual([]);
});
