/**
 * write-invalidate 的委托核验、文件收集与扫描主逻辑。
 *
 * <p>由 `check-write-invalidate.mjs` 拆分而来。
 */
import {
    CROSS_MODULE_DELEGATES,
    EMIT_DELEGATES,
    EXT,
    MIN_FIELD_PROJECTIONS,
    REFRESH_CALL,
    ROOT,
    SKIP,
    delegateQualifies,
    fieldProjectionCount,
} from "./rules1.mjs";
import { join, relative, resolve } from "node:path";
import { readFileSync, readdirSync, statSync } from "node:fs";

export function delegateDetails(text) {
    const qualified = new Map();
    const projection = new Map();
    for (const span of functionSpans(text)) {
        const body = text.slice(span.start, span.end + 1);
        if (!qualified.has(span.name) && delegateQualifies(body)) qualified.set(span.name, body);
        const count = fieldProjectionCount(body);
        if (count >= MIN_FIELD_PROJECTIONS && count > (projection.get(span.name) ?? 0)) {
            projection.set(span.name, count);
        }
    }
    return { qualified, projection };
}

/** 跨模块白名单的定义点是否仍然成立（定义存在 + 定义体合格 + 刷新行仍在其内）。 */
export function verifyCrossModuleDelegates(dirFiles) {
    const problems = [];
    for (const entry of CROSS_MODULE_DELEGATES) {
        // 定义点证据与「本次扫了哪些根」无关：按子路径扫描时定义文件可能不在扫描集内，
        // 此时直接按 ROOT 读定义文件，否则 `node … <子目录>` 会误报 E_DELEGATE_UNVERIFIED。
        let raw = dirFiles.get(entry.file);
        if (raw === undefined) {
            try {
                raw = readFileSync(join(ROOT, entry.file), "utf8");
            } catch {
                raw = undefined;
            }
        }
        if (raw === undefined) {
            problems.push(`${entry.name}: 定义文件缺失 ${entry.file}`);
            continue;
        }
        const text = stripComments(raw);
        const span = functionSpans(text).find((s) => s.name === entry.name);
        if (!span) {
            problems.push(`${entry.name}: ${entry.file} 内找不到同名函数定义 ⇒ 白名单条目已失效`);
            continue;
        }
        const body = text.slice(span.start, span.end + 1);
        if (!delegateQualifies(body)) {
            problems.push(
                `${entry.name}: ${entry.file} 的定义体不再满足委托判据 ⇒ 内部刷新已被删掉`,
            );
            continue;
        }
        // 定义点行号必须对得上：卡面要求「定义点 file:line + 内部刷新行号」是硬证据，
        // 不能让行号随便漂（漂了就说明文件被动过、白名单需要重审）。
        const defLine = text.slice(0, span.start).split("\n").length;
        if (entry.line && Math.abs(defLine - entry.line) > 2) {
            problems.push(
                `${entry.name}: 定义点行号漂移（登记 ${entry.file}:${entry.line}，实测 :${defLine}）`,
            );
        }
        const proof = /^(.+):(\d+)\s+(.+)$/.exec(entry.refreshAt ?? "");
        if (proof) {
            const at = raw.split("\n")[Number(proof[2]) - 1] ?? "";
            if (!at.includes(proof[3].trim())) {
                problems.push(`${entry.name}: 登记的内部刷新点 ${entry.refreshAt} 在该行已不存在`);
            }
        }
    }
    return problems;
}

/**
 * 事件委托白名单是否仍然成立。四处证据一个都不能少，否则这条「emit 后由宿主刷新」
 * 就会退化成无人复核的口号：
 *   ① 发事件组件里存在 `function <functionName>`，且其体内确实出现 `emit("<event>")`；
 *   ② 宿组件模板里存在 `@<event>="<refreshCall>"`（允许 `@event="handler"` 或
 *      `@event="handler(...)"` 两种写法，后者取 handler 名再验定义体）；
 *   ③ 宿组件里存在 `<refreshCall>` 的函数定义，且体内命中 `REFRESH_CALL`；
 *   ④ 若登记了 `refreshAt`（`file:line 片段`），该行必须仍包含那段代码。
 * 任一不过 ⇒ 报问题，main() 以 `E_EMIT_DELEGATE_UNVERIFIED` 退出 2。
 */
