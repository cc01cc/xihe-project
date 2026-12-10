import type { Page } from "@playwright/test";
import { CHROME_EXCLUDED_KEYS, type LayoutReading } from "./contracts";

// ── 帧门（task-93 ③ / task-82 定因）────────────────────────────────────────────
// 任何「读布局宽度」的断言之前都必须先过这道门。背景（实测）：后台标签页或不可见窗口里 rAF 不推进，
// reka Splitter 面板的 flex-grow 过渡（px 336 → % 21.1）会冻结在起始帧，于是 sidebar 读成 1585px、
// workspace-main / chat-composer 读成 0；直接读数的结果在 0 / 中间态 / 稳态之间随机。
// 复用片段：one/.tmp/xh/ui-gates/splitter-transition/frame-gate.mjs（此处内联，保持 spec 不依赖未跟踪的临时目录）。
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

        // 顶带扫描：上限取内容区起点（旧探针写死 120 导致 5 条带被截断成 4 条，A2）
        const scanTo = Math.max(1, Math.round(contentTop ?? Math.min(240, viewport.h / 2)));
        const contentX = Math.round(viewport.w * 0.55);
        // 每段带 attributed：像素是否归属某个**具名** chrome 元素（data-testid / role=tablist）。
        // 只命中裸标签（div/span/none）的段不计入 A2 覆盖 —— 否则 tiling 恒等覆盖，门就永远不会红（task-120）。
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
        // task-120：A2 的覆盖和必须用**未经 4px 过滤**的 raw 段算，否则 1440 的 2px 碎片会被当成缺口。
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
        // ①A2 口径（task-120 / task-117 归因）：chrome 区覆盖和按 **raw 段**累加（含 ≤4px 碎片），
        // 不是 Σ(>4px 带高)。task-117 当时 1440 的 workspace-secondary-nav 被 28px 行内导航项切成 2/28/2
        // 三段，两侧各 2px 在旧口径里被丢掉 ⇒ Σ带高 120 vs chromeHeight 124（**历史读数**：该导航带已由
        // task-118 移除，现 chromeHeight=64），红的是量测口径不是产品缺口。
        // 最后一段可能越过容器底边 ⇒ 按 chromeEnd 截断；运行态横幅不在产品 chrome 里 ⇒ 扣掉 chromeNotice。
        // 只累加 **attributed** raw 段（命中 data-testid / role=tablist）：逐 y tiling 的覆盖和恒等于
        // chromeEnd，若不分归属，A2 就永远不可能红 —— 那不是门。只命中裸标签的段进 chromeUnattributed。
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

        // D-1907 rev5：开合图标必须在顶栏右侧常驻区、**不得**落在右栏 DOM 子树内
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
            // 右栏展开态的第二个判据：D-1907 rev3 要求开合由「唯一 aria-pressed 图标」表达（现状是六面板图标）
            ariaPressedTrue: document.querySelectorAll('[aria-pressed="true"]').length,
            // 顶部历史面板图标（files/code/changes/monitor/members/delegation；六个 id 由 1407521e3
            // task-137/D-1907 一次性删除，src 内 0 命中）。这里保留字面量清单只为 rect 可见读数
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
