/**
 * task-486（S2）/ BL-561：右栏分隔条的无障碍契约 —— **接线判据**（mock lane，L0 单 spec）。
 *
 * 迁移（2026-12-01 · D-1978）：原判据断的是 `WorkspaceShellDockview.vue` 的 `.dv-sash`
 * （树↔主列那条缝）。dockview 实验路径已冻结（`WorkspaceDock.vue` 的 `dockviewEnabled`
 * 恒 false），产品路径只有手写 dock；树也随 `D-1777` 搬进右栏 `files` 面板。
 * 契约本身仍有效（分隔条可聚焦、可键盘调整、播报值不撒谎），只是被测件改为
 * `WorkspaceDock.vue` 的 `dock-resizer`（主列↔右栏那条缝）。
 *
 * 判据：
 *   ① `dock-resizer` 有 `role=separator` + `tabindex=0` + `aria-valuenow/min/max` + 可读名；
 *   ② 右栏之外的其它分隔条不冒充 dock-width 契约（判别力）；
 *   ③ 方向键让宽度变化，播报值等于实际几何；
 *   ④ Home/End 到 min/max；双击复位回默认宽；
 *   ⑤ 变化写回 CP `user-layouts/workspaces/<id>.dockWidth`（单一 writer 仍是 Workbench），reload 后保持。
 *
 * 跑法：`$env:XIHE_UI_PORT='12737'; pnpm exec playwright test --config e2e/playwright.config.ts
 * e2e/mock/task486-sash-a11y.spec.ts`
 */
import { expect, test } from "./helpers/mock-test";
import type { Page } from "@playwright/test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { closeDockPanel, openDockPanel } from "../helpers/dock";
import { EXPECT_TIMEOUT_MS } from "../timeouts";
import {
    DOCK_WIDTH_DEFAULT,
    DOCK_WIDTH_KEYBOARD_STEP,
    DOCK_WIDTH_MIN,
    TREE_COLLAPSED_WIDTH,
} from "../../src/composables/useWorkspaceLayout";

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const SESSION_ID = "session-1";
// D-1978：右栏属于当前会话；工作台首页没有会话身份，不能作为本 spec 的右栏入口。
const WORKSPACE_PATH = `/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`;
const SASH_LABEL = "调整面板宽度";

/**
 * 打开工作台并**等树宽落到期望值**。
 *
 * 为什么必须等：挂载后树宽先落在库默认最小宽 200，再由产品值纠到 240（`addPanel({initialWidth})`
 * 不被库兑现 ⇒ 依赖同步后的 setSize）。裸读会读到中间帧，判据会在「产品对、读数早」上假红。
 */
