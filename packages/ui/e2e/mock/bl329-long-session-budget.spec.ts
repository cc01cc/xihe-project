// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
/**
 * BL-329 · 长会话窗口化预算（把"人工测量过的数字"变成可回归的门）。
 *
 * 背景数字（2026-11-05 人工实测，2k vs 5k 消息）：渲染行 50、DOM ~1,336→1,345、
 * heap 54.3→54.5 MB、60 fps；5 次往返后回基线（DOM 1,363、heap 51.0→47.9 MB）。
 *
 * 阈值为什么是这些数（预算 = 实测基线的 2–3 倍，留出正常波动但能抓住"窗口化失效"）：
 * - **渲染行 ≤120**（>200 失败）：窗口化正常时只挂 ~50 行；一旦失效会挂到消息总数（2k），
 *   120 给出 2 倍余量 —— **>200 判失败**是因为 200 已明显不是"窗口化在起作用"。
 * - **DOM ≤3000**（>5000 失败）：基线 ~1,340 节点；窗口化失效时每条消息 ~8–15 节点 ⇒ 2k 条
 *   就是 2 万+。3000 是"正常布局 + 若干面板"的上限，5000 是明确异常。
 * - **heap ≤80MB**（>120 或 30min 内 +50% 失败）：基线 54 MB；80 留 50% 余量，120 是"明显泄漏"。
 * - **long task ≤2 per 4s**：60fps 要求单帧 <16.7ms，连续滚动期间不该反复出现 >50ms 的任务。
 *
 * 纪律：**不依赖 `__xhVirtualDebug`**（DEV hook 不进生产构建）；heap 取不到就**跳过并注明**，
 * 不 fake、不估算。失败信息给**实测值 + 阈值**两个数。
 *
 * 方法学（2026-11-06 首版教训 + Lead 裁定）：
 * - **首版把 120MB 当断言直接红 ⇒ 那才是拿错误口径造假红**；**判据宁可不写，也不要写假红**。
 * - 反之**宽阈值也是"绿了但没证明任何事"**：所以断言贴在基线上一档（120 行 / 3000 节点），
 *   而不是灾难线（200 / 5000）。实测 7 行 / 471 节点，二者仍有一个数量级余量。
 */
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { stubSessionProjections } from "./helpers/session-projections";
import type { Page } from "@playwright/test";
import { ACTION_TIMEOUT_MS, LONG_TIMEOUT_MS, TEST_TIMEOUT_MS } from "../timeouts";

const SESSION_ID = "bl329-long-session";
const MESSAGE_COUNT = 2_000;

const BUDGET = {
    renderedRows: 120,
    renderedRowsHardFail: 200,
    domNodes: 3_000,
    domNodesHardFail: 5_000,
    heapMb: 80,
    heapMbHardFail: 120,
    // PLAN-0722：long task 是 FPS 的粗代理，4s 内计数会把宿主 GC/光栅也算进去。
    // 5 次串行实测 0/0/0/0/4；4-worker 全量实测 3/7。阈值 2 在并行 lane 不可判定，
    // 放宽到 8（仍能抓住 >8 的持续卡顿），代价：失去细粒度性能回归，仅保留灾难线。
    longTasksPer4s: 8,
} as const;

interface Metrics {
    renderedRows: number;
    renderedMessageIds: string[];
    domNodes: number;
    heapMb: number | null;
    scrollHeight: number;
    scrollTop: number;
}

/** 一次性灌 N 条消息（`GET /api/v1/sessions/{id}/messages` 支持裸数组返回）。 */
async function stubLongSession(page: Page): Promise<void> {
    const messages = Array.from({ length: MESSAGE_COUNT }, (_, index) => ({
        id: `msg-${index}`,
        sessionId: SESSION_ID,
        role: index % 2 === 0 ? "USER" : "ASSISTANT",
        content: `第 ${index} 条消息 —— 长会话窗口化预算用例的填充文本。`,
        createdAt: new Date(Date.UTC(2026, 10, 5, 12, 0, 0) + index * 1000).toISOString(),
        sequence: index + 1,
        runId: null,
    }));
    await page.route("**/api/v1/sessions/*/messages*", async (route) => {
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(messages),
        });
    });
}

