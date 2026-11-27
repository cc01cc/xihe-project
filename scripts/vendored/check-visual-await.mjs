#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-visual-await.mjs
// sha256: 3ec57ce424b0a45eff71c418ed0aeaad2768f379364f80bbca3d376b846d57e7  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * check-visual-await.mjs — 禁止裸调用 `expectPlatformScreenshot`（必须 await）。
 *
 * 背景（2026-11-22 run6 实测）：`e2e/helpers/visual.ts` 的 `expectPlatformScreenshot`
 * 是 async，非 Linux 分支里会 `test.skip(true, …)`。没 await 时：
 *   - win32：test.skip 变成**未处理拒绝** ⇒ 用例被记 failed（run6 里 6 条 plan-0602 全红）；
 *   - linux：浮空 Promise 不会打断断言 ⇒ **截图断言被吞掉 = 假绿**。
 * 同一行代码在两个平台上是两种错误方向，所以必须机械禁止。
 *
 * 用法：
 *   node internal/A03-xihe/scripts/check-visual-await.mjs
 *   node internal/A03-xihe/scripts/check-visual-await.mjs --root <one 根>
 *
 * 判据：任何 `expectPlatformScreenshot(` 调用点前不得缺少 `await `；
 * 允许的行：import/export 语句、注释、定义（`function`/`=>`）。
 * 退出码：0 = 无裸调用；1 = 有裸调用（逐行打印 file:line）；2 = 路径/参数错误。
 */
import { readdirSync, readFileSync, statSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const ONE_ROOT = resolve(HERE, "../../..");
const CALL = "expectPlatformScreenshot";

export function scanFile(text) {
    const hits = [];
    const lines = text.split(/\r?\n/);
    lines.forEach((line, index) => {
        const trimmed = line.trim();
        if (!trimmed.includes(`${CALL}(`)) return;
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) return;
        if (/^(import|export)\b/.test(trimmed)) return;
        if (/^(async\s+)?function\b/.test(trimmed)) return;
        if (new RegExp(`(export\\s+)?(const|let|var)\\s+${CALL}`).test(trimmed)) return;
        if (trimmed.includes(`await ${CALL}(`)) return;
        // 形如 `await Promise.all([...])` 里出现的也算已 await —— 保守起见只认前缀 await。
        hits.push({ line: index + 1, text: trimmed });
    });
    return hits;
}

function walk(dir, out) {
    for (const name of readdirSync(dir)) {
        const full = join(dir, name);
        const stat = statSync(full);
        if (stat.isDirectory()) {
            if (name === "node_modules" || name === "test-results") continue;
            walk(full, out);
        } else if (/\.(ts|mts|js|mjs)$/.test(name)) {
            out.push(full);
        }
    }
}

export function scanTree(e2eDir) {
    const files = [];
    walk(e2eDir, files);
    const findings = [];
    for (const file of files) {
        for (const hit of scanFile(readFileSync(file, "utf8"))) {
            findings.push({ file, line: hit.line, text: hit.text });
        }
    }
    return findings;
}

function parseArgs(argv) {
    const opts = { root: ONE_ROOT };
    for (let i = 0; i < argv.length; i += 1) {
        if (argv[i] === "--root") {
            opts.root = resolve(argv[i + 1]);
            i += 1;
        } else if (argv[i] === "--help" || argv[i] === "-h") {
            opts.help = true;
        } else {
            throw new Error(`未知参数：${argv[i]}`);
        }
    }
    return opts;
}

function main() {
    let opts;
    try {
        opts = parseArgs(process.argv.slice(2));
    } catch (err) {
        console.error(`[visual-await] ${err.message}`);
        return 2;
    }
    if (opts.help) {
        console.log("usage: check-visual-await.mjs [--root <one 根>]");
        return 0;
    }
    const e2eDir = join(opts.root, "A03-xihe", "packages", "ui", "e2e");
    let findings;
    try {
        findings = scanTree(e2eDir);
    } catch (err) {
        console.error(`[visual-await] 扫描失败：${err.message}`);
        return 2;
    }
    if (!findings.length) {
        console.log("[visual-await] OK 无裸调用 expectPlatformScreenshot");
        return 0;
    }
    console.error(`[visual-await] FAIL ${findings.length} 处 expectPlatformScreenshot 缺少 await：`);
    for (const item of findings) {
        console.error(`  ${relative(opts.root, item.file).replace(/\\/g, "/")}:${item.line}  ${item.text}`);
    }
    return 1;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    process.exitCode = main();
}