async function openWorkbench(
    page: Page,
    expectedDockWidth: number = DOCK_WIDTH_DEFAULT,
): Promise<void> {
    await page.goto(WORKSPACE_PATH);
    await page.waitForSelector('[data-testid="workspace-workbench"]', {
        state: "attached",
        timeout: EXPECT_TIMEOUT_MS,
    });
    await page.waitForSelector('[data-testid="workspace-aux-panel"]', {
        state: "visible",
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect
        .poll(() => dockWidth(page), { timeout: EXPECT_TIMEOUT_MS })
        .toBe(expectedDockWidth);
    // 主列宽度会随 flex-grow 动画继续变；等两栏几何稳定后再按键，否则会读到中间帧。
    await waitForStableGroups(page);
}

/** 两栏几何两次采样一致 ⇒ 稳态（readiness probe，不是 sleep）。 */
async function waitForStableGroups(page: Page): Promise<void> {
    await page.waitForFunction(
        () => {
            const w = (sel: string): number => {
                const el = document.querySelector(sel);
                return el ? Math.round(el.getBoundingClientRect().width) : -1;
            };
            const key = [
                w('[data-testid="workspace-main"]'),
                w('[data-testid="workspace-aux-panel"]'),
            ].join("/");
            const box = globalThis as { __xh486Stable?: { at: number; key: string } };
            const now = performance.now();
            if (!box.__xh486Stable || box.__xh486Stable.key !== key) {
                box.__xh486Stable = { at: now, key };
                return false;
            }
            return now - box.__xh486Stable.at >= 300;
        },
        undefined,
        { timeout: EXPECT_TIMEOUT_MS, polling: 50 },
    );
}

/** 右栏宽度（真实几何，不是 store 值）。 */
async function dockWidth(page: Page): Promise<number> {
    return page.evaluate(() => {
        const el = document.querySelector('[data-testid="workspace-aux-panel"]');
        return el ? Math.round(el.getBoundingClientRect().width) : -1;
    });
}

/** 播报值是否等于实际宽度 —— 播报不撒谎的机器判据。 */
async function expectValueTracksGeometry(page: Page): Promise<void> {
    const expected = await dockWidth(page);
    const actual = Number(await dockSash(page).getAttribute("aria-valuenow"));
    expect(
        Math.abs(actual - expected),
        `播报值 ${actual}px 与几何 ${expected}px 不一致`,
    ).toBeLessThanOrEqual(2);
}

/** 主列↔右栏那道缝（`WorkspaceDock` 手写分支）。 */
const dockSash = (page: Page) => page.getByTestId("dock-resizer");

async function storedDockWidth(page: Page): Promise<number | null> {
    return page.evaluate(async (workspaceId) => {
        try {
            // read-only: 读回持久化的 dockWidth，只用于断言 aria-valuenow 与实际几何一致
            const response = await fetch(
                `/api/v1/user-layouts/workspaces/${encodeURIComponent(workspaceId)}`,
                { headers: { Authorization: "Bearer mock-token" } },
            );
            if (!response.ok) return null;
            const parsed = (await response.json()) as { dockWidth?: unknown };
            return typeof parsed.dockWidth === "number" ? parsed.dockWidth : null;
        } catch {
            return null;
        }
    }, WORKSPACE_ID);
}

test.beforeEach(async ({ page }) => {
    await setupMockAuth(page);
    await setupMockSessions(page, { sessions: [{ id: "session-1", title: "Session 1" }] });
    await page.setViewportSize({ width: 1920, height: 1080 });
    const layouts = new Map<
        string,
        {
            navWidth: number | null;
            treeWidth: number | null;
            dockWidth: number | null;
            revision: number;
        }
    >();
    const keyOf = (url: URL): string =>
        url.pathname.includes("/workspaces/")
            ? `workspace:${decodeURIComponent(url.pathname.split("/").at(-1) ?? "")}`
            : "global";
    await page.route(/\/api\/v1\/user-layouts(?:\/.*)?$/, async (route) => {
        const url = new URL(route.request().url());
        const key = keyOf(url);
        const stored = layouts.get(key) ?? {
            navWidth: null,
            treeWidth: null,
            dockWidth: null,
            revision: 0,
        };
        if (route.request().method() === "GET") {
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    scope: key === "global" ? "global" : "workspace",
                    workspaceId: key === "global" ? null : key.slice("workspace:".length),
                    ...stored,
                    orgTreeWidth: null,
                    sessionOrder: [],
                    pinnedPanelViews: [],
                    mainFloorHintShown: false,
                    schemaVersion: 1,
                }),
            });
            return;
        }
        const patch = (route.request().postDataJSON() ?? {}) as { dockWidth?: number | null };
        const next = {
            ...stored,
            dockWidth: typeof patch.dockWidth === "number" ? patch.dockWidth : stored.dockWidth,
            revision: stored.revision + 1,
        };
        layouts.set(key, next);
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                scope: key === "global" ? "global" : "workspace",
                workspaceId: key === "global" ? null : key.slice("workspace:".length),
                ...next,
                orgTreeWidth: null,
                sessionOrder: [],
                pinnedPanelViews: [],
                mainFloorHintShown: false,
                schemaVersion: 1,
            }),
        });
    });
});

test("① 接线：主列↔右栏那道缝有 separator 契约（可读名 + 焦点 + 播报值）", async ({ page }) => {
    await openWorkbench(page);
    const sash = dockSash(page);
    await expect(sash).toHaveCount(1);
    await expect(sash).toHaveAttribute("role", "separator");
    await expect(sash).toHaveAttribute("aria-label", SASH_LABEL);
    await expect(sash).toHaveAttribute("aria-orientation", "vertical");
    await expect(sash).toHaveAttribute("tabindex", "0");
    const now = Number(await sash.getAttribute("aria-valuenow"));
    const min = Number(await sash.getAttribute("aria-valuemin"));
    const max = Number(await sash.getAttribute("aria-valuemax"));
    expect(Number.isFinite(now), "aria-valuenow 必须是数值").toBe(true);
    expect(min).toBeLessThan(max);
    expect(now).toBeGreaterThanOrEqual(min);
    expect(now).toBeLessThanOrEqual(max);
});

