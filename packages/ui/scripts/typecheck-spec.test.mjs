import assert from "node:assert/strict";
import { test } from "node:test";
import {
    collectSpecFiles,
    compareWithBaseline,
    evaluate,
    parseErrors,
    toBaselineObject,
    toFileCodeCounts,
} from "./typecheck-spec.mjs";

const ROOT = "H:/repo/packages/ui";

test("collectSpecFiles 只收本包 src 下的 spec，且去重排序", () => {
    const output = [
        "H:/repo/packages/ui/src/b.spec.ts",
        "H:/repo/packages/ui/src/__tests__/a.spec.ts",
        "H:/repo/packages/ui/src/a.spec.ts",
        "H:/repo/packages/ui/src/a.spec.ts",
        "H:/repo/packages/ui/node_modules/pkg/x.spec.ts",
        "H:/repo/packages/ui/src/not-a-spec.ts",
        "H:/other/packages/ui/src/outside.spec.ts",
    ].join("\n");
    assert.deepEqual(collectSpecFiles(output, ROOT), [
        "src/__tests__/a.spec.ts",
        "src/a.spec.ts",
        "src/b.spec.ts",
    ]);
});

test("parseErrors 同时返回可解析诊断与不可解析的 error TS 行", () => {
    const output = [
        "src/a.spec.ts(1,2): error TS2322: bad type",
        "  continuation line",
        "src/__tests__/b.spec.ts(3,4): error TS2550: .at requires ES2022",
        "error TS5058: The specified path does not exist.",
    ].join("\n");
    const parsed = parseErrors(output);
    assert.equal(parsed.errors.length, 2);
    assert.deepEqual(parsed.errors[0], {
        file: "src/a.spec.ts",
        line: 1,
        column: 2,
        code: "TS2322",
    });
    assert.equal(parsed.unparsed.length, 1);
    assert.match(parsed.unparsed[0], /TS5058/);
});

test("toFileCodeCounts 按 (文件, TS 码) 计数", () => {
    const counts = toFileCodeCounts([
        { file: "src/a.spec.ts", code: "TS2322" },
        { file: "src/a.spec.ts", code: "TS2322" },
        { file: "src/a.spec.ts", code: "TS2550" },
    ]);
    assert.equal(counts.get("src/a.spec.ts\u0000TS2322"), 2);
    assert.equal(counts.get("src/a.spec.ts\u0000TS2550"), 1);
});

const baselineOf = (files, specFiles = []) => ({ files, specFiles });

test("compareWithBaseline：与基线一致 ⇒ 无新增、无收账", () => {
    const result = compareWithBaseline(
        [{ file: "src/a.spec.ts", code: "TS2322" }],
        ["src/a.spec.ts"],
        baselineOf({ "src/a.spec.ts": { TS2322: 1 } }, ["src/a.spec.ts"]),
    );
    assert.equal(result.totalErrors, 1);
    assert.equal(result.baselineErrors, 1);
    assert.equal(result.newErrors.length, 0);
    assert.equal(result.stale.length, 0);
    assert.equal(result.missingSpecs.length, 0);
});

test("compareWithBaseline：同文件同码超出基线计数 ⇒ 新增", () => {
    const result = compareWithBaseline(
        [
            { file: "src/a.spec.ts", code: "TS2322" },
            { file: "src/a.spec.ts", code: "TS2322" },
        ],
        ["src/a.spec.ts"],
        baselineOf({ "src/a.spec.ts": { TS2322: 1 } }, ["src/a.spec.ts"]),
    );
    assert.deepEqual(result.newErrors, [
        { file: "src/a.spec.ts", code: "TS2322", count: 2, allowed: 1 },
    ]);
});

test("compareWithBaseline：实际少于基线 ⇒ 可收账但不判红", () => {
    const result = compareWithBaseline(
        [],
        ["src/a.spec.ts"],
        baselineOf({ "src/a.spec.ts": { TS2322: 2 } }, ["src/a.spec.ts"]),
    );
    assert.equal(result.newErrors.length, 0);
    assert.deepEqual(result.stale, [
        { file: "src/a.spec.ts", code: "TS2322", baseline: 2, actual: 0 },
    ]);
});

