import { expect, test } from "./helpers/mock-test";
import type { Route, Page } from "@playwright/test";
import { PERMISSION_ATOMS } from "./helpers/auth";

const META: Record<string, Record<string, unknown>> = {
    chunkSize: {
        key: "chunkSize",
        source: "instance",
        locked: false,
        writable: true,
        reason: null,
        instanceEligible: true,
        defaultPresent: true,
        overridable: true,
    },
    topK: {
        key: "topK",
        source: "code",
        locked: false,
        writable: true,
        reason: null,
        instanceEligible: true,
        defaultPresent: true,
        overridable: true,
    },
    chunkOverlap: {
        key: "chunkOverlap",
        source: "instance",
        locked: false,
        writable: true,
        reason: null,
        instanceEligible: true,
        defaultPresent: true,
        overridable: true,
    },
    minScore: {
        key: "minScore",
        source: "env",
        locked: true,
        writable: false,
        reason: "ENV_LOCKED",
        instanceEligible: true,
        defaultPresent: false,
        overridable: true,
    },
};

async function mockConfig(page: Page, role: "ADMIN" | "USER") {
    await page.addInitScript((role) => {
        localStorage.setItem("xihe-token", "mock-token");
        localStorage.setItem(
            "xihe-user",
            JSON.stringify({
                id: "user-1",
                email: "test@xihe.local",
                name: "Test",
                // PLAN-0610 W3-2b decision #22: authority comes from the capability projection,
                // never from the retired `role` string — `authStore.isAdmin` reads
                // `user.capabilities.isInstanceAdmin`. A fixture that only carries `role` models a
                // pre-upgrade cached user, so the instance layer this spec is about is unreachable
                // (the page silently falls back to the user layer and every source reads "user").
                capabilities: {
                    isInstanceAdmin: role === "ADMIN",
                    isInstanceSuper: role === "ADMIN",
                    workspaceAdminOf:
                        role === "ADMIN" ? ["11111111-1111-4111-8111-111111111111"] : [],
                },
            }),
        );
        localStorage.setItem(
            "xihe-workspace",
            JSON.stringify({
                id: "11111111-1111-4111-8111-111111111111",
                name: "Mock Workspace",
                ownerId: "user-1",
            }),
        );
    }, role);
    await page.route("**/api/v1/**", async (route) => {
        await route.fulfill({ status: 200, contentType: "application/json", body: "{}" });
    });
    /**
     * task-248（2026-11-15）：兜底 `{}` 会把 `GET /me/permissions` 吃成**空投影**，而自 D-1521
     * （`f66d091d3`，11:37）起实例层域页的读面判据是**动作原子** `READ_INSTANCE_CONTENT`，
     * 不是能力位 `isInstanceAdmin`（`src/views/settings/SettingsDomainView.vue:86-92`：
     * `selfPermissionsStatus === "ready" && !auth.canReadInstanceContent` ⇒ 渲染 403 视图、**不挂域面板**）。
     * 本 spec 的 localStorage 只种了能力位 ⇒ 实测页面渲「这一层需要实例管理员能力」、`config-domain-rag` 不存在。
     * 修法与同族先例一致（`config-settings.spec.ts:42-66`、`plan-0752-settings-ia.spec.ts:105`）：
     * **只补这一条投影**，原子表复用夹具导出的 `PERMISSION_ATOMS`，不在这里拼第二份词表；
     * **必须注册在兜底之后**（Playwright LIFO ⇒ 后注册者胜）。
     */
    await page.route("**/api/v1/me/permissions", (route: Route) => {
        if (route.request().method() !== "GET") return route.fallback();
        return route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                userId: "user-1",
                // 必须是**双态**桩：本 spec 有三条用例故意用 USER（`ordinary user has no instance layer
                // in the settings sidebar`）验证「没有原子 ⇒ 侧栏不出实例层、域页 403」。
                // 无条件给满原子会把这个负例变成假绿（第一次改完就是这样红的：11 passed / 1 failed）。
                instanceCapabilities:
                    role === "ADMIN"
                        ? ["isInstanceAdmin", "isInstanceSuper", "canCreateWorkspace"]
                        : [],
                instancePermissions: role === "ADMIN" ? PERMISSION_ATOMS : [],
                workspaces: [
                    {
                        workspaceId: "11111111-1111-4111-8111-111111111111",
                        workspaceRole: role === "ADMIN" ? "WS_OWNER" : "WS_VIEWER",
                        workspaceAdmin: role === "ADMIN",
                        permissions: role === "ADMIN" ? PERMISSION_ATOMS : [],
                    },
                ],
            }),
        });
    });
    // task-466（D-1322 统一口径，照 task-461 / BL-318 先例）：兜底 `200 {}` 会吞掉页面合法调用的
    // 会话集合面（`/sessions?scope=workspaceless` 与 `/workspaces/{id}/sessions`），`api.ts` 的
    // `normalizeSessionListPayload` 要求 `sessions` 数组 ⇒ `{}` 必 throw ⇒ logger[ERROR] ⇒ 共享 console 门红。
    // **后注册者优先（LIFO）**，所以这条必须在兜底之后。非 GET 仍 `fallback()` 交回上层。
    // **边界**：`{sessions: []}` 是合法空集，在这里成立只因为本 spec **不断言会话内容**；
    // 要验会话内容的 spec 必须给真行，空集会让断言变成空断言（D-1281 同族）⇒ 不许照抄到需要内容的场景。
    await page.route(/\/api\/v1\/(?:workspaces\/[^/]+\/)?sessions(?:\?.*)?$/, (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        return route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ sessions: [] }),
        });
    });
    // PLAN-0560: workspace settings page resolves the workspace context first.
    await page.route("**/api/v1/workspaces/11111111-1111-4111-8111-111111111111", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                id: "11111111-1111-4111-8111-111111111111",
                name: "Mock Workspace",
                ownerId: "user-1",
            }),
        }),
    );
    const handleMeta = async (route: any) => {
        const requestUrl = new URL(route.request().url());
        const domain = requestUrl.pathname.split("/")[4] ?? "";
        const layer = requestUrl.searchParams.get("layer") ?? "instance";
        const keys =
            domain === "rag"
                ? Object.values(META).map((item) => ({ ...item }))
                : domain === "model-config"
                  ? [
                        {
                            key: "profile",
                            source: "user",
                            locked: false,
                            writable: true,
                            reason: null,
                            instanceEligible: false,
                            defaultPresent: false,
                            overridable: true,
                        },
                        {
                            key: "modelParams",
                            source: "user",
                            locked: false,
                            writable: true,
                            reason: null,
                            instanceEligible: false,
                            defaultPresent: false,
                            overridable: true,
                        },
                    ]
                  : [];
        if (layer === "user") {
            keys.forEach((item: any) => {
                if (item.key === "chunkSize") Object.assign(item, { source: "user" });
                if (item.key === "chunkOverlap") Object.assign(item, { source: "instance" });
                if (item.key === "minScore") Object.assign(item, { source: "env", locked: true });
            });
        }
        if (layer === "workspace") {
            keys.forEach((item: any) => {
                if (item.key === "chunkSize") Object.assign(item, { source: "workspace" });
                if (item.key === "chunkOverlap") Object.assign(item, { source: "instance" });
            });
        }
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ domain, layer, keys }),
        });
    };
    await page.route("**/api/v1/config/**", async (route) => {
        const requestUrl = new URL(route.request().url());
        const domain = requestUrl.pathname.split("/").pop() ?? "";
        if (domain === "meta") {
            await route.fallback();
            return;
        }
        const layer = requestUrl.searchParams.get("layer");
        const entries =
            domain === "rag"
                ? layer === "workspace"
                    ? { chunkSize: "800", minScore: "0.35" }
                    : layer === "user"
                      ? { chunkSize: "1200", minScore: "0.35" }
                      : { chunkSize: "1000", chunkOverlap: "200", minScore: "0.35" }
                : {};
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                domain,
                entries,
                envOverridden: domain === "rag" ? { minScore: "0.35" } : {},
            }),
        });
    });
    await page.route("**/api/v1/config/*/meta**", handleMeta);
    await page.route("**/api/v1/provider-connections**", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ connections: [] }),
        }),
    );
    await page.route("**/api/v1/events**", (route) =>
        route.fulfill({
            status: 200,
            headers: { "Content-Type": "text/event-stream" },
            body: "retry: 5000\n\n",
        }),
    );
}

