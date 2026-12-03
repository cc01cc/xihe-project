/**
 * task-63：**字段在 wire 上有 ≠ 行为对** —— 两条真链路用例，各带判别力对照。
 *
 * 来源：task-49 矩阵里「丢字段有副作用」的唯二两处，此前**都没有实测**。
 *
 * ## 为什么不能用单测代替
 *
 * 现有单测走的都是**直塞**（`SessionPolicyControls.spec.ts:140` 用 `$patch` 把 `canWrite` 塞进 store）。
 * 直塞绕过了 `normalizeWorkspace` ⇒「CP 说不可写」这条线整条是盲区。本文件从 `page.route` 的 wire 响应出发，
 * 经 `api.getWorkspace` → `normalizeWorkspace` → store → 组件，断言落在**用户能看见的控件**与
 * **真正发出去的字节**上。
 *
 * ## 三条防假绿
 *
 * 1. **线路必须真被走到**：页签上下文收窄成 `{ id }`（`bootFreshTab`），否则 `hydrateWorkspace`
 *    （`stores/auth.ts:461`）短路返回内存对象、`GET /workspaces/{id}` 连发都不发;那时 wire 写什么都到不了 UI。
 *    相关用例都断言 `detailHits`，把「wire 被读过」变成读数。
 * 2. **每条主用例都有同形对照**：description 有值 / 无值；canWrite `false` / `true` / 省略。
 *    没有对照的负断言分不清「判据活着」与「判据恒真」。
 * 3. **断言落在后果上**：description 断言 **PATCH 请求体**（覆盖发生在那一刻），canWrite 断言**控件的
 *    enabled/disabled 与按钮在不在**。
 *
 * ## 本文件的实测结论（2026-11-13，mock 车道）
 *
 * - **映射层是好的**：wire 的 `description` / `canWrite` 都完整进了 store 与页签上下文（第 1、4–6 条）。
 * - **但设置页的编辑态初始化与加载是脱钩的**：`WorkspaceSettingsView.vue:270-273` 的
 *   `onMounted(() => { startEdit(); void loadWorkspace(); })` 先跑 `startEdit()`、再**不等**它地拉工作区;
 *   `startEdit()`（`:206-210`）把 `editDescription` 初值取自 `auth.workspace?.description ?? ""`，
 *   之后**没有任何 watch 重新初始化**。于是在「挂载时 store 里的 workspace 还不带 description」的态下，
 *   输入框停在空串，而 `handleSave()`（`:218-221`）**无条件**发送 `description: editDescription.value.trim()`
 *   ⇒ 点保存即把既有描述覆盖成空串。第 2 条用例就是这一格的复现（标 `fixme`，属**产品缺陷**，本卡不解）。
 * - **入口缺口**：`/resources/**`、`/settings/**` 挂的是 `ResourcesLayout` / `SettingsLayout`（都不是
 *   `AppLayout`），而 `hydrateWorkspace()` 只在 `AppLayout.vue:307` 等页面内触发 ⇒ **直接从资源区落地时
 *   工作区投影一次都不取**，`canWriteWorkspace` 只能落到角色回落。第 7 条用例钉住这个现状。
 *
 * 已知边界：只覆盖 mock 车道（证不了「CP 真的会那么回」）；`GET` 的时序/竞态不在本文件范围。
 */
import { expect, test } from "./helpers/mock-test";
import type { Page } from "@playwright/test";
import { setupMockAuth } from "./helpers/auth";

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111",
    DESCRIPTION = "多根工作区（这条描述必须活下来）",
    MCP_CONFIG = { mcpServers: { "task63-demo": { command: "node", args: ["server.js"] } } };

/** wire 上我们关心的三个字段。省略 = 该字段**不出现在响应里**（正是要对照的那一态）。 */
interface WireShape {
    description?: string | null;
    workspaceRole?: "OWNER" | "EDITOR" | "VIEWER";
    canWrite?: boolean;
}

interface Probes {
    /** `GET /workspaces/{id}` 被产品代码真读了几次（防「wire 根本没被读」的假绿）。 */
    detailHits: { count: number };
    /** 保存时真正发出去的 PATCH 请求体（覆盖就发生在这些字节里）。 */
    patches: Record<string, unknown>[];
}

