#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-e2e-agent-names.mjs
// sha256: 881d534960e9af5eaf826e4b2496dcf912405e699f6265aa6da48d41c2e7e6d9  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * check-e2e-agent-names.mjs —— task-883：host-approval 夹具曾把含空格的
 * `"Approval Agent"` 直接送进 `POST /api/v1/agent-principals`，run12 在 CP 的
 * `INVALID_NAME_FORMAT` 400 处才红（`auth/NameFormat.java`）。
 *
 * 本门只判**真正进入**该 POST 的 `data.name` 取值，不判文件里任意 `name:` 字面量：
 * 早先 Lead 粗扫把 workspace / preset / 工具名都算进来，得到 22 条误报（bl328 实际合法）。
 * 判据串来自 `packages/ui/e2e/real/helpers/agent-name.ts` 的 `AGENT_NAME_PATTERN`（SSOT），
 * 不在本脚本复制第二份正则。
 *
 * ## 取值怎么追
 * 1. 直接 `request.post(`${CP_URL}/api/v1/agent-principals`, { data: { name: <expr> } })`；
 * 2. 同文件/跨文件的 helper：`data.name` 若来自函数参数，则回溯该函数全部调用点，
 *    再按实参（位置参数或 `options.name`）求值 —— `approval.spec.ts` 的
 *    `createBoundAgent({ name: agentName(...) })` 就是这一形。
 * 3. `agentName(...)` 由 helper 自身 fail-loud 保证合法，只计数不下判。
 *    `Date.now()...` / 已证明只含字母数字的局部常量视为安全动态片段。
 *
 * ## 零容忍
 * 非法 ⇒ exit 1（`E_E2E_AGENT_NAME_INVALID`，打印 `文件:行号 + 取值`）。
 * 静态追不到 ⇒ **也 exit 1**（`E_E2E_AGENT_NAME_UNRESOLVED`）：没有 warning、没有豁免基线。
 *
 * 用法：
 * ```
 * node internal/A03-xihe/scripts/check-e2e-agent-names.mjs
 * node internal/A03-xihe/scripts/check-e2e-agent-names.mjs --root <one 根> --json
 * ```
 *
 * @module check-e2e-agent-names
 */
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const DEFAULT_ROOT = path.resolve(HERE, "../../..");

export const EXIT = Object.freeze({ OK: 0, RED: 1, BAD_INPUT: 2 });
export const E2E_REL = "A03-xihe/packages/ui/e2e";
export const AGENT_NAME_REL = "A03-xihe/packages/ui/e2e/real/helpers/agent-name.ts";

const CREATE_URL = /\/api\/v1\/(?:instance\/)?agent-principals(?![\w\/-])/;

/* ------------------------------------------------------------------ */
/* 文本工具：注释遮罩、括号配对、顶层切分                              */
/* ------------------------------------------------------------------ */

/**
 * 把注释替换为空格（保留换行与偏移），字符串/模板字面量原样保留。
 * 反证②依赖这一点：注释里的非法串不能被当成 POST 取值。
 */
export function maskComments(src) {
    let out = "";
    let i = 0;
    const n = src.length;
    while (i < n) {
        const ch = src[i];
        const next = src[i + 1];
        if (ch === "/" && next === "/") {
            while (i < n && src[i] !== "\n") {
                out += " ";
                i += 1;
            }
            continue;
        }
        if (ch === "/" && next === "*") {
            out += "  ";
            i += 2;
            while (i < n && !(src[i] === "*" && src[i + 1] === "/")) {
                out += src[i] === "\n" ? "\n" : " ";
                i += 1;
            }
            if (i < n) {
                out += "  ";
                i += 2;
            }
            continue;
        }
        if (ch === "'" || ch === '"') {
            const end = skipQuoted(src, i);
            out += src.slice(i, end);
            i = end;
            continue;
        }
        if (ch === "`") {
            const end = skipTemplate(src, i);
            out += src.slice(i, end);
            i = end;
            continue;
        }
        out += ch;
        i += 1;
    }
    return out;
}

/** 跳过 `'...'` / `"..."`，返回闭合引号之后的下标。 */
function skipQuoted(src, start) {
    const quote = src[start];
    let i = start + 1;
    while (i < src.length) {
        if (src[i] === "\\") {
            i += 2;
            continue;
        }
        if (src[i] === quote) return i + 1;
        i += 1;
    }
    return src.length;
}