/**
 * 展开 rag 域卡，**只展开、不切换**（task-474）。
 *
 * <p>旧写法 `domain.locator("button").first().click()` 是**盲点第一个按钮**：`ConfigDomainPanel.vue`
 * 的头部按钮 `config-domain-toggle-${domain}` 就排第一，而域卡自 `9e63df3d2 feat(ui): 配置域卡默认展开`
 * 起**默认展开**（`:90 const expanded = ref(true)`）⇒ 那一下点击是在**收起**卡片 ⇒ 字段全被 `v-if="expanded"`
 * 摘掉 ⇒ 4 条用例红在「字段找不到」。**产品没错**（默认展开是有意的），错的是这条交互假设过期（D-1333 第一类）。
 * 所以：只在 `aria-expanded === "false"` 时点，并**正向前置**断言字段真的可见 —— 万一以后默认态再翻回折叠，
 * 这里仍会展开成功，而不会静默地什么都不做。</p>
 */
async function openRag(page: Page) {
    const domain = page.getByTestId("config-domain-rag");
    await expect(domain).toBeVisible();
    const toggle = page.getByTestId("config-domain-toggle-rag");
    if ((await toggle.getAttribute("aria-expanded")) === "false") {
        await toggle.click();
        await expect(toggle).toHaveAttribute("aria-expanded", "true");
    }
    // 字段只在展开态渲染（`ConfigDomainPanel.vue:627` 的 `v-if="expanded"`）⇒ 可见即「卡确实是开的」。
    await expect(page.getByTestId("config-field-rag-chunkSize")).toBeVisible();
}

