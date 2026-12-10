import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";
import { PERMISSION_ATOMS, permissionAtomsWithout, setupMockAuth } from "./helpers/auth";

// 旧资源路径清单的**唯一单源**（`task-315`）：本文件与 `src/router/__tests__/legacy-paths.spec.ts`
// 共用同一份数据，不再各自手抄。`e2e → src/lib` 是既有惯例（同目录 `plan-0752-settings-ia.spec.ts`
// 就引 `src/lib/settingsIaRequests`），不是本卡新开的依赖方向。
import { LEGACY_RESOURCE_PATHS } from "../../src/lib/legacyRoutes";
// task-68：模块条数的期望从 SSOT 取，不再写死字面量（同 `session-management.spec.ts:189`、
// `global-rail-dual-state.spec.ts:120` 的既有范式）。
import { GLOBAL_MODULES } from "../../src/lib/globalModules";

/**
 * PLAN-0772 M2：资源面搬出 `/settings`、成为**第三个顶层入口**（`/resources/*`）。
 *
 * <p>本 spec 只钉 M2 的**可判定**部分（信息架构与布线，不重测各面板的读写链路 —— 那些由
 * `skills-import` / `agent-principals` / `credential-manager` 等既有 spec 继续覆盖）：</p>
 * <ul>
 *   <li>全局条**五个**实例级入口（`workbench` / `org-members` / `resources` / `settings` / `scheduled-tasks`），
 *       `/resources` 上「资源」是当前项；设置区左栏**一个资源条目都没有**
 *       （负数判据：两个入口 = 双入口）。**为什么是四个而不是三个（task-350）**：本 spec 写于
 *       `08cae77b9`（task-188 资源区搬家），当时 `GLOBAL_MODULES` 只有三项；`dc3603db6`
 *       （`task-240` / PLAN-0773 M3，Lead 裁 (a)「实例级面进全局模块」）加了第 2 位的
 *       `org-members`，产品侧单测 `src/lib/__tests__/globalModules.spec.ts` 同批改成「四个模块」，
 *       而**本文件的 `3` 没跟着改** ⇒ 到 HEAD 上必红。判为「规格落后产品」，不是副作用。</li>
 *   <li><b>再改一次（`task-11` / `D-1220` ③ 回退）</b>：`D-1220` ③ 曾把「定时任务」做成跟着工作区上下文出现的
 *       rail 面板组；`task-11` 把面板组整段摘除、改为**第五个实例级模块**（顶层 `/scheduled-tasks`），
 *       于是 `GLOBAL_MODULES` 从四项变五项 ⇒ 本文件计数 4→5。同前例：规格落后产品，不是副作用。</li>
 *   <li>层 tab 的**存在性**必须等于后端真实层（凭据 3 / MCP 2 / 技能 3）：多画一层就是编造能力，
 *       少画一层就是藏能力。</li>
 *   <li>层 tab **写回 `?layer=`**（决策 9 的新能力：每个层都是可分享深链）。</li>
 *   <li>实例层 tab 的门槛是**能力位**（CP 守卫原文 `instance:admin`），没有能力时置灰并给理由，
 *       **不是隐藏**、也不是拿角色名特判。</li>
 *   <li>旧路径**直接删除、无 redirect**（决策 10）：渲染设置区 404 视图，URL 不跳走。</li>
 * </ul>
 *
 * <p>为什么这些要在浏览器里验：它们全都是**布线**（路由 meta、布局装配、query 解析）。单测只覆盖
 * `settingsIa` 的纯函数，证明不了「装到页面上还成立」。</p>
 */
