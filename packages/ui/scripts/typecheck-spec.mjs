#!/usr/bin/env node
/**
 * spec 类型门。
 *
 * 背景：`packages/ui/tsconfig.json` 的 `exclude` 同时排除了
 * `src/…/__tests__/…`、`src/…/*.spec.ts`、`src/test-setup.ts`，所以
 * `vue-tsc --noEmit` 对本仓所有测试文件都只是「空集绿」：exit 0 但一个 spec
 * 也没编译。多张卡的验收证据因此对测试代码零覆盖。
 *
 * 本门用独立配置 `tsconfig.spec.json` 覆盖测试文件，并且**同时输出两个数**：
 *   files=<参与编译的 spec 文件数>  errors=<类型错误数>
 * 判据：
 *   1. files === 0 ⇒ exit 1（抽取为空即红）；
 *   2. 基线覆盖只增不减：基线里的 spec 不再出现 ⇒ exit 1；
 *   3. 错误按 (文件, TS 码) 计数，只许缩小：新增或超出基线 ⇒ exit 1；
 *   4. 编译器自身失败但解析不出诊断 ⇒ exit 2（判不了不等于通过）。
 *
 * 为什么不要求 errors === 0：当前存量 493 条已按
 * 三档归卡/规则级处置，本门先保证「测试文件真的被编译」且「不新增错误」。
 * 基线只允许缩小：修好一条就从基线删一条，门会打印可收账条目。
 *
 * 用法：
 *   node scripts/typecheck-spec.mjs                  # 门
 *   node scripts/typecheck-spec.mjs --write-baseline # 重写基线（需评审）
 *   node scripts/typecheck-spec.mjs --verbose        # 逐条打印存量错误
 */
import { spawnSync } from "node:child_process";
import { existsSync, readFileSync, writeFileSync } from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";

const PACKAGE_ROOT = path.resolve(import.meta.dirname, "..");
const TSCONFIG = path.join(PACKAGE_ROOT, "tsconfig.spec.json");
const BASELINE = path.join(PACKAGE_ROOT, "scripts", "typecheck-spec-baseline.json");
const VUE_TSC = path.join(PACKAGE_ROOT, "node_modules", "vue-tsc", "bin", "vue-tsc.js");
/**
 * The spec surface has grown past the default V8 heap (~4 GB): vue-tsc aborts
 * with exit 134 before emitting diagnostics, which previously looked like
 * "files=0". Keep an explicit, reviewable ceiling for the child compiler.
 */
const COMPILER_HEAP_MB = 6144;

const LISTED_SPEC = /^\s*(?:[A-Za-z]:[\\/]|\/).*\.spec\.ts\s*$/;
const COMPILER_ERROR = /^(?<file>.+?)\((?<line>\d+),(?<col>\d+)\): error (?<code>TS\d+)/;

function toPosix(value) {
    return value.replace(/\\/g, "/");
}

/** 从 `--listFiles` 输出中收集本包 src 下的 spec 文件（相对包根，去重排序）。 */
export function collectSpecFiles(output, root) {
    const rootPosix = toPosix(root).replace(/\/+$/, "").toLowerCase();
    const found = new Set();
    for (const raw of output.split(/\r?\n/)) {
        if (!LISTED_SPEC.test(raw)) continue;
        const posix = toPosix(raw.trim());
        if (!posix.toLowerCase().startsWith(`${rootPosix}/`)) continue;
        const rel = posix.slice(rootPosix.length + 1);
        if (rel.startsWith("src/")) found.add(rel);
    }
    return [...found].sort();
}

/** 解析编译器诊断；解析不出的 `error TS…` 单独返回，避免静默放过。 */
export function parseErrors(output) {
    const errors = [];
    const unparsed = [];
    for (const line of output.split(/\r?\n/)) {
        const match = COMPILER_ERROR.exec(line);
        if (match) {
            errors.push({
                file: toPosix(match.groups.file),
                line: Number(match.groups.line),
                column: Number(match.groups.col),
                code: match.groups.code,
            });
            continue;
        }
        if (/\berror TS\d+/.test(line)) unparsed.push(line);
    }
    return { errors, unparsed };
}

export function toFileCodeCounts(errors) {
    const counts = new Map();
    for (const error of errors) {
        const key = `${error.file}\u0000${error.code}`;
        counts.set(key, (counts.get(key) ?? 0) + 1);
    }
    return counts;
}