/**
 * 起一个**新鲜页签**（页签上下文只知道 id）并把 wire 桩好。
 *
 * 为什么收窄 seed：夹具默认 seed 是 `{ id, name, ownerId }`（`helpers/auth.ts:201-215`），
 * `hydrateWorkspace` 看到 id 命中且有 `ownerId` 就直接返回内存对象 —— 测试会变成「断言 seed 里的值」，
 * 而 seed 是我们自己写进去的（假链路）。收窄后 store 必须发 `GET /workspaces/{id}`。
 *
 * 这个形状不是凭空造的：`workspaceContext.migrateLegacyWorkspace()`（`lib/workspaceContext.ts:59-75`）
 * 把旧 localStorage 迁进页签时**只写 `{ id, name }`**，角色与 `canWrite` 都丢掉 —— 那是真实可达的态。
 */
async function bootFreshTab(
    page: Page,
    wire: WireShape,
    options: { manage?: boolean } = {},
): Promise<Probes> {
    // task-414 / task-133：管理面（`canManageWorkspace`）是**能力位** `workspaceAdminOf`，不再按角色名判
    // （`stores/auth.ts:261-265`）。夹具只写 `workspaceRole: "OWNER"` 等于造了一个现实中不存在的属主
    // ⇒ 常规 tab 的编辑表单不渲染（同型先例：`views/settings/__tests__/ToolFacesView.spec.ts:93`）。
    await setupMockAuth(
        page,
        options.manage
            ? {
                  capabilities: {
                      isInstanceAdmin: false,
                      isInstanceSuper: false,
                      workspaceAdminOf: [WORKSPACE_ID],
                  } as unknown as Record<string, boolean>,
              }
            : undefined,
    );

    await page.addInitScript(() => {
        sessionStorage.setItem(
            "xihe-workspace",
            JSON.stringify({ id: "11111111-1111-4111-8111-111111111111" }),
        );
        localStorage.removeItem("xihe-workspace");
    });

    const probes: Probes = { detailHits: { count: 0 }, patches: [] };

    // 兜底先注册（Playwright：后注册者优先），保证下面的具名桩覆盖它。
    await page.route("**/api/v1/**", (route) =>
        route.fulfill({ status: 200, contentType: "application/json", body: "{}" }),
    );

    // 工作区外壳会拉会话列表；兜底的 `{}` 会让它报 "missing sessions" 并整页加载失败。
    await page.route(/\/api\/v1\/sessions(?:\?.*)?$/, (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        return route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ sessions: [] }),
        });
    });

    // 工作区详情 + 保存：**这一对是本文件的主角**。
    await page.route(`**/api/v1/workspaces/${WORKSPACE_ID}`, async (route) => {
        const request = route.request();
        if (request.method() === "PATCH") {
            const body = request.postDataJSON() as Record<string, unknown>;
            probes.patches.push(body);
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    id: WORKSPACE_ID,
                    name: typeof body.name === "string" ? body.name : "Mock Workspace",
                    description: body.description ?? null,
                    ownerId: "user-1",
                    workspaceRole: wire.workspaceRole ?? "OWNER",
                    ...(wire.canWrite === undefined ? {} : { canWrite: wire.canWrite }),
                }),
            });
            return;
        }
        probes.detailHits.count += 1;
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                id: WORKSPACE_ID,
                name: "Mock Workspace",
                ownerId: "user-1",
                storageBackend: "host_directory",
                storageRef: "/mock/11111111-1111-4111-8111-111111111111",
                storageMode: "direct_attach",
                executionMode: "windows-host",
                workspaceRole: wire.workspaceRole ?? "OWNER",
                ...(wire.description === undefined ? {} : { description: wire.description }),
                ...(wire.canWrite === undefined ? {} : { canWrite: wire.canWrite }),
            }),
        });
    });

    // MCP 配置读面：给**真实形状**，否则禁用的 textarea 里没有可读内容（「禁用」与「空壳」分不开）。
    await page.route(`**/api/v1/workspaces/${WORKSPACE_ID}/mcp-config`, (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(MCP_CONFIG),
        }),
    );
    // task-1505：WorkspaceMcpPanel 改为「实例注册表的开关清单」，挂载即读 mcp-effective；
    // JSON 配置面（mcp-config）已不再是本面板的读源。没有明文桩时面板落错误态。
    await page.route(`**/api/v1/workspaces/${WORKSPACE_ID}/mcp-effective`, (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                servers: [
                    {
                        name: "task63-demo",
                        transport: "stdio",
                        label: "task63-demo",
                        enabled: true,
                    },
                ],
                count: 1,
            }),
        }),
    );
    if (options.manage) {
        await page.route(`**/api/v1/workspaces/${WORKSPACE_ID}/mcp-disabled`, (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ disabled: [] }),
            }),
        );
    }

    return probes;
}

const SETTINGS_URL = `/workbench/${WORKSPACE_ID}/settings`;

