import { describe, expect, it } from "vitest";
import fs from "node:fs";
import { fileURLToPath } from "node:url";
import ts from "typescript";

import { messages } from "../index";
import { SUPPORTED_LOCALES } from "../locales";
import {
    FOLD_COPY_PATH_PATTERN,
    findInternalTerms,
    INTERNAL_TERM_COPY_EXCEPTIONS,
    INTERNAL_TERM_FAMILIES,
    INTERNAL_TERM_WHITELIST,
    validateCopyExceptions,
    validateWhitelist,
} from "../../lib/userTerminology";

/**
 * 用户可见文案不得泄漏内部词汇。
 *
 * <p>扫面三处：两种 locale 的**每一个文案值**（不含注释与键名），以及
 * `src/lib/errorMessages.ts` 与 `src/composables/api/_errors.ts` 里的**字符串字面量**。</p>
 *
 * <p><b>为什么是测试而不是独立脚本</b>：曾有一道普查脚本做同一件事，
 * 但它要先起 Vite 的 `ssrLoadModule` 拿 TypeScript 编译器，再自写一层扫描/白名单/例外判定。
 * 判据本身（词表、白名单、例外）都在 `src/lib/userTerminology.ts` 里，测试直接读那份 SSOT 即可，
 * 编译器换成 `ts.createSourceFile` 这种稳定入口 —— 少一套运行设施，判据一条不少。</p>
 *
 * <p><b>防假绿</b>：空扫面（没有 locale、没有文案、没取到字面量）一律算失败；并把「已知内部词必须
 * 被抓到」写成反向用例，避免词表坏了而门永远绿。</p>
 */

/** 扫描错误文案的两个源文件（相对本 spec 的路径解析，避免依赖 cwd）。 */
const COPY_SOURCES = [
    { location: "errorMessages", relative: "../../lib/errorMessages.ts" },
    { location: "_errors", relative: "../../composables/api/_errors.ts" },
] as const;

interface CopyCandidate {
    /** 白名单/例外按「去掉 locale 前缀」的路径对齐。 */
    path: string;
    locale?: string;
    location?: string;
    text: string;
}

function flatten(node: unknown, path: string[]): Array<{ path: string; value: string }> {
    if (typeof node === "string") {
        return [{ path: path.join("."), value: node }];
    }
    if (Array.isArray(node)) {
        return node.flatMap((item, index) => flatten(item, [...path, String(index)]));
    }
    if (node && typeof node === "object") {
        return Object.entries(node as Record<string, unknown>).flatMap(([key, value]) =>
            flatten(value, [...path, key]),
        );
    }
    return [];
}

/**
 * 只取**字符串字面量**（含无插值模板）：注释与标识符不进扫描面 —— 注释里写「读面」是合法的，
 * 出现在用户文案里才不合法。AST 走查比正则剥注释可靠（正则会被模板与转义骗）。
 */
function collectStringLiterals(filePath: string): string[] {
    const sourceText = fs.readFileSync(filePath, "utf8");
    const source = ts.createSourceFile(filePath, sourceText, ts.ScriptTarget.Latest, true);
    const out: string[] = [];
    const visit = (node: ts.Node): void => {
        if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) {
            out.push(node.text);
        } else if (ts.isTemplateExpression(node)) {
            // 模板插值：逐段取（插值表达式本身不是文案）。
            out.push(node.head.text);
            for (const span of node.templateSpans) out.push(span.literal.text);
        }
        ts.forEachChild(node, visit);
    };
    visit(source);
    return out;
}

/**
 * 一条候选文案 → 内部词命中。诊断面（`technical-details` 或路径里带 technical/diagnostic/raw）
 * 允许白名单豁免，**主文案**只允许逐条精确例外（path + family + 命中词三者同时相等），
 * 这样一条宽正则永远不能豁免整个文件。
 */
