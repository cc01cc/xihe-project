import { type Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";

/**
 * task-118（D-1907 rev7 红线）：**会话页不挂工作区级导航带**。
 *
 * <p>为什么断言必须落在 e2e：这条改动的失败形态是「静默消失」——
 * 挂载点 `#workspace-nav-actions` 若随导航带一起被摘掉，六面板开关会退回
 * `WorkspaceToolbar` 的原地分支（`md:hidden`，桌面不可见），而单测里"点得到按钮"照样绿。
 * 同理"会话页没有导航带"也不能只靠单元测试（路由 meta + 壳层 v-if 两处都可能被改回）。
 *
 * <p>task-1372 后会话页 y=0 是 32px 会话顶栏（`session-topbar`），容器页签行从 y=32 开始。
 * 同一工作区的 `/members` 页仍渲染工作区级导航带（`workspace-secondary-nav`）。判据因此从
 * 「页签行贴顶」改成「顶栏贴顶 + 页签行紧随其后」，不删除「会话页无工作区导航」的要求。
 */
const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const CHAT_PATH = `/workbench/${WORKSPACE_ID}/session/session-1`;

/** 与会话页同一套桩（沿用 viewport-matrix 的口径：config/provider/mcp/environment 全给显式桩）。 */
async function setupFixtures(page: Page) {
    await setupMockAuth(page);
    await setupMockSessions(page, { sessions: [{ id: "session-1", title: "Chrome Test" }] });
    await page.addInitScript(() => {
        localStorage.setItem("xihe-mock-filetree", JSON.stringify([]));
    });
    await page.route("**/api/v1/config/**", (route) =>
        route.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({}) }),
    );
    await page.route("**/api/v1/provider-catalog", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ catalogRevision: "chrome", providers: [] }),
        }),
    );
    await page.route("**/api/v1/provider-connections", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ connections: [] }),
        }),
    );
    await page.route("**/api/v1/mcp", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                jsonrpc: "2.0",
                id: 1,
                result: { content: [{ type: "text", text: JSON.stringify({ entries: [] }) }] },
            }),
        }),
    );
    await page.route(`**/api/v1/workspaces/${WORKSPACE_ID}/environment`, (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                workspaceId: WORKSPACE_ID,
                status: "ready",
                storageBackend: "host_directory",
                storageRef: WORKSPACE_ID,
                executionSpec: {
                    status: "assigned",
                    generation: 1,
                    sandboxSpecHash: "chrome-spec",
                },
                runtime: { status: "ready", deviceId: "chrome-device", lastHeartbeatAt: "now" },
            }),
        }),
    );
    // team_tasks 是聊天列仍保留的只读投影；形状必须过 `api.ts` 的 normalize。
    await page.route("**/api/v1/sessions/*/team-tasks", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ tasks: [] }),
        }),
    );
}

