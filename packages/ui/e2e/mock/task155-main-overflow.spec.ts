// task-155：主栏页签行上限与溢出策略。
//
// task-1738 起主栏页签按会话隔离：打开多个会话不再累积成 workspace-global 页签。
// 溢出态必须在同一会话内构造，本文件用「合法面板 + 会话主区迁移夹具」把主栏铺满，
// 再通过行尾「+」创建一个空白页签制造第 9 个页签。
//
// 判据保持不变：
//   ① 上限生效（8 个可见页签，第 9 个进溢出）；
//   ② 溢出触发器显示计数并能列出溢出页签；
//   ③ 溢出时「+」不被覆盖、宽 > 0、全部页签可达。
import { expect, test, type Page } from "@playwright/test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS } from "../timeouts";
import { DOCK_TAB_IDS } from "../../src/composables/useWorkspaceLayout";
import { MAIN_MAX_TABS } from "../../src/features/workspace/lib/workTabs";
import { SESSION_CONFIG_VIEW } from "../../src/features/workspace/lib/panelTabs";

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const SESSION_ID = "task155-session";
const OTHER_SESSION_ID = "task155-other";
const SESSIONS = [SESSION_ID, OTHER_SESSION_ID] as const;
/** 合法主区页签：会话聊天 + 6 个静态面板 + 会话配置迁移页签 = 上限 8。 */
const SEEDED_MAIN_TABS = [
    `session:${SESSION_ID}:chat`,
    ...DOCK_TAB_IDS.slice(0, MAIN_MAX_TABS - 2).map((view) => `pane:main:${view}`),
    `pane:main:${SESSION_CONFIG_VIEW}:${SESSION_ID}`,
];

function log(tag: string, payload: object): void {
    console.log("[task155] " + tag + " " + JSON.stringify(payload));
}

function mainRow(page: Page) {
    return page.locator('[data-testid="workspace-container-tabs"][data-container="main"]');
}

/**
 * task-1868 key format, mirrored here instead of importing `useTabWorkspaceView`:
 * that module imports the auth store, whose module graph reaches the router and
 * `createWebHistory()` at collection time (no `location` in the Playwright worker).
 * The storage key is the contract under test, so a literal mirror is intentional.
 */
const TAB_WORKSPACE_VIEW_PREFIX = "xihe:tab-view:v1:";

function tabWorkspaceViewKey(userId: string, workspaceId: string): string {
    return `${TAB_WORKSPACE_VIEW_PREFIX}${encodeURIComponent(userId)}:${encodeURIComponent(
        workspaceId,
    )}`;
}

async function boot(page: Page): Promise<void> {
    await setupMockAuth(page, {});
    await setupMockSessions(page, {
        sessions: SESSIONS.map((id) => ({ id, title: id })),
    });
    // task-1867: the workbench withholds its default geometry until the CP layout GET
    // resolves. Without this stub the request would reach the catch-all 404 and the
    // shell would stay on its loading surface.
    await page.route(/\/api\/v1\/user-layouts(?:\/.*)?$/, async (route) => {
        const url = new URL(route.request().url());
        const patch = (route.request().postDataJSON() ?? {}) as {
            navWidth?: number | null;
            treeWidth?: number | null;
            dockWidth?: number | null;
        };
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                scope: url.pathname.includes("/workspaces/") ? "workspace" : "global",
                workspaceId: url.pathname.includes("/workspaces/")
                    ? decodeURIComponent(url.pathname.split("/").at(-1) ?? "")
                    : null,
                navWidth: patch.navWidth ?? null,
                treeWidth: patch.treeWidth ?? null,
                dockWidth: patch.dockWidth ?? null,
                orgTreeWidth: null,
                sessionOrder: [],
                pinnedPanelViews: [],
                mainFloorHintShown: false,
                schemaVersion: 1,
                revision: route.request().method() === "GET" ? 0 : 1,
            }),
        });
    });
}

