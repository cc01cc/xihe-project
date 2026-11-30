#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-locale-entry.mjs
// sha256: 4a6f4760b28cff5e38ce74dcef8ce733027b3cb500e50225aa3fbe1524f45665  synced: 2026-11-27
// 改上游后重跑: node scripts/sync-vendored.mjs --repo A03-xihe --upstream-path internal/A03-xihe/scripts/check-locale-entry.mjs ｜ 正文与上游有差异：本副本保留无 devkit 依赖的手写参数解析（独立 clone 必须可跑）
/**
 * check-locale-entry.mjs —— `packages/ui/AGENTS.md:123`「语言切换唯一入口」的**机器判据**（task-158）
 *
 * ## 判据原文
 * `A03-xihe/packages/ui/AGENTS.md:123`：语言切换唯一入口 `src/i18n/locale.ts#applyLocale`
 * （同时写 `i18n.global.locale` 与 `<html lang>`）；**业务代码禁止**直接写 `i18n.global.locale`
 * 或改 `<html lang>`；新增语言只加 `SUPPORTED_LOCALES` 与两侧资源。落地前该规则**零门**。
 *
 * ## 判什么形态（只判「写」，不判「读」）
 * 只匹配赋值：`i18n.global.locale(.value)? = …`、`document.documentElement.lang = …`，
 * 并含复合/逻辑赋值（`+=`、`||=`、`??=` —— 它们同样落写）。读取（`const l = …locale.value`）、
 * 比较（`===` / `!==`）、箭头（`=>`）一律不算。负向夹具逐条钉住这个边界（`.test.mjs` T1）。
 *
 * ## 扫描面（census 教训：不许手写目录遍历）
 * 面 = `A03-xihe/packages/ui`，清单默认用
 *     git -C <A03-xihe> ls-files -z -- 'packages/ui/**'
 * 取**仓内全量**（含根目录 `.html`）。task-124 census 之所以把 8 处读成 1 处，就是只扫了
 * `src` 下只按 `.ts`/`.vue` 收 ⇒ 漏掉 `index.html` / `preview-real.html` 两处（现 :54 / :57）。因此本门加**面完整性自检**
 * `assertFaceCoversEntryHtml()`：磁盘上有 `index.html` 而清单里没有 ⇒ exit 2（判不了不许当绿）。
 * `--face-source walk` 为显式夹具面兜底（临时目录不在任何 git 仓内），同样按扩展名收 `.html`。
 *
 * ## 四类分档（一刀切放行与一刀切判红都不做）
 *   entry        `src/i18n/locale.ts` —— 唯一入口本体。**排除路径只有这一条**（卡面硬要求），
 *                按精确文件路径匹配，不按目录、不按通配。
 *   testFixture  路径含 `__tests__` 段、或 `.spec.ts` 结尾 —— 测试里直接设 locale 是合法夹具
 *                （census 的缓解措施）。
 *   bootPreapply 入口 HTML 内联脚本里的 `<html lang>` 写（现 `index.html:54`、`preview-real.html:57`；行号会随改动漂移，判据只认文件与写点形态）
 *                —— **不白名单放行，改判「一致性」**，见下节。
 *   parked       **预览稿**（仓根 `preview*.html`，dev-only、不随产品发布）的首屏前置写。
 *                task-1498 裁定：本门默认只判**运行层**（index.html + src/**），预览稿的迁移
 *                归 freeze ledger 另卡 ⇒ 默认不参与一致性判定，但**不静默丢弃**：计入
 *                `buckets.parked` 并在报告里点名。`--include-preview` 可临时按同一判据评估。
 *   violation    其余任何写 ⇒ 红。
 *
 * ## 首屏前置（bootPreapply）的定性与判据（卡面要求 2）
 * 定性结论：**它是防 FOUC 的首屏前置，不是绕过入口的第三份实现**，依据三条（均可复现）：
 *   ① `index.html:17` 起是 `<head>` 里的普通 `<script>`（块到 :75，语言 IIFE 在 :18-56）（非 `type=module`），执行时机在解析期；
 *      `main.ts` 经 `index.html:138` 的 `<script type="module">` 加载 ⇒ 天然 deferred，晚于前者。
 *      所以「head 先写 lang、main.ts 后写 lang」是**顺序必需**，不是重复实现的偶然。
 *   ② `src/main.ts:21` `useSettingsStore().initLanguage()` → `stores/settings.ts:114-118` →
 *      `applyLocale()`（`src/i18n/locale.ts:48-55`）—— 入口本体确实二次应用同一个值。
 *   ③ `index.html:82` 的注释自己声明了契约：「语言沿用已设好的 `<html lang>`」——挂载前的静态 boot
 *      占位依赖 head 脚本已经写好的 lang。
 * 定性成立 ⇒ 按卡面走**一致性判据**（而不是豁免白名单）：
 *   规则：对每个输入 `xihe-language` 取值，跑完入口 HTML 的内联脚本后，
 *         `document.documentElement.lang` 必须等于 `normalizeLocale(脚本跑完后持久化的 xihe-language)`。
 *   输入域不是本门自己拍的，而是从 `src/i18n/locale.ts` **推导**：`DEFAULT_LOCALE` +
 *   `SUPPORTED_LOCALES` + `normalizeLocale` switch 里的全部 `case "…"` 别名，
 *   再按 `normalizeLocale` 自己声明能接受的形态扩展（`-`→`_`、全大写、JSON 引号形态）+ 键缺失（null）。
 *   ⇒ 语言/别名表一涨，输入域自动跟着涨：AGENTS.md:123 说「新增语言只加 `SUPPORTED_LOCALES`」，
 *     那么**只改 locale.ts 不改 index.html 就会当场红**（夹具 T5 实测）。
 *   两侧映射都用真值算：`normalizeLocale` 直接 import 仓内 `locale.ts` 本体（不复制规则，
 *   免得本门变成第三份实现）；HTML 侧在 `node:vm` 沙箱里跑它自己的内联脚本读回 lang。
 *   另外钉一条「钉值必须真的钉」：`preview-real.html` 自称固定 zh-CN，则用**异语言**种子跑时，
 *   它必须把 `xihe-language` 改写成自己写进 lang 的那个值；删掉它的 `setItem` ⇒ 红（夹具 T6）。
 *
 * ## 已知盲区（照实登记，不吹全覆盖）
 *   ① 只认 `i18n.global.locale` / `documentElement.lang` 两个引用形态。把 documentElement 赋给变量
 *      再 `el.lang = …`、或 `document.querySelector("html").setAttribute("lang", …)` 不在本门
 *      （真树 0 实例；出现时按新增引用形态登记，不猜）。
 *   ② 行内判定：赋值必须与引用在**同一行**（跨行换行的赋值会漏报，方向是少报不误伤）。
 *   ③ 一致性判据只覆盖「reachable 输入域」。**域外**手工写入的取值（如 `en-AU`）在
 *      `index.html` 的前缀规则（`indexOf("en")===0`）与 `normalizeLocale` 的别名表之间不等价 ⇒
 *      本门打 **WARN**（不静默归零、也不判红）：产品写入路径经 `setLanguage` 先归一
 *      （`stores/settings.ts:107-111`），`en-AU` 只有手改 localStorage 才可能出现。
 *   ④ `<html lang="zh-CN">` 的静态属性不是赋值 ⇒ 不匹配；它只是首帧默认值，由 `applyLocale` 覆盖。
 *   ⑤ 本门会**执行**入口 HTML 的内联脚本（vm 沙箱，无 fs/net/定时器注入）。面 = 自家仓，属可接受；
 *      超时 2s 即判执行失败 ⇒ exit 2。
 *   ⑥ 不剥注释/字符串：注释里写着 `documentElement.lang = …` 或字符串里含该形态都会计入命中。
 *      方向是**多报**（不会把真写漏成绿）；当前真树 0 条此类噪声，出现时按白名单外的新形态处置。
 *
 * ## 用法
 *   node internal/A03-xihe/scripts/check-locale-entry.mjs              # 真树（默认面 packages/ui）
 *   node internal/A03-xihe/scripts/check-locale-entry.mjs --json       # 机读
 *   node internal/A03-xihe/scripts/check-locale-entry.mjs --selftest    # 内置夹具正反两向（不碰产品树）
 *   node internal/A03-xihe/scripts/check-locale-entry.mjs --root <dir> [--face-source walk]
 *
 * ## 姿态与退出码
 * **report-only**：本卡不改 `xh-commit.mjs`、不接 `lint`/`validate`/`mise`（接线另有卡）。
 *   0 = 无 violation 且首屏前置一致
 *   1 = 有 violation（入口外直写 / 一致性不成立 / 钉值未真的钉）
 *   2 = 判不了（面不存在、清单丢了入口 HTML、文件读不到、locale.ts 加载失败、内联脚本执行失败）
 *      —— 同 task-157 口径：**未知不等于安全**。
 *
 * @module check-locale-entry
 */