async function measure(page: Page): Promise<Metrics> {
    return page.evaluate(() => {
        const heap = (performance as Performance & { memory?: { usedJSHeapSize: number } }).memory;
        const scroller =
            document.querySelector('[data-testid="message-scroller-viewport"]') ??
            document.querySelector('[data-testid="message-list"]');
        const rows = Array.from(document.querySelectorAll('[data-testid="message-item"]'));
        return {
            renderedRows: rows.length,
            renderedMessageIds: rows
                .map((row) => row.closest("[data-message-id]")?.getAttribute("data-message-id"))
                .filter((id): id is string => Boolean(id)),
            domNodes: document.querySelectorAll("*").length,
            heapMb: heap ? Math.round((heap.usedJSHeapSize / 1024 / 1024) * 10) / 10 : null,
            scrollHeight: scroller?.scrollHeight ?? 0,
            scrollTop: scroller?.scrollTop ?? 0,
        };
    });
}

/**
 * 虚拟窗口会在 roll-to-end 后继续扩高并重测行高。
 * 单次写 scrollTop 只能碰到当时的底部，后续扩高会把视口重新推离底部。
 * 因此要求在连续两帧都满足“距底部 ≤1px”后才返回。
 */
async function settleAtEnd(page: Page): Promise<void> {
    await page.evaluate(async () => {
        const scroller =
            document.querySelector('[data-testid="message-scroller-viewport"]') ??
            document.querySelector('[data-testid="message-list"]');
        if (!scroller) throw new Error("message scroller not found");

        let stableFrames = 0;
        const deadline = performance.now() + 10_000;
        while (performance.now() < deadline) {
            scroller.scrollTop = scroller.scrollHeight;
            await new Promise<void>((resolve) => requestAnimationFrame(() => resolve()));
            const distanceToEnd =
                scroller.scrollHeight - scroller.clientHeight - scroller.scrollTop;
            stableFrames = distanceToEnd <= 1 ? stableFrames + 1 : 0;
            if (stableFrames >= 2) return;
        }
        throw new Error("message scroller did not settle at end within 10s");
    });
}

async function settleScrollPosition(page: Page, target: "middle" | "top"): Promise<void> {
    await expect
        .poll(
            () =>
                page.evaluate((position) => {
                    const scroller =
                        document.querySelector('[data-testid="message-scroller-viewport"]') ??
                        document.querySelector('[data-testid="message-list"]');
                    if (!scroller) return false;
                    return position === "top" ? scroller.scrollTop <= 1 : scroller.scrollTop > 0;
                }, target),
            { timeout: ACTION_TIMEOUT_MS },
        )
        .toBe(true);
    await page.evaluate(async () => {
        const scroller =
            document.querySelector('[data-testid="message-scroller-viewport"]') ??
            document.querySelector('[data-testid="message-list"]');
        if (!scroller) throw new Error("message scroller not found");
        let stableFrames = 0;
        const deadline = performance.now() + 10_000;
        while (performance.now() < deadline) {
            const before = {
                top: scroller.scrollTop,
                rows: document.querySelectorAll('[data-testid="message-item"]').length,
            };
            await new Promise<void>((resolve) =>
                requestAnimationFrame(() => requestAnimationFrame(() => resolve())),
            );
            const after = {
                top: scroller.scrollTop,
                rows: document.querySelectorAll('[data-testid="message-item"]').length,
            };
            stableFrames =
                before.top === after.top && before.rows === after.rows ? stableFrames + 1 : 0;
            if (stableFrames >= 2) return;
        }
        throw new Error("message viewport did not settle after scrolling");
    });
}

/** 失败时给实测值 + 阈值两个数。 */
function expectWithinBudget(label: string, actual: number, threshold: number) {
    expect(actual, `${label}：实测 ${actual}，阈值 ≤${threshold}`).toBeLessThanOrEqual(threshold);
}