test("② 红线：树列与其它分隔条不得冒充 dock-width 契约（挂上 = 两个控件改同一根轴）", async ({
    page,
}) => {
    await openWorkbench(page);
    const counts = await page.evaluate(() => ({
        total: document.querySelectorAll('[role="separator"]').length,
        decorated: document.querySelectorAll('[data-testid="dock-resizer"]').length,
    }));
    // 页面至少还有侧栏分隔条；只有右栏 dock-resizer 允许带 dock-width 契约。
    expect(counts.total, "至少两条 separator，否则本判据不成立").toBeGreaterThanOrEqual(2);
    expect(counts.decorated, "只有右栏 dock-resizer 可带 dock-width 契约").toBe(1);

    const others = await page.evaluate(() => {
        return [...document.querySelectorAll<HTMLElement>('[role="separator"]')]
            .filter((sash) => sash.getAttribute("data-testid") !== "dock-resizer")
            .map((sash) => ({
                role: sash.getAttribute("role"),
                label: sash.getAttribute("aria-label"),
                testid: sash.getAttribute("data-testid"),
            }));
    });
    expect(others.length, "应能找到其它分隔条").toBeGreaterThanOrEqual(1);
    for (const sash of others) {
        expect(sash.label, "其它分隔条不得带 dock-width 可读名").not.toBe(SASH_LABEL);
        expect(sash.testid, "其它分隔条不得复用 dock-resizer testid").not.toBe("dock-resizer");
    }
});

test("②b 折叠态仍锁 40px：键盘在那道 rail 上不改变宽度（rail 没有可拖的余地）", async ({
    page,
}) => {
    // Open the files panel and collapse it through the product's own tree-head
    // control. Seeding only `{ treeCollapsed: true }` is a partial layout record:
    // the loader may normalize it away, and at >1800px the default is "dock open
    // on the files tab", so asserting the rail without opening it first is not a
    // stable precondition.
    await openWorkbench(page);
    // The default wide layout already has files/monitor. Close them first so the
    // following call exercises the real blank-tab + picker path rather than merely
    // switching to an existing tab.
    await closeDockPanel(page, "files");
    await closeDockPanel(page, "monitor");
    // Open/activate the dock's files panel, then collapse via the tree head's own
    // control. The helper is also the regression probe for “files was opened from
    // the panel picker, but never became the active tab”.
    await openDockPanel(page, "files", { timeoutMs: EXPECT_TIMEOUT_MS });
    await page.getByTestId("workspace-toolbar-toggle-tree").click();
    await expect(page.getByTestId("workspace-file-rail")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    const collapsed = await page.evaluate(() => {
        const el = document.querySelector('[data-testid="workspace-file-rail"]');
        return el ? Math.round(el.getBoundingClientRect().width) : -1;
    });
    expect(collapsed, "折叠态是 40px rail").toBe(TREE_COLLAPSED_WIDTH);

    // 折叠的是 files 面板体，右栏 dock 宽仍可调；rail 本身没有 separator。
    const railSeparators = await page
        .locator('[data-testid="workspace-file-rail"] [role="separator"]')
        .count();
    expect(railSeparators, "折叠 rail 内不得有可拖分隔条").toBe(0);
});

test("③ 方向键让右栏宽度变化，且播报值与真实几何一致", async ({ page }) => {
    await openWorkbench(page);
    const sash = dockSash(page);
    const before = await dockWidth(page);
    await sash.focus();

    // ArrowLeft grows the dock (it grows toward the left edge).
    await page.keyboard.press("ArrowLeft");
    await expect
        .poll(() => dockWidth(page), { timeout: EXPECT_TIMEOUT_MS })
        .toBe(before + DOCK_WIDTH_KEYBOARD_STEP);
    await expectValueTracksGeometry(page);

    const wider = await dockWidth(page);
    await page.keyboard.press("ArrowRight");
    await expect
        .poll(() => dockWidth(page), { timeout: EXPECT_TIMEOUT_MS })
        .toBe(wider - DOCK_WIDTH_KEYBOARD_STEP);
    await expectValueTracksGeometry(page);
});

/** The restore target is the documented default, not the current container max. */
test("④ Home/End 到 min/容器的 max 边界，双击复位回默认宽", async ({ page }) => {
    await openWorkbench(page);
    const sash = dockSash(page);
    await sash.focus();

    await page.keyboard.press("Home");
    expect(await dockWidth(page)).toBe(DOCK_WIDTH_MIN);

    await page.keyboard.press("End");
    const max = Number(await sash.getAttribute("aria-valuemax"));
    expect(await dockWidth(page)).toBe(max);

    // At container max the dock may already equal the restored default (the row is
    // narrow); move off it first so the double-click reset is observable.
    await page.keyboard.press("Home");
    expect(await dockWidth(page)).toBe(DOCK_WIDTH_MIN);
    await sash.dblclick();
    expect(await dockWidth(page)).toBe(DOCK_WIDTH_DEFAULT);
});

test("⑤ 宽度写回持久键，reload 后保持（单一 writer 不变）", async ({ page }) => {
    await openWorkbench(page);
    const sash = dockSash(page);
    await sash.focus();
    await page.keyboard.press("End");
    const wide = await dockWidth(page);

    await expect.poll(async () => storedDockWidth(page), { timeout: EXPECT_TIMEOUT_MS }).toBe(wide);

    await page.reload();
    await openWorkbench(page, wide);
    expect(await dockWidth(page), "reload 后宽度应保持").toBe(wide);
});