import { execFileSync } from "node:child_process";
import { existsSync, readFileSync, readdirSync, statSync } from "node:fs";
import { dirname, join, relative, resolve, sep } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { createContext, Script } from "node:vm";

const HERE = dirname(fileURLToPath(import.meta.url));
const ONE = resolve(HERE, "..", "..", "..");
const A03 = resolve(ONE, "A03-xihe");

export const EXIT = Object.freeze({ OK: 0, RED: 1, BAD_INPUT: 2 });

/** 唯一入口本体（face 相对路径）。排除路径**只此一条**，卡面硬要求。 */
export const ENTRY_FILE = "src/i18n/locale.ts";
/** 持久化键 —— 一致性判据的两端都挂在这个键上。 */
export const LANGUAGE_KEY = "xihe-language";
/** 扫描面扩展名。`.html` 必须在内（census 就是漏在这里）。 */
export const FACE_EXTENSIONS = Object.freeze([
    ".html",
    ".htm",
    ".vue",
    ".ts",
    ".tsx",
    ".js",
    ".jsx",
    ".mjs",
    ".cjs",
]);

/**
 * 预览稿判定（task-1498）：仓根 `preview*.html` 是设计走查用的静态稿，不进产品构建、
 * 不随发布。它们的 locale 迁移按 freeze ledger 另卡处理；本门默认跳过但显式计数。
 */