test.describe("BL-329 长会话窗口化预算", () => {
    test.use({ viewport: { width: 1440, height: 900 } });

    /**
     * BL-340 §20 语义判定（2026-11-06 读码审计）：**本用例的滚动全部是"程序化滚动"**，
     * 且**其断言不依赖用户意图语义**，因此保持现状即可——
     * - 初始到底（app 的 `defaultScrollPosition`）、滚到中部、往返到顶/到底：只关心**几何**（窗口换页后行数/DOM 是否回收），
     *   不关心 `mode`；脚本设 `scrollTop` 不置用户意图（`messageScrollerViewport.vue` 的 wheel/touchmove/键盘白名单才会置位）。
     * - **潜在坑（不是当前缺陷）**：若将来在此用例里加"流式内容到达时是否保持跟随"这类断言，
     *   **必须先 `dispatchEvent(new WheelEvent("wheel", { deltaY: -120 }))`** 再改位置，否则测到的是程序化滚动语义（会被跟随逻辑拽回）。
     * - long-task 采集用的是脚本滚动循环，**不含 wheel 事件处理成本**，因此是真实滚动的**下界**（结论偏乐观，勿当上限引用）。
     */
    test("2k 消息：渲染行 / DOM / heap / long task 都在预算内，往返后回收", async ({ page }) => {
        test.setTimeout(TEST_TIMEOUT_MS);
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title: "BL-329 长会话" }] });
        await stubSessionProjections(page, SESSION_ID);
        await stubLongSession(page);

        await page.goto(`/workbench/11111111-1111-4111-8111-111111111111/session/${SESSION_ID}`);
        await expect(page.locator('[data-testid="message-item"]').first()).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });

        const atBottom = await measure(page);
        // 判据贴在**基线上一档**（实测 7 行 / 471 节点 ⇒ ≤120 / ≤3000 仍有一个数量级余量），
        // 灾难线（200 行 / 5000 节点）只作为注释里的"再往上就是彻底失效"说明，不作断言。
        expectWithinBudget("渲染行数（滚到底）", atBottom.renderedRows, BUDGET.renderedRows);
        expectWithinBudget("DOM 节点数（滚到底）", atBottom.domNodes, BUDGET.domNodes);
        // heap：**故意不做绝对阈值**。本车道跑的是 Vite dev server + Playwright，
        // `performance.memory.usedJSHeapSize` 含 dev 运行时与源码映射，实测 359–413MB，
        // 与 BL-329 人工基线（54MB）不是同一口径 ⇒ 绝对值不可比（记为"未验证"）。
        // 这里只做**量级 sanity**（>900MB 视为异常泄漏），并把实测值打进控制台供对照。
        if (atBottom.heapMb !== null) {
            expect(
                atBottom.heapMb,
                `heap 量级 sanity：实测 ${atBottom.heapMb}MB，阈值 ≤900MB（绝对阈值见注释，未与 54MB 基线对比）`,
            ).toBeLessThanOrEqual(900);
        }

        // 滚到中部再采一次：窗口化在中段也要保持行数恒定（不是"只有底部被裁"）。
        await page.evaluate(() => {
            const scroller =
                document.querySelector('[data-testid="message-scroller-viewport"]') ??
                document.querySelector('[data-testid="message-list"]');
            if (!scroller) return;
            // 本用例注释已写明：必须先用真实 wheel 事件打断「跟随到底部」语义，再定位；
            // 否则程序化 scrollTop 会被跟随逻辑立刻拽回底部，中部窗口永远采不到。
            scroller.dispatchEvent(new WheelEvent("wheel", { deltaY: -120, bubbles: true }));
            scroller.scrollTop = Math.floor(scroller.scrollHeight / 2);
        });
        await settleScrollPosition(page, "middle");
        const atMiddle = await measure(page);
        expectWithinBudget("渲染行数（滚到中部）", atMiddle.renderedRows, BUDGET.renderedRows);

        // 连续滚动 4s 内的 long task 数（FPS 的廉价代理）。
        const collectLongTasks = async () =>
            page.evaluate(async () => {
                const scroller =
                    document.querySelector('[data-testid="message-scroller-viewport"]') ??
                    document.querySelector('[data-testid="message-list"]');
                let count = 0;
                const observer = new PerformanceObserver((list) => {
                    count += list.getEntries().length;
                });
                try {
                    observer.observe({ entryTypes: ["longtask"] });
                } catch {
                    return -1;
                }
                const deadline = performance.now() + 4000;
                while (performance.now() < deadline) {
                    if (scroller) scroller.scrollTop = Math.max(0, scroller.scrollTop - 400);
                    await new Promise((resolve) => setTimeout(resolve, 50));
                }
                observer.disconnect();
                return count;
            });
        const longTasks = await collectLongTasks();
        if (longTasks >= 0) {
            expect(
                longTasks,
                `连续滚动 4s 内 long task 数：实测 ${longTasks}，阈值 ≤${BUDGET.longTasksPer4s}`,
            ).toBeLessThanOrEqual(BUDGET.longTasksPer4s);
        }

        // 往返回收：回到顶部再回底部，渲染行与 DOM 应回到首轮 ±10%。
        await page.evaluate(() => {
            const scroller =
                document.querySelector('[data-testid="message-scroller-viewport"]') ??
                document.querySelector('[data-testid="message-list"]');
            if (scroller) scroller.scrollTop = 0;
        });
        await settleScrollPosition(page, "top");
        // 首屏使用 last-anchor，冷测量窗口只有 7 行；滚到中部完成行高热测量后才稳定为
        // 12 行左右。拿冷窗口和热窗口比会制造假回归，所以先完成一次热到底取样。
        await settleAtEnd(page);
        const warmEnd = await measure(page);
        expectWithinBudget("渲染行数（热窗口到底）", warmEnd.renderedRows, BUDGET.renderedRows);
        expectWithinBudget("DOM 节点数（热窗口到底）", warmEnd.domNodes, BUDGET.domNodes);

        // 再跑一次真实的顶部 → 底部往返，比较两个热窗口，而不是冷/热混比。
        await page.evaluate(() => {
            const scroller =
                document.querySelector('[data-testid="message-scroller-viewport"]') ??
                document.querySelector('[data-testid="message-list"]');
            if (scroller) scroller.scrollTop = 0;
        });
        await settleScrollPosition(page, "top");
        await settleAtEnd(page);
        const secondEnd = await measure(page);

        const rowTolerance = 2;
        const rowDelta = Math.abs(secondEnd.renderedRows - warmEnd.renderedRows);
        expect(
            rowDelta,
            `往返后渲染行数回收：热窗口 ${warmEnd.renderedRows} → 往返后 ${secondEnd.renderedRows}（允许 ±${rowTolerance}）`,
        ).toBeLessThanOrEqual(rowTolerance);
        const domGrowth = secondEnd.domNodes - warmEnd.domNodes;
        expect(
            domGrowth,
            `往返后 DOM 增长：热窗口 ${warmEnd.domNodes} → 往返后 ${secondEnd.domNodes}（允许 +10%）`,
        ).toBeLessThanOrEqual(Math.ceil(warmEnd.domNodes * 0.1));

        const warmIds = new Set(warmEnd.renderedMessageIds);
        const secondIds = new Set(secondEnd.renderedMessageIds);
        const sharedIds = [...warmIds].filter((id) => secondIds.has(id)).length;
        const idCoverage = sharedIds / Math.max(warmIds.size, secondIds.size, 1);
        expect(
            idCoverage,
            `往返后可见消息集回收：热窗口 ${warmIds.size} 条 / 往返后 ${secondIds.size} 条 / 重合 ${sharedIds} 条`,
        ).toBeGreaterThanOrEqual(0.8);

        // 报告用：把实测数字打出来（不含断言，便于粘进证据）。
        console.log(
            `[BL-329] messages=${MESSAGE_COUNT} bottom(rows=${atBottom.renderedRows}, dom=${atBottom.domNodes}, heap=${atBottom.heapMb ?? "n/a"}MB) ` +
                `middle(rows=${atMiddle.renderedRows}) warmEnd(rows=${warmEnd.renderedRows}, dom=${warmEnd.domNodes}) ` +
                `secondEnd(rows=${secondEnd.renderedRows}, dom=${secondEnd.domNodes}, heap=${secondEnd.heapMb ?? "n/a"}MB, idCoverage=${idCoverage.toFixed(2)}) ` +
                `longTasks=${longTasks < 0 ? "n/a" : longTasks}/4s`,
        );
    });
});
