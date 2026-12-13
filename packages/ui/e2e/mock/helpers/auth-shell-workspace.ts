/**
 * 页面壳桩③：工作区读面（jobs/environment/git-status/定时任务/成员/凭据）。 注册位置保持在兜底路由之后（LIFO 语义见 auth.ts 头注释）。
 *
 * <p>由 `helpers/auth.ts` 拆分而来；入口与注册顺序的说明见 auth.ts 头注释。
 */
import {
    mockWorkspaceEnvironment,
    mockWorkspaceJobs,
} from "../../../src/preview/mock/data/workspaceEnvironment";
import { type Page } from "@playwright/test";
import { MOCK_WORKSPACE_ID } from "./auth-fixtures";

export async function installShellWorkspaceStubs(page: Page): Promise<void> {
    // ②d 工作区读面：`/jobs` 直接复用预览夹具的**纯工厂**
    //     （`src/preview/mock/data/workspaceEnvironment.ts:88` `mockWorkspaceJobs`，每次调用造新对象 ⇒
    //     没有跨用例的可变状态）。为什么不手抄一份：那份夹具覆盖「状态矩阵 + 7 个取消原因 + 清理进度」
    //     三列，手抄必然漂移，而环境页的三列断言正是按它写的。
    await page.route("**/api/v1/workspaces/*/jobs", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const url = new URL(route.request().url());
        const workspaceId = url.pathname.split("/")[4] ?? MOCK_WORKSPACE_ID;
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(mockWorkspaceJobs(workspaceId)),
        });
    });

    // ②e 工作区环境投影：`GET /api/v1/workspaces/{id}/environment` → `WorkspaceEnvironment`。
    //     `composables/api.ts:5086` 的 `getWorkspaceEnvironment` 会发这条（环境页 / 状态栏壳），
    // 缺桩会落 404 兜底 warn（状态栏/环境页每次挂载都会命中）。
    //     形状复用预览 mock 的同一工厂（`src/preview/mock/data/workspaceEnvironment.ts:149`
    //     `mockWorkspaceEnvironment`）：与上面 `/jobs` 同源，**不手抄一份**，否则两处形状必然漂移。
    await page.route("**/api/v1/workspaces/*/environment", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const url = new URL(route.request().url());
        const workspaceId = url.pathname.split("/")[4] ?? MOCK_WORKSPACE_ID;
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(mockWorkspaceEnvironment(workspaceId)),
        });
    });

    // 文件树是**右栏 `files` 面板**；
    // 打开「变更」面板的「待提交」tab 时，`WorkspaceChangesPanel.vue` 会打这条路
    // （→ `api.getWorkspaceGitStatus`）。
    // 没有桩就落 `**/api/v1/**` 的 404 兜底 ⇒ `page-failures` 三通道门把整条用例判红：
    // 实测 20+ 条**正文断言全过**、
    // 红只来自这一条 404（红点落点与根因相距最远的那类假红）。
    // 形状照 `docs/api/openapi.yaml` 的 `GET /workspaces/{workspaceId}/git-status`
    // （required `isRepository` / `entries`，entry `{status, path}`）：**非 Git 工作区**的
    // 合法读数就是 `isRepository:false` + 空 entries —— 不虚构脏文件（脏文件数会改文件树徽标，
    // 那属于各 spec 自己的夹具面；spec 内后注册的 `page.route` 照旧覆盖本桩）。
    // ⚠️ **新增工作台 spec 的硬规矩**：任何 `goto("/workspace/**")` 且会打开「变更」面板
    // 「待提交」tab 的用例都必须经 `setupMockAuth()`（本桩在这里）；自己拼 `page.route` 的，
    // 同批补一条 `git-status` 桩。缺桩 = 正文断言全过却被三通道门判红（假红），排查入口见
    // `e2e/README.md` §「公共桩：待提交 tab 打 git-status」。
    await page.route("**/api/v1/workspaces/*/git-status", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ isRepository: false, entries: [] }),
        });
    });

    // 定向读数：`GET /workspaces/{id}/scheduled-tasks?size=200` 缺桩时会落到真
    // 服务端 404，而 mock 测试的严格控制台断言（`page-failures.ts`）把 404 记为失败 ⇒ 读数用例
    // 明明拿到了数却永远红。这里补**只读列表**桩：正则限定路径以 `/scheduled-tasks` **结尾**
    // （故不会吞掉 `/scheduled-tasks/{id}` 的详情/重跑/删除路由）。
    // **这是读数所需的路由，不是产品面新增**；返回空列表 = 与「本工作区暂无定时任务」一致。
    await page.route(/\/api\/v1\/workspaces\/[^/]+\/scheduled-tasks(\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const url = new URL(route.request().url());
        const workspaceId = url.pathname.split("/")[4] ?? MOCK_WORKSPACE_ID;
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ workspaceId, page: 0, size: 200, tasks: [] }),
        });
    });

    // 顶层自动化任务页（`/scheduled-tasks`）读的是实例级列表：
    // `GET /api/v1/scheduled-tasks?size=200`。同 tick 连点用例会先点 resources、再点
    // scheduled-tasks，最后一次导航落在该页；缺这条桩会把合法页面读面记成 404，
    // 从而让「最后一次点击获胜」的 URL 断言通过、三通道门却判红。只接 GET，
    // 详情/rerun/remove/postpone 等写面继续走 fallback。
    await page.route(/\/api\/v1\/scheduled-tasks(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ size: 200, hasMore: false, nextCursor: null, tasks: [] }),
        });
    });

    // `GET /workspaces/{id}/members` 是**裸数组**（`api.ts:5040-5046`：非数组按空集处理）。
    // 行只给与登录身份自洽的那一条（OWNER = `user-1`，与 `me/permissions` 的 WS_OWNER 同源），
    // 不虚构别的成员 —— 成员页的「改角色/移除」断言要用自己的夹具（spec 内 page.route 后注册优先）。
    await page.route("**/api/v1/workspaces/*/members", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify([
                {
                    userId: "user-1",
                    username: "xihe-operator",
                    email: "operator@xihe.local",
                    name: "操作员",
                    role: "OWNER",
                    createdAt: "2026-01-01T00:00:00Z",
                },
            ]),
        });
    });

    // `GET /instance/credentials` → `{ credentials, count }`（`data/instanceResources.ts:198-200`）。
    // 行形状照 `MockInstanceCredential`（同文件 :21-27 + :206-215 的创建路径）：**永不含明文/suffix**，
    // 只有 `fingerprint`。空集会让实例资源页显示「暂无」；这里给一条 active，页面才有「有数据」形态。
    await page.route("**/api/v1/instance/credentials", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const credentials = [
            {
                id: "cred-mock-1",
                label: "部署令牌",
                kind: "token",
                deliveryTier: "lease",
                status: "active",
                fingerprint: "sha256:0f0f0f0f…mock",
                revision: 1,
                createdAt: "2026-01-01T00:00:00Z",
                replacedAt: null,
            },
        ];
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ credentials, count: credentials.length }),
        });
    });
}