export const PREVIEW_HTML_RE = /^preview[^/]*\.html?$/i;

/** 该路径是不是「默认 park 的预览稿」。 */
export function isParkedPreview(relPath) {
    return PREVIEW_HTML_RE.test(toPosix(relPath));
}
const SKIP_DIRS = new Set([
    "node_modules",
    ".git",
    ".vite",
    "dist",
    "build",
    "target",
    "coverage",
    "out",
    ".output",
    ".tmp",
]);

/* ------------------------------------------------------------------ 判据本体 */

/** 被监视的两个引用（只认这两个字面量，见「盲区①」）。 */
const REFERENCES = [
    { kind: "locale", re: /i18n\s*\.\s*global\s*\.\s*locale\b/g },
    { kind: "lang", re: /documentElement\s*\.\s*lang\b/g },
];

/** locale 引用后面可跟可选的 `.value` / `?.value`（两者都算同一个引用）。 */
const VALUE_SEGMENT = /^\s*(\?\s*)?\.\s*value\b/;
const SIMPLE_ASSIGN = /^=(?![=>])/;
const LOGICAL_ASSIGN = /^(?:\|\||&&|\?\?)=/;
const COMPOUND_ASSIGN = /^(?:[+*/%-]|&&|\|\|)=/;

/**
 * 引用之后的文本是「写」吗？返回操作符；不是写返回 null。
 * locale 分支要同时试「带 `.value` 的尾巴」与「裸引用尾巴」，才能既认 `…locale.value = x`
 * 又认 `…locale = x`，而 `…locale.value === x` / `…locale.value.length` 必须返回 null。
 */
function assignmentOperator(tail, isLocale) {
    const candidates = isLocale
        ? [tail, tail.replace(VALUE_SEGMENT, "")]
        : [tail];
    for (const candidate of candidates) {
        const rest = candidate.replace(/^\s+/, "");
        if (LOGICAL_ASSIGN.test(rest)) return rest.slice(0, 3);
        if (COMPOUND_ASSIGN.test(rest)) return rest.slice(0, 2);
        if (SIMPLE_ASSIGN.test(rest)) return "=";
    }
    return null;
}

/** 扫一段文本，返回全部「写」命中（1-based 行号 + 操作符 + 该行原文）。 */
export function findWrites(text) {
    const hits = [];
    const lines = String(text).split("\n");
    for (let i = 0; i < lines.length; i += 1) {
        const line = lines[i].replace(/\r$/, "");
        for (const ref of REFERENCES) {
            ref.re.lastIndex = 0;
            let m;
            while ((m = ref.re.exec(line)) !== null) {
                const op = assignmentOperator(
                    line.slice(m.index + m[0].length),
                    ref.kind === "locale",
                );
                if (op === null) continue;
                hits.push({
                    line: i + 1,
                    kind: ref.kind,
                    operator: op,
                    text: line.trim(),
                });
            }
        }
    }
    return hits;
}

/* ------------------------------------------------------------------ 面清单 */

function toPosix(p) {
    return p.split(sep).join("/");
}

/** git 清单（仓相对路径）→ face 相对路径。非仓内目录 / git 不可用 ⇒ null（交调用方兜底）。 */
function gitListFiles(faceDir) {
    try {
        const out = execFileSync("git", ["-C", faceDir, "ls-files", "-z"], {
            encoding: "utf8",
            maxBuffer: 1 << 28,
        });
        return out.split("\0").filter(Boolean).map(toPosix);
    } catch {
        return null;
    }
}

function walkListFiles(faceDir) {
    const out = [];
    const stack = [faceDir];
    while (stack.length > 0) {
        const dir = stack.pop();
        let names;
        try {
            names = readdirSync(dir);
        } catch {
            continue;
        }
        for (const name of names) {
            const abs = join(dir, name);
            let st;
            try {
                st = statSync(abs);
            } catch {
                continue;
            }
            if (st.isDirectory()) {
                if (!SKIP_DIRS.has(name)) stack.push(abs);
            } else if (st.isFile()) {
                out.push(toPosix(relative(faceDir, abs)));
            }
        }
    }
    return out;
}

/**
 * 面完整性自检：磁盘上有入口 `index.html`，清单里却没有 ⇒ 面被写窄了（census 的失败形态）。
 * 抛错 ⇒ 上层转 exit 2。**判不了不许当全绿。**
 */
