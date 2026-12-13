/**
 * ui-mock-shot 的单镜拍摄与网络失败追踪。
 *
 * <p>由 `ui-mock-shot.mjs` 拆分而来。
 */
import fs from "node:fs";
import path from "node:path";
import { CANVAS, VIEWPORT, SHOT_CSS, SHOT_CSS_FULL } from "./shots.mjs";
import { sha } from "./git-state.mjs";
import {
    findScroller,
    FOCUS_STEP_KEYS,
    viewportPlan,
    waitForAttached,
    applyFocusSteps,
    SSE_URL_RE,
} from "./focus.mjs";

export function attachNetworkTracker(page) {
    const inflight = new Set();
    const trackable = (req) =>
        !SSE_URL_RE.test(req.url()) &&
        (req.resourceType() === "fetch" || req.resourceType() === "xhr");
    page.on("request", (req) => {
        if (trackable(req)) inflight.add(req);
    });
    page.on("requestfinished", (req) => inflight.delete(req));
    page.on("requestfailed", (req) => inflight.delete(req));
    return {
        // 连续 quietMs 无在途即视为静置；预算耗尽不抛（慢请求不该卡死整批），交连拍收敛兜底。
        async waitQuiet(quietMs = 500, budgetMs = 15000) {
            const deadline = Date.now() + budgetMs;
            let quietSince = inflight.size === 0 ? Date.now() : null;
            while (Date.now() < deadline) {
                if (inflight.size === 0) {
                    if (quietSince === null) quietSince = Date.now();
                    if (Date.now() - quietSince >= quietMs) return;
                } else {
                    quietSince = null;
                }
                await page.waitForTimeout(80);
            }
        },
    };
}