export function verifyEmitDelegates(dirFiles) {
    const problems = [];
    const read = (file) => {
        let raw = dirFiles.get(file);
        if (raw === undefined) {
            try {
                raw = readFileSync(join(ROOT, file), "utf8");
            } catch {
                raw = undefined;
            }
        }
        return raw;
    };
    for (const entry of EMIT_DELEGATES) {
        const tag = `${entry.file}|${entry.functionName}|@${entry.event}`;
        const emitterRaw = read(entry.file);
        if (emitterRaw === undefined) {
            problems.push(`${tag}: 发事件文件缺失 ${entry.file}`);
            continue;
        }
        const emitter = stripComments(emitterRaw);
        const spans = functionSpans(emitter).filter((span) => span.name === entry.functionName);
        if (spans.length === 0) {
            problems.push(`${tag}: ${entry.file} 内找不到函数 ${entry.functionName}`);
            continue;
        }
        const emitRe = new RegExp(
            String.raw`emit\s*\(\s*"` + escapeName(entry.event) + String.raw`"`,
        );
        const emitting = spans.some((span) => emitRe.test(emitter.slice(span.start, span.end + 1)));
        if (!emitting) {
            problems.push(`${tag}: 函数 ${entry.functionName} 体内已不再 emit("${entry.event}")`);
            continue;
        }
        const consumerRaw = read(entry.consumerFile);
        if (consumerRaw === undefined) {
            problems.push(`${tag}: 宿主文件缺失 ${entry.consumerFile}`);
            continue;
        }
        // 模板里的 `@event="..."` 必须能在**原文**里找到（stripComments 会抹掉 HTML 注释，
        // 但模板不是 JS 注释，直接读原文更贴近真实绑定）。
        const bindingRe = new RegExp(
            String.raw`@` + escapeName(entry.event) + String.raw`\s*=\s*"([^"]+)"`,
        );
        const binding = bindingRe.exec(consumerRaw);
        if (!binding) {
            problems.push(
                `${tag}: 宿主 ${entry.consumerFile} 未绑定 @${entry.event} ⇒ emit 后无人刷新`,
            );
            continue;
        }
        const handlerExpr = binding[1].trim();
        const handlerName =
            /^([A-Za-z0-9_$]+)\s*$/u.exec(handlerExpr)?.[1] ??
            /^([A-Za-z0-9_$]+)\s*\(/u.exec(handlerExpr)?.[1];
        if (!handlerName) {
            problems.push(
                `${tag}: @${entry.event} 的绑定不是可复核的 handler 名（实测 "${handlerExpr}"）`,
            );
            continue;
        }
        if (entry.refreshCall && handlerName !== entry.refreshCall) {
            problems.push(
                `${tag}: @${entry.event} 现绑定 ${handlerName}，登记的是 ${entry.refreshCall} ⇒ 需重审`,
            );
            continue;
        }
        const consumer = stripComments(consumerRaw);
        const handlerSpan = functionSpans(consumer).find((span) => span.name === handlerName);
        if (!handlerSpan) {
            problems.push(`${tag}: 宿主内找不到 handler ${handlerName} 的定义`);
            continue;
        }
        const handlerBody = consumer.slice(handlerSpan.start, handlerSpan.end + 1);
        // 转发型节点：handler 自己不刷新，而是把同一事件继续 emit 给下一跳；
        // 下一跳必须也有登记（否则整条链路在某处断了）。这比「看 handler 名字里带 load」
        // 更严格：名字可以随便起，emit 语句与下一条登记必须同时存在。
        const forwardRe = new RegExp(
            String.raw`emit\s*\(\s*"` + escapeName(entry.event) + String.raw`"`,
        );
        const forwards = forwardRe.test(handlerBody);
        const hasNextHop =
            forwards &&
            EMIT_DELEGATES.some(
                (next) =>
                    next.file === entry.consumerFile &&
                    next.functionName === handlerName &&
                    next.event === entry.event,
            );
        if (!REFRESH_CALL.test(handlerBody) && !hasNextHop) {
            problems.push(
                `${tag}: handler ${handlerName} 既不刷新也不把 @${entry.event} 转发给下一跳`,
            );
            continue;
        }
        if (entry.refreshAt) {
            const proof = /^(.+):(\d+)\s+(.+)$/.exec(entry.refreshAt);
            if (proof) {
                const at = (read(proof[1]) ?? "").split("\n")[Number(proof[2]) - 1] ?? "";
                if (!at.includes(proof[3].trim())) {
                    problems.push(`${tag}: 登记的刷新点 ${entry.refreshAt} 在该行已不存在`);
                }
            }
        }
    }
    return problems;
}
/**
 * 方法简写分支的黑名单：这些名字后面跟 `(` 只可能是控制流/表达式，不是函数定义。
 * 命中黑名单的匹配整条丢弃（不建立 span），否则 `if`/`for` 会冒充 owner 名。
 */
export const CONTROL_KEYWORDS = new Set([
    "if",
    "for",
    "while",
    "switch",
    "catch",
    "do",
    "else",
    "try",
    "finally",
    "return",
    "typeof",
    "function",
    "new",
    "await",
    "yield",
    "with",
    "delete",
    "void",
    "instanceof",
    "in",
    "of",
    "case",
    "default",
    "throw",
]);

// 第三分支（方法简写）允许 `async` 前缀与 TS 返回类型注解 `: Promise<X>`；
// 返回类型段禁止 `;` 与 `=`，避免把 `foo(a); x = {` 这类跨语句误配成函数体。
// 签名段一律用「一层嵌套」`(?:[^()]|\([^()]*\))*`：`[^)]*` 遇到参数默认值里的
// `t("…")` 会在内层 `)` 提前收尾，实测让 `session.ts` 的 `createSession` 归不了属。
export const FUNCTION_START =
    /(?:async\s+)?function\s+([A-Za-z0-9_$]+)\s*(?:<[^<>]*>)?\((?:[^()]|\([^()]*\))*\)\s*(?::[^{;=]*)?\{|(?:const|let|var)\s+([A-Za-z0-9_$]+)\s*=\s*(?:async\s*)?\([^;]*?\)\s*=>\s*\{|(?:async\s+|static\s+|get\s+|set\s+)*([A-Za-z0-9_$]+)\s*(?:<[^<>]*>)?\((?:[^()]|\([^()]*\))*\)\s*(?::[^{;=]*)?\{/g;

export function stripComments(text) {
    return text.replace(
        /("(?:[^"\\\n]|\\.)*"|'(?:[^'\\\n]|\\.)*'|`(?:[^`\\]|\\.)*`)|(\/\/[^\n]*|\/\*[\s\S]*?\*\/)/g,
        (m, str, comment) => str || comment.replace(/[^\n]/g, " "),
    );
}

export function collectFiles(roots) {
    const files = [];
    /**
     * 本门扫的是**调用方**；`api.ts` 与拆分后的 `api/` 分片是 HTTP 客户端定义处，
     * 不是写后读面（只排 `api.ts` 会把定义处自己的 `apiPost` 当调用方扫）。
     */
    function isApiDefinition(display) {
        return display === "src/composables/api.ts" || display.startsWith("src/composables/api/");
    }
    function walk(dir) {
        for (const entry of readdirSync(dir, { withFileTypes: true })) {
            if (SKIP.has(entry.name) || entry.name === "__tests__") continue;
            const path = join(dir, entry.name);
            if (entry.isDirectory()) walk(path);
            else if (EXT.test(entry.name)) {
                const display = relative(ROOT, path).replace(/\\/g, "/");
                if (!isApiDefinition(display)) files.push(path);
            }
        }
    }
    for (const root of roots) {
        const path = resolve(ROOT, root);
        let stats;
        try {
            stats = statSync(path);
        } catch {
            console.error("FAIL 路径不存在: " + root);
            process.exit(2);
        }
        if (stats.isDirectory()) walk(path);
        else files.push(path);
    }
    return files;
}

/** 括号配对；返回与 `openIndex` 处的 `{` 配对的 `}` 下标，找不到就退回到文本末尾。 */
export function matchBrace(text, openIndex) {
    let depth = 0;
    for (let i = openIndex; i < text.length; i += 1) {
        if (text[i] === "{") depth += 1;
        else if (text[i] === "}") {
            depth -= 1;
            if (depth === 0) return i;
        }
    }
    return text.length - 1;
}

export function functionSpans(text) {
    const spans = [];
    for (const match of text.matchAll(FUNCTION_START)) {
        const name = match[1] ?? match[2] ?? match[3] ?? "anonymous";
        // 方法简写分支认到的名字落在黑名单 ⇒ 那不是函数定义，丢弃整条匹配。
        if (CONTROL_KEYWORDS.has(name)) continue;
        const openIndex = match.index + match[0].lastIndexOf("{");
        spans.push({ name, start: match.index, end: matchBrace(text, openIndex) });
    }
    return spans;
}

/**
 * `src/composables/api/*.ts` 分片里真实存在的 HTTP 方法名。只认这些名字，避免把
 * Dockview 之类同名实例（`api.addPanel` / `api.setActive`）误当成写调用。
 * `apiPost` 是单独的 HTTP helper，另算。
 */
export const METHOD_EXTRACT = /^\s{4}(?:async\s+)?([A-Za-z0-9_$]+)\s*\(/gm;

export function collectHttpMethodNames(dir = join(ROOT, "src", "composables", "api")) {
    const names = new Set();
    let files = 0;
    let entries;
    try {
        entries = readdirSync(dir, { withFileTypes: true });
    } catch {
        return { names, files };
    }
    for (const entry of entries) {
        if (!entry.isFile() || !entry.name.endsWith(".ts")) continue;
        files += 1;
        const source = readFileSync(join(dir, entry.name), "utf8");
        for (const match of source.matchAll(METHOD_EXTRACT)) names.add(match[1]);
    }
    return { names, files };
}

export const API_METHODS = collectHttpMethodNames();
export const HTTP_METHODS = API_METHODS.names;

/** 空集合 = 门失明（提取式失效或分片被挪走）；必须与「门通过」在读数上可区分。 */
export function httpMethodsError(names) {
    if (names.size > 0) return null;
    return (
        "E_HTTP_METHODS_EMPTY: 未能从 src/composables/api/*.ts 提取任何 HTTP 方法名；" +
        "门无法区分 api.* 写调用与同名实例，拒绝退化为「只看动词」"
    );
}

/**
 * 扫描一个文件。`options.delegateNames` = 本文件内**已通过定义体严格验证**的本地委托名
 * （见 `localDelegates`）；跨模块委托由 `main()` 先验证白名单再并入。
 * 每个被委托放过的位置都记进 `DELEGATE_USES`，供证据逐条回溯（谁放了行、依据哪个定义）。
 */

export function escapeName(name) {
    return name.replace(/[$.*+?^{}()|[\]\\]/g, String.raw`\$&`);
}
