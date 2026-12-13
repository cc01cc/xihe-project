#!/usr/bin/env node
import process from "node:process";
import {
    COMPOSITING_MAX_LSB_CROSS,
    compareStability,
    isCompositingDiff,
} from "./lib/ui-mock-shot/compare.mjs";
import { DirtyTreeError, fail } from "./lib/ui-mock-shot/git-state.mjs";
import {
    MOCK_ENV_KEYS,
    REUSE_PROBE_TIMEOUT_MS,
    boundBaseFromLog,
    candidateBases,
    freePort,
    mockEnvSnapshot,
    waitForServer,
} from "./lib/ui-mock-shot/server.mjs";
import { SHOTS } from "./lib/ui-mock-shot/shots.mjs";
import { focusPlan, viewportPlan } from "./lib/ui-mock-shot/focus.mjs";
import { launchOptions } from "./lib/ui-mock-shot/shoot.mjs";
import { parseArgs, parseExtraShot } from "./lib/ui-mock-shot/args.mjs";
import { runCli } from "./lib/ui-mock-shot/cli.mjs";

async function runSelftest() {
    const checks = [];
    const check = (name, ok, detail) => {
        checks.push({ name, ok, detail });
    };

    // 负例 1：刚释放的空端口（TCP 没人听）⇒ 复用模式必须在预算内快速失败
    const deadPort = await freePort();
    const deadBase = "http://127.0.0.1:" + deadPort;
    const startedAt = Date.now();
    let probeError = null;
    try {
        await waitForServer({
            bases: candidateBases(deadBase),
            child: null,
            timeoutMs: REUSE_PROBE_TIMEOUT_MS,
            options: { failFastWhenNoListener: true },
        });
    } catch (error) {
        probeError = error;
    }
    const elapsed = Date.now() - startedAt;
    check("空端口必须失败", probeError !== null, probeError === null ? "居然探通了" : "");
    check(
        "空端口必须快速失败（<=" + REUSE_PROBE_TIMEOUT_MS + " ms）",
        elapsed <= REUSE_PROBE_TIMEOUT_MS,
        "实测 " + elapsed + " ms",
    );
    const message = probeError?.message ?? "";
    const candidates = candidateBases(deadBase);
    check(
        "失败报告列出全部候选 URL",
        candidates.every((url) => message.includes(url)),
        candidates.join(" | "),
    );
    check("失败报告带 TCP 直连诊断", /TCP 直连诊断/.test(message), "");
    check(
        "候选覆盖 127.0.0.1 / localhost / [::1]",
        ["127.0.0.1", "localhost", "[::1]"].every((host) =>
            candidates.some((url) => url.includes(host)),
        ),
        candidates.join(" | "),
    );

    // 负例 2：解析 vite 打印的 Local: 行（"脚本实际绑定的 host"的唯一可信来源）
    check(
        "解析 vite 的 Local: 行",
        boundBaseFromLog("  ➜  Local:   http://127.0.0.1:5199/", "http://fallback:1") ===
            "http://127.0.0.1:5199",
        boundBaseFromLog("  ➜  Local:   http://127.0.0.1:5199/", "http://fallback:1"),
    );
    check(
        "无 Local: 行时回落 base",
        boundBaseFromLog("vite 没有打印地址", "http://fallback:1") === "http://fallback:1",
        "",
    );

    // 负例 3：--chromium-arg 必须可重复、按序收集，并原样透传进 launch options
    const parsedArgs = parseArgs([
        "--chromium-arg=--disable-gpu",
        "--chromium-arg",
        "--use-gl=swiftshader",
    ]);
    check(
        "--chromium-arg 可重复且按序收集",
        JSON.stringify(parsedArgs.chromiumArgs) ===
            JSON.stringify(["--disable-gpu", "--use-gl=swiftshader"]),
        JSON.stringify(parsedArgs.chromiumArgs),
    );
    check(
        "--chromium-arg 原样透传到 launch options",
        JSON.stringify(launchOptions(parsedArgs)) ===
            JSON.stringify({
                channel: "chrome-beta",
                args: ["--disable-gpu", "--use-gl=swiftshader"],
            }),
        JSON.stringify(launchOptions(parsedArgs)),
    );
    const defaultLaunchOptions = JSON.stringify(launchOptions(parseArgs([])));
    check(
        "无 --chromium-arg 时 launch options 不带 args",
        defaultLaunchOptions === JSON.stringify({ channel: "chrome-beta" }),
        defaultLaunchOptions,
    );

    // 焦点步骤的声明校验（纯函数，不需要浏览器）—— 每条都同时钉「合法形状」与「非法形状必须抛」，
    // 因为这里的失败路径决定「选择器写错」是静默跳过还是开拍前红。
    const throws = (fn) => {
        try {
            fn();
            return false;
        } catch {
            return true;
        }
    };
    const single = focusPlan({ focus: "input[data-testid=x]" });
    check(
        "focus: 标量声明 → 1 个 focus 选择器",
        JSON.stringify(single) ===
            JSON.stringify({
                focus: ["input[data-testid=x]"],
                tab: 0,
                expectFocus: [],
            }),
        JSON.stringify(single),
    );
    const ordered = focusPlan({ focus: ["#a", "#b"], expectFocus: ["#b"] });
    check(
        "focus: 数组按声明顺序展开 + expectFocus 独立",
        JSON.stringify(ordered) ===
            JSON.stringify({ focus: ["#a", "#b"], tab: 0, expectFocus: ["#b"] }),
        JSON.stringify(ordered),
    );
    const tabbed = focusPlan({ tab: 3 });
    check("tab: 3 → tab 次数 3", tabbed.tab === 3, String(tabbed.tab));
    check(
        "focus 与 tab 同时声明 ⇒ 必须抛",
        throws(() => focusPlan({ focus: "#a", tab: 2 })),
        "",
    );
    check(
        'tab 越界（0 / 41 / 1.5 / "3"）⇒ 必须抛',
        [0, 41, 1.5, "3"].every((value) => throws(() => focusPlan({ tab: value }))),
        "",
    );
    check(
        '空/非字符串选择器（focus: "" / [null]）⇒ 必须抛',
        throws(() => focusPlan({ focus: "" })) && throws(() => focusPlan({ focus: [null] })),
        "",
    );
    // --extra-shot 的焦点字段解析（纯函数）
    const plain = parseExtraShot("t40:focus:/workspace/x");
    check(
        "extra-shot: 无焦点字段时保持原形状",
        JSON.stringify(plain) ===
            JSON.stringify({
                id: "t40",
                name: "focus",
                path: "/workspace/x",
                app: true,
                adHoc: true,
            }),
        JSON.stringify(plain),
    );
    const withFocus = parseExtraShot(
        't40:focus:/workspace/x:focus=[data-testid="chat-input"];tab=2',
    );
    check(
        "extra-shot: focus= 与 tab= 都进声明（路径不被拆坏）",
        withFocus.path === "/workspace/x" &&
            JSON.stringify(withFocus.focus) === JSON.stringify(['[data-testid="chat-input"]']) &&
            withFocus.tab === 2,
        JSON.stringify({ path: withFocus.path, focus: withFocus.focus, tab: withFocus.tab }),
    );
    const colonValue = parseExtraShot("t40:focus:/workspace/x;focus=:focus-visible");
    check(
        "extra-shot: 字段值里的 : 不被当分隔符",
        JSON.stringify(colonValue.focus) === JSON.stringify([":focus-visible"]),
        JSON.stringify(colonValue.focus),
    );
    check(
        "extra-shot: 未知字段 / 空值 / tab 非整数 ⇒ 必须抛",
        throws(() => parseExtraShot("t40:f:/x;hover=#a")) &&
            throws(() => parseExtraShot("t40:f:/x;focus=")) &&
            throws(() => parseExtraShot("t40:f:/x;tab=abc")) &&
            throws(() => parseExtraShot("t40")),
        "",
    );
    check(
        "extra-shot: 声明的焦点字段能通过 focusPlan（互斥/越界仍在这里被拦）",
        focusPlan(parseExtraShot("t40:f:/x:focus=#a")).focus.length === 1 &&
            throws(() => focusPlan(parseExtraShot("t40:f:/x:focus=#a;tab=2"))),
        "",
    );
    // viewport= 解析与语义约束（纯函数）
    const withViewport = parseExtraShot("t40:narrow:/workspace/x;viewport=900x1400");
    check(
        "extra-shot: viewport= 解析成 <w>x<h> 并保留 app 镜头",
        withViewport.viewport === "900x1400" && withViewport.app === true,
        JSON.stringify(withViewport.viewport),
    );
    check(
        "extra-shot: viewport= 非法形态/越界 ⇒ 必须抛（不许静默忽略）",
        throws(() => parseExtraShot("t40:n:/x;viewport=900")) &&
            throws(() => parseExtraShot("t40:n:/x;viewport=abcxdef")) &&
            throws(() => parseExtraShot("t40:n:/x;viewport=100x1400")) &&
            throws(() => parseExtraShot("t40:n:/x;viewport=900x99999")),
        "",
    );
    check(
        "viewportPlan: 未声明 = null（存量镜头零改动），声明则两维同时给出",
        viewportPlan({ id: "a", app: true }) === null &&
            JSON.stringify(viewportPlan({ id: "a", app: true, viewport: "900x1400" })) ===
                JSON.stringify({ width: 900, height: 1400 }),
        "",
    );
    check(
        "viewportPlan: 对 app:false 的 mock 画布镜头声明 ⇒ 必须抛（画布由 SHOT_CSS 钉死）",
        throws(() => viewportPlan({ id: "a", app: false, viewport: "900x1400" })),
        "",
    );
    check(
        "expand/hover + focus 同镜头 ⇒ 必须抛（实测定位点击后拍出无环图）",
        throws(() => focusPlan({ focus: "#a", expand: "#b" })) &&
            throws(() => focusPlan({ focus: "#a", hover: "#b" })) &&
            !throws(() => focusPlan({ tab: 2, expand: "#b" })),
        "",
    );
    check(
        "未声明焦点步骤 → 空计划（存量 16 张镜头零影响）",
        JSON.stringify(focusPlan({ id: "01", name: "window", path: "/settings" })) ===
            JSON.stringify({ focus: [], tab: 0, expectFocus: [] }),
        "",
    );

    // manifest 的 env 快照。它存在的理由是「同一 commit 能拍出两组不同外观的图」
    // —— 那条证据缺口如果只写在注释里，下次加开关还是会忘；这里用 check 把它钉住。
    const envEmpty = mockEnvSnapshot({});
    const envSet = mockEnvSnapshot({
        XIHE_UI_MOCK_ENV_STORAGE_MODE: "managed_import",
        XIHE_UI_NOT_A_MOCK_SWITCH: "x",
    });
    check(
        "manifest env: 未设任何 mock 开关 ⇒ {}（不是 null，表示「查过了，没有」）",
        Object.keys(envEmpty).length === 0 && JSON.stringify(envEmpty) === "{}",
        JSON.stringify(envEmpty),
    );
    check(
        "manifest env: 只记白名单键（无关 env 不进快照），值原样保留",
        JSON.stringify(envSet) ===
            JSON.stringify({ XIHE_UI_MOCK_ENV_STORAGE_MODE: "managed_import" }),
        JSON.stringify(envSet),
    );
    check(
        "manifest env: 白名单覆盖环境页那条开关（漏登记就回到「靠反推才知道」）",
        MOCK_ENV_KEYS.includes("XIHE_UI_MOCK_ENV_STORAGE_MODE"),
        MOCK_ENV_KEYS.join(","),
    );

    // 交付批次的结构守卫 —— 「存量 16 条一字不动、新三条追加在尾部」是批次约束，
    // 落成 check 之后，任何人把新条目插到中间都会在这里红，而不是等下一批图 sha 全变才发现。
    const shotIds = SHOTS.map((shot) => shot.id);
    const legacyIds = shotIds.slice(0, 16);
    const expectedLegacy = [
        "01",
        "02",
        "03",
        "04",
        "05",
        "06",
        "07",
        "08",
        "09",
        "10",
        "11",
        "12",
        "13",
        "14",
        "15",
        "16",
    ];
    check(
        "SHOTS: 存量 16 条仍在最前面且顺序未变（01..16）",
        JSON.stringify(legacyIds) === JSON.stringify(expectedLegacy),
        shotIds.join(","),
    );
    check(
        "SHOTS: 17/18/19 追加在尾部，且都是 app 镜头 + 声明了 waitFor（字符串或数组）",
        ["17", "18", "19"].every((id) => {
            const shot = SHOTS.find((item) => item.id === id);
            // waitFor 支持数组（与 expand 同语义）⇒ 判据是「声明了非空等待」，
            // 字符串与非空数组都算；空数组/缺省不算。
            const declares =
                (typeof shot?.waitFor === "string" && shot.waitFor.length > 0) ||
                (Array.isArray(shot?.waitFor) && shot.waitFor.length > 0);
            return shot?.app === true && declares;
        }),
        shotIds.slice(16).join(","),
    );
    // 光比较「两个 expand 数组不相等」是不够的（长度不同就过）—— 必须钉到**行本身**：
    // 两张图点的是不是同一行，只有 memberId 说得清。
    const detailRows = ["17", "18"].map((id) => {
        const expand = SHOTS.find((shot) => shot.id === id)?.expand ?? [];
        // 必须钉**行内按钮** `org-member-open-*`：行 `<tr>` 没有 click handler，
        // 点它拍出来的图与「什么都没点」逐字节相同（实测）。
        const hit = expand.find((selector) => selector.includes("org-member-open-"));
        return hit ? /org-member-open-([^\]"]+)/.exec(hit)?.[1] : undefined;
    });
    check(
        "SHOTS: 成员详情双态点到**不同成员**（HUMAN=mock-user / AGENT=ap-codebot）",
        JSON.stringify(detailRows) === JSON.stringify(["mock-user", "ap-codebot"]),
        JSON.stringify(detailRows),
    );
    // 15-18 必须显式声明 rail 前置态（消除批次顺序携带）；缺省镜头不声明。
    const railShots = ["15", "16", "17", "18"].map(
        (id) => SHOTS.find((shot) => shot.id === id)?.rail,
    );
    check(
        "SHOTS: 15-18 均声明 rail=expanded（R2 前置态显式化）",
        JSON.stringify(railShots) ===
            JSON.stringify(["expanded", "expanded", "expanded", "expanded"]),
        JSON.stringify(railShots),
    );

    // --verify-stable 的比较逻辑（纯函数，负例自检不开浏览器）。正例全同 + 负例点名，
    // 与臂 C/臂 D 同风格：既钉「相等判为 true」，也钉「不等判 false 且**点名镜头**」。
    const mkResult = (id, sha16, bottomSha) => ({
        id,
        sha256_16: sha16,
        bottom: bottomSha ? { sha256_16: bottomSha } : null,
    });
    const allSame = compareStability(
        [mkResult("01", "aaaa"), mkResult("02", "bbbb")],
        [mkResult("01", "aaaa"), mkResult("02", "bbbb")],
    );
    check(
        "--verify-stable: 两遍全同 → equal=true",
        allSame.equal === true,
        JSON.stringify(allSame.shots),
    );
    const drift = compareStability(
        [mkResult("01", "aaaa"), mkResult("02", "bbbb")],
        [mkResult("01", "aaaa"), mkResult("02", "cccc")],
    );
    check(
        "--verify-stable: 单镜 sha 不等 → equal=false 且点名 02",
        drift.equal === false && drift.mismatches.length === 1 && drift.mismatches[0].id === "02",
        JSON.stringify(drift.mismatches),
    );
    const bottomDrift = compareStability(
        [mkResult("03", "aaaa", "dddd")],
        [mkResult("03", "aaaa", "eeee")],
    );
    check(
        "--verify-stable: bottom 图 sha 不等也算不一致",
        bottomDrift.equal === false && bottomDrift.mismatches[0].id === "03",
        JSON.stringify(bottomDrift.mismatches),
    );
    const missingShot = compareStability([mkResult("04", "aaaa")], []);
    check(
        "--verify-stable: 第二遍缺镜 → equal=false 且 secondSha=null",
        missingShot.equal === false && missingShot.mismatches[0].second === null,
        JSON.stringify(missingShot.mismatches),
    );

    // 校准：合成级等价 = 布局守卫(layoutPixels=0 硬不变量) + maxΔ≤作用域阈值
    // （同调用≤1LSB / 跨调用≤2LSB）+ 差异像素≤cap。GPU AA 是每浏览器会话的，故按作用域分档。
    const TOTAL = 1920 * 1080; // 2073600，cap = floor(0.0001*TOTAL) = 207
    const st = (over) => ({
        sizeMismatch: false,
        diffPixels: 1,
        maxDelta: 1,
        layoutPixels: 0,
        totalPixels: TOTAL,
        ...over,
    });
    const compOk = compareStability([mkResult("05", "aaaa")], [mkResult("05", "bbbb")], {
        pixelStats: new Map([["05", st()]]),
    });
    check(
        "--verify-stable: 1px/1LSB → compositingEquivalent（equal=true 但 byteEqual=false）",
        compOk.equal === true &&
            compOk.shots[0].byteEqual === false &&
            compOk.shots[0].compositingEquivalent === true &&
            compOk.shots[0].classification === "compositingEquivalent",
        JSON.stringify(compOk.shots[0]),
    );
    const compHiLSB = compareStability([mkResult("06", "aaaa")], [mkResult("06", "bbbb")], {
        pixelStats: new Map([["06", st({ maxDelta: 2 })]]),
    });
    check(
        "--verify-stable 同调用: maxDelta=2 (>1LSB) → drift",
        compHiLSB.equal === false && compHiLSB.shots[0].classification === "drift",
        JSON.stringify(compHiLSB.shots[0]),
    );
    // 跨调用（subset vs full）maxLsb=2：2LSB 亚阈值 AA 正例放行（实测 shot15 131px maxΔ2 layout0）。
    const compCross = compareStability([mkResult("08", "aaaa")], [mkResult("08", "bbbb")], {
        pixelStats: new Map([["08", st({ diffPixels: 131, maxDelta: 2 })]]),
        maxLsb: COMPOSITING_MAX_LSB_CROSS,
    });
    check(
        "跨调用 maxLsb=2: 131px/maxΔ2/layout0 → compositingEquivalent（校准正例）",
        compCross.equal === true && compCross.shots[0].classification === "compositingEquivalent",
        JSON.stringify(compCross.shots[0]),
    );
    const compCrossSame = compareStability([mkResult("09", "aaaa")], [mkResult("09", "bbbb")], {
        pixelStats: new Map([["09", st({ diffPixels: 131, maxDelta: 2 })]]),
    });
    check(
        "同调用 maxLsb=1: 同 131px/maxΔ2 → drift（作用域分档，跨批差不进同调用）",
        compCrossSame.equal === false && compCrossSame.shots[0].classification === "drift",
        JSON.stringify(compCrossSame.shots[0]),
    );
    // 布局守卫负例：layoutPixels>0 必红，即使 maxLsb 放到跨批档（证守卫独立咬得住，防滑坡关键）。
    check(
        "布局守卫: layoutPixels=5 → false，即使 maxLsb=2（硬不变量优先于档位）",
        isCompositingDiff(
            st({ diffPixels: 5, maxDelta: 1, layoutPixels: 5 }),
            COMPOSITING_MAX_LSB_CROSS,
        ) === false,
        "",
    );
    const compLayout = compareStability([mkResult("10", "aaaa")], [mkResult("10", "bbbb")], {
        pixelStats: new Map([
            ["10", st({ diffPixels: 100209, maxDelta: 245, layoutPixels: 100209 })],
        ]),
        maxLsb: COMPOSITING_MAX_LSB_CROSS,
    });
    check(
        "布局漂移负例: 100209px/maxΔ245（rail 位移实测）→ drift，跨批档也红",
        compLayout.equal === false && compLayout.shots[0].classification === "drift",
        JSON.stringify(compLayout.shots[0]),
    );
    const compManyPx = compareStability([mkResult("07", "aaaa")], [mkResult("07", "bbbb")], {
        pixelStats: new Map([["07", st({ diffPixels: 500 })]]),
    });
    check(
        "--verify-stable: 500px (>0.01% cap=207) 即使各 1LSB → drift",
        compManyPx.equal === false && compManyPx.shots[0].classification === "drift",
        JSON.stringify(compManyPx.shots[0]),
    );
    check(
        "isCompositingDiff: sizeMismatch / null → false",
        isCompositingDiff(st({ sizeMismatch: true, diffPixels: 0, maxDelta: 0 })) === false &&
            isCompositingDiff(null) === false,
        "",
    );
    check(
        "isCompositingDiff: 边界 cap=207 通过 / 208 拒",
        isCompositingDiff(st({ diffPixels: 207 })) === true &&
            isCompositingDiff(st({ diffPixels: 208 })) === false,
        "cap=" + Math.floor(TOTAL * 0.0001),
    );

    for (const item of checks) {
        process.stdout.write(
            (item.ok ? "PASS  " : "FAIL  ") +
                item.name +
                (item.detail ? "  (" + item.detail + ")" : "") +
                "\n",
        );
    }
    const failed = checks.filter((item) => !item.ok);
    if (failed.length > 0) {
        fail(1, "自检失败 " + failed.length + "/" + checks.length);
        return;
    }
    process.stdout.write("[ui-mock-shot] 自检通过 " + checks.length + "/" + checks.length + "\n");
}

async function main() {
    const opts = parseArgs(process.argv.slice(2));
    if (opts.selftest) {
        await runSelftest();
        return;
    }
    await runCli(opts);
}

main().catch((error) => {
    const code = process.exitCode && process.exitCode !== 0 ? process.exitCode : 1;
    if (String(error.message).includes("dev server")) {
        fail(2, error.message);
    } else if (error instanceof DirtyTreeError) {
        fail(1, error.message);
    } else if (String(error.message).includes("连拍")) {
        fail(3, error.message);
    } else {
        fail(code, error.stack || error.message);
    }
});
