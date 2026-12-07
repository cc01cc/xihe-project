/**
 * 说明（Lead 2026-11-15 裁定）：本 spec 访问 `scheduled-tasks` 页只为「有面包屑的页面」这一读数，
 * 其列表接口 `GET /workspaces/{id}/scheduled-tasks` 的桩加在 `helpers/auth.ts`（**读数所需**，
 * 不是产品面新增）。此前缺桩 ⇒ 404 ⇒ 严格控制台断言失败 ⇒ 读数有效但 spec 恒红，
 * 那会让后来人分不清「真回归」与「已知红」。
 */
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { EXPECT_TIMEOUT_MS } from "../timeouts";

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";

/**
 * task-174 两条**定向**读数（Lead 2026-11-15 要求：两个读数冲突时不许选一个信）。
 *
 * ① 状态栏 `aria-current`：旧口径在 chat 页读到 0，但 task-1796 收口后会话页也有
 *    「工作台 › 工作区 › 会话」三段，末段是唯一当前页。这里同时报属性计数、`page` 计数、
 *    节点明细与状态栏实例数，避免把 `aria-current="false"` 或重复挂载误读成「两个当前页」。
 *
 * ② 顶部全局页签行：`v-if="tabs.length > 0 && claims === 0"` —— **条件隐藏 ≠ 实例移除**。
 *    必须在**确实有 tab 打开**（`v-if` 为真）的页面读实例数；为 0 才说明实例真的不再渲染。
 */
test.describe("task-174 定向读数", () => {
    test("① 有面包屑的页面：状态栏 aria-current + 面包屑元素存在性", async ({ page }) => {
        await setupMockAuth(page, {});
        await setupMockSessions(page, { sessions: [{ id: "targeted-session", title: "T" }] });
        const reads: Record<string, unknown> = {};

        for (const target of [
            { name: "chat", path: `/workbench/${WORKSPACE_ID}/session/targeted-session` },
            { name: "scheduled", path: `/workbench/${WORKSPACE_ID}/scheduled-tasks` },
        ]) {
            await page.goto(target.path);
            await page.locator('[data-testid="workspace-status-bar"]').waitFor({
                state: "visible",
                timeout: EXPECT_TIMEOUT_MS,
            });
            const bar = page.locator('[data-testid="workspace-status-bar"]');
            reads[target.name] = {
                statusBarInstances: await bar.count(),
                statusBarAriaCurrent: await bar.locator("[aria-current]").count(),
                statusBarAriaCurrentPage: await bar.locator('[aria-current="page"]').count(),
                statusBarAriaCurrentNodes: await bar
                    .locator("[aria-current]")
                    .evaluateAll((nodes) =>
                        nodes.map((node) => ({
                            tag: node.tagName.toLowerCase(),
                            dataSlot: node.getAttribute("data-slot"),
                            current: node.getAttribute("aria-current"),
                            text: (node.textContent ?? "").replace(/\s+/g, " ").trim().slice(0, 40),
                        })),
                    ),
                breadcrumbAny: await page
                    .locator(
                        '[data-testid*="breadcrumb"], nav[aria-label*="面包屑"], [aria-label*="readcrumb"]',
                    )
                    .count(),
                barTextHasWs: (await bar.innerText()).includes("Mock Workspace"),
            };
        }

        console.log("[task174-targeted] " + JSON.stringify(reads));
        // 只钉「两个页面都读到了」，结论由读数 + 卡面裁定，不在这里强行判甲/乙。
        expect(Object.keys(reads)).toEqual(["chat", "scheduled"]);
        // 新 IA 下 chat 与 scheduled 都必须恰好一个状态栏、一个 `aria-current="page"`；
        // 计数包含属性而非节点时，`=2` 可能只是根段写了 `false`，不能据此判重复当前项。
        for (const [name, reading] of Object.entries(reads)) {
            const r = reading as {
                statusBarInstances: number;
                statusBarAriaCurrentPage: number;
            };
            expect(r.statusBarInstances, name + " 只挂一个状态栏").toBe(1);
            expect(r.statusBarAriaCurrentPage, name + " 只保留一个 aria-current=page").toBe(1);
        }
    });

    test("② 有 tab 打开时：全局行实例数（条件隐藏 vs 实例移除）", async ({ page }) => {
        await setupMockAuth(page, {});
        await setupMockSessions(page, {
            sessions: [
                { id: "targeted-a", title: "A" },
                { id: "targeted-b", title: "B" },
            ],
        });
        // 先钉两个会话页签（mainTabs 有内容 ⇒ TabBar 的 v-if 为真）。
        await page.goto(`/workbench/${WORKSPACE_ID}/session/targeted-a`);
        await page
            .locator('[data-testid="workspace-main"]')
            .waitFor({ state: "visible", timeout: EXPECT_TIMEOUT_MS });
        await page.goto(`/workbench/${WORKSPACE_ID}/session/targeted-b`);
        await page
            .locator('[data-testid="workspace-main"]')
            .waitFor({ state: "visible", timeout: EXPECT_TIMEOUT_MS });
        await page.goto(`/workbench/${WORKSPACE_ID}/session/targeted-a`);
        await page
            .locator('[data-testid="workspace-container-tabs"]')
            .first()
            .waitFor({ state: "visible", timeout: EXPECT_TIMEOUT_MS });

        const state = await page.evaluate(() => {
            // task-1868：页签视图已从 `localStorage["xihe-layout-ws:<id>"]` 迁到
            // `sessionStorage["xihe:tab-view:v1:<userId>:<workspaceId>"]` 的
            // `sessions[sessionId].mainTabs`。这里扫描前缀而不是猜 userId，避免测试复制仓储键。
            const key = Object.keys(sessionStorage).find((k) => k.startsWith("xihe:tab-view:v1:"));
            const raw = key ? sessionStorage.getItem(key) : null;
            const parsed = raw
                ? (JSON.parse(raw) as {
                      sessions?: Record<string, { mainTabs?: string[] }>;
                  })
                : null;
            const mainTabs = Object.values(parsed?.sessions ?? {}).flatMap(
                (session) => session.mainTabs ?? [],
            );
            return {
                layoutKey: key ?? null,
                mainTabs,
                globalTabBarRows: document.querySelectorAll('[data-testid="workspace-tab-bar"]')
                    .length,
                containerRowTabs: Array.from(
                    document.querySelectorAll('[data-testid="workspace-container-tabs"]'),
                ).map((node) => ({
                    container: node.getAttribute("data-container"),
                    tabs: node.querySelectorAll('[role="tab"]').length,
                })),
            };
        });

        console.log("[task174-targeted] " + JSON.stringify({ judge2: state }));
        // 「有 tab 打开」这个前提必须先成立，否则「全局行 = 0」可能只是因为 v-if 为假。
        expect(state.layoutKey, "前提：使用新的 tab-view 存储键").toContain("xihe:tab-view:v1:");
        expect((state.mainTabs ?? []).length, "前提：至少一个钉住的页签").toBeGreaterThan(0);
        expect(state.globalTabBarRows, "全局行实例数（前提已成立）").toBe(0);
    });
});
