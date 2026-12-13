/**
 * write-invalidate 的 CLI 主流程。
 *
 * <p>由 `check-write-invalidate.mjs` 拆分而来。
 */
import {
    API_METHODS,
    HTTP_METHODS,
    collectFiles,
    delegateDetails,
    httpMethodsError,
    stripComments,
    verifyCrossModuleDelegates,
    verifyEmitDelegates,
} from "./rules2.mjs";
import { CROSS_MODULE_DELEGATES, EMIT_DELEGATES, ROOT } from "./rules1.mjs";
import { compare, readBaseline, scanText, writeBaselineDoc } from "./core.mjs";
import { relative } from "node:path";
import { readFileSync } from "node:fs";

export function main(runSelftest) {
    const args = process.argv.slice(2);
    if (args.includes("--selftest")) return runSelftest();
    const methodsError = httpMethodsError(HTTP_METHODS);
    if (methodsError) {
        console.error(methodsError);
        return 2;
    }
    const json = args.includes("--json");
    const write = args.includes("--write-baseline");
    const roots = args.filter((arg) => !arg.startsWith("--"));
    const files = collectFiles(roots.length > 0 ? roots : ["src"]);
    // 空集守卫：`files=0` 与「全绿」在读数上同形 —— 根因就是
    // 「没扫到东西」被读成「没发现问题」。这条必须打在读数输出之前。
    if (files.length === 0) {
        console.error(
            "FAIL E_NOTHING_SCANNED: files=0（一个源文件都没扫到）⇒ 什么都没检查到不等于通过" +
                "（根：" +
                (roots.length > 0 ? roots.join(", ") : "src") +
                "）",
        );
        return 1;
    }
    // 先读全文：跨模块白名单要按「定义点」复核，必须能看到被定义文件本身。
    const texts = new Map();
    for (const file of files) {
        texts.set(relative(ROOT, file).replace(/\\/g, "/"), readFileSync(file, "utf8"));
    }
    // 白名单条目失效（定义被删/刷新被摘掉）⇒ 硬失败，绝不退化成「不认识这个名字就算了」。
    const crossProblems = verifyCrossModuleDelegates(texts);
    if (crossProblems.length > 0) {
        console.error("E_DELEGATE_UNVERIFIED: 跨模块委托白名单有条目验不过定义点 ⇒ 委托判据已失效");
        for (const problem of crossProblems) console.error("  - " + problem);
        return 2;
    }
    // 事件委托同理：宿主绑定/handler 刷新被删 ⇒ 硬失败，不允许静默退化成「认识 emit」。
    const emitProblems = verifyEmitDelegates(texts);
    if (emitProblems.length > 0) {
        console.error(
            "E_EMIT_DELEGATE_UNVERIFIED: 事件委托白名单有条目验不过宿主链路 ⇒ emit 后无人刷新",
        );
        for (const problem of emitProblems) console.error("  - " + problem);
        return 2;
    }
    const crossNames = new Set(CROSS_MODULE_DELEGATES.map((entry) => entry.name));
    globalThis.DELEGATE_USES = [];
    const findings = [];
    for (const [display, raw] of texts) {
        const details = delegateDetails(stripComments(raw));
        const names = new Set([...details.qualified.keys(), ...crossNames]);
        const emitForFile = EMIT_DELEGATES.filter((entry) => entry.file === display);
        findings.push(
            ...scanText(display, raw, {
                delegateNames: names,
                projectionDelegates: details.projection,
                emitDelegates: emitForFile,
            }),
        );
    }
    if (write) {
        const written = writeBaselineDoc(findings);
        if (written.error) {
            console.error(`FAIL refusing to rewrite baseline: ${written.error}`);
            return written.exitCode;
        }
        console.log(`baseline written: ${written.count} entries (${findings.length} findings)`);
        return 0;
    }
    const baseline = readBaseline();
    const result = compare(findings, baseline);
    // 第二种失明形态：基线条目一条都没命中 ⇒ 全部 STALE。
    // 这与「扫描集为空」是同一件事的另一种读数（扫描面偏了同样会全 STALE），
    // 所以同样报红，而不是只打 STALE 就 exit 0。
    const baselineTotal = Object.keys(baseline).length;
    const allStale = baselineTotal > 0 && result.stale.length === baselineTotal;
    // 顶层（取不到函数归属）写调用必须是**可计数信号**，不再靠全文宽松静默放行。
    const topLevelN = findings.filter((finding) => finding.function === "top-level").length;
    // 委托放行必须可数、可回溯：`delegates=` 放行了几处、`registered=`/`verified=` 白名单规模。
    const delegateUses = globalThis.DELEGATE_USES;
    if (json)
        console.log(
            JSON.stringify(
                {
                    methods: HTTP_METHODS.size,
                    apiShards: API_METHODS.files,
                    files: files.length,
                    topLevelN,
                    delegates: delegateUses.length,
                    delegateRegistered: CROSS_MODULE_DELEGATES.length,
                    delegateVerified: crossNames.size,
                    emitDelegateRegistered: EMIT_DELEGATES.length,
                    delegateUses,
                    findings,
                    ...result,
                },
                null,
                2,
            ),
        );
    else {
        console.log(
            `write-invalidate: ${findings.length} findings / ${Object.keys(baseline).length} baseline entries` +
                ` (methods=${HTTP_METHODS.size}, apiShards=${API_METHODS.files}, files=${files.length},` +
                ` top_level_n=${topLevelN}, delegates=${delegateUses.length},` +
                ` registered=${CROSS_MODULE_DELEGATES.length}, verified=${crossNames.size},` +
                ` emitRegistered=${EMIT_DELEGATES.length})`,
        );
        for (const use of delegateUses) {
            console.log(
                `DELEGATED ${use.file}:${use.line} ${use.function}|${use.call} via=${use.via.join(",")}`,
            );
        }
        for (const item of result.over) {
            console.log(`FAIL ${item.key} (+${item.count - item.allowed})`);
        }
        if (result.stale.length > 0) {
            console.error(
                `FAIL E_BASELINE_STALE: ${result.stale.length} 条基线条目在当前树上已不存在 — ` +
                    "基线条目必须仍成立；消失即「这条短路已修好」，留着的后果是门对该调用点不再报警" +
                    "（收缩基线后重跑）",
            );
            for (const item of result.stale) console.error(`  E_BASELINE_STALE ${item}`);
        }
    }
    if (allStale) {
        console.error(
            "FAIL E_BASELINE_ALL_STALE: " +
                result.stale.length +
                "/" +
                baselineTotal +
                " 条基线全部 STALE ⇒ 一条都没命中，扫描面或调用点归属已失效" +
                "（这不是「都修好了」，是这个门没在看该看的东西）",
        );
        return 1;
    }
    if (result.over.length > 0 || result.stale.length > 0) return 1;
    return 0;
}