function evaluateCandidates(candidates: readonly CopyCandidate[]) {
    const foldedPaths = new Set(
        candidates
            .filter(
                (candidate) =>
                    candidate.location === "technical-details" ||
                    FOLD_COPY_PATH_PATTERN.test(candidate.path),
            )
            .map((candidate) => candidate.path),
    );
    const allowed = new Set(
        INTERNAL_TERM_WHITELIST.map((entry) => `${entry.path}::${entry.family}`),
    );
    const excepted = new Set(
        INTERNAL_TERM_COPY_EXCEPTIONS.map(
            (entry) => `${entry.path}::${entry.family}::${entry.match}`,
        ),
    );

    const failures: string[] = [];
    let whitelisted = 0;
    let excused = 0;
    for (const candidate of candidates) {
        for (const hit of findInternalTerms(candidate.text)) {
            const key = `${candidate.path}::${hit.family}`;
            if (foldedPaths.has(candidate.path) && allowed.has(key)) {
                whitelisted += 1;
                continue;
            }
            if (excepted.has(`${candidate.path}::${hit.family}::${hit.match}`)) {
                excused += 1;
                continue;
            }
            failures.push(
                `[${candidate.locale ?? "copy"}] ${candidate.path}: ${hit.family} → ${hit.match} ` +
                    `in "${candidate.text}"`,
            );
        }
    }
    return { failures, whitelisted, excused };
}

const localeCandidates: CopyCandidate[] = Object.entries(
    messages as Record<string, unknown>,
).flatMap(([locale, tree]) =>
    flatten(tree, []).map((entry) => ({ path: entry.path, locale, text: entry.value })),
);

const copyCandidates: CopyCandidate[] = COPY_SOURCES.flatMap((source) =>
    collectStringLiterals(fileURLToPath(new URL(source.relative, import.meta.url))).map((text) => ({
        path: source.location,
        location: source.location,
        text,
    })),
);

describe("用户文案词表门：内部词汇不得进用户可见文案", () => {
    it("扫面非空（空扫面是假绿）", () => {
        expect([...SUPPORTED_LOCALES]).toHaveLength(2);
        expect(Object.keys(messages)).toEqual([...SUPPORTED_LOCALES]);
        for (const locale of SUPPORTED_LOCALES) {
            const count = localeCandidates.filter((entry) => entry.locale === locale).length;
            expect(count).toBeGreaterThan(500);
        }
        // 错误文案字面量必须真的取到：取不到说明 AST 走查或路径解析坏了。
        expect(copyCandidates.length).toBeGreaterThan(20);
    });

    it("词表与白名单/例外自身必须自洽（免得守则本身先坏掉）", () => {
        expect(INTERNAL_TERM_FAMILIES.length).toBeGreaterThan(20);
        expect(validateWhitelist(INTERNAL_TERM_WHITELIST)).toEqual([]);
        expect(validateCopyExceptions(INTERNAL_TERM_COPY_EXCEPTIONS)).toEqual([]);
    });

    it("两种 locale 的全部文案 + 两处错误文案字面量都不含内部词汇", () => {
        const { failures } = evaluateCandidates([...localeCandidates, ...copyCandidates]);
        expect(failures, failures.join("\n")).toEqual([]);
    });

    it("反向自检：已知内部词必须被判中（否则上一条可能恒真）", () => {
        const probe = findInternalTerms("这里显示读面派生值");
        expect(probe.map((hit) => hit.family)).toContain("read_face");
        expect(probe.map((hit) => hit.family)).toContain("derived_value");
        // 占位符里的标识符不是渲染文案。
        expect(findInternalTerms("授权给 {principal} 使用")).toEqual([]);
        // 精确例外只豁免列出的那一条，换个词就照样红。
        const exceptedOnly = evaluateCandidates([
            {
                path: "onboarding.providerWizardMcpRuntimeChecking",
                text: "正在检查 Node.js 运行时",
            },
            { path: "other.path", text: "正在检查 Node.js 运行时" },
        ]);
        expect(exceptedOnly.failures).toHaveLength(1);
        expect(exceptedOnly.excused).toBe(1);
    });
});