/** 迁移夹具：把合法的会话主区页签写进 task-1868 的 browser-tab-private 存储。 */
async function seedSessionMainTabs(page: Page, ids: readonly string[]): Promise<void> {
    const key = tabWorkspaceViewKey("user-1", WORKSPACE_ID);
    await page.addInitScript(
        (payload) => {
            sessionStorage.setItem(payload.key, JSON.stringify(payload.value));
        },
        {
            key,
            value: {
                version: 1,
                sessions: {
                    [SESSION_ID]: {
                        mainTabs: ids,
                        activeMainTab: ids[0] ?? null,
                        rightTabs: [],
                        activeRightTab: null,
                        treeCollapsed: false,
                        dockCollapsed: true,
                        dockFocus: false,
                        activeColumn: "main",
                        openTarget: "right",
                    },
                },
            },
        },
    );
}

async function openSession(page: Page, sessionId = SESSION_ID): Promise<void> {
    await page.goto(`/workbench/${WORKSPACE_ID}/session/${sessionId}`);
    await page.locator('[data-testid="workspace-main"]').waitFor({
        state: "visible",
        timeout: EXPECT_TIMEOUT_MS,
    });
}

interface OverflowReading {
    tabCount: number;
    tablistScrollWidth: number;
    tablistClientWidth: number;
    tablistOverflowX: string;
    /** 行（nav）自身的右边界 —— 溢出判定的对照基准。 */
    navRight: number;
    /** 最后一个页签中心是否还能被指针命中（被裁剪/被覆盖 = false）。 */
    lastTabHittable: boolean;
    lastTabRight: number;
    /** 行尾「+」中心命中的是不是它自己（被溢出的页签盖住 = false）。 */
    plusHittable: boolean;
    plusWidth: number;
}

async function measure(page: Page): Promise<OverflowReading> {
    return page.evaluate(() => {
        const nav = document.querySelector(
            '[data-testid="workspace-container-tabs"][data-container="main"]',
        );
        if (!nav) {
            throw new Error("main 行不存在");
        }
        const tablist = nav.querySelector('[role="tablist"]');
        const tabs = Array.from(nav.querySelectorAll('[role="tab"]'));
        const last = tabs[tabs.length - 1];
        const plus = nav.querySelector('[data-testid="workspace-container-plus-main"]');
        const hit = (el: Element | null): boolean => {
            if (!el) return false;
            const box = el.getBoundingClientRect();
            const target = document.elementFromPoint(box.x + box.width / 2, box.y + box.height / 2);
            return !!target && (target === el || el.contains(target));
        };
        return {
            tabCount: tabs.length,
            tablistScrollWidth: tablist?.scrollWidth ?? -1,
            tablistClientWidth: tablist?.clientWidth ?? -1,
            tablistOverflowX: tablist ? getComputedStyle(tablist).overflowX : "none",
            navRight: nav.getBoundingClientRect().right,
            lastTabHittable: hit(last),
            lastTabRight: last ? last.getBoundingClientRect().right : Number.NaN,
            plusHittable: hit(plus),
            plusWidth: plus ? plus.getBoundingClientRect().width : 0,
        };
    });
}

