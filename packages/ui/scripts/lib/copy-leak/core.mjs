/**
 * copy-leak 的根路径、泄漏模式表、分类与参数解析。
 *
 * <p>由 `check-copy-leak.mjs` 拆分而来。
 */
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { parseArgs as parseNodeArgs } from "node:util";

export const HERE = resolve(dirname(fileURLToPath(import.meta.url)), "..", "..");
export const UI_ROOT = resolve(HERE, "..");
export const A03_ROOT = resolve(UI_ROOT, "../..");

/** 9 形态。与 DEV-011 §14.2 的正则白名单逐条对应，改动必须两侧同批。 */
export const LEAK_PATTERNS = [
    ["类名", /[A-Z][A-Za-z]*(Controller|Service|Repository|Middleware)\b/],
    ["命令", /\bgrep\b/],
    ["契约文件名", /\b(openapi|swagger)\.ya?ml\b/],
    ["源码 文件:行号", /\b[\w./-]+\.(ts|vue|java|yaml|yml|mjs|js|json):\d+/],
    ["接口路径", /\/api\/v1\//],
    ["权限原子/枚举常量", /\b[A-Z][A-Z0-9]+(_[A-Z0-9]+)+\b/],
    ["内部票号", /\b[A-Z]-\d+\b/],
    ["内部术语 读面", /读面|\bread-face\b|\bread face\b/i],
    ["内部术语 契约", /契约|\bcontracts?\b/i],
];

export const BLIND_SPOTS = [
    "只覆盖矩阵里列出的 route × tab 格子；弹窗 / 浮层 / tooltip 里的文案不覆盖",
    "只跑 zh-CN；英文界面要另跑一次 --language en-US（i18n-scan 只保证键与占位一致，不保证英文读得通）",
    "只跑一个视口（默认 1920x1080）；窄视口可能走不同的条件渲染分支",
    "需要真实栈 + 真实数据；没有实例时本轮 SKIP，**SKIP 不等于通过**",
    "文本层两把轴：main.innerText（老账、判红轴）+ body 级不含 main 的 portal 子树（新轴，默认只报不判红，--portals-enforce 才并账）。sr-only 与 display:none 在两把轴上都不计入（innerText 为空）",
    "portal 轴只扫已经存在的 body 级子树：矩阵里没声明 open 步骤的浮层，门不会自己去点开，依然不覆盖",
    "#app 内的导航 chrome（rail / 侧栏 / 页签栏 / 面包屑）不进扫描轴，只由 --survey-roots 量出文本量并如实报 —— 改成 body 一把根会把这批正常文案并进泄露账",
];

export function classify({
    stackReachable,
    matrixReadable,
    browserError,
    loginError,
    findings,
    enforce,
    requireStack,
}) {
    if (!matrixReadable) return { exit: 2, reason: "matrix unreadable" };
    if (!stackReachable)
        return {
            exit: requireStack ? 2 : 0,
            reason: requireStack
                ? "stack unreachable (--require-stack)"
                : "stack unreachable (SKIP)",
        };
    if (browserError) return { exit: 2, reason: "browser launch failed: " + browserError };
    if (loginError) return { exit: 2, reason: "login failed: " + loginError };
    if (findings > 0)
        return { exit: enforce ? 1 : 0, reason: enforce ? "findings" : "findings (report-only)" };
    return { exit: 0, reason: "clean" };
}

export function parseArgs(argv) {
    let CLI;
    try {
        CLI = parseNodeArgs({
            args: argv,
            options: {
                url: { type: "string" },
                api: { type: "string" },
                matrix: { type: "string" },
                json: { type: "string" },
                identifier: { type: "string" },
                language: { type: "string" },
                channel: { type: "string" },
                viewport: { type: "string" },
                out: { type: "string" },
                enforce: { type: "boolean" },
                "require-stack": { type: "boolean" },
                selftest: { type: "boolean" },
                "survey-roots": { type: "boolean" },
                anchor: { type: "boolean" },
                "portals-enforce": { type: "boolean" },
                help: { type: "boolean" },
            },
            strict: true,
            allowPositionals: true,
        }).values;
    } catch (error) {
        console.error("[copy-leak] " + error.message);
        process.exit(2);
    }
    if (CLI.help === true) {
        console.log("see header docs");
        process.exit(0);
    }
    return {
        url:
            CLI.url !== undefined
                ? String(CLI.url)
                : process.env.XIHE_UI_URL || "http://localhost:12640",
        api:
            CLI.api !== undefined
                ? String(CLI.api)
                : process.env.XIHE_API_URL || "http://localhost:12641",
        matrix:
            CLI.matrix !== undefined
                ? resolve(String(CLI.matrix))
                : resolve(HERE, "copy-leak-matrix.json"),
        json: CLI.json !== undefined ? resolve(String(CLI.json)) : null,
        identifier: CLI.identifier !== undefined ? String(CLI.identifier) : "admin@xihe.local",
        language: CLI.language !== undefined ? String(CLI.language) : "zh-CN",
        channel: CLI.channel !== undefined ? String(CLI.channel) : "chrome-beta",
        enforce: CLI.enforce === true,
        requireStack: CLI["require-stack"] === true,
        selftest: CLI.selftest === true,
        surveyRoots: CLI["survey-roots"] === true,
        anchor: CLI.anchor === true,
        viewport: CLI.viewport !== undefined ? String(CLI.viewport) : "1920x1080",
        out: CLI.out !== undefined ? resolve(String(CLI.out)) : null,
        portalsEnforce: CLI["portals-enforce"] === true,
    };
}
