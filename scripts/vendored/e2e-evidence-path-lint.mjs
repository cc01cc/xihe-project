#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/e2e-evidence-path-lint.mjs
// sha256: dcbe35fc6f8f8c8c14a788fd56ad2b8f761ac8cf660a6259995e83f13c20b363  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 本副本另含 --root 覆写，正文与上游有差异
// E2E 证据落点门 e2e-evidence-path —— 「截图/写盘目标不许依赖机器或 cwd」的机器断言。
//
// 触发事件（task-892）：`task36-readstate-fix.spec.ts:83` 用相对字面量写截图，在
// cwd=packages/ui 时把证据落进 `packages/ui/internal/...`，A03 工作树凭空多出一个
// 未跟踪目录；同类缺陷此前已复发两次（task-46 探针 OUT、机器绝对路径写盘）。
//
// 判据（只认「写盘实参位」，不按「字符串里出现盘符」粗判）：
//   E_EVIDENCE_MACHINE_ABSOLUTE  字面量以盘符 / 根路径开头（换机换盘即失效）
//   E_EVIDENCE_CWD_DEPENDENT     相对字面量，解析后落在**未被 gitignore** 的仓内路径
//   E_EVIDENCE_NOT_PERSISTED     相对字面量，解析后落在被忽略路径或跨出仓根
//   E_STRAY_EVIDENCE_DIR         `packages/ui/internal/` 存在（错位落点残留目录）
//
// 退出码：0 干净 / 1 新命中或 stray / 2 用法或环境错误（判不了 ≠ 通过）。

