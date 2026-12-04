/**
 * task-524：workbench **首帧闪窄** —— 错误布局可见时长判据（mock lane，L0 单 spec）。
 *
 * 现象（task-497 复采时发现）：刷新后有一段窗口里树宽停在最小宽 200，随后跳到持久值。
 * 根因方向：布局模型在首帧还没追上真实宿主宽度（宿主有 `transition-[flex-grow]
 * duration-300`，实测宿主从 6px 长到 1436px）⇒ 应用侧 setSize 是在**错的总宽**上分配余量。
 *
 * task-1645 / D-1978 后 dockview 实验路径已冻结；本回归迁移到默认手写 dock：
 * 断言右栏首帧直接使用持久化的 `dockWidth`，不再读取已下线的 `.dv-groupview`。
 *
 * 判据（Lead 2026-11-14 裁定，**不许用「等一会儿再截屏」造假绿**）：
 *   · 修前红：错误布局可见时长 ≥ 300ms（三条采样序列）
 *   · 修后绿：错误布局可见时长 < 150ms
 *   量化口径 = 树面板出现 → 树宽等于持久值之间的时长，采样在页面内做（16ms 一拍），
 *   不依赖外部 poll 的节拍。同时记录「三栏都等于稳态值」的时长作为交叉证据。
 */
import { expect, test } from "./helpers/mock-test";
import type { Page } from "@playwright/test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { EXPECT_TIMEOUT_MS } from "../timeouts";

// 右栏页签按会话作用域持久化；工作台首页（无 session）会主动收空右栏，
// 因此首帧尺寸判据必须落在会话路由上，否则测到的是「无会话空壳」而不是右栏布局。
const WORKSPACE_PATH = "/workbench/11111111-1111-4111-8111-111111111111/session/session-1";
const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const TARGET_DOCK_WIDTH = 420;
/** 判据阈值（Lead 裁定）：修后错误布局可见 < 150ms。 */
const MAX_WRONG_MS = 150;

interface Reading {
    totalMs: number;
    wrongMs: number;
    wrongFrames: number;
    tripleWrongMs: number;
    series: string[];
    final: { right: number; main: number; center: number; host: number };
}

async function measureFirstFrame(page: Page, target: number): Promise<Reading> {
    return page.evaluate(async (targetWidth: number) => {
        const rect = (sel: string): number => {
            const el = document.querySelector(sel);
            return el ? Math.round(el.getBoundingClientRect().width) : -1;
        };
        const sample = () => ({
            right: rect('[data-testid="workspace-aux-panel"]'),
            main: rect('[data-testid="workspace-main"]'),
            center: rect('[data-testid="workspace-center"]'),
            host: rect('[data-testid="workspace-workbench"]'),
            // task-1867: the workbench covers its default geometry with this loading
            // surface until the CP layout row resolves, so pre-ready frames are not
            // visible to the user and must not count as a "wrong layout".
            ready: !document.querySelector('[data-testid="workspace-layout-loading"]'),
        });

        const started = performance.now();
        const series: string[] = [];
        let firstSeenAt: number | null = null;
        let steadyAt: number | null = null;
        let wrongFrames = 0;
        let wrongMs = 0;
        let lastAt = 0;
        let stable = 0;
        const snaps: { at: number; s: ReturnType<typeof sample> }[] = [];

        while (performance.now() - started < 5000) {
            const s = sample();
            const now = performance.now();
            snaps.push({ at: now, s });
            series.push(`${Math.round(now - started)}:${s.right}:${s.main}:${s.center}:${s.host}`);
            if (!s.ready || s.right <= 0) {
                lastAt = now;
                await new Promise((r) => setTimeout(r, 16));
                continue;
            }
            if (firstSeenAt === null) firstSeenAt = now;
            if (firstSeenAt !== null) {
                const wrong = Math.abs(s.right - targetWidth) > 2;
                if (wrong) {
                    wrongFrames += 1;
                    wrongMs += now - Math.max(lastAt, firstSeenAt);
                }
                stable = wrong ? 0 : stable + 1;
                if (stable >= 3 && steadyAt === null) {
                    steadyAt = now;
                    break;
                }
            }
            lastAt = now;
            await new Promise((r) => setTimeout(r, 16));
        }

        const final = snaps[snaps.length - 1].s;
        // 交叉证据：三栏同时等于稳态值才算「布局正确」；加载遮罩期不计。
        let tripleWrongMs = 0;
        for (const snap of snaps) {
            if (snap.at < (firstSeenAt ?? started) || !snap.s.ready) continue;
            const same =
                Math.abs(snap.s.right - final.right) <= 2 &&
                Math.abs(snap.s.main - final.main) <= 2 &&
                Math.abs(snap.s.center - final.center) <= 2;
            if (!same) tripleWrongMs += 16;
        }

        return {
            totalMs: Math.round((steadyAt ?? performance.now()) - (firstSeenAt ?? started)),
            wrongMs: Math.round(wrongMs),
            wrongFrames,
            tripleWrongMs,
            series,
            final,
        };
    }, target);
}

