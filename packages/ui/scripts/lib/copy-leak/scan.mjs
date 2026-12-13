/**
 * copy-leak 的根面探测、模式应用与扫码流程。
 *
 * <p>由 `check-copy-leak.mjs` 拆分而来。
 */
import { LEAK_PATTERNS } from "./core.mjs";

export async function probe(url) {
    try {
        const ctl = new AbortController();
        const t = setTimeout(() => ctl.abort(), 2500);
        const r = await fetch(url, { signal: ctl.signal });
        clearTimeout(t);
        return r.ok || r.status < 500;
    } catch {
        return false;
    }
}

export function applyPatterns(text) {
    const out = [];
    for (const [shape, re] of LEAK_PATTERNS) {
        const m = text.match(new RegExp(re.source, "g" + (re.flags.includes("i") ? "i" : "")));
        if (m) out.push({ shape, count: m.length, samples: [...new Set(m)].slice(0, 5) });
    }
    return out;
}

/**
 * 取文根：**两把轴分开取，不合成一把 body**。
 *
 * 为什么不直接用 document.body（最直觉的那个选项）：
 *   Vue 挂在 #app 里，#app 又包含 <main> 与整条导航 chrome。改成 body 一把根会**同时**
 *   把「portal 盲区」与「应用外壳 chrome」两件事并进老账，一夜冒出的大批命中分不清
 *   哪条是产品泄露、哪条是导航正常文案 —— 必须先分类，不能直接当泄露修。
 *   而实测盲区（MobileChangesSheet）恰恰是 **body 直接子层、且不含 main** 的那批子树
 *   （reka-ui / 自建 portal 一律挂到 document.body）。所以按这个形状取：
 *   只圈 portal 族，逐块带身份，命中天然归类。
 *
 * 仍必须 innerText 不用 textContent（理由同主循环那条注释：隐藏子树会假阳）。
 * 隐藏子树的 innerText 为空串 ⇒ 老口径「sr-only / display:none 不计入」在这里仍然成立，
 * 没有因为多取一把根而被悄悄放宽。
 */
export async function readRoots(page, containerSel) {
    return page.evaluate((container) => {
        const SKIP = new Set([
            "SCRIPT",
            "STYLE",
            "LINK",
            "META",
            "TITLE",
            "TEMPLATE",
            "NOSCRIPT",
            "IFRAME",
        ]);
        const ident = (el) => {
            // 归类全靠这个身份串 —— 只给 tag 名（实测锚点宿主曾只报出 "div"）等于没归类
            const cls =
                (typeof el.className === "string" ? el.className.trim().split(/\s+/)[0] : "") || "";
            return (
                el.tagName.toLowerCase() +
                (el.id ? "#" + el.id : "") +
                (el.getAttribute("data-testid")
                    ? "[data-testid=" + el.getAttribute("data-testid") + "]"
                    : "") +
                (el.getAttribute("role") ? "[role=" + el.getAttribute("role") + "]" : "") +
                (cls ? "." + cls.slice(0, 28) : "")
            );
        };
        const mainEl = document.querySelector("main");
        const 面容器 = container ? document.querySelector(container) : null;
        // 取文根优先级：main → 面自带容器 → body 兜底。**用了哪一把必须落进读数**：
        // 实测 /members（OrgMembersView.vue:40 明写「本页没有 <main>」）静默落到 body，
        // 报告里却只写「2940 字符」，读起来像标准轴 —— 那是仪器在撒谎，不是产品泄露。
        const root = mainEl || 面容器 || document.body;
        const 根 = mainEl ? "main" : 面容器 ? "container:" + ident(面容器) : "body(兜底)";
        if (!mainEl && !container) {
            return {
                根,
                有main: false,
                mainChars: 0,
                // eslint-disable-next-line unicorn/prefer-dom-node-text-content
                bodyChars: (document.body.innerText || "").length,
                // eslint-disable-next-line unicorn/prefer-dom-node-text-content
                mainText: (document.body.innerText || "").trim(),
                portals: [],
                壳内非main: [],
            };
        }
        const portals = [];
        const 壳内非main = [];
        for (const el of Array.from(document.body.children)) {
            if (SKIP.has(el.tagName)) continue;
            // eslint-disable-next-line unicorn/prefer-dom-node-text-content
            const t = (el.innerText || "").trim();
            if (el === root || el.contains(root)) {
                // #app 这一支：含 main，也含导航 chrome。chrome 不进扫描轴（那是另一条盲区，
                // 由 survey 单独量出「壳内非 main 文本量」并如实报，不静默并账）。
                if (t.length) 壳内非main.push({ 身份: ident(el), chars: t.length });
                continue;
            }
            if (!t) continue;
            portals.push({
                身份: ident(el),
                在main内: !!mainEl && mainEl.contains(el),
                chars: t.length,
                text: t,
            });
        }
        return {
            根,
            有main: !!mainEl,
            // eslint-disable-next-line unicorn/prefer-dom-node-text-content
            mainChars: root === document.body ? 0 : (root.innerText || "").length,
            // eslint-disable-next-line unicorn/prefer-dom-node-text-content
            bodyChars: (document.body.innerText || "").length,
            // eslint-disable-next-line unicorn/prefer-dom-node-text-content
            mainText: (root.innerText || "").trim(),
            portals,
            壳内非main,
        };
    }, containerSel || null);
}

