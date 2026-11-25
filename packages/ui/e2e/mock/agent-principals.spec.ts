import { expect, test } from "./helpers/mock-test";
import { setupMockAuth } from "./helpers/auth";
import { ACTION_TIMEOUT_MS } from "../timeouts";

/**
 * task-1134：task-1010（用户 2026-11-24 裁定 A）已把 `/members` 里的独立「智能体主体」区块
 * 删除，只保留一个去「设置 → 平台智能体」的轻量入口（`org-members-agents-link`）。
 *
 * <p>旧 spec（PLAN-0750 M3）断言的 `agent-principals-panel` / `agent-principals-empty` /
 * `agent-principals-create-*` 现在没有任何路由挂载 —— 组件文件仍在，但已不是可达界面。
 * 因此这里改钉**当前 IA**：成员页能到达平台智能体页、旧区块不再渲染。</p>
 *
 * <p>平台智能体的创建契约（不同端点 `/instance/agent-principals`）由
 * `task430-instance-agent-create-contract.spec.ts` 与 `task431-instance-agent-whitelist.spec.ts`
 * 覆盖；旧的用户级创建 U1 网络断言随 UI 移除失效，不能靠改选择器保留。</p>
 */
test.describe("agent-principals entry after task-1010", () => {
    test.use({ viewport: { width: 1440, height: 900 } });

    test("members page links to the platform agents page without the removed panel", async ({
        page,
    }) => {
        await setupMockAuth(page);
        await page.route("**/api/v1/me/permissions", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    userId: "user-1",
                    instanceCapabilities: [],
                    instancePermissions: [],
                    workspaces: [],
                }),
            }),
        );
        await page.route("**/api/v1/instance/agent-principals", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ agents: [], count: 0 }),
            }),
        );

        await page.goto("/members");

        // 当前宿主页仍在；旧的独立区块必须**不在**（防止有人把已删形态加回来）。
        await expect(page.getByTestId("org-members-page")).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(page.getByTestId("agent-principals-panel")).toHaveCount(0);

        const link = page.getByTestId("org-members-agents-link");
        await expect(link).toBeVisible();
        await expect(link).toContainText("平台智能体属于整个实例");

        await link.getByRole("link").click();
        await expect(page).toHaveURL(/\/settings\/instance\/agent-principals$/);
        await expect(page.getByTestId("settings-instance-agents")).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
    });
});
