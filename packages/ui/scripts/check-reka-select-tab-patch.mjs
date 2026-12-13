#!/usr/bin/env node
/**
 * check-reka-select-tab-patch.mjs — reka-ui Select「Tab 关层并前移焦点」patch 的退役判据门
 * （上游 PR unovue/reka-ui#3168 合入 v3 但未发版）。
 *
 * 为什么要有这门（判据级理由，不是「多个检查」）：
 *   `patches/reka-ui@2.11.0.patch` 是打在**已构建产物**上的 92 行补丁（dist/Select/
 *   SelectContentImpl.js|.cjs 各 2 hunk），上游 2.11.0 里 `if (event.key === "Tab")
 *   event.preventDefault();` 把 Tab 无条件吞掉 ⇒ 键盘用户离不开弹层。上游已在
 *   PR #3168 改成「Tab 关层 + 非 Shift 前移焦点」，但 **没有任何已发布版本包含它**
 *   （2.11.0 发布于 2026-10-05，alpha 3.0.0-alpha.0 发布于 2026-11-05 08:35，
 *   PR 合并于 2026-11-06 12:44 ⇒ 时序上必然早于合并）。所以 patch 现在**必须留着**。
 *
 *   退役是「上游发布了等价行为」才发生的动作，不是「patch 看着多余」。本门把这条
 *   判据机器化，避免靠人记「等发版再看看」——那是纯文档维护，用户明确否决过。
 *
 * 本门只读回答三件事：
 *   ① 安装树里 reka-ui 的实际版本 + patch_hash（lock 与 workspace 声明各取一处）
 *   ② dist 里 Tab 分支是「无条件吞掉」还是「关层并前移」
 *      —— 必须同时识别 v2 落点（dist/Select/SelectContentImpl）与 v3 落点
 *      （dist/Select/useSelect，上游把处理搬了文件），靠平衡括号解析 if 体，不靠行号
 *   ③ 结论 PATCH_REQUIRED / PATCH_OBSOLETE（后者附版本号）
 *
 * 缓存红线（E1/E3 教训，写进行为而不是文档提醒）：
 *   `.vite/deps/reka-ui.js`（1.55 MB 预打包副本）是**第二个代码来源**，可与 dist 各自
 *   独立过期：缓存旧而 dist 新 ⇒ 行为验证假红（E3）；两者都旧 ⇒ 假绿（E1）。因此本门
 *   在 dist=FIXED 时**要求**预打包副本同样含修复标记，否则**拒绝给结论**（exit 2，
 *   verdict=INCONCLUSIVE_CACHE_STALE），并提示 `--purge-cache`。不静默删缓存：删它会让
 *   正在跑的 dev server 重新优化依赖，这是有副作用的行为，必须由调用者显式触发。
 *
 * 为什么不进 `pnpm run lint` 链（诚实说明，不假装已接线）：
 *   它读的是 `node_modules/` 与上游 registry 的事实，不是本仓源码。
 *   · 干净检出/CI 没有 node_modules ⇒ 只能 NOT_EVALUATED，接进 lint 只会造假绿噪声；
 *   · 它的红表示「上游发版了该退役了」，不是本仓缺陷，不该阻断无关改动；
 *   · 正确触发点是依赖升级卡与定期巡检（`--registry`），不是每次 lint。
 *   因此本门作为独立可执行件交付，由升级卡/巡检调用；接入点写进 docs 的退役清单。
 *
 * 用法：
 *   node scripts/check-reka-select-tab-patch.mjs                  # 本地结论文（只读）
 *   node scripts/check-reka-select-tab-patch.mjs --json           # 机读输出
 *   node scripts/check-reka-select-tab-patch.mjs --purge-cache    # 先删 .vite 预打包副本再判定
 *   node scripts/check-reka-select-tab-patch.mjs --expect required # 断言「patch 仍必需」
 *   node scripts/check-reka-select-tab-patch.mjs --registry       # 查已发布版本是否含修复
 *   node scripts/check-reka-select-tab-patch.mjs --upstream       # 拉同版本上游 tarball 做退役对照
 *   node scripts/check-reka-select-tab-patch.mjs --registry --tmp-dir <scratch-dir>/probe
 *   node scripts/check-reka-select-tab-patch.mjs --selftest       # 内存夹具，不碰 node_modules
 *
 * 退出码：0 = 结论已定（且满足 --expect）；1 = 结论与 --expect 相反；2 = 用法/环境/结论不可定。
 */
import { existsSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import path from "node:path";
import process from "node:process";
import { fileURLToPath } from "node:url";
import {
    EXIT,
    DEFAULT_UI_ROOT,
    VERDICT,
    scanTabBranches,
    classifyDist,
    distState,
    cacheState,
    readInstalledVersion,
    readPatchWiring,
    decide,
    fetchJson,
    extractTarball,
    probeRegistry,
} from "./lib/reka-select-tab-patch/core.mjs";

export {
    DEFAULT_UI_ROOT,
    EXIT,
    FIX_MARKERS,
    HERE,
    KEY_TAB,
    TAB_LANDING_FILES,
    VERDICT,
    cacheState,
    classifyDist,
    classifyTabBranch,
    decide,
    distState,
    extractTarball,
    fetchJson,
    findIfCondition,
    ifBody,
    lineOf,
    probeRegistry,
    readInstalledVersion,
    readPatchWiring,
    scanTabBranches,
} from "./lib/reka-select-tab-patch/core.mjs";

export function selftest() {
    const v2Swallow = `
function handleKeyDown(event) {
    const isModifierKey = event.ctrlKey || event.altKey || event.metaKey;
    if (event.key === "Tab") event.preventDefault();
    if (event.code === "Space") { return; }
}`;
    const v2Patched = `
function handleKeyDown(event) {
    const isModifierKey = event.ctrlKey || event.altKey || event.metaKey;
    if (event.key === "Tab" && !isModifierKey) {
        event.preventDefault();
        if (!event.shiftKey) tabFocusOut();
        onOpenChange(false);
        return;
    }
}`;
    const v3AlphaSwallow = `
function onKeydown(event) {
    const isModifierKey = event.ctrlKey || event.altKey || event.metaKey;
    if (event.key === "Tab") event.preventDefault();
}`;
    const v3UpstreamFixed = `
function onKeydown(event) {
    const isModifierKey = event.ctrlKey || event.altKey || event.metaKey;
    if (event.key === "Tab" && !isModifierKey) {
        event.preventDefault();
        if (context.onOpenChange(false, "focus-outside", event)) focusOut(event.shiftKey);
        return;
    }
}`;
    const focusScopeModal = `
function onKeyDown(event) {
    if (event.key === "Tab" && rootContext.modal.value) event.preventDefault();
}`;

    const cases = [
        {
            id: "v2 未打补丁 ⇒ SWALLOW",
            got: () =>
                distState(classifyDistFromTexts({ "Select/SelectContentImpl.js": v2Swallow })),
            want: "SWALLOW",
        },
        {
            id: "v2 我们的 patch ⇒ FIXED",
            got: () =>
                distState(classifyDistFromTexts({ "Select/SelectContentImpl.js": v2Patched })),
            want: "FIXED",
        },
        {
            id: "v3 alpha 落点搬迁后仍吞 ⇒ SWALLOW",
            got: () => distState(classifyDistFromTexts({ "Select/useSelect.js": v3AlphaSwallow })),
            want: "SWALLOW",
        },
        {
            id: "v3 上游 #3168 ⇒ FIXED",
            got: () => distState(classifyDistFromTexts({ "Select/useSelect.js": v3UpstreamFixed })),
            want: "FIXED",
        },
        {
            id: "FocusScope modal Tab 不算 Select 分支",
            got: () =>
                distState(
                    classifyDistFromTexts({ "Select/SelectContentImpl.js": focusScopeModal }),
                ),
            want: "NO_TAB_HANDLER",
        },
        {
            id: "落点全部消失 ⇒ 不可判定",
            got: () =>
                decide({
                    dist: classifyDistFromTexts({}),
                    cache: { state: "missing", markers: [] },
                    version: "9.9.9",
                }).verdict,
            want: VERDICT.INCONCLUSIVE_STATE,
        },
        {
            id: "dist 已修但缓存旧的 ⇒ 拒绝结论（不假绿）",
            got: () =>
                decide({
                    dist: classifyDistFromTexts({ "Select/SelectContentImpl.js": v2Patched }),
                    cache: { state: "swallow", markers: [] },
                    version: "2.11.0",
                }).verdict,
            want: VERDICT.INCONCLUSIVE_CACHE,
        },
        {
            id: "离线看到「已修」不许判退役，只能判「patch 生效中」",
            got: () =>
                decide({
                    dist: classifyDistFromTexts({ "Select/SelectContentImpl.js": v2Patched }),
                    cache: { state: "fixed", markers: ["tabFocusedOut"] },
                    version: "2.11.0",
                    wiring: { declared: "2.11.0" },
                }).verdict,
            want: VERDICT.EFFECT_INSTALLED,
        },
        {
            id: "上游 tarball 仍吞 + 本地已修 ⇒ REQUIRED（patch 在干活）",
            got: () =>
                decide({
                    dist: classifyDistFromTexts({ "Select/SelectContentImpl.js": v2Patched }),
                    cache: { state: "fixed", markers: ["tabFocusedOut"] },
                    version: "2.11.0",
                    wiring: { declared: "2.11.0" },
                    upstream: { state: "SWALLOW" },
                }).verdict,
            want: VERDICT.REQUIRED,
        },
        {
            id: "上游 tarball 已自带修复 ⇒ OBSOLETE",
            got: () =>
                decide({
                    dist: classifyDistFromTexts({ "Select/SelectContentImpl.js": v2Patched }),
                    cache: { state: "fixed", markers: ["tabFocusedOut"] },
                    version: "2.11.0",
                    wiring: { declared: "2.11.0" },
                    upstream: { state: "FIXED" },
                }).verdict,
            want: VERDICT.OBSOLETE,
        },
        {
            id: "声明了 patch 但 dist 仍吞 ⇒ 判定为没打上，不是「不需要」",
            got: () =>
                decide({
                    dist: classifyDistFromTexts({ "Select/SelectContentImpl.js": v2Swallow }),
                    cache: { state: "swallow", markers: [] },
                    version: "2.11.0",
                    wiring: { declared: "2.11.0" },
                    upstream: { state: "SWALLOW" },
                }).verdict,
            want: VERDICT.NOT_APPLIED,
        },
        {
            id: "dist 吞 + 缓存也吞 ⇒ REQUIRED",
            got: () =>
                decide({
                    dist: classifyDistFromTexts({ "Select/SelectContentImpl.js": v2Swallow }),
                    cache: { state: "swallow", markers: [] },
                    version: "2.11.0",
                }).verdict,
            want: VERDICT.REQUIRED,
        },
        {
            id: "修饰键 Tab 不算吞掉（条件带 modal 才排除）",
            got: () =>
                scanTabBranches(
                    'if (event.key === "Tab" && event.shiftKey) { doSomething(); return; }',
                )[0]?.kind ?? "none",
            want: "OTHER",
        },
    ];

    const failed = [];
    for (const c of cases) {
        let got;
        try {
            got = c.got();
        } catch (e) {
            got = `throw: ${e.message}`;
        }
        const ok = got === c.want;
        if (!ok) failed.push(c.id);
        process.stdout.write(
            `[reka-tab-patch] selftest ${ok ? "PASS" : "FAIL"} ${c.id} ⇒ ${got}\n`,
        );
    }
    process.stdout.write(
        `[reka-tab-patch] selftest ${cases.length - failed.length}/${cases.length}\n`,
    );
    return failed.length === 0;
}

/** 夹具版 classifyDist（不碰磁盘）。 */
export function classifyDistFromTexts(texts) {
    const files = [];
    const handlers = [];
    for (const [rel, text] of Object.entries(texts)) {
        const found = scanTabBranches(text);
        files.push({ file: rel, bytes: text.length, handlers: found.length });
        for (const f of found) handlers.push({ file: rel, ...f });
    }
    const fixed = handlers.filter((h) => h.kind === "ADVANCE").length;
    const swallow = handlers.filter((h) => h.kind === "SWALLOW").length;
    return { files, handlers, fixed, swallow };
}

function parseArgv(argv) {
    const opts = {
        json: argv.includes("--json"),
        selftest: argv.includes("--selftest"),
        registry: argv.includes("--registry"),
        upstream: argv.includes("--upstream"),
        purgeCache: argv.includes("--purge-cache"),
        prerelease: argv.includes("--include-prerelease"),
        expect: null,
        root: DEFAULT_UI_ROOT,
        tmpDir: path.resolve("H:/zeotmp/task1040/registry-probe"),
    };
    const idx = (f) => argv.indexOf(f);
    if (idx("--expect") !== -1) opts.expect = argv[idx("--expect") + 1] ?? "";
    if (idx("--root") !== -1) opts.root = path.resolve(argv[idx("--root") + 1] ?? "");
    if (idx("--tmp-dir") !== -1) opts.tmpDir = path.resolve(argv[idx("--tmp-dir") + 1] ?? "");
    return opts;
}

async function main() {
    const opts = parseArgv(process.argv.slice(2));
    if (opts.selftest) return selftest() ? EXIT.OK : EXIT.CONTRADICT;

    const uiRoot = opts.root;
    const pkgRoot = path.join(uiRoot, "node_modules", "reka-ui");
    const distDir = path.join(pkgRoot, "dist");
    const cacheFile = path.join(uiRoot, "node_modules", ".vite", "deps", "reka-ui.js");

    if (opts.registry) {
        try {
            const probe = await probeRegistry({ tmpDir: opts.tmpDir, prerelease: opts.prerelease });
            const verdict = probe.stableFixed
                ? `${VERDICT.OBSOLETE} ${probe.stableFixed}`
                : VERDICT.REQUIRED;
            for (const r of probe.rows) {
                process.stdout.write(
                    `${r.version}\t${r.prerelease ? "prerelease" : "published"}\t${r.published ?? "-"}\t${r.state}\t${r.handlers.join("|") || "-"}\n`,
                );
            }
            process.stdout.write(`registry-verdict: ${verdict}\n`);
            process.stdout.write(`tmp: ${probe.cleaned ? "已清理" : "未清理"}\n`);
            if (opts.json) {
                process.stdout.write(
                    `${JSON.stringify({ mode: "registry", verdict, rows: probe.rows })}\n`,
                );
            }
            return EXIT.OK;
        } catch (e) {
            process.stderr.write(`[reka-tab-patch] registry probe 失败：${e.message}\n`);
            return EXIT.BAD_INPUT;
        }
    }

    if (!existsSync(pkgRoot)) {
        process.stderr.write(`[reka-tab-patch] 找不到 ${pkgRoot}（未安装依赖？）\n`);
        return EXIT.BAD_INPUT;
    }
    if (opts.purgeCache) {
        const mapFile = `${cacheFile}.map`;
        let removed = 0;
        for (const f of [cacheFile, mapFile]) {
            if (existsSync(f)) {
                rmSync(f, { force: true });
                removed++;
                process.stdout.write(`[reka-tab-patch] 已删缓存副本 ${path.relative(uiRoot, f)}\n`);
            }
        }
        if (removed === 0) process.stdout.write("[reka-tab-patch] 缓存副本本就不存在\n");
    }

    const version = readInstalledVersion(pkgRoot);
    const wiring = readPatchWiring(uiRoot);
    const dist = classifyDist(distDir);
    const cache = cacheState(cacheFile);

    let upstream = null;
    if (opts.upstream && version) {
        try {
            const meta = await fetchJson("https://registry.npmjs.org/reka-ui");
            const dist_url = meta.versions?.[version]?.dist?.tarball;
            if (!dist_url) throw new Error(`registry 没有 ${version} 的 tarball`);
            const probeDir = path.join(opts.tmpDir, `upstream-${version}`);
            rmSync(probeDir, { recursive: true, force: true });
            const tgz = path.join(opts.tmpDir, `reka-ui-${version}.tgz`);
            const res = await fetch(dist_url, { signal: AbortSignal.timeout(120_000) });
            if (!res.ok) throw new Error(`tarball HTTP ${res.status}`);
            mkdirSync(probeDir, { recursive: true });
            writeFileSync(tgz, Buffer.from(await res.arrayBuffer()));
            extractTarball(tgz, probeDir);
            const upstreamDist = classifyDist(path.join(probeDir, "package", "dist"));
            upstream = {
                version,
                state: distState(upstreamDist),
                handlers: upstreamDist.handlers.map((h) => `${h.file}:${h.line} ${h.kind}`),
                source: dist_url,
            };
            process.stdout.write(`upstream ${version}: ${upstream.state} (${dist_url})\n`);
        } catch (e) {
            process.stderr.write(`[reka-tab-patch] upstream 对照失败：${e.message}\n`);
            return EXIT.BAD_INPUT;
        } finally {
            rmSync(path.join(opts.tmpDir, `upstream-${version}`), { recursive: true, force: true });
            rmSync(path.join(opts.tmpDir, `reka-ui-${version}.tgz`), { force: true });
            process.stdout.write(`[reka-tab-patch] upstream 临时目录已清理\n`);
        }
    }

    const result = decide({ dist, cache, version, wiring, upstream });

    const payload = {
        mode: "local",
        uiRoot,
        installed: { version, patchHash: wiring.lockHash, lockVersion: wiring.lockVersion },
        declared: {
            version: wiring.declared,
            patchFile: wiring.patchFile,
            patchExists: wiring.patchExists,
        },
        upstream,
        dist: {
            state: distState(dist),
            files: dist.files,
            handlers: dist.handlers,
        },
        cache,
        ...result,
    };

    if (opts.json) {
        process.stdout.write(`${JSON.stringify(payload, null, 2)}\n`);
    } else {
        process.stdout.write(`installed: ${version}\n`);
        process.stdout.write(`patch_hash: ${wiring.lockHash ?? "(无)"}\n`);
        process.stdout.write(
            `declared: ${wiring.declared ?? "(无)"} -> ${wiring.patchFile ?? "(无)"}\n`,
        );
        for (const f of dist.files) {
            process.stdout.write(`dist ${f.file}: ${f.bytes} B, ${f.handlers} 个 Tab 分支\n`);
        }
        for (const h of dist.handlers) {
            process.stdout.write(`  ${h.file}:${h.line} ${h.kind}  cond=${h.cond}\n`);
        }
        process.stdout.write(
            `cache: ${cache.state}${cache.markers?.length ? ` markers=${cache.markers.join(",")}` : ""}\n`,
        );
        process.stdout.write(
            `verdict: ${result.verdict}${result.version ? ` (${result.version})` : ""} — ${result.reason}\n`,
        );
    }

    if (result.verdict === VERDICT.INCONCLUSIVE_CACHE) {
        process.stderr.write(
            "[reka-tab-patch] 预打包副本与 dist 不一致 ⇒ 先 --purge-cache 再判定（E1 假绿 / E3 假红根因）\n",
        );
        return EXIT.BAD_INPUT;
    }
    if (result.verdict === VERDICT.INCONCLUSIVE_STATE) {
        process.stderr.write("[reka-tab-patch] 落点不可识别 ⇒ 需人工核对上游是否再次搬迁文件\n");
        return EXIT.BAD_INPUT;
    }
    if (opts.expect) {
        const alias = {
            required: VERDICT.REQUIRED,
            obsolete: VERDICT.OBSOLETE,
            effect: VERDICT.EFFECT_INSTALLED,
        };
        const want = alias[opts.expect] ?? opts.expect;
        if (result.verdict !== want) {
            process.stderr.write(
                `[reka-tab-patch] 结论 ${result.verdict} 与 --expect ${opts.expect} 相反\n`,
            );
            return EXIT.CONTRADICT;
        }
    }
    return EXIT.OK;
}

const invokedDirectly =
    process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (invokedDirectly) {
    main().then(
        (code) => process.exit(code),
        (e) => {
            process.stderr.write(`[reka-tab-patch] 崩溃：${e?.stack ?? e}\n`);
            process.exit(EXIT.BAD_INPUT);
        },
    );
}

export { main };