test.describe("PLAN-0772 M2: 资源模块（/resources）信息架构", () => {
    test.use({ viewport: { width: 1440, height: 900 } });

    test("全局条第三入口 + 设置区左栏不再有资源条目（计数变 5 / 17）", async ({ page }) => {
        // task-163：显式点名「不给 MANAGE_ROLES」——此前夹具无条件给全量原子，本用例算术里那步
        // 「−1 按权限过滤（roles 要 MANAGE_ROLES）」在夹具层根本不成立（实测 14 vs 期望 13）。
        await setupMockAuth(page, {
            capabilities: { isInstanceAdmin: true },
            permissionAtoms: permissionAtomsWithout("MANAGE_ROLES"),
        });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/session-1");
        const rail = page.getByTestId("global-rail-module-resources");
        await expect(rail).toBeVisible();
        // 计数口径（`task-11` 起 5，此前 4）：rail 把 `GLOBAL_MODULES` 劈成主区（除 `settings`
        // 的其余项）+ footer（`settings` 一项），两处共用 `global-rail-module-*` 前缀。
        // **期望值从 SSOT 现算**（task-68）：写死字面量会被产品演进甩下 —— 本文件的 3→4→5 已经连踩两次。
        // 「哪五个」仍逐个钉住下面的 id 清单（带名基线），所以派生计数不会把判据变弱。
        await expect(page.locator('[data-testid^="global-rail-module-"]')).toHaveCount(
            GLOBAL_MODULES.length,
        );
        for (const moduleId of [
            "workbench",
            "org-members",
            "resources",
            "settings",
            "scheduled-tasks",
        ]) {
            await expect(page.getByTestId(`global-rail-module-${moduleId}`)).toHaveCount(1);
        }

        await rail.click();
        await expect(page).toHaveURL(/\/resources\/credentials($|\?)/);
        await expect(rail).toHaveAttribute("aria-current", "page");
        // 资源页自带标题；凭据页已按「归属」列合并三层，不再渲染层 tab（`ResourcesLayout.vue`
        // 的 `layers` 对 credentials 恒为空）。
        // 布局**不渲染 h1**（Lead 裁定：面板自带标题已够，两个同级标题读屏会念两遍）；
        // 页名由面包屑末级承担。
        await expect(page.getByTestId("resources-breadcrumb")).toContainText("凭据");
        await expect(page.getByTestId("resource-layer-tabs")).toHaveCount(0);

        await page.getByTestId("global-rail-module-settings").click();
        await expect(page).toHaveURL(/\/settings/);
        // 判据是**负数**：搬家后设置区左栏一个资源条目都不该有。
        await expect(page.locator('[data-testid^="settings-nav-resource-"]')).toHaveCount(0);
        // 计数也随之变（入口数徽标）。**用户层现在是 5**（task-485 之后；此前是 7）：
        // 用户层矩阵 8 个配置域（`agent-profile` 已迁出设置区，9 → 8）
        //  − 3 个模型域（`llm-provider` / `context-policy` / `api-request-templates`）折 1 个「模型配置」组
        //  − 2 个智能体域（`agent-templates` / `agent-runtime`）折 1 个「智能体配置」组（task-485 新组）
        //  ⇒ 8 − 3 − 2 + 2 = **5 个入口**。域一个都没合并（锁定/继承/env 覆盖仍按域求值）。
        await expect(page.getByTestId("settings-nav-count-user")).toHaveText("5 个入口");
        // 实例层现在是 **17 个入口**：
        //    8 个实例配置域折成 7 个入口（3 模型域 −2；2 智能体域 −1）
        //  + 1 个设置页跨区入口「UI 组件目录」
        //  + 2 运维 + 7 安全 = 17
        await expect(page.getByTestId("settings-nav-count-instance")).toHaveText("17 个入口");
        await expect(page.getByTestId("settings-nav-domain-instance-components")).toHaveAttribute(
            "href",
            "/components",
        );
        await expect(page.getByTestId("global-rail-module-components")).toHaveCount(0);
    });

    test("凭据：按「归属」合并三层，无层 tab，筛选项来自行数据", async ({ page }) => {
        await setupMockAuth(page, {
            capabilities: { isInstanceAdmin: true },
            // `PERMISSION_ATOMS` 是共享夹具里「产品真的会判」的原子词表；凭据页的挂载门
            // 是 `credential_manage`（不是 `isInstanceAdmin`），所以这里必须显式补上。
            permissionAtoms: [
                ...PERMISSION_ATOMS,
                { actionClass: "credential_manage", resource: "*" },
            ],
        });
        await page.route(/\/api\/v1\/credentials(?:\?.*)?$/, (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    credentials: [
                        {
                            id: "mock-cred-1",
                            label: "部署令牌",
                            kind: "token",
                            deliveryTier: "lease",
                            ownerType: "USER",
                            ownerId: "user-1",
                            status: "active",
                            fingerprint: "fp:mock",
                            revision: 1,
                            createdAt: "2026-12-01T00:00:00Z",
                            replacedAt: null,
                            referenceCount: 0,
                        },
                    ],
                    count: 1,
                }),
            }),
        );
        await page.route(/\/api\/v1\/workspaces\/[^/]+\/credentials(?:\?.*)?$/, (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ credentials: [], count: 0 }),
            }),
        );
        await page.route("**/api/v1/instance/credentials", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ credentials: [], count: 0 }),
            }),
        );
        await page.route("**/api/v1/provider-connections**", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ connections: [] }),
            }),
        );
        await page.route(/\/api\/v1\/credentials\/[^/]+\/events(?:\?.*)?$/, (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ events: [] }),
            }),
        );
        await page.goto("/resources/credentials");

        // 旧契约「三层 tab + `?layer=` 深链」已退场：凭据是三种归属合并后的单张表
        // （`CredentialsResourceTable.vue`），层由每行的「归属」列表达。
        await expect(page.getByTestId("credentials-resource")).toBeVisible();
        await expect(page.getByTestId("settings-page-title")).toContainText("凭据");
        await expect(page.locator('[data-testid^="resource-layer-tab-"]')).toHaveCount(0);
        await expect(page.getByTestId("resource-layer-tabs")).toHaveCount(0);
        // `DataTable` 同时渲染桌面表与移动卡片视图 ⇒ 同一行 testid 会有两份；
        // 这里验的是内容已上屏，不是“只有一份 DOM”。
        await expect(page.getByTestId("credentials-row-mock-cred-1").first()).toBeVisible();
        await expect(page.getByRole("columnheader", { name: "归属" })).toBeVisible();
        await expect(page.getByTestId("credentials-row-mock-cred-1").first()).toContainText("个人");
    });

    test("没有工作区上下文时：凭据页仍可读，不再按层置灰（归属列表达数据来源）", async ({
        page,
    }) => {
        await setupMockAuth(page, { capabilities: { isInstanceAdmin: true } });
        // 清掉工作区上下文：`workspaceContext` 的存储是 sessionStorage（唯一 SSOT），但老式 localStorage
        // 键 `xihe-workspace` 会被 `migrateLegacyWorkspace` 回填 ⇒ 两个都要清。
        await page.addInitScript(() => {
            localStorage.removeItem("xihe-workspace");
            sessionStorage.clear();
        });
        await page.goto("/resources/credentials");

        // 凭据层 tab 已撤；无工作区上下文不再让整页置灰，用户/实例归属仍可读。
        await expect(page.getByTestId("credentials-resource")).toBeVisible();
        await expect(page.locator('[data-testid^="resource-layer-tab-"]')).toHaveCount(0);
        await expect(page.getByTestId("resource-layer-disabled-reasons")).toHaveCount(0);
    });
    test("MCP：只剩全平台一层（无个人层 + 本工作区层已迁）", async ({ page }) => {
        await setupMockAuth(page, { capabilities: { isInstanceAdmin: true } });
        // 兜底桩不认 `/api/v1/instance/mcp`（task-64：没有宽松放行口）⇒ 这条读面必须显式给响应，
        // 形状照 `src/services/instanceResources.ts:510-521`（servers[] + count）。
        let instanceMcpHits = 0;
        await page.route("**/api/v1/instance/mcp", (route) => {
            instanceMcpHits += 1;
            return route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    servers: [
                        { id: "mcp-1", name: "fs-server", transport: "stdio", enabled: true },
                    ],
                    count: 1,
                }),
            });
        });
        // task-1505：实例 MCP 面板挂载即读 managed Node runtime 与 MCP catalog；
        // 兜底 `{}` 不认这两个端点，页面会发 404 并在控制台留错。给合法形状。
        await page.route("**/api/v1/instance/mcp/runtimes/node", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    kind: "node",
                    version: "24.0.0",
                    platform: "win32",
                    state: "installed",
                    installDir: "/mock/node",
                    executablePath: "/mock/node/node.exe",
                    sourceKind: "managed",
                    source: "bundled",
                    downloadBytes: 0,
                    downloadedBytes: 0,
                    installedBytes: 0,
                    probedVersion: "24.0.0",
                    pathIsolated: true,
                    errorCode: null,
                    errorDetail: null,
                    checkedAt: "2026-12-01T00:00:00Z",
                }),
            }),
        );
        await page.route("**/api/v1/instance/mcp/catalog", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    version: 1,
                    updatedAt: "2026-12-01T00:00:00Z",
                    entries: [],
                    count: 0,
                }),
            }),
        );
        await page.goto("/resources/mcp");

        // 两条依据叠加：①G1 后端没有个人层（`mcp_remote_servers.workspace_id NOT NULL`）；
        // ②task-145 / DSD-1511：WORKSPACE 层迁到「工作区设置」⇒ 资源区可见层只剩 INSTANCE
        // （SSOT：`src/lib/settingsIa.ts:498-502` `visibleLayersForResource`）。
        // 默认层随可见层回落：INSTANCE（`settingsIa.ts:504-517` `defaultLayerForResource`）。
        await expect(page.getByTestId("instance-mcp-panel")).toBeVisible();
        // task-162：页签条只在 `layers.length > 1` 时渲染 ⇒ 单层可见时计数 0 是**预期**，不是缺页签。
        await expect(page.locator('[data-testid^="resource-layer-tab-"]')).toHaveCount(0);
        // 层的正面证据只剩读面：页面必须真的打到 `/api/v1/instance/mcp`（INSTANCE 分支）——
        // 实测「不带 `?layer=` 的列表 URL 不会被改写」，所以地址栏不能当层证据（详见本卡证据 README）。
        await expect.poll(() => instanceMcpHits).toBeGreaterThan(0);
    });

    test("实例层门槛是能力位：没有 instance:admin 时凭据页只给 403 说明", async ({ page }) => {
        // task-176：用例语义是「没有 instance:admin」，而夹具默认 caps = isInstanceAdmin:true
        // ⇒ 必须用预设表达「非实例管理员」（owner：本工作区属主，但无实例级能力）。
        await setupMockAuth(page, { capabilitiesPreset: "owner" });
        await page.goto("/resources/credentials");

        await expect(page.getByTestId("settings-page-title")).toContainText("凭据");
        await expect(page.getByTestId("credentials-manage-denied")).toBeVisible();
        await expect(page.locator('[data-testid^="resource-layer-tab-"]')).toHaveCount(0);
        await expect(page.getByTestId("credentials-create-button")).toHaveCount(0);
    });

    test("技能：三类共用一个列表，不再渲染资源层 tab", async ({ page }) => {
        await setupMockAuth(page, { capabilities: { isInstanceAdmin: true } });
        await page.route(/\/api\/v1\/skills(\?.*)?$/, (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    items: [
                        {
                            skillId: "skill-user-1",
                            name: "my-snippets",
                            definitionScope: { type: "user", workspaceId: null },
                            description: "只属于我",
                            bodyTokensEst: 120,
                            oversize: false,
                            trusted: false,
                            sourcePath: "skills/my-snippets/SKILL.md",
                            contentHash: "a".repeat(64),
                            version: 2,
                            attachments: [],
                            updatedAt: "2026-11-12T08:00:00.000Z",
                        },
                        {
                            skillId: "skill-instance-1",
                            name: "platform-skill",
                            definitionScope: { type: "instance", workspaceId: null },
                            description: "平台定义",
                            bodyTokensEst: 10,
                            oversize: false,
                            trusted: true,
                            sourcePath: "skills/platform-skill/SKILL.md",
                            contentHash: "b".repeat(64),
                            version: 1,
                            attachments: [],
                            updatedAt: "2026-11-12T08:00:00.000Z",
                        },
                    ],
                }),
            }),
        );

        await page.goto("/resources/skills");

        await expect(page.locator('[data-testid^="resource-layer-tab-"]')).toHaveCount(0);
        await expect(page.getByTestId("resource-layer-tabs")).toHaveCount(0);
        await expect(page.locator('[data-testid^="skills-scope-filter-"]')).toHaveCount(4);
        await expect(page.locator('[data-testid^="skill-item-"]')).toHaveCount(2);
        await expect(page.locator('[data-skill-scope="USER"]')).toHaveCount(1);
        await expect(page.locator('[data-skill-scope="INSTANCE"]')).toHaveCount(1);
    });

    test("技能：本工作区层有只读面板（不是空白页）", async ({ page }) => {
        await setupMockAuth(page, { capabilities: { isInstanceAdmin: true } });
        // `setupMockAuth` 在 `/api/v1/**` 上挂了**兜底桩**（未匹配的端点一律回 `{}`），它会抢在 mock
        // 中间件前面把本层读面也回成空对象（实测：不挡就拿到 `{}`）⇒ 本用例自己给这条读面一个显式
        // 响应，形状照 `preview/mock/data/skills.ts` 的 `WORKSPACE_BASE`，只留列表要用的三个字段。
        await page.route(/\/api\/v1\/skills\?definitionScope=workspace/, (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    items: [
                        {
                            skillId: "skill-ws01-repo-conventions",
                            name: "repo-conventions",
                            definitionScope: {
                                type: "workspace",
                                workspaceId: "11111111-1111-4111-8111-111111111111",
                            },
                        },
                        {
                            skillId: "skill-ws02-release-checklist",
                            name: "release-checklist",
                            definitionScope: {
                                type: "workspace",
                                workspaceId: "11111111-1111-4111-8111-111111111111",
                            },
                        },
                        // 故意混进一条 instance 行：本层页面上绝不许它显示成「本工作区技能」。
                        {
                            skillId: "skill-x-instance-leak",
                            name: "instance-leak",
                            definitionScope: { type: "instance", workspaceId: null },
                        },
                    ],
                }),
            }),
        );

        await page.goto(`/workbench/11111111-1111-4111-8111-111111111111/settings?tab=skills`);
        // D-1432/task-41：WORKSPACE 层技能面板的宿主是**工作区设置的 skills tab**（资源区只剩指路卡）。
        await expect(page.getByTestId("ws-settings-skills")).toBeVisible();
        await expect(page.getByTestId("workspace-skills-panel")).toBeVisible();
        // 写面未接线必须**写在页面上**：入口不隐藏、也不假装可用。
        await expect(page.getByTestId("workspace-skills-write-unavailable")).toBeVisible();
        // 读面正常时只会是「列表」或「空态」，**不许**落到错误态。
        await expect(page.getByTestId("workspace-skills-error")).toHaveCount(0);
        // 本层只显示**本工作区**的行：两条 workspace 行上屏，混进来的 instance 行被挡住并计数说出来。
        await expect(page.locator('[data-testid^="workspace-skill-item-"]')).toHaveCount(2);
        await expect(page.getByTestId("workspace-skills-foreign-ignored")).toContainText("1 条");
        await expect(
            page.locator('[data-testid="workspace-skill-item-skill-x-instance-leak"]'),
        ).toHaveCount(0);
    });
    test("技能：个人层已接线（读面不挂原子，行只来自个人库）", async ({ page }) => {
        await setupMockAuth(page, { capabilities: { isInstanceAdmin: true } });
        // `setupMockAuth` 在 `/api/v1/**` 上挂了兜底桩（未匹配端点一律 `{}`），会抢在 mock 中间件前面
        // 把 `/me/permissions` 也回成 `{}` ⇒ 原子投影为空、写面按钮恒 disabled。本用例要断言"有写权"的
        // 形态，所以按真实授予组显式给原子（必须注册在 `setupMockAuth` **之后**：Playwright 后注册优先）。
        await page.route("**/api/v1/me/permissions", (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    userId: "user-1",
                    instanceCapabilities: ["config:instance:admin"],
                    instancePermissions: [{ actionClass: "MANAGE_PERSONAL_SKILLS", resource: "*" }],
                }),
            }),
        );
        // 个人层读面 = `GET /skills?definitionScope=user`（**只带 scope、不带 workspaceId**）。
        await page.route(/\/api\/v1\/skills(\?|$)/, (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    items: [
                        {
                            skillId: "skill-user-1",
                            name: "my-snippets",
                            definitionScope: { type: "user", workspaceId: null },
                            description: "只属于我",
                            bodyTokensEst: 120,
                            oversize: false,
                            trusted: false,
                            sourcePath: "skills/my-snippets/SKILL.md",
                            contentHash: "a".repeat(64),
                            version: 2,
                            attachments: [],
                            updatedAt: "2026-11-12T08:00:00.000Z",
                        },
                        // 故意混进一条 instance 行：个人页面上绝不许它出现（隐私口径，比工作区面板更硬）。
                        {
                            skillId: "skill-instance-leak",
                            name: "instance-leak",
                            definitionScope: { type: "instance", workspaceId: null },
                            description: "平台定义",
                            bodyTokensEst: 10,
                            oversize: false,
                            trusted: false,
                            sourcePath: "skills/instance-leak/SKILL.md",
                            contentHash: "b".repeat(64),
                            version: 1,
                            attachments: [],
                            updatedAt: "2026-11-12T08:00:00.000Z",
                        },
                    ],
                }),
            }),
        );

        await page.goto("/resources/skills?layer=USER");
        await expect(page.getByTestId("skills-resource-view")).toBeVisible();
        // USER 筛选只显示个人库的行；instance 行不会因共用列表而漏进来。
        await expect(page.locator('[data-testid^="skill-item-"]')).toHaveCount(1);
        await expect(page.locator('[data-testid="skill-item-skill-instance-leak"]')).toHaveCount(0);
        // 写面按原子判：夹具默认授予 `MANAGE_PERSONAL_SKILLS`（CP 默认授予每个账号，D-1019）⇒ 按钮可点。
        await expect(page.getByTestId("skills-import")).toBeEnabled();
        await expect(page.getByTestId("skills-write-disabled")).toHaveCount(0);
    });
    test("技能：全平台筛选对已认证用户开放，且不伪造层 tab", async ({ page }) => {
        await setupMockAuth(page, { capabilities: { isInstanceAdmin: false } });
        await page.route(/\/api\/v1\/skills(?:\?.*)?$/, (route) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    items: [
                        {
                            skillId: "skill-instance-1",
                            name: "platform-skill",
                            definitionScope: { type: "instance", workspaceId: null },
                            description: "平台定义",
                            bodyTokensEst: 10,
                            oversize: false,
                            trusted: true,
                            sourcePath: "skills/platform-skill/SKILL.md",
                            contentHash: "b".repeat(64),
                            version: 1,
                            attachments: [],
                            updatedAt: "2026-11-12T08:00:00.000Z",
                        },
                    ],
                }),
            }),
        );
        await page.goto("/resources/skills?layer=INSTANCE");
        await expect(page.locator('[data-testid^="resource-layer-tab-"]')).toHaveCount(0);
        await expect(page.getByTestId("skills-scope-filter-instance")).toBeVisible();
        await expect(page.locator('[data-skill-scope="INSTANCE"]')).toHaveCount(1);
    });
    /*
     * task-96/task-97：这里原有三条「智能体在资源区」的用例 —— 三层 tab、工作区层诚实态、
     * 实例层能力位置灰。**它们测的是已被摘除的页面**（资源区 `/resources/agents` 现在 302 到新家），
     * 因此连同断言一起删除，不是被放松；
     *
     * 去向由 `task97-agent-landing-redirect.spec.ts` 统一钉住（URL 终态 + 宿主页标识）；
     * 三个新家的正文行为各有归属：平台智能体页 `task401/402/430/431`、组织成员页
     * `agent-principals.spec.ts`、工作区成员页 `workspace-members.spec.ts`。
     */
    test("旧资源路径直接删除（无 redirect）：渲染 404，URL 不跳走", async ({ page }) => {
        await setupMockAuth(page, { capabilities: { isInstanceAdmin: true } });
        // 数据来源换成单源（`src/lib/legacyRoutes.ts`，`task-315`）；下面三条断言与循环体一个字未动 ——
        // 七条路径的 404 负断言是「没留两套页面」的唯一机器证据，不许为了单源削弱它。
        const legacy = LEGACY_RESOURCE_PATHS;
        for (const path of legacy) {
            await page.goto(path);
            // 决策 10：用户 2026-11-12 裁定「不用考虑旧的兼容性，要改就全改」⇒ 不留 redirect。
            await expect(page).toHaveURL(new RegExp(`${path}$`));
            await expect(page.getByTestId("settings-not-found")).toBeVisible();
        }
    });

    test("知识库是后端缺口（G3）：资源区给缺口说明页，左栏那一行可进入解释页", async ({ page }) => {
        await setupMockAuth(page, { capabilities: { isInstanceAdmin: true } });
        await page.goto("/resources/knowledge");
        await expect(page.getByTestId("resources-knowledge-gap")).toBeVisible();
        // 缺口资源没有层 tab（一层都不存在，画 tab 就是编造能力）。
        await expect(page.locator('[data-testid^="resource-layer-tab-"]')).toHaveCount(0);

        const gapRow = page.getByTestId("settings-nav-resource-knowledge");
        await expect(gapRow).toBeVisible();
        await expect(gapRow).toHaveAttribute("href", "/resources/knowledge");
        await expect(page.getByTestId("settings-nav-resource-gap-knowledge")).toHaveCount(0);
    });
});