export function assertFaceCoversEntryHtml(list, faceDir) {
    const missing = ["index.html"].filter(
        (name) => existsSync(join(faceDir, name)) && !list.includes(name),
    );
    if (missing.length > 0) {
        throw new Error(
            "面清单漏掉入口 HTML（磁盘上存在但未被列出）：" +
                missing.join(", ") +
                " —— 这正是 task-124 census 读成「仅 1 处」的成因，判不了不许当绿",
        );
    }
    return list;
}

/** 取面：`git`（默认，仓内全量）/ `walk`（夹具目录兜底）/ `auto`（git 失败即 walk）。 */
export function listFace(faceDir, faceSource = "git") {
    if (!existsSync(faceDir)) {
        throw new Error("面不存在：" + faceDir);
    }
    let list = null;
    let via = null;
    if (faceSource === "git" || faceSource === "auto") {
        list = gitListFiles(faceDir);
        if (list !== null) via = "git";
    }
    if (faceSource === "walk") {
        list = walkListFiles(faceDir);
        via = "walk";
    }
    if (list === null) {
        if (faceSource === "git") {
            throw new Error(
                "git ls-files 在面上失败（不是仓或 git 不可用）：" +
                    faceDir +
                    " —— 夹具面请用 --face-source walk",
            );
        }
        list = walkListFiles(faceDir);
        via = "walk";
    }
    assertFaceCoversEntryHtml(list, faceDir);
    const kept = list.filter((rel) =>
        FACE_EXTENSIONS.includes(
            rel.slice(rel.lastIndexOf(".")).toLowerCase(),
        ),
    );
    if (kept.length === 0) {
        throw new Error("面里没有任何可扫文件（清单 0 条）：" + faceDir);
    }
    return { via, relPaths: kept, listed: list.length };
}

/* ------------------------------------------------------------------ 分档 */

/** 命中落在哪一档：entry / testFixture / bootPreapply / violation。 */
export function classifyHit(relPath) {
    const posix = toPosix(relPath);
    if (posix === ENTRY_FILE) return "entry";
    if (posix.endsWith(".spec.ts") || posix.split("/").includes("__tests__")) {
        return "testFixture";
    }
    if (/\.html?$/i.test(posix)) return "bootPreapply";
    return "violation";
}

/* ------------------------------------------------- locale.ts 真值（不复制规则） */

const stubI18nSource =
    "export const i18n = { global: { locale: { value: '' } } };\n";
let hooksRegistered = false;

/**
 * 直接加载仓内 `locale.ts` 本体（`normalizeLocale` 是唯一权威映射）。
 * `./index` 会牵进 vue-i18n（本门不需要 DOM），用 registerHooks 换成最小替身。
 * 加载不了 ⇒ 抛错 ⇒ exit 2。宁可判不了，不把「读不到规则」当成绿。
 */
export async function loadLocaleModule(localeAbsPath) {
    const mod = await import("node:module");
    if (typeof mod.registerHooks !== "function") {
        throw new Error(
            "当前 Node 无 module.registerHooks（需 Node 22.15+/24），无法加载 locale.ts 本体",
        );
    }
    const target = pathToFileURL(resolve(localeAbsPath)).href;
    if (!hooksRegistered) {
        mod.registerHooks({
            resolve(specifier, context, next) {
                if (
                    specifier === "./index" &&
                    String(context.parentURL ?? "").endsWith(ENTRY_FILE)
                ) {
                    return { url: "xh-stub-i18n.mjs", shortCircuit: true };
                }
                return next(specifier, context);
            },
            load(url, context, next) {
                if (url === "xh-stub-i18n.mjs") {
                    return {
                        format: "module",
                        source: stubI18nSource,
                        shortCircuit: true,
                    };
                }
                return next(url, context);
            },
        });
        hooksRegistered = true;
    }
    const m = await import(target);
    if (typeof m.normalizeLocale !== "function") {
        throw new Error("locale.ts 未导出 normalizeLocale：" + localeAbsPath);
    }
    return m;
}

/**
 * 从 locale.ts **源码**推导可达输入域（不硬写别名表 —— 表一改，判据跟着改）。
 * 取 `normalizeLocale` 函数体里的全部 `case "…"`，加 DEFAULT/SUPPORTED，
 * 再按 normalizeLocale 声明容忍的形态扩展：`-`→`_`、全大写、JSON 引号、键缺失。
 */