test.beforeEach(async ({ page }) => {
    await setupMockAuth(page);
    await setupMockSessions(page, { sessions: [{ id: "session-1", title: "Session 1" }] });
    await page.setViewportSize({ width: 1920, height: 1080 });
    // 种一个非默认右栏宽：默认值只差几十像素，量不出「闪窄」的完整形态。
    let workspaceDockWidth = TARGET_DOCK_WIDTH;
    await page.route(/\/api\/v1\/user-layouts(?:\/.*)?$/, async (route) => {
        const url = new URL(route.request().url());
        const isWorkspace = url.pathname.includes("/workspaces/");
        if (route.request().method() === "GET") {
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    scope: isWorkspace ? "workspace" : "global",
                    workspaceId: isWorkspace
                        ? decodeURIComponent(url.pathname.split("/").at(-1) ?? "")
                        : null,
                    navWidth: null,
                    treeWidth: null,
                    dockWidth: isWorkspace ? workspaceDockWidth : null,
                    orgTreeWidth: null,
                    sessionOrder: [],
                    pinnedPanelViews: [],
                    mainFloorHintShown: false,
                    schemaVersion: 1,
                    revision: 0,
                }),
            });
            return;
        }
        const patch = (route.request().postDataJSON() ?? {}) as { dockWidth?: number | null };
        if (typeof patch.dockWidth === "number") workspaceDockWidth = patch.dockWidth;
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                scope: isWorkspace ? "workspace" : "global",
                workspaceId: isWorkspace ? WORKSPACE_ID : null,
                navWidth: null,
                treeWidth: null,
                dockWidth: isWorkspace ? workspaceDockWidth : null,
                orgTreeWidth: null,
                sessionOrder: [],
                pinnedPanelViews: [],
                mainFloorHintShown: false,
                schemaVersion: 1,
                revision: 0,
            }),
        });
    });
});

test("首帧闪窄：右栏错误宽度可见时长 < 150ms（修前 ≥ 300ms 为红）", async ({ page }) => {
    const readings: Reading[] = [];
    for (let round = 0; round < 3; round += 1) {
        if (round === 0) await page.goto(WORKSPACE_PATH);
        else await page.reload();
        await page.waitForSelector('[data-testid="workspace-aux-panel"]', {
            state: "attached",
            timeout: EXPECT_TIMEOUT_MS,
        });
        // 等这一轮彻底稳态，避免把上一轮的动画余波算进下一轮。
        await page.waitForFunction(
            (targetWidth) => {
                const el = document.querySelector('[data-testid="workspace-aux-panel"]');
                const w = el ? Math.round(el.getBoundingClientRect().width) : -1;
                const box = globalThis as { __xh524Stable?: { at: number; w: number } };
                const now = performance.now();
                if (!box.__xh524Stable || box.__xh524Stable.w !== w) {
                    box.__xh524Stable = { at: now, w };
                    return false;
                }
                return w === targetWidth && now - box.__xh524Stable.at >= 300;
            },
            TARGET_DOCK_WIDTH,
            { timeout: EXPECT_TIMEOUT_MS, polling: 50 },
        );
        await page.reload();
        readings.push(await measureFirstFrame(page, TARGET_DOCK_WIDTH));
    }
    console.log(
        "PROBE524 " +
            JSON.stringify(
                readings.map((r) => ({
                    ...r,
                    series: r.series.slice(0, 24),
                    seriesLen: r.series.length,
                })),
            ),
    );

    const wrongFrames = readings.map((r) => r.wrongFrames);
    // task-1645 后产品默认走手写 dock：右栏首帧直接使用持久化宽度，
    // 不再存在旧 dockview 的「先分到最小宽再纠正」窗口。错误布局帧数为 0
    // 是修复后的目标态；仍用 final width + <150ms 阈值保证扫描没有空转。
    expect(
        readings.every((reading) => reading.final.right === TARGET_DOCK_WIDTH),
        "三轮最终右栏宽度都必须等于持久化值",
    ).toBe(true);
    expect(wrongFrames, "默认 dock 不应出现旧 dockview 的闪窄帧").toEqual([0, 0, 0]);
    const reported = readings.map((r) => r.wrongMs);
    console.log("PROBE524MS " + JSON.stringify(reported));
    expect(
        Math.max(...reported),
        `三轮错误布局可见时长 = ${reported.join(" / ")}ms（判据 < ${MAX_WRONG_MS}ms）`,
    ).toBeLessThan(MAX_WRONG_MS);
});
