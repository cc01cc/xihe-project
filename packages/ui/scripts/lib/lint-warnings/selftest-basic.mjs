/**
 * lint-warnings 自检 ①–⑧（旧链计数/渲染）。
 *
 * <p>由 `check-lint-warnings.mjs` 拆分而来。
 */
import { readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { parseOxlintJson } from "./core.mjs";
import { grownFamilies, renderReport, summarize } from "./areas.mjs";

export function runBasicCases(dir, report) {
    const writeFixture = (name, diagnostics, extra = {}) => {
        const path = join(dir, name);
        writeFileSync(
            path,
            JSON.stringify({
                diagnostics,
                number_of_files: 10,
                ...extra,
            }),
            "utf8",
        );
        return path;
    };
    const warn = (code, file, line) => ({
        severity: "warning",
        code,
        message: "m",
        filename: file,
        labels: [{ span: { line, column: 1 } }],
    });
    const err = (code, file, line) => ({ ...warn(code, file, line), severity: "error" });
    const base = {
        total: 4,
        errors: 0,
        byRule: { "import(first)": 2, "typescript(consistent-type-imports)": 2 },
        locations: {
            "import(first)": ["a.ts:1", "b.ts:1"],
            "typescript(consistent-type-imports)": ["c.ts:3", "d.ts:9"],
        },
    };
    const cases = [
        {
            name: "① 族计数全等 ⇒ exit 0（不乱红）",
            fixture: writeFixture("equal.json", [
                warn("import(first)", "a.ts", 1),
                warn("import(first)", "b.ts", 1),
                warn("typescript(consistent-type-imports)", "c.ts", 3),
                warn("typescript(consistent-type-imports)", "d.ts", 9),
            ]),
            baseline: base,
            enforce: true,
            wantExit: 0,
            wantText: ["无增长的族。"],
        },
        {
            name: "② 某族 +1（总数也 +1）⇒ exit 1 且点名该族与新增 file:line",
            fixture: writeFixture("grow-one.json", [
                warn("import(first)", "a.ts", 1),
                warn("import(first)", "b.ts", 1),
                warn("import(first)", "e.ts", 7),
                warn("typescript(consistent-type-imports)", "c.ts", 3),
                warn("typescript(consistent-type-imports)", "d.ts", 9),
            ]),
            baseline: base,
            enforce: true,
            wantExit: 1,
            wantText: ["import(first)", "2 → 3", "e.ts:7"],
        },
        {
            name: "③ 总数不变、A 族 +1 而 B 族 −1 ⇒ exit 1（**总数拦会漏掉的那一例**）",
            fixture: writeFixture("swap.json", [
                warn("import(first)", "a.ts", 1),
                warn("import(first)", "b.ts", 1),
                warn("import(first)", "e.ts", 7),
                warn("typescript(consistent-type-imports)", "c.ts", 3),
            ]),
            baseline: base,
            enforce: true,
            wantExit: 1,
            wantText: ["import(first)", "Δ +0"],
        },
        {
            name: "④ 总数下降但某族上升 ⇒ exit 1（防止被总数掩盖）",
            fixture: writeFixture("total-down.json", [
                warn("import(first)", "a.ts", 1),
                warn("import(first)", "b.ts", 1),
                warn("import(first)", "e.ts", 7),
            ]),
            baseline: base,
            enforce: true,
            wantExit: 1,
            wantText: ["import(first)", "2 → 3", "Δ -1"],
        },
        {
            name: "⑤ report-only 下同一条也 exit 0（默认不阻断）",
            fixture: writeFixture("report-only.json", [
                warn("import(first)", "a.ts", 1),
                warn("import(first)", "b.ts", 1),
                warn("import(first)", "z.ts", 1),
            ]),
            baseline: base,
            enforce: false,
            wantExit: 0,
            wantText: ["REPORT-ONLY"],
        },
        {
            name: "⑦ 有 error ⇒ exit 1（errors 恒为硬失败，与 --enforce 无关）",
            fixture: writeFixture("has-error.json", [
                err("eslint(no-unused-vars)", "x.ts", 2),
                warn("import(first)", "a.ts", 1),
                warn("import(first)", "b.ts", 1),
                warn("typescript(consistent-type-imports)", "c.ts", 3),
                warn("typescript(consistent-type-imports)", "d.ts", 9),
            ]),
            baseline: base,
            enforce: false,
            wantExit: 1,
            wantText: ["errors 1", "FAIL errors="],
        },
        {
            name: "⑧ 文件已在基线、行号整体 +100 且同文件多一处 ⇒ 计数红，但**不出现噪音条目**",
            fixture: writeFixture("line-shift.json", [
                warn("import(first)", "a.ts", 101),
                warn("import(first)", "a.ts", 102),
                warn("import(first)", "b.ts", 101),
                warn("typescript(consistent-type-imports)", "c.ts", 103),
                warn("typescript(consistent-type-imports)", "d.ts", 109),
            ]),
            baseline: base,
            enforce: true,
            wantExit: 1,
            wantText: ["import(first)", "2 → 3"],
            wantAbsent: ["新增文件", "a.ts:101"],
        },
        {
            name: "⑥ 基线无 byRule（旧格式）⇒ 不按族红，只告警",
            fixture: writeFixture("legacy.json", [warn("import(first)", "z.ts", 1)]),
            baseline: { total: 0 },
            enforce: true,
            wantExit: 0,
            wantText: ["基线无族数据"],
        },
    ];
    let failed = 0;
    let checked = 0;
    for (const testCase of cases) {
        checked += 1;
        const now = summarize(
            parseOxlintJson(readFileSync(testCase.fixture, "utf8"), testCase.fixture).diagnostics,
        );
        const grown = grownFamilies(now, testCase.baseline);
        const legacyBaseline = !testCase.baseline.byRule;
        const lines = renderReport(now, testCase.baseline, grown);
        let exit = 0;
        if (now.errors > 0) exit = 1;
        else if (testCase.enforce && grown.length && !legacyBaseline) exit = 1;
        else if (testCase.enforce && grown.length) lines.push("WARN 基线无族数据 ⇒ 本次不按族阻断");
        if (now.errors > 0) lines.push("FAIL errors=" + now.errors);
        if (exit === 0 && !testCase.enforce && grown.length)
            lines.push("REPORT-ONLY 有增长但未 --enforce");
        const text = lines.join("\n");
        const exitOk = exit === testCase.wantExit;
        const textOk =
            testCase.wantText.every((needle) => text.includes(needle)) &&
            (testCase.wantAbsent ?? []).every((needle) => !text.includes(needle));
        if (!exitOk || !textOk) {
            failed += 1;
            report.error(
                "FAIL " + testCase.name + " ⇒ exit=" + exit + "（期望 " + testCase.wantExit + "）",
            );
            report.error(text);
        } else {
            report.log("PASS " + testCase.name);
        }
    }
    return { checked, failed };
}