import { spawnSync } from "node:child_process";
import { existsSync, readFileSync, readdirSync, statSync, writeFileSync } from "node:fs";
import { dirname, isAbsolute, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
export const DEFAULT_BASELINE = resolve(HERE, "e2e-evidence-path-baseline.txt");

function gitOut(args, cwd) {
    const r = spawnSync("git", ["-C", cwd, ...args], { encoding: "utf8", timeout: 20000, windowsHide: true });
    return r.error || r.status !== 0 ? null : r.stdout.trim();
}

function isA03Checkout(root) {
    return Boolean(root) && existsSync(join(root, "packages", "control-plane"));
}

/**
 * 默认仓库根解析：先看 **cwd 所在 git 工作树**（worktree 的 `.git` 是指针文件，
 * 交给 `git rev-parse` 解析，不假设 `<root>/.git` 是目录）；cwd 不是 A03 检出时，
 * 再从本脚本所在仓的 `--git-common-dir` 回到主 checkout 的 `A03-xihe`。
 */
export function resolveDefaultRepo({ cwd = process.cwd(), here = HERE } = {}) {
    const cwdToplevel = gitOut(["rev-parse", "--path-format=absolute", "--show-toplevel"], cwd);
    const cwdCommon = gitOut(["rev-parse", "--path-format=absolute", "--git-common-dir"], cwd);
    if (isA03Checkout(cwdToplevel)) {
        return { repo: cwdToplevel, source: "cwd-toplevel", commonDir: cwdCommon };
    }
    const hereCommon = gitOut(["rev-parse", "--path-format=absolute", "--git-common-dir"], here);
    if (hereCommon) {
        const candidate = resolve(dirname(hereCommon), "A03-xihe");
        if (isA03Checkout(candidate)) {
            return { repo: candidate, source: "git-common-dir", commonDir: hereCommon };
        }
    }
    return { repo: null, source: "unresolved", commonDir: null };
}

const RESOLVED_REPO = resolveDefaultRepo();
export const DEFAULT_REPO =
    (process.env.XIHE_A03_ROOT ? resolve(process.env.XIHE_A03_ROOT) : null) ??
    RESOLVED_REPO.repo ??
    resolve(HERE, "../../../A03-xihe");

export const EXIT = Object.freeze({ CLEAN: 0, VIOLATION: 1, USAGE: 2 });
export const CODE = Object.freeze({
    MACHINE_ABSOLUTE: "E_EVIDENCE_MACHINE_ABSOLUTE",
    CWD_DEPENDENT: "E_EVIDENCE_CWD_DEPENDENT",
    NOT_PERSISTED: "E_EVIDENCE_NOT_PERSISTED",
    STRAY: "E_STRAY_EVIDENCE_DIR",
    USAGE: "E_USAGE",
    GIT: "E_GIT",
});

/** 写盘族：screenshot 读 `path:` 属性，其余读第一实参。 */
export const WRITE_FNS = Object.freeze(["screenshot", "writeFileSync", "mkdirSync", "renameSync", "copyFile"]);
export const SCAN_DIRS = Object.freeze(["packages/ui/e2e", "e2e"]);
/** Playwright 的 cwd：相对截图/写盘路径按这里解析。 */
export const PLAYWRIGHT_CWD = "packages/ui";
export const STRAY_DIR = "packages/ui/internal";

const SOURCE_RE = /\.(?:ts|mjs|js)$/;
const ABSOLUTE_RE = /^(?:[A-Za-z]:[\\/]|\\\\|\/)/;

function toPosix(p) {
    return String(p || "").replace(/\\/g, "/");
}

/** 注释与字符串内容等长空白化（保留换行）：用于找「真正的代码调用点」。 */
function maskNonCode(text) {
    const out = text.split("");
    let state = "normal";
    for (let i = 0; i < text.length; i += 1) {
        const ch = text[i];
        const next = text[i + 1];
        if (state === "normal") {
            if (ch === "/" && next === "/") { state = "line"; out[i] = " "; out[i + 1] = " "; i += 1; continue; }
            if (ch === "/" && next === "*") { state = "block"; out[i] = " "; out[i + 1] = " "; i += 1; continue; }
            if (ch === "'") { state = "single"; out[i] = " "; continue; }
            if (ch === '"') { state = "double"; out[i] = " "; continue; }
            if (ch === "`") { state = "template"; out[i] = " "; continue; }
            continue;
        }
        if (state === "line") {
            if (ch === "\n") state = "normal";
            else out[i] = " ";
            continue;
        }
        if (state === "block") {
            if (ch === "*" && next === "/") { out[i] = " "; out[i + 1] = " "; i += 1; state = "normal"; continue; }
            if (ch !== "\n") out[i] = " ";
            continue;
        }
        if (state === "single" || state === "double") {
            if (ch === "\\") { out[i] = " "; if (i + 1 < out.length) out[i + 1] = " "; i += 1; continue; }
            if ((state === "single" && ch === "'") || (state === "double" && ch === '"')) { out[i] = " "; state = "normal"; continue; }
            if (ch !== "\n") out[i] = " ";
            continue;
        }
        if (state === "template") {
            if (ch === "\\") { out[i] = " "; if (i + 1 < out.length) out[i + 1] = " "; i += 1; continue; }
            if (ch === "`") { out[i] = " "; state = "normal"; continue; }
            if (ch !== "\n") out[i] = " ";
        }
    }
    return out.join("");
}

function findMatchingParen(text, open) {
    let depth = 0;
    let state = "normal";
    for (let i = open; i < text.length; i += 1) {
        const ch = text[i];
        const next = text[i + 1];
        if (state === "normal") {
            if (ch === "/" && next === "/") { state = "line"; i += 1; continue; }
            if (ch === "/" && next === "*") { state = "block"; i += 1; continue; }
            if (ch === "'") { state = "single"; continue; }
            if (ch === '"') { state = "double"; continue; }
            if (ch === "`") { state = "template"; continue; }
            if (ch === "(") depth += 1;
            else if (ch === ")") {
                depth -= 1;
                if (depth === 0) return i;
            }
            continue;
        }
        if (state === "line") { if (ch === "\n") state = "normal"; continue; }
        if (state === "block") { if (ch === "*" && next === "/") { state = "normal"; i += 1; } continue; }
        if (state === "single" || state === "double") {
            if (ch === "\\") { i += 1; continue; }
            if ((state === "single" && ch === "'") || (state === "double" && ch === '"')) state = "normal";
            continue;
        }
        if (state === "template") {
            if (ch === "\\") { i += 1; continue; }
            if (ch === "`") state = "normal";
        }
    }
    return -1;
}

/** 从 idx 起取一个字符串/模板字面量；表达式返回 null。 */
function extractLiteral(text, idx) {
    let i = idx;
    while (i < text.length && /\s/.test(text[i])) i += 1;
    const quote = text[i];
    if (quote !== '"' && quote !== "'" && quote !== "`") return null;
    let value = "";
    let interpolated = false;
    for (let j = i + 1; j < text.length; j += 1) {
        const ch = text[j];
        if (ch === "\\") { value += text[j + 1] ?? ""; j += 1; continue; }
        if (ch === quote) return { kind: interpolated ? "template" : "literal", value, start: i };
        if (quote === "`" && ch === "$" && text[j + 1] === "{") { interpolated = true; }
        value += ch;
    }
    return null;
}

function lineAt(text, offset) {
    return (text.slice(0, offset).match(/\n/g) ?? []).length + 1;
}

/** 抽取一个文件里的写盘目标（只看调用点实参位）。 */
export function scanText(text) {
    const masked = maskNonCode(text);
    const hits = [];
    const callRe = /\b([A-Za-z_$][\w$]*)\s*\(/g;
    for (const m of masked.matchAll(callRe)) {
        const name = m[1];
        if (!WRITE_FNS.includes(name)) continue;
        const open = masked.indexOf("(", m.index);
        if (open < 0) continue;
        const close = findMatchingParen(text, open);
        if (close < 0) continue;
        const args = text.slice(open + 1, close);
        if (name === "screenshot") {
            const pathRe = /\bpath\s*:/g;
            const pm = pathRe.exec(maskNonCode(args));
            if (!pm) continue;
            const valueIdx = open + 1 + pm.index + pm[0].length;
            const lit = extractLiteral(text, valueIdx);
            if (!lit) continue;
            hits.push({ fn: name, kind: lit.kind, value: lit.value, line: lineAt(text, lit.start) });
            continue;
        }
        const lit = extractLiteral(text, open + 1);
        if (!lit) continue;
        hits.push({ fn: name, kind: lit.kind, value: lit.value, line: lineAt(text, lit.start) });
    }
    return hits;
}

function listFiles(root) {
    if (!existsSync(root)) return [];
    return readdirSync(root).flatMap((name) => {
        if (name === "node_modules") return [];
        const p = join(root, name);
        if (statSync(p).isDirectory()) return listFiles(p);
        return SOURCE_RE.test(name) ? [p] : [];
    });
}

function gitIgnored(repo, repoRel) {
    const r = spawnSync("git", ["-C", repo, "check-ignore", "-q", "--", repoRel], { encoding: "utf8" });
    if (r.error) return { ok: false, reason: String(r.error.code || r.error.message || r.error) };
    if (r.status === 0) return { ok: true, ignored: true };
    if (r.status === 1) return { ok: true, ignored: false };
    return { ok: false, reason: "git check-ignore exit " + r.status + "：" + String(r.stderr || "").trim() };
}

/** 判一个相对字面量的落点。返回 finding 或 null（允许形态）。 */
export function classifyRelative({ repo, fileRepoRel, value }) {
    const target = resolve(repo, PLAYWRIGHT_CWD, value);
    const repoRel = toPosix(relative(repo, target));
    const inside = repoRel !== "" && !repoRel.startsWith("../") && !isAbsolute(repoRel);
    if (!inside) {
        return {
            code: CODE.NOT_PERSISTED,
            file: fileRepoRel,
            landing: value,
            reason: "跨出 A03 仓根，证据不会入库（解析为 " + toPosix(target) + "）",
        };
    }
    const ig = gitIgnored(repo, repoRel);
    if (!ig.ok) return { code: CODE.GIT, file: fileRepoRel, landing: value, reason: ig.reason };
    if (ig.ignored) {
        return {
            code: CODE.NOT_PERSISTED,
            file: fileRepoRel,
            landing: value,
            reason: "落在被 gitignore 的路径（" + repoRel + "）：用例绿了但证据不会入库",
        };
    }
    return {
        code: CODE.CWD_DEPENDENT,
        file: fileRepoRel,
        landing: value,
        reason: "相对 cwd 解析到未被忽略的仓内路径（" + repoRel + "）：会污染工作树",
    };
}

export function scanRepo({ repo = DEFAULT_REPO, scanDirs = SCAN_DIRS } = {}) {
    const findings = [];
    let scannedFiles = 0;
    let callSites = 0;
    const judgeErrors = [];
    for (const dir of scanDirs) {
        const abs = resolve(repo, dir);
        for (const file of listFiles(abs)) {
            scannedFiles += 1;
            const text = readFileSync(file, "utf8");
            const fileRepoRel = toPosix(relative(repo, file));
            for (const hit of scanText(text)) {
                callSites += 1;
                if (hit.kind === "template") {
                    const prefix = hit.value.split("${")[0];
                    if (ABSOLUTE_RE.test(prefix)) {
                        findings.push({
                            code: CODE.MACHINE_ABSOLUTE,
                            file: fileRepoRel,
                            line: hit.line,
                            landing: hit.value,
                            reason: "机器绝对路径（模板串里的盘符硬编码，换机/换盘即静默不落盘）",
                        });
                    }
                    continue;
                }
                if (hit.kind !== "literal") continue;
                if (ABSOLUTE_RE.test(hit.value)) {
                    findings.push({
                        code: CODE.MACHINE_ABSOLUTE,
                        file: fileRepoRel,
                        line: hit.line,
                        landing: hit.value,
                        reason: "机器绝对路径（换机/换盘即静默不落盘）",
                    });
                    continue;
                }
                const rel = classifyRelative({ repo, fileRepoRel, value: hit.value });
                if (!rel) continue;
                if (rel.code === CODE.GIT) { judgeErrors.push(rel); continue; }
                rel.line = hit.line;
                findings.push(rel);
            }
        }
    }
    if (existsSync(resolve(repo, STRAY_DIR))) {
        findings.push({
            code: CODE.STRAY,
            file: STRAY_DIR,
            line: 0,
            landing: "directory exists",
            reason: "错位落点残留目录（未被 gitignore，会以未跟踪状态污染 git status）",
        });
    }
    return { findings, scannedFiles, callSites, judgeErrors };
}

export function baselineKey(f) {
    return f.file + ":" + f.line + " " + f.code;
}

export function parseBaseline(text) {
    const keys = new Set();
    for (const raw of String(text || "").split(/\r?\n/)) {
        const line = raw.trim();
        if (!line || line.startsWith("#")) continue;
        const m = /^(\S+):(\d+)\s+(\S+)/.exec(line);
        if (!m) continue;
        keys.add(m[1] + ":" + m[2] + " " + m[3]);
    }
    return keys;
}

export function lint({ repo = DEFAULT_REPO, baselinePath = DEFAULT_BASELINE, scanDirs = SCAN_DIRS } = {}) {
    const scan = scanRepo({ repo, scanDirs });
    const baseline = existsSync(baselinePath)
        ? parseBaseline(readFileSync(baselinePath, "utf8"))
        : new Set();
    const current = new Set();
    const fresh = [];
    const baselined = [];
    for (const f of scan.findings) {
        if (f.code === CODE.STRAY) { fresh.push(f); continue; }
        const key = baselineKey(f);
        current.add(key);
        if (baseline.has(key)) baselined.push(f);
        else fresh.push(f);
    }
    const stale = [...baseline].filter((k) => !current.has(k));
    return { ...scan, baseline, fresh, baselined, stale };
}

function formatFinding(f) {
    return f.file + ":" + f.line + "  " + f.code + "  " + f.landing + (f.reason ? "  — " + f.reason : "");
}

function writeBaseline(path, findings) {
    const lines = [
        "# e2e 证据落点基线（只减不增）：file:line CODE landing",
        "# 由 `node internal/A03-xihe/scripts/e2e-evidence-path-lint.mjs --update-baseline` 生成；",
        "# 修掉一处就重跑 --update-baseline 让基线收缩，不允许手工新增行。",
        "",
        ...findings
            .filter((f) => f.code !== CODE.STRAY)
            .map((f) => f.file + ":" + f.line + "  " + f.code + "  " + f.landing)
            .sort(),
    ];
    writeFileSync(path, lines.join("\n") + "\n", "utf8");
}

export function usage() {
    return [
        "用法: node internal/A03-xihe/scripts/e2e-evidence-path-lint.mjs [--repo <A03 检出>] [--baseline <path>] [--json] [--update-baseline] [--self-test]",
        "",
        "判据：只扫 packages/ui/e2e/** 与 e2e/** 的 screenshot({path}) / writeFileSync / mkdirSync / renameSync / copyFile 实参位。",
        "  E_EVIDENCE_MACHINE_ABSOLUTE  盘符/根路径字面量",
        "  E_EVIDENCE_CWD_DEPENDENT     相对字面量解析到未被忽略的仓内路径（会污染工作树）",
        "  E_EVIDENCE_NOT_PERSISTED     相对字面量解析到被忽略路径或跨出仓根（证据不会入库）",
        "  E_STRAY_EVIDENCE_DIR         packages/ui/internal/ 目录存在",
        "",
        "存量基线只减不增：新命中 exit 1；基线里已修掉的条目报 stale（WARN），用 --update-baseline 收缩。",
        "退出码：0 干净 / 1 新命中或 stray / 2 用法或环境错误",
    ].join("\n");
}

function parseArgs(argv) {
    const out = { repo: DEFAULT_REPO, baselinePath: DEFAULT_BASELINE, json: false, updateBaseline: false, selfTest: false, help: false };
    for (let i = 0; i < argv.length; i += 1) {
        const a = argv[i];
        if (a === "--json") out.json = true;
        else if (a === "--update-baseline") out.updateBaseline = true;
        else if (a === "--self-test") out.selfTest = true;
        else if (a === "--help" || a === "-h") out.help = true;
        else if (a === "--root" || a === "--repo" || a === "--baseline") {
            const v = argv[i + 1];
            if (!v || v.startsWith("--")) return { error: a + " 缺少取值" };
            if (a === "--root" || a === "--repo") out.repo = resolve(v);
            else out.baselinePath = resolve(v);
            i += 1;
        } else return { error: "未知参数：" + a };
    }
    return out;
}

function main() {
    const args = parseArgs(process.argv.slice(2));
    if (args.error) { console.error("[e2e-evidence-path] " + CODE.USAGE + " " + args.error + "\n" + usage()); return EXIT.USAGE; }
    if (args.help) { console.log(usage()); return EXIT.CLEAN; }
    if (args.selfTest) { console.error("[e2e-evidence-path] " + CODE.USAGE + " 自测请看 e2e-evidence-path-lint.test.mjs（node --test）"); return EXIT.USAGE; }
    if (!existsSync(args.repo)) {
        console.error("[e2e-evidence-path] " + CODE.USAGE + " 仓库路径不存在：" + args.repo);
        return EXIT.USAGE;
    }
    const probe = spawnSync("git", ["-C", args.repo, "rev-parse", "--is-inside-work-tree"], { encoding: "utf8" });
    if (probe.status !== 0) {
        console.error("[e2e-evidence-path] " + CODE.GIT + " 不是 git 仓库：" + args.repo);
        return EXIT.USAGE;
    }
    const r = lint({ repo: args.repo, baselinePath: args.baselinePath });
    if (r.judgeErrors.length) {
        for (const e of r.judgeErrors) console.error("[e2e-evidence-path] " + CODE.GIT + " " + formatFinding(e));
        return EXIT.USAGE;
    }
    if (args.updateBaseline) {
        writeBaseline(args.baselinePath, r.findings);
        console.log("[e2e-evidence-path] 基线已写 " + args.baselinePath + "（" + r.findings.filter((f) => f.code !== CODE.STRAY).length + " 条）");
    }
    const ok = r.fresh.length === 0;
    if (args.json) {
        console.log(JSON.stringify({
            ok,
            repo: args.repo,
            scannedFiles: r.scannedFiles,
            callSites: r.callSites,
            findings: r.findings.length,
            new: r.fresh.map((f) => ({ code: f.code, file: f.file, line: f.line, landing: f.landing, reason: f.reason })),
            baselined: r.baselined.length,
            stale: r.stale,
        }, null, 2));
    } else {
        console.log("[e2e-evidence-path] 扫描 " + r.scannedFiles + " 文件 / 写盘调用 " + r.callSites + " ⇒ 命中 " + r.findings.length + "（基线 " + r.baselined.length + " / 新增 " + r.fresh.length + "）");
        for (const f of r.fresh) console.log("   ✗ " + formatFinding(f));
        for (const s of r.stale) console.log("   · stale（已修掉，跑 --update-baseline 收缩）：" + s);
        if (ok) console.log("[e2e-evidence-path] PASS（exit 0）");
        else console.log("[e2e-evidence-path] FAIL 新增 " + r.fresh.length + " 条（exit 1）");
    }
    return ok ? EXIT.CLEAN : EXIT.VIOLATION;
}

const invokedDirectly = process.argv[1] && resolve(process.argv[1]) === resolve(fileURLToPath(import.meta.url));
if (invokedDirectly) process.exit(main());
