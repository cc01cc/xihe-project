/**
 * ui-mock-shot 的拍摄编排主流程。
 *
 * <p>由 `ui-mock-shot.mjs` 拆分而来。
 */
import fs from "node:fs";
import path from "node:path";
import process from "node:process";
import { uiRoot } from "./base.mjs";
import { CANVAS, VIEWPORT, SHOTS } from "./shots.mjs";
import {
    MOCK_APP_TOKEN,
    sha,
    DirtyTreeError,
    fail,
    gitState,
    loadDirtyProofs,
} from "./git-state.mjs";
import { parseExtraShot } from "./args.mjs";
import {
    REUSE_PROBE_TIMEOUT_MS,
    candidateBases,
    waitForServer,
    mockEnvSnapshot,
    startServer,
} from "./server.mjs";
import { viewportPlan, focusPlan } from "./focus.mjs";
import { attachNetworkTracker, shootOne, launchOptions } from "./shoot.mjs";
import { LAYOUT_DIFF_THRESHOLD, comparePngPixels, compareStability } from "./compare.mjs";

export async function runCli(opts) {
    // 交付批次 = SHOTS（`--only` 时按 id 收窄）；临时加拍镜头追加在后面，manifest 带 adHoc 标记。
    const extraShots = opts.extraShots.map(parseExtraShot);
    const shots = (
        opts.only ? SHOTS.filter((shot) => opts.only.has(shot.id)) : SHOTS.slice()
    ).concat(opts.only ? extraShots.filter((shot) => opts.only.has(shot.id)) : extraShots);
    if (shots.length === 0) throw new Error("--only 没有匹配到任何镜头");
    // 焦点声明在**起 server 之前**校验完 —— 选择器形状/互斥/次数越界在这里就该红，
    // 而不是拍完一堆图之后才发现最后一张的 focus 根本落不到位。
    for (const shot of shots) {
        try {
            focusPlan(shot);
        } catch (error) {
            fail(1, "镜头 " + shot.id + " 的焦点步骤声明有误：" + error.message);
            return;
        }
        // 视口声明同批预检（形态非法 / 对 mock 画布镜头声明 ⇒ 起 server 之前就红）。
        try {
            viewportPlan(shot);
        } catch (error) {
            fail(1, "镜头 " + shot.id + " 的视口声明有误：" + error.message);
            return;
        }
    }

    const git = gitState();
    if (git.dirtyPaths.length > 0 && !opts.allowDirty) {
        throw new DirtyTreeError(git);
    }
    if (git.gitError) {
        process.stderr.write(
            "[ui-mock-shot] 警告: 读不到 git 状态（" +
                git.gitError +
                "），manifest 里 commit=null\n",
        );
    }
    // 脏树能不能当交付批次，取决于「每一条脏改动是否被一条可复算命令证明不影响渲染」，
    // 而不是取决于树脏不脏 —— 缺少证明就到这里为止（loadDirtyProofs 会点名缺哪条）。
    const dirtyNonRendering =
        git.dirtyPaths.length > 0
            ? loadDirtyProofs(opts.dirtyProof, git.dirtyPaths, git.repoRoot)
            : [];
    if (git.dirtyPaths.length > 0) {
        process.stderr.write(
            "[ui-mock-shot] 说明: 工作树有 " +
                git.dirtyPaths.length +
                " 处未提交改动，已逐条附「不影响渲染」的证明（manifest.dirtyNonRendering，命令 + 实际输出）；" +
                "allowDirty: true\n",
        );
    }
    fs.mkdirSync(opts.out, { recursive: true });

    let server = null;
    let base = opts.url;
    let serverInfo = null;
    if (base) {
        // --url 复用模式也要探活：没人监听时必须在几秒内失败，而不是把 Playwright 的
        // 30 s 导航超时当成"截图失败"（现象会与根因脱钩 —— 那些图根本没到页面这一步）。
        const reuseCandidates = candidateBases(base);
        const ready = await waitForServer({
            bases: reuseCandidates,
            child: null,
            timeoutMs: REUSE_PROBE_TIMEOUT_MS,
            // 复用模式：TCP 都没人听就该立刻报 ——「指向空端口必须快速失败」这条判据落在这里。
            options: { failFastWhenNoListener: true },
        }).catch((error) => {
            throw new Error(
                "dev server 探活失败（--url 复用模式）：\n" +
                    error.message +
                    "\n提示：--url 是「复用已起的 dev server」，探不到说明该端口没有 server；要自起请去掉 --url。",
            );
        });
        base = ready.base;
        serverInfo = {
            mode: "reused",
            base,
            readyVia: ready.readyVia,
            attempts: ready.attempts,
            candidates: reuseCandidates,
        };
        process.stdout.write(
            "[ui-mock-shot] 复用 dev server: " + base + "（探通 via " + ready.readyVia + "）\n",
        );
    } else {
        server = await startServer();
        base = server.base;
        serverInfo = {
            mode: "spawned",
            base,
            readyVia: server.readyVia,
            candidates: server.candidates,
        };
        process.stdout.write(
            "[ui-mock-shot] 临时 dev server: " + base + "（探通 via " + server.readyVia + "）\n",
        );
    }

    const browser = await chromium.launch(launchOptions(opts));
    // 浏览器指纹：不记它，「这批图是哪台浏览器、带什么开关拍的」就不可复算（只能靠反推）。
    const browserInfo = {
        channel: opts.channel,
        version: browser.version(),
        chromiumArgs: (opts.chromiumArgs ?? []).slice(),
    };
    process.stdout.write(
        "[ui-mock-shot] 浏览器: " +
            browserInfo.channel +
            " " +
            browserInfo.version +
            "  args=" +
            (browserInfo.chromiumArgs.length > 0 ? browserInfo.chromiumArgs.join(" ") : "(默认)") +
            "\n",
    );
    const results = [];
    try {
        const context = await browser.newContext({ viewport: VIEWPORT });
        // 每个新文档开拍前先种 mock token（`addInitScript` 对后续所有导航生效，只需挂一次）。
        await context.addInitScript((token) => {
            localStorage.setItem("xihe-token", token);
        }, MOCK_APP_TOKEN);
        const page = await context.newPage();
        const consoleErrors = [];
        page.on("console", (message) => {
            if (message.type() === "error") consoleErrors.push(message.text());
        });
        const tracker = attachNetworkTracker(page);
        for (const shot of shots) {
            const result = await shootOne({ page, base, shot, outDir: opts.out, tracker });
            results.push(result);
            process.stdout.write(
                [
                    result.id,
                    "sha=" + result.sha256_16,
                    "scan=" + result.probe.singleLineElements + "/" + result.probe.textNodes,
                    "wrap=" + result.probe.wrapped,
                    "chromeIn=" + result.probe.chromeInsideCanvas,
                    // 底部图是**另一张文件**，必须报它自己的 sha：只印主图 sha 时，从 stdout 誊写
                    // 报告的人会把「04 的 sha」当成「04 与 04-bottom 的 sha」（2026-11-11 实测发生过）。
                    result.bottom
                        ? "bottom=yes(+" +
                          result.bottom.overflow.gap +
                          "px, sha=" +
                          result.bottom.sha256_16 +
                          ")"
                        : "bottom=n/a",
                ].join("  ") + "\n",
            );
        }
        // --verify-stable 第二遍（写到 .verify/，不覆盖交付图），逐镜比 sha。
        // 目的：把「跨批一致」从人工发现变门 —— 单次运行的连拍收敛只挡「还在动」，
        // 挡不住「动到另一个稳定布局」；只有同调用两遍比 sha 才拦得住跨批漂移。
        let stability = null;
        if (opts.verifyStable) {
            const verifyOut = path.join(opts.out, ".verify");
            fs.mkdirSync(verifyOut, { recursive: true });
            // 第二遍必须用**全新 context + page**：复用第一遍的页会带上残留路由/浮层/active 模块状态
            // （实测复用同页，rail 展开镜头的 expand click 被 active 的 settings 模块按钮拦截而超时）。
            // 新 context 存储隔离 ⇒ 与第一遍同样从零起，才能公平比「同一批两遍」。
            const context2 = await browser.newContext({ viewport: VIEWPORT });
            await context2.addInitScript((token) => {
                localStorage.setItem("xihe-token", token);
            }, MOCK_APP_TOKEN);
            const page2 = await context2.newPage();
            const tracker2 = attachNetworkTracker(page2);
            const results2 = [];
            for (const shot of shots) {
                results2.push(
                    await shootOne({
                        page: page2,
                        base,
                        shot,
                        outDir: verifyOut,
                        tracker: tracker2,
                    }),
                );
            }
            await context2.close();
            // sha 不等的镜头用浏览器 canvas 原生解码逐像素比，判「合成级等价 vs 布局漂移」。
            // 用 browser.newPage()（独立 context、无 token init 脚本）⇒ about:blank 不触 localStorage。
            const pixelStats = new Map();
            const differIdx = shots
                .map((_, i) => i)
                .filter((i) => results[i].sha256_16 !== results2[i].sha256_16);
            if (differIdx.length > 0) {
                const diffPage = await browser.newPage();
                await diffPage.goto("about:blank");
                for (const i of differIdx) {
                    const stats = await diffPage.evaluate(comparePngPixels, [
                        fs.readFileSync(results[i].file).toString("base64"),
                        fs.readFileSync(results2[i].file).toString("base64"),
                        LAYOUT_DIFF_THRESHOLD,
                    ]);
                    pixelStats.set(results[i].id, stats);
                }
                await diffPage.close();
            }
            stability = compareStability(results, results2, { pixelStats });
            process.stdout.write(
                "[ui-mock-shot] --verify-stable: " +
                    (stability.equal
                        ? "通过（byteEqual=" +
                          stability.byteEqualCount +
                          " compositingEquivalent=" +
                          stability.compositingEquivalentCount +
                          "）"
                        : "漂移 " + stability.mismatches.length + " 镜") +
                    "\n",
            );
            for (const s of stability.shots) {
                if (s.compositingEquivalent) {
                    process.stdout.write(
                        "  ~ " +
                            s.id +
                            " 合成级等价（" +
                            s.diffPixels +
                            "px maxΔ" +
                            s.maxDelta +
                            " LSB，非 byte）\n",
                    );
                }
            }
            for (const m of stability.mismatches) {
                process.stdout.write(
                    "  ✗ " + m.id + " first=" + m.first + " second=" + m.second + "\n",
                );
            }
        }
        // 证明文件本身也钉住：换了证明文件，sha 会变
        const dirtyProof = opts.dirtyProof
            ? {
                  path: path.relative(uiRoot, opts.dirtyProof).replace(/\\/g, "/"),
                  sha256_16: sha(fs.readFileSync(opts.dirtyProof)),
              }
            : null;
        fs.writeFileSync(
            path.join(opts.out, "manifest.json"),
            JSON.stringify(
                {
                    commit: git.commit,
                    dirtyPaths: git.dirtyPaths,
                    // 每条脏路径的「不影响渲染」证据：{ path, reason, expect, command, cwd, exit, output }
                    dirtyNonRendering,
                    dirtyProof,
                    allowDirty: opts.allowDirty,
                    base,
                    // 服务器怎么来的、探通用的是哪个候选地址：自起模式修好之后，
                    // "这图是自起拍的还是复用拍的"必须能从 manifest 里读出来。
                    server: serverInfo,
                    // mock 开关快照 —— 同一 commit 的「另一态」图只能靠这个字段区分。
                    // 未设置任何开关时是空对象（`{}`），不是 null：读的人一眼看出「查过了，没有」。
                    env: mockEnvSnapshot(),
                    // 浏览器指纹：channel / 版本 / 启动参数。换浏览器整张图就会变（实测
                    // chrome-beta → chrome 让 04 主图从 0525a43b 变成 8901dbee），必须留痕。
                    browser: browserInfo,
                    viewport: VIEWPORT,
                    canvas: CANVAS,
                    // --verify-stable 的结果（未开时为 null）——
                    // 逐镜 firstSha/secondSha/equal，读 manifest 就能判断这批图是否跨批可复现。
                    stability,
                    shots: results,
                    consoleErrors,
                },
                null,
                4,
            ),
        );
        // 门：跨批不稳定 ⇒ exit 1 并点名（manifest 已先落盘，证据不丢）。fail() 只置 exitCode，
        // 不抛异常，所以 finally 仍会关浏览器、server.stop()。
        if (stability && !stability.equal) {
            fail(
                1,
                "跨批不稳定（--verify-stable）：" +
                    stability.mismatches
                        .map((item) => item.id + " first=" + item.first + " second=" + item.second)
                        .join(", "),
            );
        }
    } finally {
        await browser.close();
        if (server) server.stop();
    }

    const wrapped = results.filter((item) => item.probe.wrapped > 0);
    const chromeInside = results.filter((item) => item.probe.chromeInsideCanvas > 0);
    if (wrapped.length > 0) {
        fail(3, "折行检查失败：" + wrapped.map((item) => item.id).join(","));
        return;
    }
    if (chromeInside.length > 0) {
        fail(3, "画布内出现 data-mock-chrome：" + chromeInside.map((item) => item.id).join(","));
        return;
    }
    process.stdout.write("[ui-mock-shot] 完成，输出目录: " + opts.out + "\n");
}