export async function surveyRoots({ page, args, surfaces, wsId }) {
    const rows = [];
    for (const s of surfaces) {
        const route = String(s.route).replace("{ws}", wsId);
        if (s.via === "mock") {
            rows.push({
                id: s.id,
                route,
                status: "mock-covered",
                说明:
                    "真栈凑不出该形态，门不扫 ⇒ 本 survey 也扫不到（由 " +
                    (s.spec || "未登记 spec") +
                    " 覆盖）",
            });
            continue;
        }
        const row = { id: s.id, route, status: "ok" };
        try {
            // 面级视口必须与门一致：实测打过脸 —— 同一面门里 portal=1、普查 @1920 里 =0，
            // 因为普查先前只复刻了 goto+tab，没走 viewport/open。两套驱动读同一个面不能给两个答案。
            const vpS = /^(\d+)x(\d+)$/.exec(s.viewport || "") || [];
            if (vpS.length)
                await page.setViewportSize({ width: Number(vpS[1]), height: Number(vpS[2]) });
            await page.goto(args.url + route, { waitUntil: "domcontentloaded", timeout: 60000 });
            await page.waitForTimeout(2600);
            await page.waitForLoadState("networkidle", { timeout: 12000 }).catch(() => {});
            for (const tabName of s.tabs || []) {
                const el = page.locator("[role=tab]", { hasText: tabName }).first();
                if (await el.count()) {
                    await el.click({ timeout: 8000 }).catch(() => {});
                    await page.waitForTimeout(1500);
                }
            }
            // 与主循环同一套驱动：普查若不走 open 步骤，同一面在门与普查里的 portal 块数
            // 会互相打脸（实测就打过一次：门扫到 1 块 Sheet，普查报 0）。
            for (const osel of s.open || []) {
                await page.click(osel, { timeout: 5000 }).catch(() => {});
                await page.waitForTimeout(700);
            }
            const r = await readRoots(page, s.container || null);
            row.视口 = s.viewport || args.viewport;
            row.取文根 = r.根;
            row.main字符 = r.mainChars;
            row.body字符 = r.bodyChars;
            row.差值 = r.bodyChars - r.mainChars;
            row.有main = r.有main;
            row.portal = r.portals.map((p) => ({
                身份: p.身份,
                chars: p.chars,
                命中: applyPatterns(p.text).reduce((a, h) => a + h.count, 0),
                形态: applyPatterns(p.text).map((h) => h.shape),
            }));
            row.壳内非main = r.壳内非main;
        } catch (e) {
            row.status = "error";
            row.error = String(e.message || e).slice(0, 200);
        }
        rows.push(row);
    }
    return rows;
}

