/**
 * UI 基线读取器（focus / layout / sidebar 三个 reader 合一个模块，零覆盖损失的目录压缩）。
 */
import type { Page } from "@playwright/test";
import { CHROME_EXCLUDED_KEYS } from "./contracts";
import type {
    FocusReading,
    LayoutReading,
    NewChatAnchorReading,
    SessionsCountReading,
} from "./contracts";

/** 只用键盘 Tab 站到 chat-input，避免脚本 focus() 造出产品里不存在的焦点态。 */
export async function tabToChatInput(page: Page, maxPresses = 400): Promise<number> {
    for (let i = 1; i <= maxPresses; i += 1) {
        await page.keyboard.press("Tab");
        const tid = await page.evaluate(
            () => document.activeElement?.getAttribute("data-testid") ?? null,
        );
        if (tid === "chat-input") return i;
    }
    return -1;
}

export async function readFocusChain(page: Page): Promise<Omit<FocusReading, "presses">> {
    const reading = await page.evaluate(() => {
        // 环层 = box-shadow 里非透明、非 elevation 的层（旧探针 classifyRing 的简化版）
        const ringLayers = (shadow: string): number => {
            if (!shadow || shadow === "none") return 0;
            return shadow
                .split(/,(?![^(]*\))/)
                .map((part) => part.trim())
                .filter((part) => part.length > 0)
                .filter((part) => !/\btransparent\b/i.test(part))
                .filter((part) => {
                    // 颜色可能在前也可能在后：先判 alpha=0（rgba 第四参 / oklab|color 的 / a）
                    const rgba = part.match(/rgba?\(([^)]*)\)/i);
                    if (rgba) {
                        const args = rgba[1].split(",").map((v) => v.trim());
                        if (args.length === 4 && Number.parseFloat(args[3]) === 0) return false;
                    }
                    const slashAlpha = part.match(/\/\s*([\d.]+)\s*\)/);
                    if (slashAlpha && Number.parseFloat(slashAlpha[1]) === 0) return false;
                    // 再判「零偏移 + 零 blur + 零 spread」的空层（Chrome 计算值会带 4 个 0px）
                    const lengths = (part.match(/-?\d*\.?\d+px/g) ?? []).map(
                        (v) => Number.parseFloat(v) || 0,
                    );
                    if (lengths.length > 0 && lengths.every((v) => v === 0)) return false;
                    return true;
                }).length;
        };
        const layer = (el: Element) => {
            const cs = getComputedStyle(el);
            const widths = [
                cs.borderTopWidth,
                cs.borderRightWidth,
                cs.borderBottomWidth,
                cs.borderLeftWidth,
            ].map((w) => Number.parseFloat(w) || 0);
            return {
                tid: el.getAttribute("data-testid"),
                tag: el.tagName.toLowerCase(),
                borderTop: cs.borderTopWidth,
                borderWidthPx: Math.max(...widths),
                outline: cs.outlineWidth + " " + cs.outlineStyle + " " + cs.outlineColor,
                focusWithin: el.matches(":focus-within"),
                boxShadow: cs.boxShadow,
                ringLayers: ringLayers(cs.boxShadow),
            };
        };
        const chain: (ReturnType<typeof layer> | null)[] = [];
        let node: Element | null = document.activeElement;
        for (let i = 0; i < 4 && node; i += 1) {
            chain.push(layer(node));
            node = node.parentElement;
        }
        return {
            activeTid: document.activeElement?.getAttribute("data-testid") ?? null,
            activeTag: document.activeElement?.tagName.toLowerCase() ?? null,
            chain,
        };
    });
    return reading as Omit<FocusReading, "presses">;
}

export async function settleLayoutFrames(
    page: Page,
    timeoutMs = 8000,
    pollMs = 50,
): Promise<{ settled: boolean; forcedShots: number; finishedByForce: number }> {
    const deadline = Date.now() + timeoutMs;
    let forcedShots = 0;
    while (Date.now() < deadline) {
        const running = await page.evaluate(
            () => document.getAnimations().filter((a) => a.playState === "running").length,
        );
        if (running === 0) return { settled: true, forcedShots, finishedByForce: 0 };
        if (forcedShots < 3) {
            // 强制一帧：不可见窗口里只有截图/录屏会推进合成
            await page.screenshot();
            forcedShots += 1;
        }
        await page.waitForTimeout(pollMs);
    }
    const finishedByForce = await page.evaluate(() => {
        const anims = document.getAnimations().filter((a) => a.playState === "running");
        anims.forEach((a) => a.finish());
        return anims.length;
    });
    return { settled: false, forcedShots, finishedByForce };
}