/** 跳过模板字面量（含 `${...}`），返回闭合反引号之后的下标。 */
function skipTemplate(src, start) {
    let i = start + 1;
    while (i < src.length) {
        if (src[i] === "\\") {
            i += 2;
            continue;
        }
        if (src[i] === "`") return i + 1;
        if (src[i] === "$" && src[i + 1] === "{") {
            i = skipTemplateExpr(src, i + 1);
            continue;
        }
        i += 1;
    }
    return src.length;
}

/** 从 `${` 的 `{` 起跳到配对的 `}` 之后；内部字符串/模板按原子跳过。 */
function skipTemplateExpr(src, braceStart) {
    let depth = 0;
    let i = braceStart;
    while (i < src.length) {
        const ch = src[i];
        if (ch === "'" || ch === '"') {
            i = skipQuoted(src, i);
            continue;
        }
        if (ch === "`") {
            i = skipTemplate(src, i);
            continue;
        }
        if (ch === "{") depth += 1;
        else if (ch === "}") {
            depth -= 1;
            if (depth === 0) return i + 1;
        }
        i += 1;
    }
    return src.length;
}

/** 返回与 `src[openIdx]` 配对的闭括号之后的下标；跨字符串/模板安全。 */
export function matchBracket(src, openIdx) {
    const open = src[openIdx];
    const close = open === "(" ? ")" : open === "{" ? "}" : open === "[" ? "]" : null;
    if (!close) throw new Error("not a bracket: " + open);
    let depth = 0;
    let i = openIdx;
    while (i < src.length) {
        const ch = src[i];
        if (ch === "'" || ch === '"') {
            i = skipQuoted(src, i);
            continue;
        }
        if (ch === "`") {
            i = skipTemplate(src, i);
            continue;
        }
        if (ch === open) depth += 1;
        else if (ch === close) {
            depth -= 1;
            if (depth === 0) return i + 1;
        }
        i += 1;
    }
    return src.length;
}

/** 顶层按分隔符切分，返回 `{start,end,text}`（start/end 为绝对下标）。 */
export function splitTopLevel(src, start, end, sep = ",") {
    const parts = [];
    let from = start;
    let i = start;
    while (i < end) {
        const ch = src[i];
        if (ch === "'" || ch === '"') {
            i = skipQuoted(src, i);
            continue;
        }
        if (ch === "`") {
            i = skipTemplate(src, i);
            continue;
        }
        if (ch === "(" || ch === "{" || ch === "[") {
            i = matchBracket(src, i);
            continue;
        }
        if (ch === sep) {
            parts.push({ start: from, end: i, text: src.slice(from, i) });
            from = i + 1;
        }
        i += 1;
    }
    if (from < end || parts.length) parts.push({ start: from, end, text: src.slice(from, end) });
    return parts;
}

export function lineOf(src, index) {
    let line = 1;
    for (let i = 0; i < index && i < src.length; i += 1) {
        if (src[i] === "\n") line += 1;
    }
    return line;
}

/* ------------------------------------------------------------------ */
/* 表达式求值（只做本门需要的少量静态推断）                             */
/* ------------------------------------------------------------------ */

const SAFE_DYNAMIC = [
    /^Date\.now(?:\(\))?(?:\.toString\(\s*(?:36|10)\s*\))?$/,
    /^String\(\s*Date\.now\(\)\s*\)$/,
];

function stripParens(text) {
    let t = text.trim();
    while (t.startsWith("(") && t.endsWith(")") && matchBracket(t, 0) === t.length) {
        t = t.slice(1, -1).trim();
    }
    return t;
}

