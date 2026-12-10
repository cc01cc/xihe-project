import type { Page } from "@playwright/test";
import type { NewChatAnchorReading, SessionsCountReading } from "./contracts";
import { settleLayoutFrames } from "./layout-reader";

// ── ⑥E2' 锚点取样（task-13 / DSD-1466）────────────────────────────────────────────
// 红值（new-chat 底边 95.0 vs 首个会话行顶边 76.0，倒挂 19.0px）是**两个采样缺陷叠加**，不是布局重叠：
//   ① 首个会话行在 [data-testid="sidebar-workspace-groups"]（WorkspaceSessionGroups.vue:352，
//      min-h-0 flex-1 overflow-y-auto）里，前序步骤（会话导航 / ⑥E1 开浮层）会把该容器滚走；
//      boundingBox() 对**已滚出容器可视区**的子元素仍返回视口坐标（76 就是被裁掉的位置）。
//   ② newChat 取自 readLayout（早帧），firstSessionRow 是后补一次 boundingBox（晚帧）⇒ 跨帧比较。
// 取样口径：等组头就位 → 过帧门 → 列表 scrollTop 归零 → **一次 evaluate（rAF 对齐）**同帧取
// newChat / 首个会话行 / 列表容器 rect + scrollTop；读数同时进 annotation 供证据档引用。
export async function readNewChatAnchor(page: Page): Promise<NewChatAnchorReading> {
    // 会话行只在组容器里渲染（WorkspaceSessionGroups.vue:352）；组头未就位时首行位置仍是过渡态。
    await page
        .locator(
            '[data-testid^="sidebar-workspace-group-toggle-"], [data-testid="sidebar-standalone-group-toggle"]',
        )
        .first()
        .waitFor({ state: "visible", timeout: 5000 })
        .catch(() => {
            /* 0 组时由下面的 fail 分支暴露「取不到首个会话行」 */
        });
    await settleLayoutFrames(page);
    return page.evaluate(async () => {
        const box = (el: Element | null) => {
            if (!el) return null;
            const r = el.getBoundingClientRect();
            return { x: r.x, y: r.y, w: r.width, h: r.height };
        };
        const container = document.querySelector<HTMLElement>(
            '[data-testid="sidebar-workspace-groups"]',
        );
        const scrollTopBefore = container?.scrollTop ?? 0;
        if (container && container.scrollTop !== 0) container.scrollTop = 0;
        const nextFrame = () =>
            new Promise<void>((resolve) => {
                requestAnimationFrame(() => resolve());
            });
        const snapshot = () => ({
            container: box(container),
            newChat: box(document.querySelector('[data-testid="sidebar-new-chat"]')),
            firstRow: box(document.querySelector('[data-testid="session-item"]')),
            scrollTop: container?.scrollTop ?? 0,
        });
        // 归零后连续两帧读数一致才算就位（虚拟列表 / 折叠动画可能滞后一帧），最多 30 帧。
        await nextFrame();
        let prev = snapshot();
        let frames = 1;
        for (let i = 0; i < 30; i += 1) {
            await nextFrame();
            frames += 1;
            const next = snapshot();
            if (JSON.stringify(next) === JSON.stringify(prev)) {
                return { scrollTopBefore, frames, stable: true, ...next };
            }
            prev = next;
        }
        return { scrollTopBefore, frames, stable: false, ...prev };
    });
}

// ── ⑥E4① 会话区头计数取样（task-52 / DSD-1464）──────────────────────────────────
// 判什么：`sidebar-sessions-count` 的**文本**必须等于列表里**实际渲染**的会话行数
// （`[data-testid="sidebar-workspace-groups"]` 内 `[data-testid="session-item"]` 按节点数），
// 空态必须读成 0。裁定原文（DSD-1464 口径①）：计数 = 左栏列表当前渲染的会话总数
// （独立会话区 + 各工作区分组内会话合计，随搜索/过滤同步），单独渲染、不拼进 t() 文案。
//
// 为什么不能只 `count()` 了事：0 条会话时区头照样在（恒常），所以「区头命中 1」与「计数对」是
// 两条不同判据 —— 前者是 task-73 E4① 的可见性，后者是 DSD-1464 的读数一致性。
// 取样口径沿用 readNewChatAnchor（DSD-1466/task-13）：先等组头就位 → 过帧门 → 列表 scrollTop 归零 →
// **一次 evaluate（rAF 对齐、连续两帧一致）**同帧读数，避免「文本早帧 / 行数晚帧」的跨帧假红。
// 行被滚出容器的情形不影响计数（按 DOM 节点数，不按 rect）。
export async function readSessionsCount(page: Page): Promise<SessionsCountReading> {
    await page
        .locator(
            '[data-testid^="sidebar-workspace-group-toggle-"], [data-testid="sidebar-standalone-group-toggle"]',
        )
        .first()
        .waitFor({ state: "visible", timeout: 5000 })
        .catch(() => {
            /* 0 组 / 0 会话：由下面的容器缺失分支暴露，不在这里抛 */
        });
    await settleLayoutFrames(page);
    return page
        .evaluate(async () => {
            const container = document.querySelector<HTMLElement>(
                '[data-testid="sidebar-workspace-groups"]',
            );
            const badge = document.querySelector<HTMLElement>(
                '[data-testid="sidebar-sessions-count"]',
            );
            if (container && container.scrollTop !== 0) container.scrollTop = 0;
            const nextFrame = () =>
                new Promise<void>((resolve) => {
                    requestAnimationFrame(() => resolve());
                });
            const snapshot = () => ({
                countText: badge?.textContent?.trim() ?? null,
                rows: container
                    ? container.querySelectorAll('[data-testid="session-item"]').length
                    : 0,
                headerCount: document.querySelectorAll('[data-testid="sidebar-sessions-header"]')
                    .length,
                containerPresent: container !== null,
                scrollTop: container?.scrollTop ?? 0,
            });
            await nextFrame();
            let prev = snapshot();
            let frames = 1;
            for (let i = 0; i < 30; i += 1) {
                await nextFrame();
                frames += 1;
                const next = snapshot();
                if (JSON.stringify(next) === JSON.stringify(prev))
                    return { ...next, frames, stable: true };
                prev = next;
            }
            return { ...prev, frames, stable: false };
        })
        .then((reading) => {
            const text = reading.countText;
            const parsed = text !== null && /^-?\d+$/.test(text) ? Number.parseInt(text, 10) : null;
            return { ...reading, countText: text, countParsed: parsed };
        });
}
