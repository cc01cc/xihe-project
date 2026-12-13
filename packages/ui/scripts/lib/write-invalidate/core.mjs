/**
 * write-invalidate 的扫描/分组/基线与写回。
 *
 * <p>由 `check-write-invalidate.mjs` 拆分而来。
 */
import {
    ABSORBS_RESULT,
    BASELINE,
    REFRESH,
    REFRESH_IMMUTABLE_MERGE,
    REFRESH_IMMUTABLE_NESTED,
    REFRESH_REPLACE,
    SERVER_READ,
    WRITE_CALL,
    WRITE_VERB,
} from "./rules1.mjs";
import {
    HTTP_METHODS,
    delegateDetails,
    escapeName,
    functionSpans,
    stripComments,
} from "./rules2.mjs";
import { diff, extractExtras, loadBaseline, writeBaseline } from "../ratchet/index.mts";

export function scanText(displayPath, rawText, options = {}) {
    const text = stripComments(rawText);
    const spans = functionSpans(text);
    const findings = [];
    const details = delegateDetails(text);
    const delegates = options.delegateNames ?? new Set(details.qualified.keys());
    const projectionDelegates = options.projectionDelegates ?? details.projection;
    for (const match of text.matchAll(WRITE_CALL)) {
        const index = match.index;
        const method = match[1];
        if (method && !options.allowAnyName) {
            if (!WRITE_VERB.test(method) || !HTTP_METHODS.has(method)) continue;
        }
        // 取完整方法名（不含参数）作为 key。
        const call = method ? "api." + method : "apiPost";
        const owner =
            spans
                .filter((span) => span.start <= index && index <= span.end)
                .sort((a, b) => b.start - a.start)[0] ?? null;
        const line = text.slice(0, index).split("\n").length;
        if (!owner) {
            // 顶层作用域**无法证明**「同一函数内有读面刷新」。旧实现把判据悄悄换成
            // 「本行之后全文」，于是文件任意角落的一个 `load*` 就能替所有裸调用背书
            // （实测：31/85 写调用走这条路，全部因文件后面某处有刷新而通过）。
            // 现在记一条 `top-level` finding，让它进基线/点名，而不是静默放行。
            findings.push({ file: displayPath, function: "top-level", call, line });
            continue;
        }
        // 同一函数内出现刷新记号即放行；`REFRESH_REPLACE` 单独判一次，因为它是
        // 「集合整体替换」而不是裸词（`REFRESH` 的 `load*` 词表会误命中 `loaded`）。
        const after = text.slice(index, owner.end);
        if (
            REFRESH.test(after) ||
            REFRESH_REPLACE.test(after) ||
            REFRESH_IMMUTABLE_MERGE.test(after) ||
            REFRESH_IMMUTABLE_NESTED.test(after) ||
            (SERVER_READ.test(after) && ABSORBS_RESULT.test(after))
        ) {
            continue;
        }
        // 委托刷新：同一函数内调用了「有定义点证据」的 helper ⇒ 视同已做读面失效。
        // 判据在定义体上，不在这行上；所以删掉 helper 内部刷新后这里会自动失效。
        const segment = text.slice(index, owner.end);
        const used = [...delegates].filter((name) => {
            const re = new RegExp(String.raw`\b` + escapeName(name) + String.raw`\s*\(`);
            return re.test(segment);
        });
        if (used.length > 0) {
            globalThis.DELEGATE_USES.push({
                file: displayPath,
                line,
                call,
                function: owner.name,
                via: used,
            });
            continue;
        }
        // (b-3) 逐字段投影：helper 体 ≥2 个同名字段投影，且实参就是本次写调用的返回值变量。
        const projected = [...projectionDelegates.keys()].filter(
            (name) =>
                !delegates.has(name) && projectionDelegateUsed({ text, segment, index, name }),
        );
        if (projected.length > 0) {
            globalThis.DELEGATE_USES.push({
                file: displayPath,
                line,
                call,
                function: owner.name,
                via: projected,
            });
            continue;
        }
        // 事件委托：组件不自己刷新，而是 emit 给宿主；宿主绑定 handler 同步刷新读面。
        // 只在「同文件 + 同函数 + 当前写调用之后确实 emit」三个条件同时成立时放行，
        // 且白名单条目已在 main() 里逐条通过 verifyEmitDelegates 复核。
        const emitUsed = (options.emitDelegates ?? []).filter((entry) => {
            if (entry.file !== displayPath || entry.functionName !== owner.name) return false;
            const re = new RegExp(
                String.raw`emit\s*\(\s*"` + escapeName(entry.event) + String.raw`"`,
            );
            return re.test(segment);
        });
        if (emitUsed.length > 0) {
            globalThis.DELEGATE_USES.push({
                file: displayPath,
                line,
                call,
                function: owner.name,
                via: emitUsed.map((entry) => `emit:${entry.event}`),
            });
            continue;
        }
        findings.push({ file: displayPath, function: owner.name, call, line });
    }
    return findings;
}