/** 解析 `'x'` / `"x"`；失败返回 null。 */
export function asStringLiteral(expr) {
    const t = stripParens(expr);
    if (t.length < 2) return null;
    const q = t[0];
    if (q !== "'" && q !== '"') return null;
    if (skipQuoted(t, 0) !== t.length) return null;
    return t.slice(1, -1).replace(/\\(['"\\])/g, "$1");
}

/** 解析模板字面量；返回 `{ok, value}` 或 `{ok:false, reason}`。 */
export function asTemplateLiteral(expr, resolveDynamic) {
    const t = stripParens(expr);
    if (!t.startsWith("`") || skipTemplate(t, 0) !== t.length) return null;
    let i = 1;
    let value = "";
    while (i < t.length - 1) {
        if (t[i] === "\\") {
            value += t[i + 1] ?? "";
            i += 2;
            continue;
        }
        if (t[i] === "$" && t[i + 1] === "{") {
            const close = skipTemplateExpr(t, i + 1);
            const inner = t.slice(i + 2, close - 1);
            const verdict = resolveDynamic(inner);
            if (!verdict.ok) return { ok: false, reason: verdict.reason ?? inner.trim() };
            value += verdict.value ?? "";
            i = close;
            continue;
        }
        value += t[i];
        i += 1;
    }
    return { ok: true, value };
}

/** 取对象字面量的顶层属性（支持 shorthand 与 `key: value`），忽略 spread。 */
export function objectProps(src, objStart) {
    const end = matchBracket(src, objStart);
    const innerStart = objStart + 1;
    const innerEnd = end - 1;
    const props = [];
    for (const part of splitTopLevel(src, innerStart, innerEnd)) {
        const text = part.text.trim();
        if (!text || text.startsWith("...")) continue;
        const colon = topLevelColon(part.text);
        if (colon < 0) {
            const m = /^([A-Za-z_$][\w$]*)(?:\s*)$/.exec(text);
            if (!m) continue;
            props.push({ key: m[1], valueStart: part.start, valueText: m[1], shorthand: true });
            continue;
        }
        const keyRaw = part.text.slice(0, colon).trim();
        const key = keyRaw.replace(/^['"]|['"]$/g, "");
        if (!/^[A-Za-z_$][\w$]*$/.test(key)) continue;
        const valRaw = part.text.slice(colon + 1);
        const lead = valRaw.length - valRaw.trimStart().length;
        props.push({
            key,
            valueStart: part.start + colon + 1 + lead,
            valueText: valRaw.trim(),
            shorthand: false,
        });
    }
    return props;
}

function topLevelColon(text) {
    let i = 0;
    while (i < text.length) {
        const ch = text[i];
        if (ch === "'" || ch === '"') {
            i = skipQuoted(text, i);
            continue;
        }
        if (ch === "`") {
            i = skipTemplate(text, i);
            continue;
        }
        if (ch === "(" || ch === "{" || ch === "[") {
            i = matchBracket(text, i);
            continue;
        }
        if (ch === ":") return i;
        i += 1;
    }
    return -1;
}

/* ------------------------------------------------------------------ */
/* 扫描：函数、POST 站点、调用点                                        */
/* ------------------------------------------------------------------ */

function listTs(dir) {
    const out = [];
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
        const abs = path.join(dir, entry.name);
        if (entry.isDirectory()) out.push(...listTs(abs));
        else if (entry.name.endsWith(".ts")) out.push(abs);
    }
    return out;
}

function relPosix(root, abs) {
    return path.relative(root, abs).split(path.sep).join("/");
}

function parseParams(src, start, end) {
    return splitTopLevel(src, start, end).map((p, index) => {
        const text = p.text.trim();
        const destructured = /^\{/.test(text)
            ? objectProps(src, p.start + p.text.indexOf("{"))
            : null;
        const named = /^([A-Za-z_$][\w$]*)/.exec(text);
        return {
            index,
            text,
            name: named ? named[1] : null,
            props: destructured ? destructured.map((d) => d.key) : null,
        };
    });
}

function findFunctions(file, src) {
    const fns = [];
    const re = /(?:export\s+)?(?:async\s+)?function\s+([A-Za-z_$][\w$]*)\s*\(/g;
    for (const m of src.matchAll(re)) {
        const name = m[1];
        const exported = /^export\s/.test(m[0]);
        const paren = src.indexOf("(", m.index);
        const close = matchBracket(src, paren) - 1;
        const params = parseParams(src, paren + 1, close);
        const brace = findBodyBrace(src, close + 1);
        if (brace < 0) continue;
        const bodyEnd = matchBracket(src, brace);
        fns.push({ file, name, exported, start: m.index, paren, params, bodyStart: brace + 1, bodyEnd });
    }
    return fns;
}

function findBodyBrace(src, from) {
    for (let i = from; i < src.length; i += 1) {
        const ch = src[i];
        if (ch === "{") return i;
        if (ch === ";" || ch === "=") return -1;
    }
    return -1;
}

/** 找到创建 agent principal 的 POST；返回 `{nameText, nameStart, line}`。 */
export function findPostSites(src, masked) {
    const sites = [];
    const re = /\.post\s*\(/g;
    for (const m of masked.matchAll(re)) {
        const paren = m.index + m[0].length - 1;
        const close = matchBracket(masked, paren) - 1;
        const args = splitTopLevel(masked, paren + 1, close);
        if (args.length < 2) continue;
        const url = args[0].text.trim();
        if (!CREATE_URL.test(url)) continue;
        const cfg = args[1].text.trim();
        if (!cfg.startsWith("{")) continue;
        const cfgStart = args[1].start + args[1].text.indexOf("{");
        const dataProp = objectProps(masked, cfgStart).find((p) => p.key === "data");
        if (!dataProp) continue;
        const dataText = dataProp.valueText.trim();
        if (!dataText.startsWith("{")) continue;
        const dataStart = dataProp.valueStart;
        const nameProp = objectProps(masked, dataStart).find((p) => p.key === "name");
        if (!nameProp) continue;
        sites.push({
            nameText: nameProp.valueText,
            nameStart: nameProp.valueStart,
            line: lineOf(masked, nameProp.valueStart),
        });
    }
    return sites;
}

function localInitializer(file, src, name, before) {
    const esc = name.replace(/\$/g, "\\$");
    const decl = new RegExp(`(?:const|let|var)\\s+${esc}\\s*(?::[^=;]+)?=\\s*`, "g");
    const assign = new RegExp(`(?:^|[;{}\\n])\\s*${esc}\\s*=(?!=|>)\\s*`, "g");
    let found = null;
    for (const m of src.matchAll(decl)) {
        if (before !== undefined && m.index > before) continue;
        if (!found || m.index > found.index) found = m;
    }
    for (const m of src.matchAll(assign)) {
        if (before !== undefined && m.index > before) continue;
        if (!found || m.index > found.index) found = m;
    }
    if (!found) return null;
    const start = found.index + found[0].length;
    return readExpression(src, start);
}

/** 从表达式起点读到顶层 `;` / 行尾（只用于声明右侧）。 */
function readExpression(src, start) {
    let i = start;
    let last = start;
    while (i < src.length) {
        const ch = src[i];
        if (ch === "'" || ch === '"') {
            i = skipQuoted(src, i);
            last = i;
            continue;
        }
        if (ch === "`") {
            i = skipTemplate(src, i);
            last = i;
            continue;
        }
        if (ch === "(" || ch === "{" || ch === "[") {
            i = matchBracket(src, i);
            last = i;
            continue;
        }
        if (ch === ";" || ch === "\n") break;
        i += 1;
        last = i;
    }
    return { text: src.slice(start, last).trim(), start };
}

/* ------------------------------------------------------------------ */
/* 主判定                                                              */
/* ------------------------------------------------------------------ */

function readPattern(root) {
    const abs = path.join(root, AGENT_NAME_REL);
    if (!fs.existsSync(abs)) return { ok: false, reason: "缺少 " + AGENT_NAME_REL };
    const src = fs.readFileSync(abs, "utf8");
    const m = /AGENT_NAME_PATTERN\s*=\s*\/((?:\\.|[^\/\n])*)\//.exec(src);
    if (!m) return { ok: false, reason: AGENT_NAME_REL + " 里找不到 AGENT_NAME_PATTERN" };
    try {
        return { ok: true, pattern: new RegExp(m[1]) };
    } catch (error) {
        return { ok: false, reason: "AGENT_NAME_PATTERN 无法编译：" + error.message };
    }
}

export function scan(root) {
    const e2eAbs = path.join(root, E2E_REL);
    if (!fs.existsSync(e2eAbs)) return { error: "面不存在：" + E2E_REL };
    const files = listTs(e2eAbs).sort();
    if (files.length === 0) return { error: "E2E 面里没有任何 .ts 文件：" + E2E_REL };

    const docs = files.map((abs) => {
        const raw = fs.readFileSync(abs, "utf8");
        return { abs, rel: relPosix(root, abs), raw, src: maskComments(raw), fns: [] };
    });
    for (const doc of docs) doc.fns = findFunctions(doc.rel, doc.src);

    const patternInfo = readPattern(root);
    if (!patternInfo.ok) return { error: patternInfo.reason, names: [] };
    const pattern = patternInfo.pattern;
    const resolver = makeResolver(docs);

    const names = [];
    for (const doc of docs) {
        for (const site of findPostSites(doc.src, doc.src)) {
            const fn = insideFn(doc.fns, site.nameStart);
            const calls = fn ? resolver.callSitesOf(fn) : [];
            if (fn && calls.length > 0) {
                for (const call of calls) {
                    const env = resolver.buildEnv(fn, call.doc, call.args);
                    const verdicts = resolver.evaluate(site.nameText, call.doc.rel, site.nameStart, env);
                    for (const verdict of verdicts) {
                        names.push(toName(call.doc.rel, call.line, verdict, site.nameText, pattern));
                    }
                }
                continue;
            }
            const verdicts = resolver.evaluate(site.nameText, doc.rel, site.nameStart, new Map());
            for (const verdict of verdicts) {
                names.push(toName(doc.rel, site.line, verdict, site.nameText, pattern));
            }
        }
    }

    return { names };
}

function toName(file, line, verdict, rawExpr, pattern) {
    if (verdict.kind === "helper") return { file, line, value: "agentName(...)", status: "valid" };
    if (verdict.kind === "unresolved") {
        return {
            file,
            line,
            value: rawExpr.replace(/\s+/g, " ").slice(0, 80),
            status: "unresolved",
            reason: verdict.reason,
        };
    }
    if (verdict.kind === "invalid-dynamic") {
        return {
            file,
            line,
            value: rawExpr.replace(/\s+/g, " ").slice(0, 80),
            status: "invalid",
            reason: verdict.reason,
        };
    }
    return { file, line, value: verdict.value, status: pattern.test(verdict.value) ? "valid" : "invalid" };
}

function insideFn(fns, at) {
    return fns.find((fn) => at >= fn.bodyStart && at <= fn.bodyEnd) ?? null;
}

/** 调用点枚举 + 表达式求值（闭包持有全部文档）。 */
function makeResolver(docs) {
    const baseOf = new Map(docs.map((d) => [d.rel, d]));

    function callSitesOf(fn) {
        const out = [];
        for (const doc of docs) {
            if (!fn.exported && doc.rel !== fn.file) continue;
            if (fn.exported && doc.rel !== fn.file && !importsName(doc, fn.name)) continue;
            const re = new RegExp(`\\b${fn.name}\\s*\\(`, "g");
            for (const m of doc.src.matchAll(re)) {
                if (isDeclaration(doc, fn, m.index)) continue;
                const paren = m.index + m[0].length - 1;
                const close = matchBracket(doc.src, paren) - 1;
                const args = splitTopLevel(doc.src, paren + 1, close);
                out.push({ doc, line: lineOf(doc.src, m.index), args });
            }
        }
        return out;
    }

    function isDeclaration(doc, fn, index) {
        if (doc.rel === fn.file && index >= fn.start && index <= fn.paren) return true;
        return /function\s*$/.test(doc.src.slice(Math.max(0, index - 12), index));
    }

    function importsName(doc, name) {
        for (const m of doc.src.matchAll(/import\s+(?:type\s+)?\{([^}]*)\}\s+from\s+["'][^"']*["']/g)) {
            for (const item of m[1].split(",")) {
                const local = item.split(/\bas\b/).pop()?.trim();
                if (local === name) return true;
            }
        }
        return false;
    }

    /** 调用点所在函数的形参环境（多层 helper 链：buildFixture(tag) → provision(name: 模板)）。 */
    function callerEnv(source, at) {
        const doc = baseOf.get(source);
        if (!doc) return new Map();
        const fn = insideFn(doc.fns, at);
        if (!fn) return new Map();
        const merged = new Map();
        for (const call of callSitesOf(fn)) {
            for (const [key, values] of buildEnv(fn, call.doc, call.args)) {
                if (!merged.has(key)) merged.set(key, []);
                merged.get(key).push(...values);
            }
        }
        return merged;
    }

    /** 实参 → 形参绑定：位置参数、对象解构、以及函数体内的 `const {x} = options`。 */
    function buildEnv(fn, callDoc, args) {
        const env = new Map();
        for (const param of fn.params) {
            const arg = args[param.index];
            if (!arg) continue;
            const value = arg.text.trim();
            const start = arg.start + (arg.text.length - arg.text.trimStart().length);
            if (param.props) {
                const obj = objectLiteralAt(callDoc, value, start);
                if (obj < 0) continue;
                for (const key of param.props) {
                    const p = objectProps(callDoc.src, obj).find((it) => it.key === key);
                    if (p) env.set(key, [{ text: p.valueText, start: p.valueStart }]);
                }
                env.set("__obj:" + (param.name ?? "@" + param.index), [{ text: value, start }]);
            } else if (param.name) {
                env.set(param.name, [{ text: value, start }]);
            }
        }
        const body = fn.file === callDoc.rel ? callDoc.src.slice(fn.bodyStart, fn.bodyEnd) : "";
        const destructureRe = /(?:const|let|var)\s*\{([^}]*)\}\s*=\s*([A-Za-z_$][\w$]*)/g;
        for (const m of body.matchAll(destructureRe)) {
            const source = m[2];
            if (!fn.params.some((p) => p.name === source)) continue;
            const candidates = env.get(source);
            if (!candidates) continue;
            for (const keyRaw of m[1].split(",")) {
                const key = keyRaw.split(":")[0].trim();
                if (!key) continue;
                const values = [];
                for (const candidate of candidates) {
                    const obj = objectLiteralAt(callDoc, candidate.text, candidate.start);
                    if (obj < 0) continue;
                    const p = objectProps(callDoc.src, obj).find((it) => it.key === key);
                    if (p) values.push({ text: p.valueText, start: p.valueStart });
                }
                if (values.length) env.set(key, values);
            }
        }
        return env;
    }

    /** 取实参对象字面量；支持 `{...}` 与指向对象常量的标识符。 */
    function objectLiteralAt(doc, value, start) {
        const t = stripParens(value);
        if (t.startsWith("{")) return start + value.indexOf("{");
        if (/^[A-Za-z_$][\w$]*$/.test(t)) {
            const init = localInitializer(doc.rel, doc.src, t, start);
            const raw = init?.text?.trim();
            if (raw && raw.startsWith("{")) return init.start + init.text.indexOf("{");
        }
        return -1;
    }

    function identifierInit(source, name, at) {
        const doc = baseOf.get(source);
        if (!doc) return null;
        return localInitializer(source, doc.src, name, at);
    }

    /** 返回一个或多个求值结果（调用点多个时逐个展开）。 */
    function evaluate(expr, source, at, env, depth = 0) {
        if (depth > 8) return [{ kind: "unresolved", reason: "递归过深" }];
        const t = stripParens(expr);
        if (t.startsWith("agentName(")) return [{ kind: "helper" }];
        const literal = asStringLiteral(t);
        if (literal !== null) return [{ kind: "value", value: literal }];
        if (t.startsWith("`")) return evaluateTemplate(t, source, at, env, depth);
        if (/^[A-Za-z_$][\w$]*$/.test(t)) {
            const candidates = env.get(t);
            if (candidates) {
                // 实参表达式在**调用方**作用域求值：不能把被调函数的形参环境套回去
                // （`name` 这类同名形参/局部变量会自引用直到递归上限）。
                return candidates.flatMap((c) =>
                    evaluate(c.text, source, c.start, callerEnv(source, c.start), depth + 1),
                );
            }
            const init = identifierInit(source, t, at);
            if (!init) return [{ kind: "unresolved", reason: `无法解出 ${t} 的初值` }];
            return evaluate(init.text, source, init.start, env, depth + 1);
        }
        const member = /^([A-Za-z_$][\w$]*)\s*\.\s*([A-Za-z_$][\w$]*)$/.exec(t);
        if (member) {
            const candidates = env.get(member[1]);
            if (candidates) {
                return candidates.flatMap((c) => {
                    const obj = objectLiteralAt(baseOf.get(source), c.text, c.start);
                    if (obj < 0) return [{ kind: "unresolved", reason: `无法解出 ${t}` }];
                    const p = objectProps(baseOf.get(source).src, obj).find((it) => it.key === member[2]);
                    return p ? evaluate(p.valueText, source, p.valueStart, env, depth + 1) : [{ kind: "unresolved", reason: `对象没有 ${member[2]}` }];
                });
            }
            const init = identifierInit(source, member[1], at);
            if (init?.text?.trim().startsWith("{")) {
                const obj = init.start + init.text.indexOf("{");
                const p = objectProps(baseOf.get(source).src, obj).find((it) => it.key === member[2]);
                if (p) return evaluate(p.valueText, source, p.valueStart, env, depth + 1);
            }
        }
        return [{ kind: "unresolved", reason: "非字面量表达式" }];
    }

    function evaluateTemplate(expr, source, at, env, depth) {
        const groups = [""];
        let i = 1;
        while (i < expr.length - 1) {
            if (expr[i] === "\\") {
                for (let g = 0; g < groups.length; g += 1) groups[g] += expr[i + 1] ?? "";
                i += 2;
                continue;
            }
            if (expr[i] === "$" && expr[i + 1] === "{") {
                const close = skipTemplateExpr(expr, i + 1);
                const inner = expr.slice(i + 2, close - 1);
                const frag = fragmentCandidates(inner, source, at, env, depth + 1);
                if (!frag.ok) return [{ kind: "unresolved", reason: frag.reason }];
                const next = [];
                for (const g of groups) for (const v of frag.values) next.push(g + v);
                groups.splice(0, groups.length, ...next);
                i = close;
                continue;
            }
            for (let g = 0; g < groups.length; g += 1) groups[g] += expr[i];
            i += 1;
        }
        return groups.map((value) => ({ kind: "value", value }));
    }

    /** 模板插值：必须证明只含字母/数字/汉字（或 helper 产物）。 */
    function fragmentCandidates(expr, source, at, env, depth) {
        const t = stripParens(expr);
        if (SAFE_DYNAMIC.some((re) => re.test(t))) return { ok: true, values: ["1"] };
        if (t.startsWith("agentName(")) return { ok: true, values: ["X"] };
        const literal = asStringLiteral(t);
        if (literal !== null) {
            return /^[A-Za-z0-9\u4e00-\u9fff]*$/.test(literal)
                ? { ok: true, values: [literal] }
                : { ok: false, reason: `插值 ${t} 含非法字符` };
        }
        if (/^[A-Za-z_$][\w$]*$/.test(t)) {
            const candidates = env.get(t);
            if (candidates) {
                const values = [];
                for (const c of candidates) {
                    const res = fragmentCandidates(
                        c.text,
                        source,
                        c.start,
                        callerEnv(source, c.start),
                        depth + 1,
                    );
                    if (!res.ok) return res;
                    values.push(...res.values);
                }
                return { ok: true, values };
            }
            const init = identifierInit(source, t, at);
            if (!init) return { ok: false, reason: `插值 ${t} 无法证明只含字母数字` };
            return classifyFragmentInit(init.text, t);
        }
        if (/randomUUID\s*\(\s*\)/.test(t) && !/\.replace/.test(t)) {
            return { ok: false, reason: "裸 randomUUID() 含 '-'，必然非法" };
        }
        const nameStrip = /^([A-Za-z_$][\w$]*)\s*\.\s*name\s*\.\s*replace\s*\(\s*("_"\s*,\s*""|'_'\s*,\s*'')\s*\)$/.exec(t);
        if (nameStrip) {
            const values = catalogNamesFor(nameStrip[1]);
            if (values && values.every((v) => /^[A-Za-z0-9\u4e00-\u9fff]+$/.test(v.replace(/_/g, "")))) {
                return { ok: true, values: values.map((v) => v.replace(/_/g, "")) };
            }
            return { ok: false, reason: `无法证明 ${t} 只含字母数字` };
        }
        return { ok: false, reason: `插值 ${t} 无法静态求值` };
    }

    function classifyFragmentInit(raw, label) {
        const text = raw.trim();
        if (SAFE_DYNAMIC.some((re) => re.test(text))) return { ok: true, values: ["1"] };
        if (
            /randomUUID\s*\(\s*\)/.test(text) &&
            /\.replace\s*\(\s*\/-\/g\s*,\s*(""|'')\s*\)/.test(text) &&
            !/tmp|path/i.test(text)
        ) {
            return { ok: true, values: ["a1"] };
        }
        const lit = asStringLiteral(text);
        if (lit !== null) {
            return /^[A-Za-z0-9\u4e00-\u9fff]*$/.test(lit)
                ? { ok: true, values: [lit] }
                : { ok: false, reason: `${label} 的初值含非法字符` };
        }
        return { ok: false, reason: `插值 ${label} 的初值无法证明只含字母数字` };
    }

    /** `WORKSPACE_ROLES` 这类顶层数组常量的 `name:` 字面量（只用于 `replace("_","")` 证明）。 */
    function catalogNamesFor(identifier) {
        const loopRe = new RegExp(
            `for\\s*\\(\\s*(?:const|let|var)\\s+${identifier}\\s+of\\s+([A-Za-z_$][\\w$]*)\\s*\\)`,
        );
        for (const doc of docs) {
            const m = loopRe.exec(doc.src);
            if (m) {
                identifier = m[1];
                break;
            }
        }
        let found = null;
        for (const doc of docs) {
            const re = new RegExp(`const\\s+${identifier}\\s*=\\s*\\[`);
            const m = re.exec(doc.src);
            if (!m) continue;
            const open = doc.src.indexOf("[", m.index);
            const close = matchBracket(doc.src, open) - 1;
            const values = [];
            for (const part of splitTopLevel(doc.src, open + 1, close)) {
                const t = part.text.trim();
                if (!t.startsWith("{")) continue;
                const obj = part.start + part.text.indexOf("{");
                const p = objectProps(doc.src, obj).find((it) => it.key === "name");
                const lit = p ? asStringLiteral(p.valueText) : null;
                if (lit === null) {
                    values.length = 0;
                    break;
                }
                values.push(lit);
            }
            if (values.length) found = found ? found.concat(values) : values;
        }
        return found;
    }

    return { callSitesOf, buildEnv, evaluate };
}

function main() {
    const args = process.argv.slice(2);
    let root = DEFAULT_ROOT;
    let json = false;
    for (let i = 0; i < args.length; i += 1) {
        if (args[i] === "--root") root = path.resolve(args[++i]);
        else if (args[i] === "--json") json = true;
        else {
            process.stderr.write(`[check-e2e-agent-names] 未知参数：${args[i]}\n`);
            process.exit(EXIT.BAD_INPUT);
        }
    }
    const result = scan(root);
    if (result.error) {
        process.stderr.write(`[check-e2e-agent-names] ${result.error}\n`);
        process.exit(EXIT.BAD_INPUT);
    }
    const invalid = result.names.filter((n) => n.status === "invalid");
    const unresolved = result.names.filter((n) => n.status === "unresolved");

    if (json) {
        process.stdout.write(`${JSON.stringify({ names: result.names, invalid, unresolved }, null, 2)}\n`);
    }
    for (const n of invalid) {
        const extra = n.reason ? `（${n.reason}）` : "";
        process.stderr.write(`E_E2E_AGENT_NAME_INVALID: ${n.file}:${n.line} ${JSON.stringify(n.value)}${extra}\n`);
    }
    for (const n of unresolved) {
        process.stderr.write(
            `E_E2E_AGENT_NAME_UNRESOLVED: ${n.file}:${n.line} ${JSON.stringify(n.value)}（${n.reason}）\n`,
        );
    }
    process.stderr.write(
        `[check-e2e-agent-names] names=${result.names.length} valid=${result.names.length - invalid.length - unresolved.length}` +
            ` invalid=${invalid.length} unresolved=${unresolved.length}\n`,
    );
    process.exit(invalid.length || unresolved.length ? EXIT.RED : EXIT.OK);
}

const invokedDirectly = (() => {
    try {
        return Boolean(process.argv[1]) && fileURLToPath(import.meta.url) === path.resolve(process.argv[1]);
    } catch {
        return false;
    }
})();
if (invokedDirectly) main();