export async function readLayout(page: Page): Promise<LayoutReading> {
    const frameGate = await settleLayoutFrames(page);
    const reading = await page.evaluate((excludedKeys: string[]) => {
        const rect = (sel: string): { x: number; y: number; w: number; h: number } | null => {
            const el = document.querySelector(sel);
            if (!el) return null;
            const r = el.getBoundingClientRect();
            return { x: r.x, y: r.y, w: r.width, h: r.height };
        };

        const viewport = { w: window.innerWidth, h: window.innerHeight };
        const content = rect('[data-testid="message-scroller-viewport"]');
        const contentTop = content ? content.y : null;

        // 顶带扫描：上限取内容区起点（旧探针写死 120 导致 5 条带被截断成 4 条）
        const scanTo = Math.max(1, Math.round(contentTop ?? Math.min(240, viewport.h / 2)));
        const contentX = Math.round(viewport.w * 0.55);
        // 每段带 attributed：像素是否归属某个**具名** chrome 元素（data-testid / role=tablist）。
        // 只命中裸标签（div/span/none）的段不计入带层覆盖 —— 否则 tiling 恒等覆盖，门就永远不会红。
        const raw: { fromY: number; key: string; attributed: boolean }[] = [];
        let last: string | null = null;
        for (let y = 0; y < scanTo; y += 1) {
            const hit = document.elementFromPoint(contentX, y);
            let key: string | null = null;
            let node: Element | null = hit;
            while (node && node !== document.body) {
                const tid = node.getAttribute("data-testid");
                if (tid) {
                    key = tid;
                    break;
                }
                if (node.getAttribute("role") === "tablist") {
                    key = "role=tablist";
                    break;
                }
                node = node.parentElement;
            }
            const attributed = key !== null;
            if (!key) key = hit ? hit.tagName.toLowerCase() : "none";
            if (key !== last) {
                raw.push({ fromY: y, key, attributed });
                last = key;
            }
        }
        // raw 段 = 逐 y 扫描得到的连续片段（tiling）：先全部保留，再按 4px 判据筛出「带」。
        // 带层覆盖和必须用**未经 4px 过滤**的 raw 段算，否则 1440 的 2px 碎片会被当成缺口。
        const rawSegs: { key: string; fromY: number; h: number; attributed: boolean }[] = [];
        for (let i = 0; i < raw.length; i += 1) {
            const from = raw[i].fromY;
            const to = i + 1 < raw.length ? raw[i + 1].fromY : scanTo;
            rawSegs.push({
                key: raw[i].key,
                fromY: from,
                h: to - from,
                attributed: raw[i].attributed,
            });
        }
        const bands = rawSegs.filter((seg) => seg.h > 4);
        // 顶带 = 常驻 chrome；排除 chat 列内行与运行态横幅（口径见 CHROME_EXCLUDED_KEYS）
        // 下界取「会话区容器带」的底边（workspace-conversation）：其下是 chat 列内行（settings-summary 等），
        // 不是顶带 —— 按带数累加会把它们算进来（1440/1600 实测会出现 5~6 条假带）。
        const conversationBand = bands.find((band) => band.key === "workspace-conversation");
        const chromeEnd = conversationBand ? conversationBand.fromY + conversationBand.h : scanTo;
        const chromeBands = bands.filter(
            (band) => band.fromY < chromeEnd && !excludedKeys.includes(band.key),
        );
        // 运行期横幅（SSE 订阅上限提示）不是产品顶带，但会把整体下推；单独记账并从高度里扣掉
        const notice = rect('[data-testid="sse-subscriber-limit-notice"]');
        const chromeNotice = notice ? notice.h : 0;
        const chromeHeight = chromeEnd - chromeNotice;
        // ①带层扫描口径：chrome 区覆盖和按 **raw 段**累加（含 ≤4px 碎片），
        // 不是 Σ(>4px 带高)。1440 下 workspace-secondary-nav 被 28px 行内导航项切成 2/28/2
        // 三段，两侧各 2px 若被丢掉 ⇒ Σ带高 120 vs chromeHeight 124
        // （现 chromeHeight=64），红的是量测口径不是产品缺口。
        // 最后一段可能越过容器底边 ⇒ 按 chromeEnd 截断；运行态横幅不在产品 chrome 里 ⇒ 扣掉 chromeNotice。
        // 只累加 **attributed** raw 段（命中 data-testid / role=tablist）：逐 y tiling 的覆盖和恒等于
        // chromeEnd，若不分归属，带层门就永远不可能红 —— 那不是门。只命中裸标签的段进 chromeUnattributed。
        const chromeRaw = rawSegs.filter((seg) => seg.fromY < chromeEnd);
        const chromeCoverage = Math.max(
            0,
            chromeRaw
                .filter((seg) => seg.attributed)
                .reduce(
                    (sum, seg) => sum + (Math.min(seg.fromY + seg.h, chromeEnd) - seg.fromY),
                    0,
                ) - chromeNotice,
        );
        const chromeSlivers = chromeRaw.filter(
            (seg) => seg.h <= 4 && !excludedKeys.includes(seg.key),
        );
        const chromeUnattributed = chromeRaw.filter(
            (seg) => !seg.attributed && !excludedKeys.includes(seg.key),
        );

        const composerRect = rect('[data-testid="chat-composer"]');
        // 「横幅/顶带不得压缩 composer 可视高度」的观测值：composer 与视口的交集高度
        const composerVisibleH = composerRect
            ? Math.max(
                  0,
                  Math.min(composerRect.y + composerRect.h, viewport.h) -
                      Math.max(0, composerRect.y),
              )
            : null;

        const composerRows: { tid: string | null; h: number; w: number }[] = [];
        const composerEl = document.querySelector('[data-testid="chat-composer"]');
        const inner = composerEl?.firstElementChild ?? null;
        if (inner) {
            for (const child of Array.from(inner.children)) {
                const r = child.getBoundingClientRect();
                composerRows.push({
                    tid: child.getAttribute("data-testid"),
                    h: r.height,
                    w: r.width,
                });
            }
        }

        // 开合图标必须在顶栏右侧常驻区、**不得**落在右栏 DOM 子树内
        const dockOpenEls = Array.from(document.querySelectorAll('[data-testid="dock-open"]'));
        const dockOpenEl = dockOpenEls[0] ?? null;
        const dockOpenRect = dockOpenEl
            ? (() => {
                  const r = dockOpenEl.getBoundingClientRect();
                  return { x: r.x, y: r.y, w: r.width, h: r.height };
              })()
            : null;
        const dockOpenInRightPanel = dockOpenEl
            ? dockOpenEl.closest('[data-container="right"]') !== null
            : null;

        return {
            viewport,
            theme: document.documentElement.classList.contains("dark") ? "dark" : "light",
            themeStorage: localStorage.getItem("xihe-theme"),
            contentTop,
            content,
            bands,
            chromeBands,
            chromeEnd,
            chromeHeight,
            chromeNotice,
            chromeCoverage,
            chromeSlivers,
            chromeUnattributed,
            composer: composerRect,
            composerVisibleH,
            composerInner: inner
                ? (() => {
                      const r = inner.getBoundingClientRect();
                      return { x: r.x, y: r.y, w: r.width, h: r.height };
                  })()
                : null,
            composerRows,
            column: rect('[data-testid="workspace-conversation"]'),
            main: rect('[data-testid="workspace-main"]'),
            input: rect('[data-testid="chat-input"]'),
            dockOpen: dockOpenEls.length,
            dockOpenRect,
            dockOpenInRightPanel,
            rightTabs: document.querySelectorAll(
                '[data-testid="workspace-container-tabs"][data-container="right"]',
            ).length,
            // 右栏展开态的第二个判据：开合由「唯一 aria-pressed 图标」表达（现状是六面板图标）
            ariaPressedTrue: document.querySelectorAll('[aria-pressed="true"]').length,
            // 顶部历史面板图标（files/code/changes/monitor/members/delegation；六个 id 由 1407521e3
            // 这批 id 在 src 内 0 命中）。这里保留字面量清单只为 rect 可见读数
            // （诊断打印，现状恒空）；判据与墓碑口径见 RETIRED_PANEL_ICON_IDS 注释。
            visiblePanelIcons: [
                "workspace-toolbar-files",
                "workspace-toolbar-code",
                "workspace-toolbar-changes",
                "workspace-toolbar-monitor",
                "workspace-toolbar-members",
                "workspace-toolbar-delegation",
            ].filter((id) => {
                const el = document.querySelector(`[data-testid="${id}"]`);
                if (!el) return false;
                const r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }),
            sidebarBox: rect('[data-testid="sidebar"]'),
            sidebar: {
                newChat: rect('[data-testid="sidebar-new-chat"]'),
                search: rect('[data-testid="sidebar-session-search"]'),
                addWs: rect('[data-testid="sidebar-new-workspace"]'),
            },
        };
    }, CHROME_EXCLUDED_KEYS);
    return { ...(reading as Omit<LayoutReading, "frameGate">), frameGate };
}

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

// ── ⑥E4① 会话区头计数取样 ──────────────────────────────────────────────────────
// 判什么：`sidebar-sessions-count` 的**文本**必须等于列表里**实际渲染**的会话行数
// （`[data-testid="sidebar-workspace-groups"]` 内 `[data-testid="session-item"]` 按节点数），
// 空态必须读成 0。裁定原文（DSD-1464 口径①）：计数 = 左栏列表当前渲染的会话总数
// （独立会话区 + 各工作区分组内会话合计，随搜索/过滤同步），单独渲染、不拼进 t() 文案。
// 为什么不能只 `count()` 了事：0 条会话时区头照样在（恒常），所以「区头命中 1」与「计数对」是
// 两条不同判据 —— 前者是 E4① 的可见性，后者是读数一致性。
// 取样口径沿用 readNewChatAnchor：先等组头就位 → 过帧门 → 列表 scrollTop 归零 →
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
