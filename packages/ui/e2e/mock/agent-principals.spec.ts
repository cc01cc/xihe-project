import { expect, test } from "./helpers/mock-test";
import { setupMockAuth } from "./helpers/auth";
import { ACTION_TIMEOUT_MS } from "../timeouts";

/**
 * task-1450 / task-1471：智能体主体统一为组织成员。
 *
 * <p>`/settings/instance/agent-principals` 及其独立面板已删除；实例主体的创建、模型、
 * 技能与详情都在组织成员页 `/members`。本 spec 保留旧用例的防回流意图：独立主体面板
 * 不得复活，同时智能体必须在合并成员表里可见且可进入当前创建入口。</p>
 */
test.describe("agent-principals entry after unified member IA", () => {
    test.use({ viewport: { width: 1440, height: 900 } });

    test("agents are organization members and the removed instance panel stays absent", async ({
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
        await page.route("**/api/v1/org-units**", (route) => {
            const pathname = new URL(route.request().url()).pathname;
            const body = pathname.endsWith("/members")
                ? {
                      members: [
                          {
                              memberKind: "agent_principal",
                              memberId: "agent-1",
                              orgUnitId: "unit-root",
                              displayName: "编码助手",
                              origin: "USER",
                          },
                      ],
                  }
                : {
                      nodes: [
                          {
                              id: "unit-root",
                              name: "默认组织",
                              parentId: null,
                              depth: 0,
                              hasChildren: false,
                          },
                      ],
                  };
            return route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify(body),
            });
        });
        await page.route("**/api/v1/bindings**", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ scopeType: "instance", scopeId: null, bindings: [] }),
            }),
        );
        await page.route("**/api/v1/presets**", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: "[]",
            }),
        );

        await page.goto("/members");

        await expect(page.getByTestId("org-members-page")).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(page.getByTestId("agent-principals-panel")).toHaveCount(0);
        await expect(page.getByTestId("org-member-table")).toBeVisible();
        await expect(page.getByTestId("org-member-kind-agent-1")).toContainText("智能体");
        await expect(page.getByTestId("org-member-open-agent-1")).toContainText("编码助手");
        await expect(page.getByTestId("org-member-add-new")).toBeVisible();
        await expect(page).toHaveURL(/\/members$/);
    });
});