export function toBaselineObject(errors, specFiles) {
    const counts = toFileCodeCounts(errors);
    const files = {};
    for (const [key, count] of [...counts.entries()].sort()) {
        const [file, code] = key.split("\u0000");
        files[file] ??= {};
        files[file][code] = count;
    }
    return {
        note: "spec 类型门基线 —— 错误只许缩小、覆盖只许增长；修好一条删一条。",
        specFiles: [...specFiles].sort(),
        files,
    };
}

/** 与基线比对：错误超基线、基线 spec 消失都算回归。 */
export function compareWithBaseline(errors, specFiles, baseline) {
    const actual = toFileCodeCounts(errors);
    const known = new Map();
    for (const [file, codes] of Object.entries(baseline?.files ?? {})) {
        for (const [code, count] of Object.entries(codes)) known.set(`${file}\u0000${code}`, count);
    }

    const newErrors = [];
    for (const [key, count] of actual.entries()) {
        const allowed = known.get(key) ?? 0;
        if (count > allowed) {
            const [file, code] = key.split("\u0000");
            newErrors.push({ file, code, count, allowed });
        }
    }

    const stale = [];
    for (const [key, count] of known.entries()) {
        const actualCount = actual.get(key) ?? 0;
        if (actualCount < count) {
            const [file, code] = key.split("\u0000");
            stale.push({ file, code, baseline: count, actual: actualCount });
        }
    }

    const baselineSpecs = new Set(baseline?.specFiles);
    const actualSpecs = new Set(specFiles);
    const missingSpecs = [...baselineSpecs].filter((file) => !actualSpecs.has(file)).sort();
    const addedSpecs = [...actualSpecs].filter((file) => !baselineSpecs.has(file)).sort();

    return {
        totalErrors: errors.length,
        baselineErrors: [...known.values()].reduce((sum, count) => sum + count, 0),
        newErrors,
        stale,
        missingSpecs,
        addedSpecs,
    };
}

/**
 * 纯判定函数。specHits 必须由调用方从编译器 `--listFiles` 输出实测传入，
 * 不接受「从配置推断」。
 *
 * <p>**没有基线文件是合法终态**：类型债清零后基线文件已删除，缺失按空基线处理 ——
 * 此后任何一条真类型错误都算「新增」并直接红。代价是基线里记录的 spec 覆盖清单
 * 一并消失，`missing_specs` 只剩空集；覆盖守卫因此只留 `specHits === 0` 这一层，
 * 加上 CI 汇总里 `files=` 读数的变化。</p>
 */
export function evaluate({
    specHits,
    totalErrors,
    newErrors,
    missingSpecs,
    unparsedErrors,
    compilerExit,
}) {
    if (specHits === 0) {
        return {
            exit: 1,
            code: "E_SPEC_EMPTY",
            message:
                "spec 命中 0：没有测试文件参与类型检查（include/exclude 或 tsconfig.spec.json 失效）",
        };
    }
    if (unparsedErrors.length > 0) {
        return {
            exit: 2,
            code: "E_COMPILER_OUTPUT",
            message: `编译器输出有 ${unparsedErrors.length} 条无法解析的 error TS 诊断（判不了不等于通过）`,
        };
    }
    // 基线文件缺失 = 空基线（见函数头注释）：不再有 E_BASELINE_MISSING 这一档。
    if (compilerExit !== 0 && totalErrors === 0) {
        return {
            exit: 2,
            code: "E_COMPILER_FAILED",
            message: `编译器 exit=${compilerExit} 且没有可解析诊断（环境/配置失败）`,
        };
    }
    if (missingSpecs.length > 0) {
        return {
            exit: 1,
            code: "E_SPEC_REGRESSION",
            message: `覆盖退化：${missingSpecs.length} 个基线 spec 不再参与类型检查`,
        };
    }
    if (newErrors.length > 0) {
        return {
            exit: 1,
            code: "E_NEW_ERRORS",
            message: `新增类型错误 ${newErrors.length} 个 (文件, TS 码) 组合`,
        };
    }
    return { exit: 0, code: "OK", message: "覆盖已证明且无新增类型错误" };
}

