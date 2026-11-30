#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-vite-warmup.mjs
// sha256: 2261456d3a7ed83bc172ae4a2f60af6879abd2ac304fd9ac00bc4d71c96bc8f4  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 本副本另含 --root 覆写，正文与上游有差异
/**
 * check-vite-warmup.mjs —— dev 热身清单失效检测门（task-189，report-only）
 *
 * ## 它解决的问题
 * `A03-xihe/packages/ui/vite.config.ts` 的 `server.warmup.clientFiles` 列了若干条路由入口模块，
 * Vite 8.3.5 在服务器启动时逐条 `warmupRequest`（源码 `dist/node/chunks/node.js:36989-37010`，
 * 搬运点 :37725，默认值 :25170 是空数组）。关键事实：`mapFiles` 对**不存在的文件不报错**，
 * `transformRequest` 只爬静态 import（:20231）。⇒ 入口模块改名或搬家后，Vite 静默少热身，
 * dev 首屏退回按需变换，而没有任何信号（task-159 实测：冷服务器 workspace 页 1436ms 里 js 占 82%）。
 * 本门就是那个缺失的信号：只判「清单里列出来的路径还在不在、是不是唯一」，**不改清单**。
 *
 * ## 判据
 * 1 解析 `clientFiles:` 后紧跟的数组字面量（手写括号配平 + 字符串提取，**禁跑 vite、禁 import 该配置**）；
 * 2 存在性口径：条目 basename 含扩展名 ⇒ 相对 `packages/ui` 直接 `fs.existsSync`；
 *   不含扩展名 ⇒ 在 `packages/ui`（含 `packages/ui/src` 前缀两种写法）下按 vue / ts 两种后缀找，
 *   0 命中或多命中都判红，多命中打印候选；
 * 3 输出行格式 `E|W <path> <reason>`；全绿打印 `OK <n> clientFiles` 且 EXIT=0，有红 EXIT=1；
 * 4 `--selftest` 夹具见文末（含「改名必红」与「双匹配必红」）。
 *
 * ## 为什么是 report-only、为什么不做成 E 阻断
 * Vite 自身不校验 `clientFiles`，改名属正常重构：清单少一条只是慢一点，不是错。
 * 若把「条目比现网少」判红，任何合法的路由重构都会被误伤 ⇒ 本门只判**路径失效**（E），
 * 跨包写法与风格问题只报 W。接线面 = `one/mise.toml` 的 `check:vite-warmup`（独立任务，不进 lint-run / validate-run）。
 *
 * ## 用法
 *   node internal/A03-xihe/scripts/check-vite-warmup.mjs              # 真树
 *   node internal/A03-xihe/scripts/check-vite-warmup.mjs --config <p> # 指定 vite.config.ts（夹具用；ui 根取其 dirname）
 *   node internal/A03-xihe/scripts/check-vite-warmup.mjs --json       # 机读
 *   node internal/A03-xihe/scripts/check-vite-warmup.mjs --selftest   # 夹具自测（临时目录，不写主检出）
 *
 * ## 诚实边界
 * 只读 `clientFiles`，不读 `optimizeDeps.entries`（那是另一套语义，Vite 会自己扫）；
 * 不判「这条路径该不该热身」（价值判断归 task-159 的读数）；
 * 不判 vite 是否真的消费了这份清单（那要跑 dev server，本门禁跑）。
 */
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { basename, dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const DEFAULT_UI_ROOT = resolve(HERE, "..", "..", "..", "A03-xihe", "packages", "ui");
const CANDIDATE_EXTS = ["vue", "ts"];

function parseArgs(argv) {
    const opt = { root: null, config: null, json: false, selftest: false };
    for (let i = 0; i < argv.length; i += 1) {
        const a = argv[i];
        if (a === "--root") opt.root = resolve(argv[(i += 1)] ?? "");
        else if (a === "--config") opt.config = argv[(i += 1)];
        else if (a === "--json") opt.json = true;
        else if (a === "--selftest") opt.selftest = true;
    }
    return opt;
}

/** 取 `clientFiles:` 后第一个数组字面量的成员（字符串），括号配平，忽略注释与嵌套数组。 */
export function extractClientFiles(text) {
    const key = text.indexOf("clientFiles:");
    if (key < 0) return { error: "没有 clientFiles 键（server.warmup 段被删或改名）", entries: [] };
    const open = text.indexOf("[", key);
    if (open < 0) return { error: "clientFiles 后面找不到数组左括号", entries: [] };
    let depth = 0;
    let close = -1;
    for (let i = open; i < text.length; i += 1) {
        const ch = text[i];
        if (ch === "[") depth += 1;
        else if (ch === "]") {
            depth -= 1;
            if (depth === 0) { close = i; break; }
        }
    }
    if (close < 0) return { error: "clientFiles 数组没有闭合括号", entries: [] };
    const body = text.slice(open + 1, close);
    const entries = [];
    const str = /(["'])(?:\\.|(?!\1)[^\\])*\1/g;
    let m;
    while ((m = str.exec(body)) !== null) entries.push(m[0].slice(1, -1));
    return { error: null, entries };
}

/** 单条存在性判定。返回 { status: "ok" | "W" | "E", path, reason } */
export function checkEntry(entry, uiRoot) {
    const raw = String(entry).trim();
    if (!raw) return { status: "E", path: raw, reason: "空条目" };
    const stripped = raw.replace(/^\.\//, "").replace(/^\//, "");
    const abs = resolve(uiRoot, stripped);
    const hasExt = /\.[A-Za-z0-9]+$/.test(basename(stripped));
    if (raw.startsWith("../")) {
        return { status: "W", path: raw, reason: "跨包路径（相对 packages/ui 之外，Vite 按 root 解析，本门不判存在性）" };
    }
    if (hasExt) {
        return existsSync(abs)
            ? { status: "ok", path: abs, reason: "" }
            : { status: "E", path: raw, reason: "文件不存在（Vite 对缺失的 clientFiles 静默跳过 ⇒ 热身失效）" };
    }
    const seen = [];
    for (const base of [abs, resolve(uiRoot, "src", stripped)]) {
        for (const ext of CANDIDATE_EXTS) {
            const cand = base + "." + ext;
            if (existsSync(cand) && !seen.includes(cand)) seen.push(cand);
        }
    }
    if (seen.length === 0) {
        return { status: "E", path: raw, reason: "无扩展名且找不到 " + CANDIDATE_EXTS.join(" / ") + " 后缀文件" };
    }
    if (seen.length > 1) {
        return { status: "E", path: raw, reason: "无扩展名但多命中 " + seen.length + " 个候选: " + seen.join(", ") };
    }
    return { status: "ok", path: seen[0], reason: "" };
}

export function runCheck(configPath) {
    const uiRoot = dirname(resolve(configPath));
    let text;
    try {
        text = readFileSync(configPath, "utf8");
    } catch (e) {
        return { exitCode: 1, rows: [{ status: "E", path: configPath, reason: "读不到配置文件: " + e.message }], count: 0 };
    }
    const { error, entries } = extractClientFiles(text);
    if (error) return { exitCode: 1, rows: [{ status: "E", path: configPath, reason: error }], count: 0 };
    if (entries.length === 0) return { exitCode: 1, rows: [{ status: "E", path: configPath, reason: "clientFiles 是空数组（热身清单被清空）" }], count: 0 };
    const rows = entries.map((e) => checkEntry(e, uiRoot));
    const dup = new Set();
    const seenEntry = new Set();
    for (const r of rows) {
        if (seenEntry.has(r.path)) { dup.add(r.path); }
        seenEntry.add(r.path);
    }
    for (const d of dup) rows.push({ status: "W", path: d, reason: "清单里重复出现" });
    const exitCode = rows.some((r) => r.status === "E") ? 1 : 0;
    return { exitCode, rows, count: entries.length };
}

function writeLines(result, configPath) {
    for (const r of result.rows) {
        if (r.status === "ok") continue;
        console.log(r.status + " " + r.path + " " + r.reason);
    }
    if (result.exitCode === 0) console.log("OK " + result.count + " clientFiles (" + configPath + ")");
}

/* ------------------------------- selftest ------------------------------- */

function fixture() {
    const dir = mkdtempSync(join(tmpdir(), "vite-warmup-"));
    const ui = join(dir, "packages", "ui");
    writeFileSync(join(dir, "README.txt"), "task-189 夹具，非主检出");
    return { dir, ui };
}

function writeConfig(ui, entries) {
    mkdirSync(ui, { recursive: true });
    const body = entries.map((e) => '                    "' + e + '",').join("\n");
    const text = "export default {\n    server: {\n        warmup: {\n            clientFiles: [\n" + body + "\n        ],\n    },\n};\n";
    writeFileSync(join(ui, "vite.config.ts"), text);
    return join(ui, "vite.config.ts");
}

function touch(p) {
    mkdirSync(dirname(p), { recursive: true });
    writeFileSync(p, "export default 1;\n");
}

async function selftest() {
    const cases = [];
    const realConfig = join(DEFAULT_UI_ROOT, "vite.config.ts");
    // ① 现网清单必须全绿（不钉死条数：清单归 task-159，本门只判「列出来的都还在」）
    const real = runCheck(realConfig);
    cases.push({
        name: "现网 clientFiles 全绿",
        pass: real.exitCode === 0 && real.count > 0,
        detail: "exit=" + real.exitCode + " count=" + real.count + (real.rows.filter((r) => r.status === "E").map((r) => " | E " + r.path + " " + r.reason).join("") || ""),
    });

    const { dir, ui } = fixture();
    try {
        touch(join(ui, "src", "main.ts"));
        touch(join(ui, "src", "views", "Real.vue"));
        touch(join(ui, "src", "Dual.vue"));
        touch(join(ui, "src", "Dual.ts"));

        // ② 改名 ⇒ 必红
        const renamed = runCheck(writeConfig(ui, ["./src/main.ts", "./src/views/Real.vue", "./src/views/NoSuchView.vue"]));
        const hitRenamed = renamed.rows.some((r) => r.status === "E" && r.path === "./src/views/NoSuchView.vue");
        cases.push({ name: "条目改名成 views/NoSuchView 必红", pass: renamed.exitCode === 1 && hitRenamed, detail: "exit=" + renamed.exitCode });

        // ③ 无扩展名且双匹配 ⇒ 必红，且要打印候选
        const dual = runCheck(writeConfig(ui, ["./src/main.ts", "./src/Dual"]));
        const hitDual = dual.rows.some((r) => r.status === "E" && /多命中/.test(r.reason) && /Dual\.vue/.test(r.reason) && /Dual\.ts/.test(r.reason));
        cases.push({ name: "无扩展名双匹配必红并打印候选", pass: dual.exitCode === 1 && hitDual, detail: "exit=" + dual.exitCode });

        // ④ 无扩展名 0 命中 ⇒ 必红
        const none = runCheck(writeConfig(ui, ["./src/Ghost"]));
        cases.push({ name: "无扩展名 0 命中必红", pass: none.exitCode === 1 && none.rows.some((r) => r.status === "E"), detail: "exit=" + none.exitCode });

        // ⑤ clientFiles 段被删 ⇒ 必红（静默失效的另一种形状）
        writeFileSync(join(ui, "vite.config.ts"), "export default { server: { port: 1 } };\n");
        const gone = runCheck(join(ui, "vite.config.ts"));
        cases.push({ name: "clientFiles 段消失必红", pass: gone.exitCode === 1, detail: "exit=" + gone.exitCode });

        // ⑥ 跨包写法 ⇒ 只 W 不阻断
        const cross = runCheck(writeConfig(ui, ["../packages/agent/something"]));
        cases.push({ name: "跨包路径只报 W 不阻断", pass: cross.exitCode === 0 && cross.rows.some((r) => r.status === "W"), detail: "exit=" + cross.exitCode });

        // ⑦ 重复条目 ⇒ 只 W 不阻断
        const dup = runCheck(writeConfig(ui, ["./src/main.ts", "./src/main.ts"]));
        cases.push({ name: "重复条目只报 W 不阻断", pass: dup.exitCode === 0 && dup.rows.some((r) => r.status === "W" && /重复/.test(r.reason)), detail: "exit=" + dup.exitCode });
    } finally {
        rmSync(dir, { recursive: true, force: true });
    }

    let failed = 0;
    for (const c of cases) {
        if (!c.pass) failed += 1;
        console.log((c.pass ? "PASS " : "FAIL ") + c.name + " [" + c.detail + "]");
    }
    console.log("[vite-warmup] selftest " + (cases.length - failed) + "/" + cases.length + " passed");
    return failed === 0 ? 0 : 1;
}

/* --------------------------------- main --------------------------------- */

const opt = parseArgs(process.argv.slice(2));
if (opt.selftest) {
    process.exit(await selftest());
} else {
    const uiRoot = opt.root ? join(opt.root, "packages", "ui") : DEFAULT_UI_ROOT;
    const configPath = resolve(opt.config ?? join(uiRoot, "vite.config.ts"));
    const result = runCheck(configPath);
    if (opt.json) {
        console.log(JSON.stringify({ config: configPath, count: result.count, exitCode: result.exitCode, rows: result.rows }, null, 2));
    } else {
        writeLines(result, configPath);
    }
    process.exit(result.exitCode);
}