test.describe("task-118：会话页不挂工作区级导航带", () => {
    test.use({ viewport: { width: 1920, height: 1080 }, deviceScaleFactor: 1 });

    test("会话页 workspace-nav-* 计数为 0，且顶带首行是容器页签行", async ({ page }) => {
        await setupFixtures(page);
        await page.goto(CHAT_PATH);

        // ① 导航带本体不渲染：整族 testid 一个都不许出现（`workspace-nav-actions` 已迁走，不在这族里）。
        await expect(page.getByTestId("workspace-secondary-nav")).toHaveCount(0);
        await expect(page.locator('[data-testid^="workspace-nav-"]')).toHaveCount(0);
        // 反证：同一个工作区的成员页仍有导航带（否则"0"可能只是页面没加载完）。
        await page.goto(`/workbench/${WORKSPACE_ID}/members`);
        await expect(page.getByTestId("workspace-secondary-nav")).toBeVisible();
        await expect(page.locator('[data-testid^="workspace-nav-"]').first()).toBeVisible();
    });

    test("会话页 y=0 是 32px 会话顶栏，容器页签行从 y=32 开始，开合图标不落右栏", async ({
        page,
    }) => {
        await setupFixtures(page);
        await page.goto(CHAT_PATH);

        const topbar = page.getByTestId("session-topbar");
        const mainRow = page.locator(
            '[data-testid="workspace-container-tabs"][data-container="main"]',
        );
        await expect(topbar).toBeVisible();
        await expect(mainRow).toBeVisible();
        const topbarBox = await topbar.boundingBox();
        const rowBox = await mainRow.boundingBox();
        expect(topbarBox, "会话页顶栏必须可见").not.toBeNull();
        expect(rowBox, "容器页签行必须可见").not.toBeNull();
        expect(Math.abs((topbarBox?.y ?? Number.NaN) - 0)).toBeLessThanOrEqual(1);
        expect(Math.round(topbarBox?.height ?? 0)).toBe(32);
        expect(Math.round(rowBox?.y ?? -1), "容器页签行应紧接顶栏之后").toBe(32);
        expect(Math.round(rowBox?.height ?? 0)).toBe(32);

        // ② task-1372：开合图标在页级顶栏，不在 main 行，也不在右栏子树里。
        await expect(topbar.locator('[data-testid="workspace-dock-toggle"]')).toHaveCount(1);
        await expect(mainRow.locator('[data-testid="workspace-dock-toggle"]')).toHaveCount(0);
        await expect(
            page.locator('[data-container="right"] [data-testid="workspace-dock-toggle"]'),
        ).toHaveCount(0);
        // 六面板图标簇已整体退役（task-137）：负向判据 = 零残留，强度不降。
        await expect(page.getByTestId("workspace-panel-actions")).toHaveCount(0);

        // ③ 会话设置入口 teleport 进顶栏：右栏折叠/不在时它仍可读，且不在右栏子树里。
        await expect(page.getByTestId("session-settings")).toHaveCount(1);
        await expect(topbar.getByTestId("session-settings-summary")).toHaveCount(1);
        await expect(
            page.locator('[data-container="right"] [data-testid="session-settings"]'),
        ).toHaveCount(0);
    });

    test("工作区自己的页面入口不变：/members 与 /settings 均可达（深链合法）", async ({ page }) => {
        await setupFixtures(page);
        await page.goto(`/workbench/${WORKSPACE_ID}/members`);
        // 导航项来自路由表（useWorkspaceNav），本卡只保证导航带仍在、两个入口仍在。
        const navItems = page.locator('[data-testid^="workspace-nav-"]');
        await expect(navItems.first()).toBeVisible();
        expect(await navItems.count()).toBeGreaterThanOrEqual(6);
        await expect(page.getByTestId("workspace-nav-settings")).toBeVisible();
        await page.getByTestId("workspace-nav-settings").click();
        await expect(page).toHaveURL(new RegExp(`/workbench/${WORKSPACE_ID}/settings`));
    });

    /**
     * task-5（DSD-1450 / Q-65）：**会话页顶部不再有「设置」入口**，会话设置只经摘要行（右栏 `session-config`）。
     *
     * <p>task-1372 后会话设置摘要 teleport 到 32px 页级顶栏。判据因此分成两件事：顶栏内没有
     * **工作区级**设置入口；会话设置只能经摘要行打开 `session-config` 页签。</p>
     */
    test("task-5（DSD-1450）：会话顶栏没有工作区设置入口，会话设置只经摘要行进 session-config", async ({
        page,
    }) => {
        await setupFixtures(page);
        await page.goto(CHAT_PATH);
        await expect(page.getByTestId("session-settings-summary")).toBeVisible();

        // ① 工作区导航带整族为 0：会话页顶部不许出现工作区级的「设置」入口。
        //    反证在第三条用例：工作区页上 workspace-nav-settings 仍存在且可点（D-1907 的入口没被误删）。
        await expect(page.locator('[data-testid^="workspace-nav-"]')).toHaveCount(0);

        // ② 页级顶栏内不得出现工作区级设置入口。会话摘要自身是**会话级**唯一入口，
        //    它 teleport 到顶栏是现行契约，不能把它误判成工作区设置。
        const offenders = await page.evaluate(() => {
            const hits: { testid: string | null; text: string; top: number }[] = [];
            const topbar = document.querySelector<HTMLElement>('[data-testid="session-topbar"]');
            if (!topbar) return [{ testid: null, text: "missing session-topbar", top: -1 }];
            for (const el of Array.from(topbar.querySelectorAll<HTMLElement>("*"))) {
                const rect = el.getBoundingClientRect();
                if (rect.width === 0 && rect.height === 0) continue;
                if (el.closest('[data-testid="session-settings-summary"]')) continue;
                const own = Array.from(el.childNodes)
                    .filter((node) => node.nodeType === Node.TEXT_NODE)
                    .map((node) => (node.textContent ?? "").trim())
                    .join(" ");
                const hay = `${own} ${el.getAttribute("aria-label") ?? ""} ${el.getAttribute("title") ?? ""}`;
                if (/工作区.*(设置|配置)|(设置|配置).*工作区/.test(hay)) {
                    hits.push({
                        testid: el.dataset.testid ?? null,
                        text: hay.trim(),
                        top: Math.round(rect.top),
                    });
                }
            }
            return hits;
        });
        expect(
            offenders,
            `会话顶栏内不得有工作区级设置入口，实际命中：${JSON.stringify(offenders)}`,
        ).toEqual([]);
        await expect(page.locator('[data-testid="workspace-nav-settings"]')).toHaveCount(0);

        // ③ 唯一入口：点摘要行 ⇒ 右栏恰好开出一个 pane:right:session-config:<sid>，且它被选中。
        await page.getByTestId("session-settings-summary").click();
        const configTab = page.getByTestId("dock-tab-pane:right:session-config:session-1");
        await expect(configTab).toBeVisible();
        await expect(configTab).toHaveAttribute("aria-selected", "true");
        await expect(
            page.locator('[data-testid^="dock-tab-pane:right:session-config:"]'),
        ).toHaveCount(1);
    });
});