export async function shootOne({ page, base, shot, outDir, tracker = null }) {
    // `viewport=WxH` 的镜头按声明开拍，且**导航前**就切好 —— 页面从首帧起就是窄视口，
    // 不存在「重排没完成就 click」的竞态（抽屉触发器是 `lg:hidden`，宽视口下它压根不渲染）。
    // 没声明的镜头走存量路径（视口 = 画布 = 1920×1080），16 张交付图 sha 必须逐字节不变。
    const declaredViewport = viewportPlan(shot);
    const canvas = declaredViewport ?? { width: CANVAS.width, height: CANVAS.height };
    if (shot.app) {
        // 真页面：默认 1920×1080 视口，等真 App 挂载 + 首屏数据落定（不是空壳）。
        await page.setViewportSize(canvas);
    }
    // `expand` 允许**数组**（按顺序连点），用于「先切双态、再开二级菜单」这类
    // 需要两步才能到达的画面；字符串形态保持原语义（单次点击），旧镜头零改动。
    // 声明在函数顶部（不是点击循环前）：manifest 也要记这条序列，块内声明会 ReferenceError
    // （实测：第一次真跑就撞上 ReferenceError）。
    const expandSteps = shot.expand
        ? Array.isArray(shot.expand)
            ? shot.expand
            : [shot.expand]
        : [];
    if (!shot.app || !shot.path) {
        throw new Error("镜头 " + shot.id + " 没有真实产品路径：静态 mock 画布已退役（task-1864）");
    }
    const targetUrl = base + shot.path;
    // 真页面有 /user-events 的 SSE 长连接（stub 会保持连接）⇒ networkidle 永不满足，
    // 所以 app 镜头等 DOM 就绪 + 显式等 #app 挂载；mock 画布镜头仍用 networkidle。
    await page.goto(targetUrl, { waitUntil: shot.app ? "domcontentloaded" : "networkidle" });
    if (shot.app) {
        await page.waitForFunction(
            () => (document.querySelector("#app")?.children.length ?? 0) > 0,
            {
                timeout: 20000,
            },
        );
        // 守卫：`app` 镜头必须真的落在产品页上。没有 token 时 `#app` 也会挂载（登录表单），
        // 这个探针就是让"拍到登录页"从"肉眼看出来"变成"开拍即失败"。
        if (new URL(page.url()).pathname === "/login") {
            throw new Error(
                "[ui-mock-shot] " +
                    shot.id +
                    " 落在 /login：app 镜头缺 mock token（见 MOCK_APP_TOKEN 注释）",
            );
        }
        /**
         * **冷启动的第一张 app 镜头会拍到半挂载态**（实测）——
         * 全新的 dev server 首次渲染新路由时，Vite 还在冷转译该路由的模块，固定的 600 ms
         * 静置不够：实测 15 号（组织成员页）单独成批时拍到"只剩搜索框 + 半屏空白"，
         * 而前面先拍一张 01 预热后同一镜头正常。给镜头声明一个**内容就绪选择器**比"再加 2 秒"
         * 更准（等的是它要拍的东西出现），且只对声明者生效 —— 存量镜头时序与 sha 零改动。
         */
        // waitFor 支持数组（与 expand 同语义，按声明顺序逐个等）—— 让镜头声明
        // 「**要拍的内容**就绪」而不只是「树根落地」：异步主体卡片（GET /agent-principals、技能计数）
        // 是正常流元素，加载前后高度不同，会把整页推移几像素；两态各自都稳定 ⇒ 单次连拍必收敛，
        // 工具原判据挡不住「动到另一个稳定布局」（跨批漂移）。存量镜头不声明则不等，零改动。
        const waitFors = shot.waitFor
            ? Array.isArray(shot.waitFor)
                ? shot.waitFor
                : [shot.waitFor]
            : [];
        for (const selector of waitFors) {
            await page.waitForSelector(selector, { timeout: 20000 });
        }
        await page.evaluate(() => document.fonts.ready);
        // rail 前置态幂等 ensure（导航后、expand 前）。判 localStorage 的
        // xihe-global-rail.open（SSOT，GlobalRail.vue:73）——不取 aria-label（i18n 会假）、
        // 不取宽度像素（可拖拽）。isOpen!==want 才点 toggle：full 已展开⇒不点基线 sha 不变，
        // subset 折叠⇒补点对齐 full。shot.rail 未声明⇒整段跳过，存量镜头零影响。
        if (shot.rail) {
            await page.waitForSelector("[data-testid=global-rail-toggle]", { timeout: 20000 });
            const want = shot.rail === "expanded";
            const isOpen = await page.evaluate(() => {
                try {
                    return (
                        JSON.parse(localStorage.getItem("xihe-global-rail") ?? "{}").open === true
                    );
                } catch {
                    return false;
                }
            });
            if (isOpen !== want) {
                await page.click("[data-testid=global-rail-toggle]");
                await page.waitForTimeout(400);
            }
        }
        for (const selector of expandSteps) {
            // 域面板默认折叠；审计图要看字段级内容 ⇒ 点开再拍（这也是 B 轻量版要证的一种交互）。
            // 选择器写错必须响亮失败（与 focus 同款），否则会拍出一张"抽屉没开"的图，
            // 而那种图看起来完全正常（页面还在、只是没展开）—— 比失败更坏。
            await waitForAttached({ page, selector, shotId: shot.id, label: "expand" });
            await page.click(selector, { timeout: 10000 });
            await page.waitForTimeout(500);
        }
        if (shot.hover) {
            // 悬浮不打开菜单 ⇒ 这里只剩「把指针停在某元素上」这一个语义（拍悬停态底色之类）。
            // 900ms 静置保留，作用是「等过任何可能的延时逻辑后取景」（防拍在过渡中间）。
            await page.hover(shot.hover, { timeout: 10000 });
            await page.waitForTimeout(900);
        }
        await page.waitForTimeout(600);
        // 焦点步骤放在指针工作与静置之后 —— 焦点环必须是最后一手（否则会被后续 click/hover
        // 抢走），但也不能早于静置（rev8 实测：早于静置时目标页还没挂载，恒报"不存在"）。
        if (FOCUS_STEP_KEYS.some((key) => shot[key] !== undefined)) {
            await applyFocusSteps(page, shot);
        }
    } else {
        await page.waitForFunction(
            () => document.querySelectorAll("[data-mock-canvas]").length === 1,
        );
        // fullPage（单页长图）用不钳高的变体，整屏镜头仍用钳到 1080 的 SHOT_CSS。
        await page.addStyleTag({ content: shot.fullPage ? SHOT_CSS_FULL : SHOT_CSS });
    }
    await page.evaluate(() => document.fonts.ready);
    // focus/tab 镜头拍的就是 activeElement 的焦点环 ⇒ 这一步不能 blur（旧的收尾律只对"没有焦点声明"的镜头成立）。
    await page.evaluate(
        (keepFocus) => {
            if (!keepFocus && document.activeElement instanceof HTMLElement) {
                document.activeElement.blur();
            }
            window.scrollTo(0, 0);
            for (const el of document.querySelectorAll("[data-mock-canvas] *")) el.scrollTop = 0;
        },
        FOCUS_STEP_KEYS.some((key) => shot[key] !== undefined),
    );
    // 鼠标停在左栏会留下 hover 底色；挪到内容区空白处，避免"看起来像同时选中两项"。
    // `hover` 镜头（画面就是悬停态）与 `keepPointer` 镜头（画面里有靠指针位置维持的浮层）
    // **都不能挪鼠标**：挪走等于把悬停态拍成了常态（已没有"指针离开就关菜单"的
    // 计时器，但这条取景纪律对 hover 镜头本身仍然成立）。
    if (!shot.hover && !shot.keepPointer) {
        // 存量镜头必须保持原坐标（改一个像素就是改 sha）：只有声明了 viewport 的镜头按新视口归位，
        // 否则窄视口下鼠标会停在视口外面，hover 结果与默认镜头不可比。
        const parkX = declaredViewport ? Math.max(0, canvas.width - 200) : VIEWPORT.width - 200;
        const parkY = declaredViewport ? Math.max(0, canvas.height - 100) : VIEWPORT.height - 100;
        await page.mouse.move(parkX, parkY);
        await page.waitForTimeout(400);
    }

    // 三种取景：整窗元素（element）/ 单页长图（fullPage 画布）/ 整屏画布（默认 1920×1080）。
    const target = shot.element
        ? page.locator(shot.element)
        : shot.app
          ? null // 真页面：整屏（视口）截图，元素截图会被滚动条挤成 1910 宽
          : page.locator("[data-mock-canvas]");
    const shotOpts = shot.fullPage
        ? { fullPage: true, animations: "disabled" }
        : { animations: "disabled" };
    // 连拍前先等「无在途 fetch」静置（忽略 SSE）—— 异步数据全部落地再拍，
    // 堵住「waitFor 选择器已现、其后仍有 fetch 推布局」的残余跨批漂移。
    if (shot.app && tracker) await tracker.waitQuiet();
    let stable = null;
    let previous = null;
    let streak = 0;
    // 收敛判据是「连续 3 次一致」（streak>=2 即第 3 张同），
    // 防「A,A,B 晚落地」在第 2 张就提前收敛到未落定态；稳定镜头只是多等一拍，sha 不变。
    for (let attempt = 0; attempt < 12; attempt += 1) {
        const buf = target ? await target.screenshot(shotOpts) : await page.screenshot(shotOpts);
        const digest = sha(buf);
        if (previous && previous.digest === digest) {
            streak += 1;
            if (streak >= 2) {
                stable = { buf, digest, attempts: attempt + 1 };
                break;
            }
        } else {
            streak = 0;
        }
        previous = { buf, digest };
        await page.waitForTimeout(400);
    }
    if (!stable) {
        throw new Error(
            shot.id + " 连拍 12 次仍未收敛（sha 抖动）：" + String(previous && previous.digest),
        );
    }

    const mainFile = path.join(outDir, shot.id + "-" + shot.name + ".png");
    fs.writeFileSync(mainFile, stable.buf);
    const size = { width: stable.buf.readUInt32BE(16), height: stable.buf.readUInt32BE(20) };
    // fullPage 只校验宽下限（高 = 内容真实高度，宽 = 视口盒 2000px）；
    // element（整窗）与整屏镜头维持 1920×1080 契约。
    // 画布期望值 = 该镜头的有效画布（声明了 viewport 就是它，否则 CANVAS 1920×1080）。
    const widthOk = shot.fullPage ? size.width >= canvas.width : size.width === canvas.width;
    if (!widthOk || (!shot.fullPage && size.height !== canvas.height)) {
        throw new Error(
            shot.id +
                " 画布尺寸不对：" +
                size.width +
                "x" +
                size.height +
                "（期望 " +
                canvas.width +
                "x" +
                canvas.height +
                "）",
        );
    }

    const probe = await page.evaluate(() => {
        const canvasEl =
            document.querySelector("[data-mock-canvas]") ?? document.querySelector("#app");
        const nodes = canvasEl ? [...canvasEl.querySelectorAll("[data-single-line]")] : [];
        let textNodes = 0;
        let wrapped = 0;
        for (const el of nodes) {
            const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
            let node = walker.nextNode();
            while (node) {
                if (node.nodeValue && node.nodeValue.trim()) {
                    textNodes += 1;
                    const range = document.createRange();
                    range.selectNodeContents(node);
                    const tops = new Set(
                        [...range.getClientRects()].map((rect) => Math.round(rect.top)),
                    );
                    if (tops.size > 1) wrapped += 1;
                }
                node = walker.nextNode();
            }
        }
        return {
            singleLineElements: nodes.length,
            textNodes,
            wrapped,
            chromeInsideCanvas: canvasEl.querySelectorAll("[data-mock-chrome]").length,
            title:
                canvasEl
                    .querySelector("h1")
                    ?.parentElement?.textContent.replace(/\\s+/g, " ")
                    .trim() ?? null,
        };
    });

    const overflow =
        shot.fullPage || shot.element || shot.app ? null : await page.evaluate(findScroller);
    let bottomFile = null;
    if (overflow) {
        await page.waitForTimeout(300);
        const buf = await canvas.screenshot({ animations: "disabled" });
        bottomFile = path.join(outDir, shot.id + "-" + shot.name + "-bottom.png");
        fs.writeFileSync(bottomFile, buf);
    }

    return {
        id: shot.id,
        name: shot.name,
        // 临时加拍（`--extra-shot`）的镜头必须自证「我不是那 14 张交付批次之一」。
        adHoc: Boolean(shot.adHoc),
        // `app` 镜头跑的是真路由（`base + shot.path`）；静态 mock 画布
        // 已退役，manifest 的 url 必须始终是可复算的真实页面地址。
        url: base + shot.path,
        file: mainFile,
        sha256_16: stable.digest,
        size,
        // **逐镜**记「有效视口 → 输出画布」两列。
        // 窄幅图进证据包后，读图的人第一反应是「这图是不是被裁过」—— 只有 manifest 里写着
        // `viewport=900x1400 → canvas=900x1400` 才能自证不是裁的。顶层 viewport/canvas 仍是默认值。
        viewport: shot.app ? canvas : VIEWPORT,
        canvas,
        // **逐镜记录展开过的选择器序列** —— 图里有抽屉，但没人知道
        // 它是怎么被打开的，就等于把"怎么复现"留在了命令行里。空数组 = 这镜没展开任何东西。
        expand: expandSteps,
        // 本镜显式前置状态（审阅者一眼看出「这张图在什么状态下拍」）；未声明 = {}。
        preconditions: shot.rail ? { rail: shot.rail } : {},
        bytes: stable.buf.length,
        deterministic: true,
        probe,
        bottom: bottomFile
            ? { file: bottomFile, overflow, sha256_16: sha(fs.readFileSync(bottomFile)) }
            : null,
    };
}