test.describe("task-155 主栏页签行上限与溢出策略", () => {
    test("① 同一会话铺满 8 个合法页签：上限生效且不跨会话累积", async ({ page }) => {
        await page.setViewportSize({ width: 1920, height: 1080 });
        await boot(page);
        await seedSessionMainTabs(page, SEEDED_MAIN_TABS);

        await openSession(page);
        expect(SEEDED_MAIN_TABS, "夹具必须正好铺到上限").toHaveLength(MAIN_MAX_TABS);
        await expect(mainRow(page).locator('[role="tab"]')).toHaveCount(MAIN_MAX_TABS, {
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(
            page.getByTestId("workspace-container-overflow-main"),
            "恰好 8 个页签时不应出现溢出触发器",
        ).toHaveCount(0);

        const reading = await measure(page);
        log("probe-after", reading);
        expect(reading.lastTabRight, "上限内末页签不越出行边界").toBeLessThanOrEqual(
            reading.navRight + 1,
        );

        await openSession(page, OTHER_SESSION_ID);
        await expect(mainRow(page).locator('[role="tab"]')).toHaveCount(1, {
            timeout: EXPECT_TIMEOUT_MS,
        });
        expect(
            await mainRow(page)
                .locator("[data-tab-id]")
                .evaluateAll((nodes) => nodes.map((node) => node.getAttribute("data-tab-id"))),
            "B 会话不得继承 A 会话的页签",
        ).toEqual([`session:${OTHER_SESSION_ID}:chat`]);
    });

    test("② 同会话新开空白页签制造第 9 个：上限 + 计数触发器 + 下拉列出溢出页签", async ({
        page,
    }) => {
        await page.setViewportSize({ width: 1920, height: 1080 });
        await boot(page);
        await seedSessionMainTabs(page, SEEDED_MAIN_TABS);
        await openSession(page);

        await page.getByTestId("workspace-container-plus-main").click({
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(mainRow(page).locator('[role="tab"]')).toHaveCount(MAIN_MAX_TABS, {
            timeout: EXPECT_TIMEOUT_MS,
        });
        const trigger = page.getByTestId("workspace-container-overflow-main");
        await expect(trigger, "第 9 个页签必须进入溢出触发器").toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        expect((await trigger.innerText()).trim(), "触发器计数 = 溢出数 1").toBe("1");
        await trigger.click({ timeout: ACTION_TIMEOUT_MS });
        await expect(
            page.getByTestId("workspace-container-overflow-main-item-blank:main:1"),
            "下拉必须列出被挤出的空白页签",
        ).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(
            page.locator('[data-testid^="workspace-container-overflow-main-item-"]'),
            "溢出项数必须等于计数",
        ).toHaveCount(1, { timeout: EXPECT_TIMEOUT_MS });
    });

    test("③ 溢出时 + 不被覆盖、宽 > 0、页签全部可达", async ({ page }) => {
        await page.setViewportSize({ width: 1920, height: 1080 });
        await boot(page);
        await seedSessionMainTabs(page, SEEDED_MAIN_TABS);
        await openSession(page);
        await page.getByTestId("workspace-container-plus-main").click({
            timeout: ACTION_TIMEOUT_MS,
        });

        const trigger = page.getByTestId("workspace-container-overflow-main");
        await expect(trigger, "非空前提：溢出态成立").toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });

        const reading = await measure(page);
        log("judge3", reading);
        expect(reading.plusHittable, "溢出态「+」中心命中自身（不被页签覆盖）").toBe(true);
        expect(reading.plusWidth, "溢出态「+」宽 > 0").toBeGreaterThan(0);
        expect(reading.lastTabRight, "溢出被兜住：末可见页签不再越出行边界").toBeLessThanOrEqual(
            reading.navRight + 1,
        );

        await trigger.click({ timeout: ACTION_TIMEOUT_MS });
        const union = await page.evaluate(() => {
            const nav = document.querySelector(
                '[data-testid="workspace-container-tabs"][data-container="main"]',
            );
            const visible = Array.from(nav?.querySelectorAll("[data-tab-id]") ?? []).map((el) =>
                el.getAttribute("data-tab-id"),
            );
            const overflowItems = Array.from(
                document.querySelectorAll(
                    '[data-testid^="workspace-container-overflow-main-item-"]',
                ),
            ).map((el) =>
                el
                    .getAttribute("data-testid")
                    ?.replace("workspace-container-overflow-main-item-", ""),
            );
            return {
                visible: visible.length,
                overflow: overflowItems.length,
                union: new Set([...visible, ...overflowItems]).size,
            };
        });
        log("judge3-reachable", union);
        expect(union.union, "可见 ∪ 溢出 = 本会话 9 个页签全部可达").toBe(MAIN_MAX_TABS + 1);

        await page
            .getByTestId("workspace-container-overflow-main-item-blank:main:1")
            .click({ timeout: ACTION_TIMEOUT_MS });
        await expect(
            page.getByTestId("dock-panel-picker"),
            "点溢出项 ⇒ 空白页签被激活并显示面板选择器",
        ).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    });
});