export async function anchorPortal({ page, args, wsId }) {
    // 宿主必须是卡面点名的那块 Sheet，不能是「body 下第一个不是 main 的东西」——
    // 实测第一版落到遮罩 div.bg-black/10（innerText 为空）上：判据照样 PASS，但它证的是
    // 「任意 body 子树」，不是「这块面的文本读不到」。锚点必须钉在它所声称的那块上。
    // 反例锚点：一条**只在 portal 内可见**的泄露串。判据两侧都钉着：
    //   改前（main 一把根）必须 0 命中 ⇒ 证明盲区真实存在，不是嘴上说说；
    //   改后（portal 轴）必须报出 ⇒ 才算收敛证明。「改后 0 命中」不算通过。
    const LEAK = "XhAnchorProbeSkillController.java:42 /api/v1/xh-anchor-probe";
    await page.goto(args.url + "/workspace/" + wsId, {
        waitUntil: "domcontentloaded",
        timeout: 60000,
    });
    await page.waitForTimeout(2600);
    await page
        .click('[data-testid="workspace-toolbar-changes"]', { timeout: 4000 })
        .catch(() => {});
    await page.waitForTimeout(600);
    await page
        .click('[data-testid="workspace-diff-tab-pending"]', { timeout: 4000 })
        .catch(() => {});
    await page.waitForTimeout(800);
    const host = await page.evaluate((leak) => {
        const mainEl = document.querySelector("main");
        const SKIP = new Set([
            "SCRIPT",
            "STYLE",
            "LINK",
            "META",
            "TITLE",
            "TEMPLATE",
            "NOSCRIPT",
            "IFRAME",
        ]);
        const ident = (el) =>
            el.tagName.toLowerCase() +
            (el.id ? "#" + el.id : "") +
            (el.getAttribute("data-testid")
                ? "[data-testid=" + el.getAttribute("data-testid") + "]"
                : "") +
            (el.getAttribute("role") ? "[role=" + el.getAttribute("role") + "]" : "");
        const all = Array.from(document.body.children).filter(
            (el) => !SKIP.has(el.tagName) && !el.contains(mainEl),
        );
        const want = '[data-testid="mobile-changes-sheet"], #mobile-changes-sheet';
        const cands = all.filter((el) => el.matches(want));
        const 候选 = all.map((el) => ({
            身份: ident(el),
            // eslint-disable-next-line unicorn/prefer-dom-node-text-content
            文本非空: !!(el.innerText || "").trim(),
            是声称宿主: el.matches(want),
        }));
        const picked = cands[0] || null;
        if (!picked)
            return {
                有宿主: false,
                原因:
                    "该视口下没打开移动变更 Sheet（body 直接子层里找不到 " +
                    want +
                    "）⇒ 锚点无处注入，open 步骤或视口不对",
                候选,
            };
        const n = document.createElement("div");
        n.id = "xh-anchor-portal-leak";
        n.textContent = leak;
        picked.appendChild(n);
        return {
            有宿主: true,
            宿主身份: ident(picked),
            候选,
            注入在main内: !!(mainEl && mainEl.contains(n)),
            // 盲区的定义要两个读数同时成立：渲染文本里**看得见**（不是藏在隐藏子树里），
            // 而 main 那把根**读不到**。只证后者会漏掉「注入到一个不渲染的地方」这种假锚点。
            // eslint-disable-next-line unicorn/prefer-dom-node-text-content
            渲染可见: (document.body.innerText || "").includes(leak),
            // eslint-disable-next-line unicorn/prefer-dom-node-text-content
            main读到: !!(mainEl && (mainEl.innerText || "").includes(leak)),
        };
    }, LEAK);
    if (!host.有宿主)
        return {
            有效: false,
            原因: "该视口下 body 直接子层没有 main 外的子树 ⇒ 锚点无处注入",
            读数: host,
        };
    const r = await readRoots(page);
    const 旧根命中 = applyPatterns(r.mainText);
    // 不用 map 里 spread（oxc(no-map-spread) ↔ eslint(prefer-object-spread) 是登记在册的互斥对，
    // 仓库口径 = 抽成具名写法让 spread 不进 map 回调体）：这里直接展开成显式字段。
    const portal命中 = [];
    for (const x of r.portals) {
        for (const h of applyPatterns(x.text))
            portal命中.push({ shape: h.shape, count: h.count, samples: h.samples, 身份: x.身份 });
    }
    return {
        有效: true,
        视口: args.viewport,
        渲染可见: host.渲染可见,
        main读到: host.main读到,
        宿主身份: host.宿主身份,
        portal候选: host.候选,
        注入在main内: host.注入在main内,
        泄露串: LEAK,
        旧根命中数: 旧根命中.reduce((a, h) => a + h.count, 0),
        旧根形态: 旧根命中.map((h) => h.shape),
        新根命中数: portal命中.reduce((a, h) => a + h.count, 0),
        新根形态: portal命中.map((h) => h.shape + "@" + h.身份),
    };
}