/**
 * 探活自检（\`--selftest\`）：不开浏览器、不起 dev server，秒级跑完。
 * 为什么要有它：探活失败这条路径平时只在"真出事"时才走到，没人会手动验证；
 * 而它一旦退化成 120 s 黑盒等待，最需要诊断的时刻恰好没有诊断。
 */
/**
 * Chromium 启动参数。**必须单独成函数**：manifest 要记下它，selftest 也要断言它原样透传 ——
 * 2026-11-11 实证：同一 commit、同一 channel，仅合成路径不同就能让 1 张图差 4 个抗锯齿像素，
 * 而当时产物里没有任何字段能说明「这两批图是不是同一台浏览器、带同样开关拍的」。
 */
export function launchOptions(opts) {
    const args = opts.chromiumArgs ?? [];
    return args.length > 0
        ? { channel: opts.channel, args: args.slice() }
        : { channel: opts.channel };
}

/**
 * 跨批一致性比较（纯函数，selftest 直接测，不需要浏览器）。
 * 逐镜比主图 sha（有 bottom 图也比它的 sha）；不等即列进 mismatches 供点名。
 * 抽成纯函数是为了让负例自检能在 `--selftest` 里跑（那里不开浏览器）。
 */
// 合成级等价判据（「合成级差异每通道≤1LSB」+ 像素数阈值防滑坡成布局容差）。
// 仅当**每个差异像素每通道≤1LSB** 且 **差异像素数≤总像素 0.01%** 才算合成级（GPU 合成 AA 非确定性，已知类）。
// 布局/内容漂移 maxDelta 动辄上百、差异像素成千上万 ⇒ 必然落选，判据不会放它过。
// 校准：GPU AA 非确定性是**每浏览器会话**的 ⇒ maxΔ 阈值按作用域分档：
// 同调用内两遍（--verify-stable，同 browser）≤1LSB；跨调用（subset vs full，不同 browser）≤2LSB。