export function deriveInputDomain(localeSource, localeModule) {
    const body = localeSource.slice(
        localeSource.indexOf("function normalizeLocale"),
    );
    const cut = body.indexOf("\n}");
    const scope = cut === -1 ? body : body.slice(0, cut);
    const aliases = [];
    const re = /case\s+"([^"]+)"\s*:/g;
    let m;
    while ((m = re.exec(scope)) !== null) aliases.push(m[1]);
    const base = [
        ...(localeModule.DEFAULT_LOCALE
            ? [localeModule.DEFAULT_LOCALE]
            : []),
        ...(Array.isArray(localeModule.SUPPORTED_LOCALES)
            ? localeModule.SUPPORTED_LOCALES
            : []),
        ...aliases,
    ];
    const domain = new Set([null]);
    for (const value of base) {
        domain.add(value);
        domain.add(value.replace(/-/g, "_"));
        domain.add(value.toUpperCase());
        domain.add(JSON.stringify(value));
    }
    return [...domain].sort(
        (a, b) => String(a === null ? "" : a).localeCompare(String(b === null ? "" : b)),
    );
}

/* --------------------------------------------- 入口 HTML 内联脚本（沙箱执行） */

const SCRIPT_TAG = /<script\b([^>]*)>([\s\S]*?)<\/script>/gi;