/**
 * Lead 裁定一的判据：「只读面板必须有 API 不可用时显示什么的显式状态（不是空列表静默）」。
 *
 * <p>这条只能靠**真的让接口失败**来证明：500 时页面上必须出现错误态 + 原因 + 重试，且**不能**
 * 退化成"本工作区还没有技能"（那会把"读不到"说成"没有"）。</p>
 */
test.describe("本工作区技能 · 读失败必须显式", () => {
    // 桩出来的 500 是**有意为之**的失败面，按 mock 门禁的规矩逐条 allow。
    test.use({
        mockAllow: [...DEFAULT_MOCK_ALLOW, String.raw`\/skills\?definitionScope=workspace`],
    });

    test("500 时给错误态 + 原因（不静默成空列表）", async ({ page }) => {
        await setupMockAuth(page, { capabilities: { isInstanceAdmin: true } });
        await page.route(/\/api\/v1\/skills\?definitionScope=workspace/, (route) =>
            route.fulfill({
                status: 500,
                contentType: "application/json",
                body: JSON.stringify({ code: "INTERNAL_ERROR", detail: "boom" }),
            }),
        );

        await page.goto(`/workbench/11111111-1111-4111-8111-111111111111/settings?tab=skills`);
        await expect(page.getByTestId("workspace-skills-error")).toBeVisible();
        await expect(page.getByTestId("workspace-skills-retry")).toBeVisible();
        await expect(page.getByTestId("workspace-skills-empty")).toHaveCount(0);
    });
});
