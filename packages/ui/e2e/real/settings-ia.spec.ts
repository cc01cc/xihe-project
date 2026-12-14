// timeout-exempt: settings smoke only
import { expect, test, type APIRequestContext, type Page } from "@playwright/test";
import { generateE2EPassword } from "./helpers/password";
import { ensureWorkspace } from "./helpers/workspace";

/**
 * 真栈部分：
 *
 * `/settings/*`（实例/用户层）**不渲染** AppLayout 的工作区 <Sidebar>。
 *   组件真实 testid 是 `sidebar`
 *   （src/components/sidebar/Sidebar.vue:183）——本 spec 按真实 testid 断言。
 * - 工作区域段深链：`/workspace/:id/settings/:domain` 与域段 404 都不存在。
 * 真栈取样：375×812 抽屉可开合 + 无横向滚动；截图留档，比较判定留 Linux 轮
 *   （expectPlatformScreenshot 在非 Linux 是空操作，helpers/visual.ts:16）。
 *
 * 依赖：`packages/xhkit/src/e2e-host.mts`（或 `mise run dev`）提供的真实 CP；mock 车道另有
 * mock 车道的 settings-ia spec 覆盖同一判据的静态面。
 */
const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;
type Auth = { accessToken: string; workspaceId: string };

async function register(request: APIRequestContext): Promise<Auth> {
    const password = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();
    const response = await request.post(`${CP_URL}/api/v1/auth/register`, {
        data: {
            email: `settings-ia-real-${Date.now()}@test.local`,
            password,
            name: "Settings IA Real",
        },
    });
    expect(response.status(), await response.text()).toBe(201);
    const body = (await response.json()) as { accessToken: string };
    const workspaceId = await ensureWorkspace(request, body.accessToken);
    return { accessToken: body.accessToken, workspaceId };
}

async function installAuth(page: Page, auth: Auth): Promise<void> {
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

test.describe.configure({ retries: 0 });

test("@host PLAN-0752 V10 settings pages render without the workspace sidebar", async ({
    page,
    request,
}) => {
    const auth = await register(request);
    await installAuth(page, auth);
    for (const url of ["/settings/user/rag", "/settings/user/model-config"]) {
        await page.goto(url);
        await expect(page.getByTestId("settings-layer-header")).toBeVisible();
        await expect(page.getByTestId("settings-layer-title")).toBeVisible();
        // 判据本体：/settings/* 壳里 0 份工作区 <Sidebar>。
        await expect(page.getByTestId("sidebar")).toHaveCount(0);
        // 设置区左栏在（层进 URL 的导航没有丢）。
        await expect(page.getByTestId("settings-sidebar")).toBeVisible();
    }
});

// 工作区域段深链（`/workspace/:id/settings/:domain`、单域页、域 404）不存在；
// 工作区设置页的存活面由 mock 车道的
// `legacy ?tab= form still renders every surviving tab container` 覆盖。

// 纯移动布局断言由 mock 车道持有
// （`settings-ia` / `settings-ui-contract`）。
// 本文件保留真栈 health smoke（`config/w3-keypath.txt` 已随 W3 关键路径清单退役删除，勿再新增引用）。