test("compareWithBaseline：基线 spec 消失 ⇒ missingSpecs；新增 spec ⇒ addedSpecs", () => {
    const result = compareWithBaseline(
        [],
        ["src/a.spec.ts", "src/c.spec.ts"],
        baselineOf({}, ["src/a.spec.ts", "src/b.spec.ts"]),
    );
    assert.deepEqual(result.missingSpecs, ["src/b.spec.ts"]);
    assert.deepEqual(result.addedSpecs, ["src/c.spec.ts"]);
});

test("evaluate：spec 命中 0 ⇒ exit 1（抽取为空即红）", () => {
    const verdict = evaluate({
        specHits: 0,
        totalErrors: 0,
        newErrors: [],
        missingSpecs: [],
        unparsedErrors: [],
        compilerExit: 0,
        hasBaseline: true,
    });
    assert.equal(verdict.exit, 1);
    assert.equal(verdict.code, "E_SPEC_EMPTY");
    assert.match(verdict.message, /spec 命中 0/);
});

test("evaluate：覆盖 > 0 且无新增 ⇒ exit 0（存量错误在基线内）", () => {
    const verdict = evaluate({
        specHits: 455,
        totalErrors: 493,
        newErrors: [],
        missingSpecs: [],
        unparsedErrors: [],
        compilerExit: 2,
        hasBaseline: true,
    });
    assert.equal(verdict.exit, 0);
});

test("evaluate：新增错误 ⇒ exit 1 并点名", () => {
    const verdict = evaluate({
        specHits: 455,
        totalErrors: 494,
        newErrors: [{ file: "src/a.spec.ts", code: "TS2322", count: 2, allowed: 1 }],
        missingSpecs: [],
        unparsedErrors: [],
        compilerExit: 2,
        hasBaseline: true,
    });
    assert.equal(verdict.exit, 1);
    assert.equal(verdict.code, "E_NEW_ERRORS");
});

test("evaluate：基线 spec 消失 ⇒ exit 1（覆盖只增不减）", () => {
    const verdict = evaluate({
        specHits: 454,
        totalErrors: 493,
        newErrors: [],
        missingSpecs: ["src/a.spec.ts"],
        unparsedErrors: [],
        compilerExit: 2,
        hasBaseline: true,
    });
    assert.equal(verdict.exit, 1);
    assert.equal(verdict.code, "E_SPEC_REGRESSION");
});

test("evaluate：无法解析的 error TS ⇒ exit 2（判不了不等于通过）", () => {
    const verdict = evaluate({
        specHits: 455,
        totalErrors: 0,
        newErrors: [],
        missingSpecs: [],
        unparsedErrors: ["error TS5058: bad config"],
        compilerExit: 2,
        hasBaseline: true,
    });
    assert.equal(verdict.exit, 2);
    assert.equal(verdict.code, "E_COMPILER_OUTPUT");
});

test("evaluate：缺少基线 ⇒ exit 2", () => {
    const verdict = evaluate({
        specHits: 455,
        totalErrors: 0,
        newErrors: [],
        missingSpecs: [],
        unparsedErrors: [],
        compilerExit: 0,
        hasBaseline: false,
    });
    assert.equal(verdict.exit, 2);
    assert.equal(verdict.code, "E_BASELINE_MISSING");
});

test("evaluate：编译器非 0 且无诊断 ⇒ exit 2", () => {
    const verdict = evaluate({
        specHits: 455,
        totalErrors: 0,
        newErrors: [],
        missingSpecs: [],
        unparsedErrors: [],
        compilerExit: 1,
        hasBaseline: true,
    });
    assert.equal(verdict.exit, 2);
    assert.equal(verdict.code, "E_COMPILER_FAILED");
});

test("toBaselineObject：错误按文件/码聚合，specFiles 排序", () => {
    const baseline = toBaselineObject(
        [
            { file: "src/b.spec.ts", code: "TS2322" },
            { file: "src/a.spec.ts", code: "TS2550" },
            { file: "src/a.spec.ts", code: "TS2550" },
        ],
        ["src/b.spec.ts", "src/a.spec.ts"],
    );
    assert.deepEqual(baseline.specFiles, ["src/a.spec.ts", "src/b.spec.ts"]);
    assert.deepEqual(baseline.files, {
        "src/a.spec.ts": { TS2550: 2 },
        "src/b.spec.ts": { TS2322: 1 },
    });
});
