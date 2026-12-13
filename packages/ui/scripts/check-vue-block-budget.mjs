/**
 * check-vue-block-budget —— `.vue` 的**按块**行数预算（对应 ESLint 的 `vue/max-lines-per-block`）。
 *
 * <p>为什么需要它：oxlint 对 `.vue`/`.svelte`/`.astro` 只抽 `<script>` 块进 lint 引擎
 * （官方文档「Framework files … by linting only their `<script>` blocks」，
 * 源码 `crates/oxc_linter/src/loader/partial_loader/mod.rs`），模板与样式块**完全不进分析**，
 * 所以 `max-lines` 只能管脚本。ESLint 生态的对应做法是 `vue/max-lines-per-block`：
 * 给 `script` / `template` / `style` 分别设预算，而不是拿文件物理行数当判据
 * （SFC 里三种语言混算，物理行随模板缩进与属性换行膨胀，阈值不稳）。</p>
 *
 * <p>本门只补 oxlint 缺的那两块预算：`<template>` ≤ 500 行、每个 `<style>` 块 ≤ 300 行。
 * 脚本预算仍由 oxlint `max-lines`（500 / 测试 800）负责，两者合起来等于「按块约束」。
 * 计行跳过纯空白行（对应 `skipBlankLines: true`）。</p>
 *
 * 用法：node scripts/check-vue-block-budget.mjs [--verbose]
 * 退出码：0 通过；1 超限；2 环境错误（扫描集为空）。
 */

import fs from "node:fs";
import path from "node:path";

const HERE = import.meta.dirname;
const SRC_ROOT = path.resolve(HERE, "../src");
const TEMPLATE_MAX = 500;
const STYLE_MAX = 300;
const EXIT = { OK: 0, FAIL: 1, ENV: 2 };

const verbose = process.argv.includes("--verbose");

function walkVue(dir, out = []) {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
        if (entry.name === "node_modules" || entry.name.startsWith(".")) continue;
        const abs = path.join(entry.parentPath ?? entry.path, entry.name);
        if (entry.isDirectory()) walkVue(abs, out);
        else if (entry.name.endsWith(".vue")) out.push(abs);
    }
    return out;
}

/** 按行扫描抽取块；返回 [{ kind, start, end }] 的 0-based 行号区间（含块内内容）。 */
function extractBlocks(lines) {
    const blocks = [];
    const openIndex = (prefix, from = 0) => {
        for (let i = from; i < lines.length; i += 1) {
            if (lines[i].trimStart().startsWith(prefix)) return i;
        }
        return -1;
    };
    // template：从首个 <template…> 到最后一个 </template>（嵌套 slot 模板会把中间的同名闭合算进去）
    const templateStart = openIndex("<template");
    if (templateStart >= 0) {
        let templateEnd = -1;
        for (let i = lines.length - 1; i > templateStart; i -= 1) {
            if (lines[i].includes("</template>")) {
                templateEnd = i;
                break;
            }
        }
        if (templateEnd > templateStart) {
            blocks.push({ kind: "template", start: templateStart + 1, end: templateEnd - 1 });
        }
    }
    // style：每对 <style…> … </style>
    let cursor = 0;
    while (cursor < lines.length) {
        const start = openIndex("<style", cursor);
        if (start < 0) break;
        let end = -1;
        for (let i = start; i < lines.length; i += 1) {
            if (lines[i].includes("</style>")) {
                end = i;
                break;
            }
        }
        if (end < 0) break;
        blocks.push({ kind: "style", start: start + 1, end: end - 1 });
        cursor = end + 1;
    }
    return blocks;
}

function countNonBlank(lines, block) {
    let count = 0;
    for (let i = block.start; i <= block.end; i += 1) {
        if (lines[i].trim() !== "") count += 1;
    }
    return count;
}

function main() {
    if (!fs.existsSync(SRC_ROOT)) {
        console.error("[vue-block] 找不到 src/ 目录");
        process.exit(EXIT.ENV);
    }
    const files = walkVue(SRC_ROOT);
    if (files.length === 0) {
        console.error("[vue-block] 扫描集为空——空集不等于通过");
        process.exit(EXIT.ENV);
    }

    const violations = [];
    let maxTemplate = { lines: 0, file: "-" };
    let maxStyle = { lines: 0, file: "-" };
    let styleBlocks = 0;
    let templateBlocks = 0;

    for (const abs of files) {
        const rel = path.relative(path.resolve(HERE, ".."), abs).replace(/\\/g, "/");
        const lines = fs.readFileSync(abs, "utf8").split("\n");
        for (const block of extractBlocks(lines)) {
            const count = countNonBlank(lines, block);
            if (block.kind === "template") {
                templateBlocks += 1;
                if (count > maxTemplate.lines) maxTemplate = { lines: count, file: rel };
                if (count > TEMPLATE_MAX) {
                    violations.push(`${rel} <template> ${count} > ${TEMPLATE_MAX}`);
                }
            } else {
                styleBlocks += 1;
                if (count > maxStyle.lines) maxStyle = { lines: count, file: rel };
                if (count > STYLE_MAX) {
                    violations.push(`${rel} <style> ${count} > ${STYLE_MAX}`);
                }
            }
        }
    }

    if (verbose) {
        console.log(
            `[vue-block] template 块=${templateBlocks} style 块=${styleBlocks} ` +
                `最大模板=${maxTemplate.lines}(${maxTemplate.file}) 最大样式=${maxStyle.lines}(${maxStyle.file})`,
        );
    }

    if (violations.length > 0) {
        console.error(
            `[vue-block] FAIL scanned=${files.length} files：${violations.length} 个块超限`,
        );
        for (const row of violations.slice(0, 50)) console.error(`  x ${row}`);
        process.exit(EXIT.FAIL);
    }

    console.log(
        `[vue-block] PASS scanned=${files.length} files：<template> ≤ ${TEMPLATE_MAX} 行、` +
            `每个 <style> 块 ≤ ${STYLE_MAX} 行（跳空行），最大模板 ${maxTemplate.lines} 行`,
    );
}

main();