/** 页签上下文里现在是什么（`hydrateWorkspace` 的 `writeTabWorkspace(current)` 写的就是**规范化后**的对象）。 */
async function tabWorkspace(page: Page): Promise<Record<string, unknown>> {
    const raw = await page.evaluate(() => sessionStorage.getItem("xihe-workspace"));
    return JSON.parse(raw ?? "{}") as Record<string, unknown>;
}

/**
 * 打开**本工作区 MCP 面板**并把工作区投影取回来。
 *
 * D-1432 / task-41 把 WORKSPACE 层 MCP 从资源区**搬回工作区设置** ⇒ `?tab=mcp` 现在直接就是面板
 * （`WorkspaceSettingsView.vue:434` 的 `ws-settings-mcp` 容器），D-1023 那条「设置页 → 提示条 → 资源区」
 * 的迁移链已不存在；资源区那一层只剩指路卡（`WorkspaceLayerMovedNotice`）。
 */
async function hydrateThenOpenMcp(page: Page): Promise<void> {
    await page.goto(`${SETTINGS_URL}?tab=mcp`, { waitUntil: "load" });
    await expect(page.getByTestId("workspace-settings-page")).toBeVisible();
    await expect(page.getByTestId("ws-settings-mcp")).toBeVisible();
}

test.describe("task-63 · wire 字段 → 行为（description / canWrite）", () => {
    test("description（映射层）：wire 的值经 normalize 后进了页签上下文", async ({ page }) => {
        const probes = await bootFreshTab(page, {
            description: DESCRIPTION,
            workspaceRole: "OWNER",
        });
        await page.goto(SETTINGS_URL, { waitUntil: "load" });
        await expect(page.getByTestId("workspace-settings-page")).toBeVisible();

        // ① 线路：wire 真被读过（否则下面读的是 seed）。
        await expect.poll(() => probes.detailHits.count).toBeGreaterThan(0);
        // ② 映射层没丢：`normalizeWorkspace` 的 `description` 分支（`api.ts:2126-2131`）把它带到了页签上下文。
        await expect.poll(() => tabWorkspace(page).then((ws) => ws.description)).toBe(DESCRIPTION);
    });

    test("description（验收流程）：只改名字保存 —— 描述原值不变", async ({ page }) => {
        // task-341 ① 的回执。修前的读数（`task-63` 实测）：`ws-settings-description-input` 的值是 **""**，
        // 而页签上下文里 `description` 有值 ⇒ 点保存发 `description: ""` ⇒ 既有描述被清空。
        // 修的是挂载顺序（`onMounted` 里先 `await loadWorkspace()` 再 `startEdit()`）。
        const probes = await bootFreshTab(
                page,
                { description: DESCRIPTION, workspaceRole: "OWNER" },
                { manage: true },
            ),
            descriptionInput = page.getByTestId("ws-settings-description-input");
        await page.goto(SETTINGS_URL, { waitUntil: "load" });
        await expect(page.getByTestId("workspace-settings-page")).toBeVisible();
        await expect.poll(() => probes.detailHits.count).toBeGreaterThan(0);

        await expect(descriptionInput).toBeVisible();
        await expect(descriptionInput).toHaveValue(DESCRIPTION);

        await page.getByTestId("ws-settings-name-input").fill("Renamed Mock Workspace");
        await page.getByTestId("ws-settings-save").click();
        await expect.poll(() => probes.patches.length).toBe(1);
        expect(probes.patches[0]).toMatchObject({
            name: "Renamed Mock Workspace",
            description: DESCRIPTION,
        });
    });

    test("description（判别力对照：wire 不带该字段）：同一路径确实会写成空串", async ({ page }) => {
        // 这一条**不是验收**，是判别力证明：`handleSave` 无条件发送 description，
        // 所以「字段没到 UI」的后果就是清空既有描述 —— 上一条回执红在同一处。
        const probes = await bootFreshTab(page, { workspaceRole: "OWNER" }, { manage: true }),
            descriptionInput = page.getByTestId("ws-settings-description-input");
        await page.goto(SETTINGS_URL, { waitUntil: "load" });

        await expect(descriptionInput).toBeVisible();
        await expect(descriptionInput).toHaveValue("");

        await page.getByTestId("ws-settings-name-input").fill("Renamed Mock Workspace");
        await page.getByTestId("ws-settings-save").click();
        await expect.poll(() => probes.patches.length).toBe(1);
        expect(probes.patches[0]).toMatchObject({
            name: "Renamed Mock Workspace",
            description: "",
        });
    });

    test("canWrite（EDITOR + wire canWrite=false）：规范化后 MCP 写面只读", async ({ page }) => {
        const probes = await bootFreshTab(page, { workspaceRole: "EDITOR", canWrite: false });
        await hydrateThenOpenMcp(page);

        // 线路自查：`canWrite` 只能来自 wire（seed 里没有它）。
        expect(probes.detailHits.count).toBeGreaterThan(0);

        // task-1505：写面已变成实例注册表的开关清单（只维护关闭清单），不再有 JSON textarea。
        // 只读 ≠ 空：行仍在 DOM、仍显示读面内容。
        await expect(page.getByTestId("workspace-mcp-panel")).toBeVisible();
        await expect(page.getByTestId("workspace-mcp-row")).toHaveCount(1);
        await expect(page.getByTestId("workspace-mcp-row")).toContainText("task63-demo");
        // CP 说不可写 ⇒ 不渲染任何开关，也不渲染保存按钮。
        await expect(page.locator('[role="switch"]')).toHaveCount(0);
        await expect(page.getByTestId("workspace-mcp-readonly-reason")).toBeVisible();
        await expect(page.getByTestId("mcp-config-save")).toHaveCount(0);
    });

    test("canWrite（EDITOR + wire canWrite=true，阳性对照）：同一屏可写", async ({ page }) => {
        await bootFreshTab(page, { workspaceRole: "EDITOR", canWrite: true }, { manage: true });
        await hydrateThenOpenMcp(page);

        await expect(page.getByTestId("workspace-mcp-panel")).toBeVisible();
        await expect(page.getByTestId("workspace-mcp-row")).toHaveCount(1);
        await expect(page.locator('[role="switch"]')).toHaveCount(1);
        await expect(page.locator('[role="switch"]')).toBeEnabled();
        await expect(page.getByTestId("workspace-mcp-readonly-reason")).toHaveCount(0);
        await expect(page.getByTestId("mcp-config-save")).toHaveCount(0);
    });

    test("canWrite（EDITOR + wire 省略该字段，回落语义）：回落成可写", async ({ page }) => {
        // 钉住回落：`canWriteWorkspace = canWrite ?? workspaceRole !== "VIEWER"`（`stores/auth.ts:203-205`）
        // ⇒ 少了 wire 字段，CP 明确拒绝的 EDITOR 会显示为可写（开关可点、CP 仍拒 = 假可用）。
        await bootFreshTab(page, { workspaceRole: "EDITOR" }, { manage: true });
        await hydrateThenOpenMcp(page);

        await expect(page.getByTestId("workspace-mcp-row")).toHaveCount(1);
        await expect(page.locator('[role="switch"]')).toHaveCount(1);
        await expect(page.locator('[role="switch"]')).toBeEnabled();
        await expect(page.getByTestId("mcp-config-save")).toHaveCount(0);
    });

    test("【深链落地回执】直接落设置页 mcp tab：投影被取回，wire 的 VIEWER + canWrite=false 生效", async ({
        page,
    }) => {
        // task-341 ② 的回执。修前这条的读数是「`detailHits` = 0 且写面可写」（`task-63` 实测）。
        // 判据③（卡面）：本条**不 seed `workspaceRole`** —— 角色只能从 wire 来。
        // 靠 seed 补答案正是 `task-40` 当初漏掉这个缺口的形态（D-1199）。
        //
        // task-133（D-1432/task-41）：WORKSPACE 层 MCP 的落地页从资源区搬到了设置页 mcp tab ⇒
        // 「直接落地」现在打的是设置页深链，而不是 `/resources/mcp?layer=WORKSPACE`（后者只剩指路卡）。
        const probes = await bootFreshTab(page, { workspaceRole: "VIEWER", canWrite: false });
        await page.goto(`${SETTINGS_URL}?tab=mcp`, { waitUntil: "load" });
        await expect(page.getByTestId("ws-settings-mcp")).toBeVisible();

        // ① 设置页会自己取投影（`WorkspaceSettingsView` 的 loadWorkspace）。
        await expect.poll(() => probes.detailHits.count).toBeGreaterThan(0);
        // ② CP 的投影生效：写面（开关清单）不渲染可操作开关、保存按钮不渲染。
        await expect(page.getByTestId("workspace-mcp-panel")).toBeVisible();
        await expect(page.getByTestId("workspace-mcp-row")).toHaveCount(1);
        await expect(page.locator('[role="switch"]')).toHaveCount(0);
        await expect(page.getByTestId("workspace-mcp-readonly-reason")).toBeVisible();
        await expect(page.getByTestId("mcp-config-save")).toHaveCount(0);
    });
});