// 每次 main()/runProbe() 全量扫描前重置；单文件 selftest 也会用到，故用惰性初始化。
globalThis.DELEGATE_USES ??= [];

/** 委托名要进正则，先转义（`$` 在标识符里合法）。 */
/**
 * 判据 (b-3) 的调用点部分：helper 的实参必须由**本次**写调用的返回值变量传入。
 * 只认 `const|let|var <var> = await ` 这一种直接前缀（多行实参也成立），且 helper 的
 * 实参列表里出现同一个 `<var>`。这样「随便拿一个局部对象逐字段投影」不会被当成刷新。
 */
export function projectionDelegateUsed({ text, segment, index, name }) {
    const prefix = text.slice(0, index).split("\n").pop() ?? "";
    const binding = /^\s*(?:const|let|var)\s+([A-Za-z0-9_$]+)\s*=\s*await\s*$/.exec(prefix);
    if (!binding) return false;
    const variable = binding[1];
    const call = new RegExp(String.raw`\b` + escapeName(name) + String.raw`\s*\(([^()]*)\)`).exec(
        segment,
    );
    if (!call) return false;
    return new RegExp(String.raw`\b` + escapeName(variable) + String.raw`\b`).test(call[1]);
}

export function keyOf(finding) {
    return `${finding.file}|${finding.function}|${finding.call}`;
}

export function group(findings) {
    const entries = {};
    for (const finding of findings) {
        const key = keyOf(finding);
        entries[key] = (entries[key] ?? 0) + 1;
    }
    return entries;
}

/**
 * Baseline I/O is the ratchet engine; the judgement below is not.
 *
 * `readBaseline` keeps the shipped tolerance: a missing or unreadable file is an
 * empty baseline, which makes every finding read as new (red), never as green.
 */
export function readBaseline() {
    const loaded = loadBaseline({
        file: BASELINE,
        allowMissing: true,
        project: (doc) => (doc && typeof doc.entries === "object" ? doc.entries : {}),
    });
    return loaded.ok ? loaded.entries : {};
}

// Findings are counted per (file, function, call); the engine compares that map
// against the stored one and returns `growth` in scan order so the printed
// FAIL lines stay in the order they have always been printed.
export function compare(findings, baseline) {
    const current = group(findings);
    const d = diff(baseline, current);
    return {
        current,
        over: d.growth.map((item) => ({
            key: item.key,
            count: item.count,
            allowed: item.baseline,
        })),
        stale: d.removed.map((item) => item.key),
    };
}

export function writeBaselineDoc(findings) {
    const loaded = loadBaseline({
        file: BASELINE,
        allowMissing: true,
        project: (doc) => doc,
    });
    const written = writeBaseline({
        file: BASELINE,
        entries: group(findings),
        plan: { all: true, prune: true, requireEntries: false, reason: "gate rewrite" },
        // Curated prose in the baseline note must survive a rewrite verbatim.
        extras: extractExtras(loaded.ok ? loaded.doc : null),
    });
    if (!written.wrote) return { error: written.reason, exitCode: written.exitCode };
    return { count: Object.keys(written.entries).length };
}
