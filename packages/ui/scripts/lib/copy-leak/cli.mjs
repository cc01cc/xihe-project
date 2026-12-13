/**
 * copy-leak 的 CLI 主流程。
 *
 * <p>由 `check-copy-leak.mjs` 拆分而来。
 */
import { readFile, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { createRequire } from "node:module";
import { A03_ROOT, BLIND_SPOTS, UI_ROOT, classify, parseArgs } from "./core.mjs";
import { anchorPortal, applyPatterns, probe, readRoots, surveyRoots } from "./scan.mjs";

export async function main(runSelftest) {
    const args = parseArgs(process.argv.slice(2));
    if (args.selftest) return runSelftest();

    let matrix = null;
    try {
        matrix = JSON.parse(await readFile(args.matrix, "utf8"));
    } catch (e) {
        console.error("[copy-leak] 矩阵读不出：" + args.matrix + " —— " + e.message);
        console.error(classify({ matrixReadable: false }).reason);
        process.exit(2);
    }
    const surfaces = matrix.surfaces || [];
    console.log(
        "[copy-leak] 矩阵 " +
            args.matrix +
            "： " +
            surfaces.length +
            " 个面（" +
            (matrix.criteria || "DEV-011 §14") +
            "）",
    );

    const uiUp = await probe(args.url);
    const apiUp = await probe(args.api + "/api/v1/health");
    if (!uiUp) {
        const d = classify({
            stackReachable: false,
            matrixReadable: true,
            findings: 0,
            enforce: args.enforce,
            requireStack: args.requireStack,
        });
        console.log("[copy-leak] SKIP：前端不可达 " + args.url + "（" + d.reason + "）");
        console.log("[copy-leak] 盲区 —— 本轮**未覆盖**，引用时不许写成「已通过」：");
        for (const b of BLIND_SPOTS) console.log("        · " + b);
        if (args.json)
            await writeFile(
                args.json,
                JSON.stringify(
                    {
                        skipped: true,
                        reason: d.reason,
                        url: args.url,
                        takenAt: new Date().toISOString(),
                        blindSpots: BLIND_SPOTS,
                    },
                    null,
                    2,
                ),
                "utf8",
            );
        process.exit(d.exit);
    }
    if (!apiUp) {
        console.error(
            "[copy-leak] 判不了：前端在但 API 不可达 " +
                args.api +
                "（没有登录态就取不到真实 rendered text）",
        );
        process.exit(2);
    }

    const mod = await import(
        pathToFileURL(resolve(A03_ROOT, "packages/xhkit/src/lib/dev-admin-password.mts")).href
    );
    const resolved = mod.resolveDevAdminPassword({ projectRoot: A03_ROOT, persist: false });
    const lr = await fetch(args.api + "/api/v1/auth/login", {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ identifier: args.identifier, password: resolved.password }),
    });
    const lj = await lr.json().catch(() => ({}));
    if (!lj.accessToken) {
        console.error(
            "[copy-leak] 判不了：登录失败 HTTP " +
                lr.status +
                "（identifier=" +
                args.identifier +
                "，口令来源=" +
                resolved.source +
                "，不回显口令）",
        );
        process.exit(2);
    }
    const token = lj.accessToken;

    const wr = await fetch(args.api + "/api/v1/workspaces", {
        headers: { authorization: "Bearer " + token },
    });
    const wj = await wr.json().catch(() => null);
    const list = Array.isArray(wj) ? wj : (wj && (wj.items || wj.workspaces)) || [];
    const wsId = list.length ? list[0].id || list[0].workspaceId : null;
    if (!wsId) {
        console.error("[copy-leak] 判不了：取不到工作区 id（矩阵里 {ws} 无法替换）");
        process.exit(2);
    }

    const require = createRequire(resolve(UI_ROOT, "package.json"));
    const { chromium } = require("@playwright/test");
    let browser;
    try {
        browser = await chromium.launch({ channel: args.channel, headless: true });
    } catch (e) {
        console.error("[copy-leak] 判不了：浏览器起不来 " + (e.message || e));
        process.exit(2);
    }
    const vp = /^(\d+)x(\d+)$/.exec(args.viewport) || [];
    const ctx = await browser.newContext({
        viewport: { width: Number(vp[1]) || 1920, height: Number(vp[2]) || 1080 },
        deviceScaleFactor: 1,
        locale: args.language,
    });
    const page = await ctx.newPage();
    await page.addInitScript((t) => localStorage.setItem("xihe-token", t), token);
    await page.addInitScript(
        (w) => localStorage.setItem("xihe-user", JSON.stringify({ workspaceId: w })),
        wsId,
    );
    await page.addInitScript((lang) => {
        localStorage.setItem("xihe-theme", "light");
        localStorage.setItem("xihe-language", lang);
    }, args.language);

    if (args.surveyRoots || args.anchor) {
        const payload = {
            takenAt: new Date().toISOString(),
            url: args.url,
            api: args.api,
            viewport: args.viewport,
            language: args.language,
            channel: args.channel,
            matrix: args.matrix,
            面数: surfaces.length,
        };
        let code = 0;
        if (args.surveyRoots) {
            payload.survey = await surveyRoots({ page, args, surfaces, wsId });
            const 在main外 = payload.survey.filter((r) => (r.portal || []).length);
            console.log(
                "[copy-leak] 取文根普查 @ " +
                    args.viewport +
                    "：面 " +
                    payload.survey.length +
                    " 个 ｜ 存在 body 级 main 外子树的 " +
                    在main外.length +
                    " 个",
            );
            for (const r of payload.survey) {
                if (r.status !== "ok") {
                    console.log(
                        "  -- " + r.id.padEnd(30) + " " + r.status + (r.说明 ? " " + r.说明 : ""),
                    );
                    continue;
                }
                console.log(
                    "  " +
                        r.id.padEnd(30) +
                        " main " +
                        String(r.main字符).padStart(6) +
                        " 字符 ｜ body 外 " +
                        String(r.差值).padStart(5) +
                        " ｜ portal 子树 " +
                        (r.portal || []).length +
                        " 块" +
                        ((r.portal || []).length
                            ? " ⇒ " +
                              r.portal
                                  .map((x) => x.身份 + "(" + x.chars + "字符,命中" + x.命中 + ")")
                                  .join(" ")
                            : ""),
                );
            }
        }
        // 残缺普查不能长得像干净普查：实测撞过 UI 被别的 lane 重启的窗口，
        // 4 面 ERR_CONNECTION_REFUSED 而 exit 仍是 0 —— 那等于交一份瞎掉的读数出去。
        const 坏面 = (payload.survey || []).filter((r) => r.status === "error");
        if (坏面.length) {
            payload.不完整 = true;
            payload.坏面 = 坏面.map((r) => ({ id: r.id, error: r.error }));
            console.log(
                "[copy-leak] 普查有 " +
                    坏面.length +
                    " 面 error（" +
                    坏面.map((r) => r.id).join("、") +
                    "）⇒ 本轮读数不完整，判不了就 exit 非 0，别当干净普查用",
            );
            code ||= 1;
        }
        if (args.anchor) {
            payload.anchor = await anchorPortal({ page, args, wsId });
            const a = payload.anchor;
            if (!a.有效) {
                console.error("[copy-leak] 锚点无效：" + a.原因 + " —— " + JSON.stringify(a.读数));
                code = 2;
            } else {
                const 判据 = [
                    [
                        "宿主是卡面点名的 Sheet（不是遮罩/任意 body 子树）",
                        String(a.宿主身份).includes("mobile-changes-sheet"),
                    ],
                    ["注入串在渲染文本里可见（不是藏进隐藏子树）", a.渲染可见 === true],
                    ["main 那把根读不到它", a.main读到 === false],
                    ["注入确实落在 main 外", a.注入在main内 === false],
                    ["改前（main 一把根）0 命中 ⇒ 盲区真实", a.旧根命中数 === 0],
                    ["改后（portal 轴）报出 ⇒ 收敛证明", a.新根命中数 > 0],
                ];
                console.log(
                    "[copy-leak] 反例锚点 @ " +
                        a.视口 +
                        " 宿主 " +
                        a.宿主身份 +
                        " 串「" +
                        a.泄露串 +
                        "」",
                );
                console.log(
                    "        渲染可见=" +
                        a.渲染可见 +
                        " ｜ main读到=" +
                        a.main读到 +
                        " ｜ body 外候选块数=" +
                        a.portal候选.length,
                );
                console.log(
                    "        旧根命中 " +
                        a.旧根命中数 +
                        " " +
                        JSON.stringify(a.旧根形态) +
                        " ｜ 新根命中 " +
                        a.新根命中数 +
                        " " +
                        JSON.stringify(a.新根形态),
                );
                for (const [n, ok] of 判据) console.log("  " + (ok ? "PASS " : "FAIL ") + n);
                code = 判据.every(([, ok]) => ok) ? 0 : 1;
            }
        }
        if (args.out) {
            await writeFile(args.out, JSON.stringify(payload, null, 2), "utf8");
            console.log("[copy-leak] 读数已写入 " + args.out);
        }
        await browser.close();
        process.exit(code);
    }

    const results = [];
    for (const s of surfaces) {
        const route = String(s.route).replace("{ws}", wsId);
        if (s.via === "mock") {
            // 真栈凑不出这个形态（例：实例层列表为空）⇒ 门跑不到。**显式打印并跳过**，
            // 不静默略过 —— 静默会让「覆盖 N 面」变成假话。覆盖方由 spec 列给出，可核。
            results.push({
                id: s.id,
                route,
                tabs: s.tabs || [],
                expectedBefore: s.expectedBefore,
                status: "mock-covered",
                hits: [],
                coveredBy: s.spec || "(未登记 spec)",
            });
            continue;
        }
        const row = {
            id: s.id,
            route,
            tabs: s.tabs || [],
            expectedBefore: s.expectedBefore,
            status: "ok",
            hits: [],
        };
        try {
            // 面级视口（盲区是视口条件化的）+ 面级容器，见 surveyRoots 同款注释
            const vp0 = /^(\d+)x(\d+)$/.exec(s.viewport || "") || [];
            if (vp0.length)
                await page.setViewportSize({ width: Number(vp0[1]), height: Number(vp0[2]) });
            row.视口 = s.viewport || args.viewport;
            await page.goto(args.url + route, { waitUntil: "domcontentloaded", timeout: 60000 });
            await page.waitForTimeout(2600);
            await page.waitForLoadState("networkidle", { timeout: 12000 }).catch(() => {});
            for (const tabName of row.tabs) {
                const el = page.locator("[role=tab]", { hasText: tabName }).first();
                if (await el.count()) {
                    await el.click({ timeout: 8000 }).catch(() => {});
                    await page.waitForTimeout(1500);
                } else
                    row.hits.push({
                        shape: "(矩阵失配)",
                        count: 0,
                        samples: ["找不到 tab：" + tabName],
                    });
            }
            // open 步骤：矩阵里声明「要点哪些东西这块面才存在」。没有这一步，门的驱动只认
            // route + role=tab ⇒ **portal 类面永远不会被打开**（实测：无 open 步骤时
            // 1920 与 390 两轮普查里 portal 块数恒 0 —— 门从没点出过 Sheet，不是 Sheet 不在）。
            for (const osel of s.open || []) {
                await page.click(osel, { timeout: 5000 }).catch((e) => {
                    row.hits.push({
                        shape: "(open 步骤失配)",
                        count: 0,
                        samples: ["点不到：" + osel + " —— " + String(e.message || e).slice(0, 80)],
                    });
                });
                await page.waitForTimeout(700);
            }
            const r0 = await readRoots(page, s.container || null);
            row.取文根 = r0.根;
            row.chars = r0.mainChars;
            row.hits = row.hits.concat(applyPatterns(r0.mainText));
            // 第二条轴：body 级、main 外的 portal 子树（实测 MobileChangesSheet 挂这里）。
            // 命中**单独计数、单独归属**，默认不并进 findings —— 并进去就等于把「新覆盖」
            // 当成「新泄露」。要让它判红用 --portals-enforce。
            row.有main = r0.有main;
            row.portals = r0.portals.map((x) => ({
                身份: x.身份,
                chars: x.chars,
                hits: applyPatterns(x.text),
            }));
            row.portalChars = r0.portals.reduce((a, x) => a + x.chars, 0);
            row.portalHits = row.portals.reduce(
                (a, x) => a + x.hits.reduce((b, h) => b + h.count, 0),
                0,
            );
            row.壳内非main = r0.壳内非main;
        } catch (e) {
            row.status = "error";
            row.error = String(e.message || e).slice(0, 200);
        }
        results.push(row);
    }
    await browser.close();

    let findings = 0;
    let portalFindings = 0;
    for (const r of results) {
        const n = r.hits.reduce((a, h) => a + h.count, 0);
        findings += n;
        portalFindings += r.portalHits || 0;
        const flag =
            r.status === "error"
                ? "ERR "
                : r.status === "mock-covered"
                  ? "MOCK"
                  : n > 0
                    ? "HIT "
                    : "  ok";
        // mock-covered 不许打印「0 字符」—— 那读起来像「扫过且干净」，而门根本没扫它。
        if (r.portalHits) {
            for (const x of r.portals)
                for (const h of x.hits)
                    console.log(
                        "        [portal] " +
                            x.身份 +
                            " [" +
                            h.shape +
                            "] x" +
                            h.count +
                            " -> " +
                            h.samples.join(" | "),
                    );
        }
        const detail =
            r.status === "mock-covered"
                ? "门未扫（真栈凑不出该形态），由 " + (r.coveredBy || "未登记 spec") + " 覆盖"
                : "期望修复前 " +
                  (r.expectedBefore ?? "?") +
                  "，" +
                  (r.chars ?? 0) +
                  " 字符" +
                  (r.取文根 && r.取文根 !== "main" ? "（取文根=" + r.取文根 + "，非 main）" : "");
        console.log("  " + flag + " " + r.id.padEnd(30) + " 命中 " + n + "  (" + detail + ")");
        for (const h of r.hits)
            console.log("        [" + h.shape + "] x" + h.count + " -> " + h.samples.join(" | "));
    }
    const errors = results.filter((r) => r.status === "error").length;
    if (portalFindings)
        console.log(
            "[copy-leak] portal 轴命中 " +
                portalFindings +
                " 条：**未计入 findings**（新覆盖不等于新泄露，先按子树身份分类；要判红加 --portals-enforce）",
        );
    if (args.portalsEnforce) findings += portalFindings;
    const d = classify({
        stackReachable: true,
        matrixReadable: true,
        findings,
        enforce: args.enforce,
        requireStack: args.requireStack,
    });

    console.log("");
    console.log(
        "[copy-leak] 面 " +
            results.length +
            " 个（error " +
            errors +
            "） ｜ 9 形态命中合计 " +
            findings +
            " ｜ " +
            d.reason +
            " ｜ exit " +
            d.exit,
    );
    console.log("[copy-leak] 盲区（结构上不覆盖，勿据此认为全覆盖）：");
    for (const b of BLIND_SPOTS) console.log("        · " + b);
    if (args.json) {
        await writeFile(
            args.json,
            JSON.stringify(
                {
                    skipped: false,
                    takenAt: new Date().toISOString(),
                    url: args.url,
                    api: args.api,
                    language: args.language,
                    matrix: args.matrix,
                    surfaces: results,
                    findings,
                    exit: d.exit,
                    reason: d.reason,
                    blindSpots: BLIND_SPOTS,
                },
                null,
                2,
            ),
            "utf8",
        );
        console.log("[copy-leak] 报告已写入 " + args.json);
    }
    process.exit(d.exit);
}