function runCompiler() {
    if (!existsSync(VUE_TSC)) {
        console.error(
            `[typecheck:spec] 找不到 ${path.relative(PACKAGE_ROOT, VUE_TSC)}：请先在 packages/ui 跑 pnpm install。`,
        );
        process.exit(2);
    }
    if (!existsSync(TSCONFIG)) {
        console.error("[typecheck:spec] 缺少 tsconfig.spec.json。");
        process.exit(2);
    }
    const result = spawnSync(
        process.execPath,
        [
            `--max-old-space-size=${COMPILER_HEAP_MB}`,
            VUE_TSC,
            "-p",
            "tsconfig.spec.json",
            "--noEmit",
            "--listFiles",
        ],
        {
            cwd: PACKAGE_ROOT,
            encoding: "utf8",
            timeout: 10 * 60 * 1000,
            maxBuffer: 64 * 1024 * 1024,
            windowsHide: true,
        },
    );
    return {
        exit: result.status ?? 2,
        output: `${result.stdout ?? ""}${result.stderr ?? ""}`,
    };
}

function main() {
    const args = new Set(process.argv.slice(2));
    const writeBaseline = args.has("--write-baseline");
    const verbose = args.has("--verbose");

    if (args.has("--help") || args.has("-h")) {
        console.log("用法: node scripts/typecheck-spec.mjs [--write-baseline] [--verbose]");
        return 0;
    }

    const { exit: compilerExit, output } = runCompiler();
    const specFiles = collectSpecFiles(output, PACKAGE_ROOT);
    const { errors, unparsed } = parseErrors(output);

    if (writeBaseline) {
        if (specFiles.length === 0) {
            console.error(
                "[typecheck:spec] 拒绝写基线：files=0（没有 spec 参与编译，写进去只会制造新的假绿）",
            );
            return 1;
        }
        writeFileSync(
            BASELINE,
            `${JSON.stringify(toBaselineObject(errors, specFiles), null, 4)}\n`,
            "utf8",
        );
        console.log(
            `[typecheck:spec] 已写入基线：files=${specFiles.length} errors=${errors.length}（${path.relative(PACKAGE_ROOT, BASELINE)}）`,
        );
        return 0;
    }

    // 基线文件不存在时按空基线比对（类型债清零后的终态）。
    const baseline = existsSync(BASELINE) ? JSON.parse(readFileSync(BASELINE, "utf8")) : {};
    const comparison = compareWithBaseline(errors, specFiles, baseline);
    const verdict = evaluate({
        specHits: specFiles.length,
        totalErrors: errors.length,
        newErrors: comparison.newErrors,
        missingSpecs: comparison.missingSpecs,
        unparsedErrors: unparsed,
        compilerExit,
    });

    // 两个数必须同一行出现：只看 exit 0 不算证据。
    console.log(
        `[typecheck:spec] files=${specFiles.length} errors=${errors.length} ` +
            `new=${comparison.newErrors.length} baseline_errors=${comparison.baselineErrors} ` +
            `missing_specs=${comparison.missingSpecs.length} compiler_exit=${compilerExit}`,
    );

    if (verbose) {
        console.log(`[typecheck:spec] 存量错误逐条（${errors.length}）：`);
        for (const error of errors) {
            console.log(`  ${error.file}(${error.line},${error.column}): ${error.code}`);
        }
    }

    if (comparison.stale.length > 0) {
        console.log(
            `[typecheck:spec] 基线可收账：${comparison.stale.length} 个组合已少于基线（修好就 --write-baseline）：`,
        );
        for (const item of comparison.stale.slice(0, 20)) {
            console.log(
                `  - ${item.file} ${item.code}: 基线 ${item.baseline} → 实际 ${item.actual}`,
            );
        }
    }
    // 基线文件已删除时 addedSpecs 恒等于「全部 spec」，那行只是噪声，不打。
    if (comparison.addedSpecs.length > 0 && baseline.specFiles !== undefined) {
        console.log(
            `[typecheck:spec] 覆盖增加：${comparison.addedSpecs.length} 个新 spec 参与编译（可 --write-baseline 收账）`,
        );
    }

    for (const missing of comparison.missingSpecs.slice(0, 20)) {
        console.error(`  x 覆盖缺失: ${missing}`);
    }
    for (const item of comparison.newErrors.slice(0, 20)) {
        console.error(`  x ${item.file} ${item.code}: 基线 ${item.allowed} → 实际 ${item.count}`);
    }
    for (const line of unparsed) console.error(`  x 未解析诊断: ${line}`);

    if (verdict.exit === 0) {
        console.log(`[typecheck:spec] PASS ${verdict.message}`);
    } else {
        console.error(`[typecheck:spec] FAIL ${verdict.code}: ${verdict.message}`);
    }
    return verdict.exit;
}

const invokedDirectly =
    process.argv[1] !== undefined &&
    import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href;
if (invokedDirectly) process.exit(main());