/** 取内联（非 src、非 module）脚本，按文档顺序。 */
export function inlineScripts(html) {
    const blocks = [];
    SCRIPT_TAG.lastIndex = 0;
    let m;
    while ((m = SCRIPT_TAG.exec(String(html))) !== null) {
        const attrs = m[1] ?? "";
        if (/\ssrc\s*=/i.test(attrs)) continue;
        if (/type\s*=\s*["']module["']/i.test(attrs)) continue;
        if (!m[2] || !m[2].trim()) continue;
        blocks.push({ code: m[2], offset: m.index + m[0].indexOf(m[2]) });
    }
    return blocks;
}

function makeSandbox(seed) {
    const store = new Map();
    for (const [key, value] of Object.entries(seed ?? {})) {
        if (value !== null && value !== undefined) store.set(key, String(value));
    }
    const elementStub = () => ({
        style: {},
        setAttribute() {},
        getAttribute: () => null,
        appendChild() {},
        removeChild() {},
        addEventListener() {},
        classList: { add() {}, remove() {}, toggle() {}, contains: () => false },
    });
    const documentElement = {
        lang: null,
        ...elementStub(),
    };
    const localStorage = {
        getItem: (k) => (store.has(String(k)) ? store.get(String(k)) : null),
        setItem: (k, v) => store.set(String(k), String(v)),
        removeItem: (k) => store.delete(String(k)),
        clear: () => store.clear(),
        key: (i) => [...store.keys()][i] ?? null,
        get length() {
            return store.size;
        },
    };
    const document = {
        documentElement,
        head: { appendChild() {} },
        body: { appendChild() {}, clientWidth: 1280 },
        createElement: elementStub,
        querySelector: () => null,
        querySelectorAll: () => [],
        addEventListener() {},
        removeEventListener() {},
        cookie: "",
    };
    const window = {
        document,
        localStorage,
        matchMedia: () => ({ matches: false, addEventListener() {}, addListener() {} }),
        setTimeout: () => 0,
        clearTimeout() {},
        addEventListener() {},
    };
    const silence = () => {};
    const context = createContext({
        document,
        localStorage,
        window,
        navigator: { userAgent: "xh-locale-gate" },
        matchMedia: window.matchMedia,
        setTimeout: window.setTimeout,
        clearTimeout: window.clearTimeout,
        console: { log: silence, warn: silence, error: silence, info: silence },
        JSON,
        Math,
        Date,
        String,
        Number,
        Object,
        Array,
        Boolean,
        RegExp,
        Error,
        isNaN,
        parseInt,
        parseFloat,
    });
    return { context, documentElement, store };
}

/**
 * 跑入口 HTML 的内联脚本，返回「脚本跑完后的 lang」与「跑完后的 xihe-language」。
 * 执行失败（含引用了沙箱没有的东西、超时）⇒ 抛错 ⇒ exit 2。
 */
export function runEntryHtml(html, seed, filename = "entry.html") {
    const { context, documentElement, store } = makeSandbox(seed);
    for (const block of inlineScripts(html)) {
        new Script(block.code, { filename }).runInContext(context, {
            timeout: 2000,
        });
    }
    return {
        lang: documentElement.lang,
        persisted: store.has(LANGUAGE_KEY) ? store.get(LANGUAGE_KEY) : null,
    };
}

/** 入口 HTML 自己有没有读/钉这个键 —— 没有就证明不了「与 applyLocale 同规则」。 */
export function keyContract(html) {
    const text = String(html);
    const readRe = new RegExp(
        "localStorage\\s*\\.\\s*getItem\\s*\\(\\s*[\"']" + LANGUAGE_KEY + "[\"']",
    );
    const pinRe = new RegExp(
        "localStorage\\s*\\.\\s*setItem\\s*\\(\\s*[\"']" + LANGUAGE_KEY + "[\"']\\s*,\\s*[\"']([^\"']*)[\"']",
    );
    const pins = [];
    const pinAll = new RegExp(pinRe.source, "g");
    let m;
    while ((m = pinAll.exec(text)) !== null) pins.push(m[1]);
    return { reads: readRe.test(text), pins };
}

/**
 * 一致性判据（本门的核心，不是白名单）：
 *   对每个输入，跑完入口 HTML 后 `lang` 必须 == `normalizeLocale(跑完后的 xihe-language)`。
 * 域外取值另算 WARN（盲区③），不进红。
 */
export function checkBootConsistency({ html, inputs, normalizeLocale, outOfDomain }) {
    const checked = [];
    const mismatches = [];
    const warnings = [];
    for (const input of inputs) {
        let outcome;
        try {
            outcome = runEntryHtml(html, { [LANGUAGE_KEY]: input });
        } catch (error) {
            throw new Error(
                "入口 HTML 内联脚本执行失败（输入 " +
                    JSON.stringify(input) +
                    "）：" +
                    error.message,
            );
        }
        const expected = normalizeLocale(outcome.persisted);
        checked.push({
            input,
            persisted: outcome.persisted,
            lang: outcome.lang,
            expected,
        });
        if (outcome.lang !== expected) {
            mismatches.push({
                input,
                persisted: outcome.persisted,
                lang: outcome.lang,
                expected,
            });
        }
    }
    for (const probe of outOfDomain ?? []) {
        const outcome = runEntryHtml(html, { [LANGUAGE_KEY]: probe });
        const expected = normalizeLocale(outcome.persisted);
        if (outcome.lang !== expected) {
            warnings.push({
                input: probe,
                lang: outcome.lang,
                expected,
                why: "域外取值（产品写入路径经 setLanguage 归一，只有手改 localStorage 才出现）",
            });
        }
    }
    return { checked, mismatches, warnings };
}

/* ------------------------------------------------------------------ 主判定 */

/** 域外探针：与输入域同族但不在别名表里的取值（用于 WARN，不进红）。 */
const OUT_OF_DOMAIN_PROBES = [
    "en-AU",
    "en-CA",
    "en-ZA",
    "en-IN",
    "en_SG",
    "enx",
    "english",
    "zh-TW",
    "zh-HK",
    "fr-FR",
];

export async function run(options = {}) {
    const face = resolve(options.face ?? join(A03, "packages", "ui"));
    const faceSource = options.faceSource ?? "git";
    /* task-1498：默认只判运行层；预览稿 park 但显式计数。 */
    const includePreview = options.includePreview === true;
    const result = {
        face,
        faceSource: null,
        listed: 0,
        scanned: 0,
        includePreview,
        buckets: { entry: [], testFixture: [], bootPreapply: [], parked: [], violation: [] },
        boot: [],
        warnings: [],
        violations: [],
        error: null,
    };
    let listed;
    try {
        listed = listFace(face, faceSource);
    } catch (error) {
        result.error = error.message;
        return { exit: EXIT.BAD_INPUT, result };
    }
    result.faceSource = listed.via;
    result.listed = listed.listed;
    result.scanned = listed.relPaths.length;

    const htmlHits = [];
    for (const rel of listed.relPaths) {
        const abs = join(face, rel);
        let text;
        try {
            text = readFileSync(abs, "utf8");
        } catch (error) {
            result.error = "读取失败 " + rel + "：" + error.message;
            return { exit: EXIT.BAD_INPUT, result };
        }
        for (const hit of findWrites(text)) {
            const classified = classifyHit(rel);
            const parked =
                classified === "bootPreapply" && !includePreview && isParkedPreview(rel);
            const record = { file: rel, ...hit, bucket: parked ? "parked" : classified };
            result.buckets[record.bucket].push(record);
            if (record.bucket === "bootPreapply") htmlHits.push(record);
            if (record.bucket === "violation") result.violations.push(record);
        }
    }

    if (htmlHits.length > 0) {
        const localeAbs = join(face, ENTRY_FILE);
        let localeModule;
        let localeSource;
        try {
            if (!existsSync(localeAbs)) {
                throw new Error("唯一入口本体不存在：" + localeAbs);
            }
            localeSource = readFileSync(localeAbs, "utf8");
            localeModule = await loadLocaleModule(localeAbs);
        } catch (error) {
            result.error =
                "一致性判据无法执行（载入 locale.ts 失败 ⇒ 不许当绿）：" + error.message;
            return { exit: EXIT.BAD_INPUT, result };
        }
        const domain = deriveInputDomain(localeSource, localeModule);
        const byFile = [...new Set(htmlHits.map((h) => h.file))];
        for (const rel of byFile) {
            const abs = join(face, rel);
            let html;
            try {
                html = readFileSync(abs, "utf8");
            } catch (error) {
                result.error = "读取失败 " + rel + "：" + error.message;
                return { exit: EXIT.BAD_INPUT, result };
            }
            const contract = keyContract(html);
            const entry = {
                file: rel,
                lines: htmlHits.filter((h) => h.file === rel).map((h) => h.line),
                reads: contract.reads,
                pins: contract.pins,
                inputs: 0,
                mismatches: [],
                warnings: [],
                verdict: null,
            };
            if (!contract.reads && contract.pins.length === 0) {
                entry.verdict = "unprovable";
                result.violations.push({
                    file: rel,
                    line: entry.lines[0],
                    kind: "lang",
                    operator: "=",
                    reason:
                        "入口 HTML 写了 <html lang>，但既不读也不钉 " +
                        LANGUAGE_KEY +
                        " ⇒ 无法证明与 applyLocale 同规则（不放行）",
                });
            } else {
                // 钉值型：额外用「异语言种子」验证钉值动作真的发生（删掉 setItem ⇒ 红）。
                const supporteds = Array.isArray(localeModule.SUPPORTED_LOCALES)
                    ? [...localeModule.SUPPORTED_LOCALES]
                    : [];
                const inputs = contract.reads
                    ? domain
                    : [
                          null,
                          ...supporteds,
                          ...domain.filter((v) => typeof v === "string"),
                      ];
                const uniqueInputs = [...new Set(inputs)];
                try {
                    const checked = checkBootConsistency({
                        html,
                        inputs: uniqueInputs,
                        normalizeLocale: localeModule.normalizeLocale,
                        outOfDomain: OUT_OF_DOMAIN_PROBES.filter(
                            (probe) => !uniqueInputs.includes(probe),
                        ),
                    });
                    entry.inputs = uniqueInputs.length;
                    entry.mismatches = checked.mismatches;
                    entry.warnings = checked.warnings;
                    entry.verdict = checked.mismatches.length === 0 ? "consistent" : "drift";
                    for (const mismatch of checked.mismatches) {
                        result.violations.push({
                            file: rel,
                            line: entry.lines[0],
                            kind: "consistency",
                            operator: "=",
                            reason:
                                "同一输入两处映射不等：输入 " +
                                JSON.stringify(mismatch.input) +
                                " → 首屏前置给 " +
                                JSON.stringify(mismatch.lang) +
                                "，applyLocale 给 " +
                                JSON.stringify(mismatch.expected),
                        });
                    }
                    for (const warning of checked.warnings) {
                        result.warnings.push({ file: rel, ...warning });
                    }
                } catch (error) {
                    result.error = rel + "：" + error.message;
                    return { exit: EXIT.BAD_INPUT, result };
                }
            }
            result.boot.push(entry);
        }
    }

    return { exit: result.violations.length > 0 ? EXIT.RED : EXIT.OK, result };
}

/* ------------------------------------------------------------------ 打印 */

function linesOf(records) {
    return records.map((r) => r.file + ":" + r.line);
}

export function formatReport(ran) {
    const { result } = ran;
    const out = [];
    out.push(
        "[locale-entry] 面=" +
            relative(ONE, result.face).split(sep).join("/") +
            "（face-source=" +
            result.faceSource +
            "，清单 " +
            result.listed +
            " 条 / 可扫 " +
            result.scanned +
            " 条）",
    );
    const b = result.buckets;
    out.push(
        "  entry        " + b.entry.length + " 处（唯一入口本体，允许）： " + linesOf(b.entry).join(", "),
    );
    out.push(
        "  testFixture  " + b.testFixture.length + " 处（测试夹具，允许）： " + linesOf(b.testFixture).join(", "),
    );
    out.push(
        "  bootPreapply " + b.bootPreapply.length + " 处（入口 HTML 首屏前置，走一致性）： " + linesOf(b.bootPreapply).join(", "),
    );
    out.push(
        "  parked       " + b.parked.length + " 处（预览稿 dev-only，默认不判；迁移归 freeze ledger 另卡，--include-preview 可评估）： " + linesOf(b.parked).join(", "),
    );
    out.push("  violation    " + b.violation.length + " 处");
    for (const boot of result.boot) {
        out.push(
            "  一致性 " +
                boot.file +
                "（:" +
                boot.lines.join(",:") +
                "）reads=" +
                (boot.reads ? "yes" : "no") +
                " pins=" +
                JSON.stringify(boot.pins) +
                " 输入 " +
                boot.inputs +
                " 个 ⇒ " +
                boot.verdict +
                (boot.mismatches.length > 0
                    ? "（不等 " + boot.mismatches.length + " 个）"
                    : ""),
        );
    }
    for (const v of result.violations) {
        out.push(
            "  RED " +
                v.file +
                ":" +
                v.line +
                " [" +
                (v.kind ?? "?") +
                " " +
                (v.operator ?? "") +
                "] " +
                (v.reason ?? v.text),
        );
    }
    if (result.warnings.length > 0) {
        const byFile = {};
        for (const w of result.warnings) {
            (byFile[w.file] ??= []).push(w.input + "→" + JSON.stringify(w.lang) + "≠" + JSON.stringify(w.expected));
        }
        for (const [file, items] of Object.entries(byFile)) {
            out.push(
                "  WARN 域外可分歧输入 " +
                    items.length +
                    " 个 @ " +
                    file +
                    "：" +
                    items.join(" ; "),
            );
        }
    }
    if (result.error) out.push("  判定失败：" + result.error);
    return out.join("\n");
}

/* ------------------------------------------------------------------ 内置夹具 */

/** 判据自检（不碰产品树）：正例必须不红，反例必须红。返回不符项。 */
export function selftest() {
    const bad = [];
    const expect = (name, got, want) => {
        if (got !== want) bad.push(name + "：期望 " + String(want) + " 实得 " + String(got));
    };
    const writeCases = [
        ['i18n.global.locale.value = "en";', true],
        ["i18n.global.locale = ref;", true],
        ['i18n.global.locale?.value = "en";', true],
        ['document.documentElement.lang = "zh-CN";', true],
        ['document.documentElement.lang += "x";', true],
        ['document.documentElement.lang ||= "zh-CN";', true],
        ['document.documentElement.lang ??= "zh-CN";', true],
        ["const l = i18n.global.locale.value;", false],
        ['if (i18n.global.locale.value === "en") {', false],
        ['if (i18n.global.locale.value !== "en") {', false],
        ["const n = i18n.global.locale.value.length;", false],
        ["const lang = document.documentElement.lang;", false],
        ['if (document.documentElement.lang !== "zh-CN")', false],
        ["const f = (document.documentElement.lang) => {};", false],
    ];
    for (const [src, want] of writeCases) {
        expect("findWrites " + JSON.stringify(src), findWrites(src).length > 0, want);
    }
    expect(
        "bucket entry",
        classifyHit(ENTRY_FILE),
        "entry",
    );
    expect(
        "bucket spec",
        classifyHit("src/components/settings/__tests__/A.spec.ts"),
        "testFixture",
    );
    expect(
        "bucket 非入口 html",
        classifyHit("index.html"),
        "bootPreapply",
    );
    expect("parked 预览稿", isParkedPreview("preview-real.html"), true);
    expect("parked 不误伤运行层", isParkedPreview("index.html"), false);
    expect(
        "parked 不误伤子目录同名",
        isParkedPreview("src/features/preview-x.html"),
        false,
    );
    expect(
        "bucket vue 直写",
        classifyHit("src/features/x/y.vue"),
        "violation",
    );
    return bad;
}

/* ------------------------------------------------------------------ CLI */

function parseArgs(argv) {
    const opts = {
        face: null,
        faceSource: "git",
        json: false,
        selftest: false,
        includePreview: false,
    };
    for (let i = 0; i < argv.length; i += 1) {
        const a = argv[i];
        if (a === "--root" || a === "--face") opts.face = resolve(argv[++i]);
        else if (a === "--face-source") opts.faceSource = argv[++i];
        else if (a === "--json") opts.json = true;
        else if (a === "--selftest") opts.selftest = true;
        else if (a === "--include-preview") opts.includePreview = true;
        else if (a === "--help" || a === "-h") opts.help = true;
        else throw new Error("未知参数：" + a);
    }
    if (!["git", "walk", "auto"].includes(opts.faceSource)) {
        throw new Error("--face-source 只能是 git / walk / auto（实得 " + opts.faceSource + "）");
    }
    return opts;
}

const isMain =
    process.argv[1] !== undefined &&
    resolve(process.argv[1]) === resolve(fileURLToPath(import.meta.url));

if (isMain) {
    let opts;
    try {
        opts = parseArgs(process.argv.slice(2));
    } catch (error) {
        console.error("[locale-entry] " + error.message);
        process.exit(EXIT.BAD_INPUT);
    }
    if (opts.help) {
        console.log(
            "用法：node check-locale-entry.mjs [--root <dir>] [--face-source git|walk|auto]" +
                " [--json] [--selftest] [--include-preview]",
        );
        process.exit(EXIT.OK);
    }
    if (opts.selftest) {
        const bad = selftest();
        for (const line of bad) console.error("[locale-entry] 夹具不符：" + line);
        console.log(bad.length === 0 ? "[locale-entry] selftest OK" : "[locale-entry] selftest FAIL " + bad.length);
        process.exit(bad.length === 0 ? EXIT.OK : EXIT.RED);
    }
    try {
        const ran = await run(
            opts.face
                ? { face: opts.face, faceSource: opts.faceSource, includePreview: opts.includePreview }
                : { faceSource: opts.faceSource, includePreview: opts.includePreview },
        );
        if (opts.json) {
            console.log(
                JSON.stringify(
                    {
                        exit: ran.exit,
                        ...ran.result,
                    },
                    null,
                    2,
                ),
            );
        } else {
            console.log(formatReport(ran));
        }
        process.exit(ran.exit);
    } catch (error) {
        console.error("[locale-entry] 判定异常（不许当绿）：" + error.message);
        process.exit(EXIT.BAD_INPUT);
    }
}