test.describe("PLAN-0554 config provenance", () => {
    test("instance shows source, code default and env lock without a lock switch", async ({
        page,
    }) => {
        await mockConfig(page, "ADMIN");
        // 旧：/settings/config 的 instance 层签；新：instance 层的 rag 域页（一页一域）。
        await page.goto("/settings/instance/rag", { waitUntil: "load" });
        await openRag(page);

        // 48aef0f26：层名与人话都换了 zh 词表（实例层 / 可被覆盖 / 默认值 / 环境变量锁定）。
        await expect(page.getByTestId("config-source-rag-chunkSize")).toContainText("实例层");
        await expect(page.getByTestId("config-source-rag-chunkSize")).toContainText("可被覆盖");
        await expect(page.getByTestId("config-source-rag-topK")).toContainText("默认值");
        await expect(page.getByTestId("config-source-rag-minScore")).toContainText("环境变量锁定");
        await expect(page.getByTestId("config-env-lock-rag-minScore")).toBeVisible();
        await expect(page.locator('input[type="checkbox"][name*="lock"]')).toHaveCount(0);
        await expect(page.getByRole("button", { name: /锁定|解锁/ })).toHaveCount(0);
    });

    test("user layer shows own value and inheritance", async ({ page }) => {
        await mockConfig(page, "ADMIN");
        // 旧：切到用户层签；新：用户层的 rag 域页。
        await page.goto("/settings/user/rag", { waitUntil: "load" });
        await openRag(page);

        await expect(page.getByTestId("config-source-rag-chunkSize")).toContainText("个人层");
        // task-251/D-1043：继承行 = 来源短语徽标（实例默认）+ 一句「继承自上层」，不复述同一层名。
        const inherited = page.getByTestId("config-source-rag-chunkOverlap");
        await expect(inherited).toContainText("实例默认");
        await expect(inherited).toContainText("继承自上层");
        await expect(inherited).not.toContainText("实例层继承自");
        await expect(page.getByTestId("config-source-rag-minScore")).toContainText("环境变量锁定");
    });

    // PLAN-0752 V6（task-133）：点继承层徽标 ⇒ 跳到对应层同一条目并**聚焦**那条目。
    // 旧口径 V18 只把「徽标跳转」列成覆盖面（verify.md:113 自陈缺断言），这条把它变成判据：
    // ①落地 URL 的层与域正确且带 #<setting-key>；②目标行获得焦点并短暂高亮；③**无整页刷新**。
    test("inherited source chip jumps to the same key on the instance layer", async ({ page }) => {
        await mockConfig(page, "ADMIN");
        await page.goto("/settings/user/rag", { waitUntil: "load" });
        await openRag(page);

        // 用户层里 chunkOverlap 由实例层生效 ⇒ 继承层徽标可点（chunkSize 是生效层，不可点）
        const jump = page.getByTestId("config-source-jump-rag-chunkOverlap");
        await expect(jump).toBeVisible();
        await expect(page.getByTestId("config-source-jump-rag-chunkSize")).toHaveCount(0);

        // ③ 无整页刷新的判据：SPA 内跳转会保留 window 上的标记，整页刷新会把它抹掉。
        //    （不用 framenavigated —— 同文档 pushState 也会触发它，判不出「刷新」）
        //    偏离卡面：卡里给的备选是 performance.navigation 判据，但它已废弃（Navigation
        //    Timing L1），且"某事件没触发"是**负向证据**（监听器漏挂也会绿）；这里换成**正向
        //    证据**——整页刷新必然重建 window，标记必然消失。Lead 已于 VW-35 批准该偏离。
        await page.evaluate(() => {
            (window as unknown as { __spaMarker?: string }).__spaMarker = "alive";
        });
        await jump.click();

        // ① 落地 URL：实例层 + 同域 + 锚点
        await expect(page).toHaveURL(/\/settings\/instance\/rag#chunkOverlap$/);
        // ② 目标行：自动展开、获得焦点、短暂高亮
        const row = page.getByTestId("config-field-rag-chunkOverlap");
        await expect(row).toBeVisible();
        await expect(row).toHaveClass(/ring-2/);
        expect(await page.evaluate(() => document.activeElement?.getAttribute("data-testid"))).toBe(
            "config-field-rag-chunkOverlap",
        );
        // ③ 标记仍在 ⇒ 没有整页刷新
        expect(
            await page.evaluate(
                () => (window as unknown as { __spaMarker?: string }).__spaMarker ?? "",
            ),
        ).toBe("alive");
    });

    test("workspace settings config tab shows workspace override and instance inheritance", async ({
        page,
    }) => {
        await mockConfig(page, "ADMIN");
        // task-112：原用例验「工作区覆盖 + 继承自 instance」，宿在已废弃的工作区「配置」标签上
        // （task-253 用户 2026-11-10 裁定，提交 51c1d2a40）。工作区层整体移除后，覆盖语义只剩
        // instance → user 两层 ⇒ 改到用户层 rag 域页，并把「不再是 workspace 来源」写成正面断言。
        await page.goto("/settings/user/rag", { waitUntil: "load" });
        await openRag(page);

        await expect(page.getByTestId("config-source-rag-chunkSize")).toBeVisible();
        await expect(page.getByTestId("config-source-rag-chunkSize")).not.toContainText(
            "workspace",
        );
        await expect(page.getByTestId("config-source-rag-chunkOverlap")).toContainText("实例默认");
        await expect(page.getByTestId("config-source-rag-chunkOverlap")).toContainText(
            "继承自上层",
        );
    });

    test("ordinary user has no instance layer in the settings sidebar", async ({ page }) => {
        await mockConfig(page, "USER");
        await page.goto("/settings/user/rag", { waitUntil: "load" });

        // 旧：页签里只有 user（无 instance / workspace 签）；新：侧栏只渲染「用户配置」一段层分组。
        // 058220aa0 给层分组加了入口数徽标（SettingsSidebar.vue:117/244），组标题从此是两段文本
        //（「用户配置」+「N 个入口」）⇒ 原来写死的 toHaveText("用户配置") 必然漂移。
        // 改法按 D-889：断言**性质**，不写某次渲染的**结果值**（12）。
        // task-250 §4.1：`settings-nav-group-primary` 在 `SettingsSidebar.vue:324/434` **双挂载**
        //（管理员场景 strict-mode 命中多元素）⇒ 改按全树唯一 id 定位（先例 task-242/plan-0651），
        //  组名与入口数徽标分开断言（整按钮 textContent 会把两段文本拼成一串）。
        const userGroup = page.locator("#settings-nav-user");
        await expect(userGroup).toHaveCount(1);
        await expect(userGroup).toContainText("个人配置");
        // 普通用户侧栏不得出现实例层分组：正向计数断言比「整按钮不含某串」更硬。
        await expect(page.locator("#settings-nav-instance")).toHaveCount(0);
        // 徽标数字的真性质：**等于该组实际渲染的入口数**（域链接 + 资源链接，资源含缺口占位）。
        // 这样写的好处：域/资源矩阵变（增加域、缺口补齐）时，徽标和链接一起变，断言仍成立；
        // 而写死 12 会把「矩阵变了」误报成「产品坏了」。
        const badgeNumber = Number(
            ((await page.getByTestId("settings-nav-count-user").innerText()) || "").match(
                /\d+/,
            )?.[0],
        );
        const renderedEntries = await page
            .locator(
                '[data-testid^="settings-nav-domain-user-"], [data-testid^="settings-nav-resource-"]',
            )
            .evaluateAll((elements) =>
                elements
                    .map((element) => element.getAttribute("data-testid") ?? "")
                    // 资源**分组容器**也带前缀，它不是入口，必须排除，否则恒差 1。
                    .filter((testId) => testId !== "settings-nav-resource-group"),
            );
        expect(renderedEntries.length).toBeGreaterThan(0);
        expect(Number.isNaN(badgeNumber) ? -1 : badgeNumber).toBe(renderedEntries.length);
        // 域链接必须全是用户层 URL —— 既没有 instance 段，也没有退役的 Policy 入口。
        // task-172：域链接 id 变成层限定 per-domain，「全部域链接」语义用前缀选择器取。
        const hrefs = await page
            .locator('[data-testid^="settings-nav-domain-"]')
            .evaluateAll((els) => els.map((el) => el.getAttribute("href") ?? ""));
        expect(hrefs.length).toBeGreaterThan(0);
        expect(hrefs.every((href) => /^\/settings\/user\/[\w-]+$/.test(href))).toBe(true);
        expect(hrefs.some((href) => href.includes("/policy"))).toBe(false);
        // 实例独占域对普通用户不存在：直链落 404 视图，且不渲染该域面板。
        await page.goto("/settings/user/logging", { waitUntil: "load" });
        await expect(page.getByTestId("settings-not-found")).toBeVisible();
        await expect(page.getByTestId("config-domain-logging")).toHaveCount(0);
    });

    test("provider connection keeps master-detail, new-connection and source summary", async ({
        page,
    }) => {
        await mockConfig(page, "ADMIN");
        // 旧：切到用户层签再看 ProviderHub；新：用户层 model-config 域页就是 ProviderHub 的宿主。
        await page.goto("/settings/user/model-config", { waitUntil: "load" });

        await expect(page.getByTestId("provider-hub")).toBeVisible();
        await expect(page.getByTestId("provider-hub-connect")).toBeVisible();
        await expect(page.getByTestId("provider-connection-search")).toBeVisible();
        // task-170/F-07：摘要默认只留人话结论 + 「查看」；技术标识在展开区，先展开再断言明细。
        // 并域后 model-config 页里 ProviderHub 分区与通用面板各渲染一份摘要 ⇒ 收进
        // provider-partition，避免 strict-mode 双命中。
        const providerPartition = page.getByTestId("provider-partition");
        const summary = providerPartition.getByTestId("config-source-summary-model-config");
        await expect(summary).toContainText("生效来源");
        await expect(summary).not.toContainText("model-config.profile");
        const summaryToggle = providerPartition.getByTestId(
            "config-source-summary-toggle-model-config",
        );
        await expect(summaryToggle).toHaveAttribute("aria-expanded", "false");
        await summaryToggle.click();
        await expect(summaryToggle).toHaveAttribute("aria-expanded", "true");
        await expect(summary).toContainText("model-config.profile");
    });
});
