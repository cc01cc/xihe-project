import assert from "node:assert/strict";
import { mkdtempSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import {
    buildBaseline,
    countLines,
    evaluate,
    isExcluded,
    scanRoot,
    thresholdsFor,
} from "./gates/file-size-shared.mts";

const SCRIPT = fileURLToPath(new URL("./gates/file-size-shared.mts", import.meta.url));

const PY_CONFIG = Object.freeze({
    scanRoots: ["src"],
    includeExtensions: [".py"],
    excludeDirs: ["__pycache__"],
    defaultThresholds: {
        warnLines: 100,
        errorLines: 200,
        warnBytes: 4_000,
        errorBytes: 8_000,
    },
    prefixThresholds: [
        {
            prefix: "src/generated/",
            warnLines: 400,
            errorLines: 600,
            warnBytes: 20_000,
            errorBytes: 40_000,
        },
    ],
    exemptExtensions: [],
});

const file = (path, lines, bytes) => ({ path, lines, bytes });
const baselineOf = (files, exempt = {}) => ({ files, $exempt: exempt });

test("generic engine: custom thresholds + prefix override are honoured", () => {
    assert.equal(thresholdsFor("src/app.py", PY_CONFIG).errorLines, 200);
    assert.equal(thresholdsFor("src/generated/schema.py", PY_CONFIG).errorLines, 600);

    const result = evaluate({
        files: [file("src/app.py", 201, 1_000)],
        baseline: baselineOf({}),
        config: PY_CONFIG,
    });
    assert.equal(result.errors.length, 1);
    assert.equal(result.errors[0].kind, "new-over-error");
    // The prefix override must let the same shape pass under src/generated/.
    const generated = evaluate({
        files: [file("src/generated/schema.py", 201, 1_000)],
        baseline: baselineOf({}),
        config: PY_CONFIG,
    });
    assert.equal(generated.errors.length, 0);
    assert.equal(generated.warnings.length, 0);
});

test("generic engine: new-over-error and baseline growth both block", () => {
    const grown = evaluate({
        files: [file("src/app.py", 150, 5_000)],
        baseline: baselineOf({ "src/app.py": { lines: 140, bytes: 5_000 } }),
        config: PY_CONFIG,
    });
    assert.equal(grown.errors.length, 1);
    assert.equal(grown.errors[0].kind, "grown");
    assert.equal(grown.errors[0].grewLines, true);
});

test("generic engine: exclude dirs are segment-exact", () => {
    assert.equal(isExcluded("src/__pycache__/x.py", PY_CONFIG.excludeDirs), true);
    assert.equal(isExcluded("src/__pycache__x.py", PY_CONFIG.excludeDirs), false);
});

test("generic engine: scanRoot honours scanRoots + includeExtensions", () => {
    const root = mkdtempSync(join(tmpdir(), "file-size-scan-"));
    mkdirSync(join(root, "src", "pkg"), { recursive: true });
    mkdirSync(join(root, "src", "__pycache__"), { recursive: true });
    writeFileSync(join(root, "src", "pkg", "a.py"), "a\nb\n");
    writeFileSync(join(root, "src", "pkg", "a.ts"), "x\n");
    writeFileSync(join(root, "src", "__pycache__", "skip.py"), "x\n");
    const files = scanRoot(root, PY_CONFIG);
    assert.deepEqual(
        files.map((entry) => entry.path),
        ["src/pkg/a.py"],
    );
    assert.equal(files[0].lines, 2);
});

test("generic engine: write-baseline only grows unless --prune", () => {
    const files = [file("src/big.py", 600, 30_000), file("src/small.py", 10, 100)];
    const previous = baselineOf({ "src/now-small.py": { lines: 620, bytes: 31_000 } });
    const kept = buildBaseline({ files, previous, prune: false, config: PY_CONFIG });
    assert.deepEqual(Object.keys(kept.files).sort(), ["src/big.py", "src/now-small.py"]);
    const pruned = buildBaseline({ files, previous, prune: true, config: PY_CONFIG });
    assert.deepEqual(Object.keys(pruned.files), ["src/big.py"]);
});

test("wc -l semantics", () => {
    assert.equal(countLines(""), 0);
    assert.equal(countLines("a\n"), 1);
    assert.equal(countLines("a\nb"), 2);
});

function writeConfig(root, profile) {
    const configPath = join(root, "length-gates.config.json");
    writeFileSync(
        configPath,
        JSON.stringify({ repoRoot: ".", fileSizeProfiles: { demo: profile } }, null, 2),
    );
    return configPath;
}

test("CLI: new oversized file red, baseline makes it green, growth red again", () => {
    const root = mkdtempSync(join(tmpdir(), "file-size-cli-"));
    mkdirSync(join(root, "src"), { recursive: true });
    writeFileSync(join(root, "src", "big.py"), "x\n".repeat(250));
    const configPath = writeConfig(root, {
        repoRoot: ".",
        scanRoots: ["src"],
        includeExtensions: [".py"],
        excludeDirs: [],
        defaultThresholds: {
            warnLines: 100,
            errorLines: 200,
            warnBytes: 4_000,
            errorBytes: 8_000,
        },
        prefixThresholds: [],
        exemptExtensions: [],
        baseline: { files: {}, $exempt: {} },
    });

    const before = spawnSync(process.execPath, [SCRIPT, "--config", configPath], {
        cwd: root,
        encoding: "utf8",
        windowsHide: true,
    });
    assert.equal(before.status, 1);
    assert.match(before.stderr, /FAIL file-size\[demo\]/);

    const wrote = spawnSync(
        process.execPath,
        [SCRIPT, "--config", configPath, "--write-baseline", "--all", "--reason", "bootstrap"],
        { cwd: root, encoding: "utf8", windowsHide: true },
    );
    assert.equal(wrote.status, 0);
    assert.match(wrote.stdout, /INLINE baseline：files=1/);

    // Paste the printed baseline (minus the INLINE line) back into the config.
    const printed = wrote.stdout.slice(wrote.stdout.indexOf("{"));
    const parsed = JSON.parse(printed);
    writeConfig(root, {
        repoRoot: ".",
        scanRoots: ["src"],
        includeExtensions: [".py"],
        excludeDirs: [],
        defaultThresholds: {
            warnLines: 100,
            errorLines: 200,
            warnBytes: 4_000,
            errorBytes: 8_000,
        },
        prefixThresholds: [],
        exemptExtensions: [],
        baseline: parsed,
    });
    const green = spawnSync(process.execPath, [SCRIPT, "--config", configPath], {
        cwd: root,
        encoding: "utf8",
        windowsHide: true,
    });
    assert.equal(green.status, 0);
    assert.match(green.stdout, /PASS file-size\[demo\]/);

    writeFileSync(join(root, "src", "big.py"), "x\n".repeat(260));
    const grown = spawnSync(process.execPath, [SCRIPT, "--config", configPath], {
        cwd: root,
        encoding: "utf8",
        windowsHide: true,
    });
    assert.equal(grown.status, 1);
    assert.match(grown.stdout, /基线内变大/);
});

// -------------------------------------------------------------------------------------------
// task-1068：`--only` 逐条吸收 + 吸收前清单 + error 线机器判据
// -------------------------------------------------------------------------------------------

const ABSORB_THRESHOLDS = Object.freeze({
    warnLines: 100,
    errorLines: 200,
    warnBytes: 4_000,
    errorBytes: 8_000,
});

/** 一棵带**磁盘基线**的临时树（不用内联基线：内联模式不写盘，验不了「其余条目逐字节不变」）。 */
function setupAbsorbTree(linesByName, baselineFiles) {
    const root = mkdtempSync(join(tmpdir(), "file-size-absorb-"));
    mkdirSync(join(root, "src"), { recursive: true });
    for (const [name, lines] of Object.entries(linesByName)) {
        writeFileSync(join(root, "src", name), "x\n".repeat(lines));
    }
    const configPath = writeConfig(root, {
        repoRoot: ".",
        scanRoots: ["src"],
        includeExtensions: [".py"],
        excludeDirs: [],
        defaultThresholds: ABSORB_THRESHOLDS,
        prefixThresholds: [],
        exemptExtensions: [],
        baseline: "file-size-baseline.json",
    });
    const baselinePath = join(root, "file-size-baseline.json");
    writeFileSync(
        baselinePath,
        JSON.stringify({ files: baselineFiles, $exempt: {} }, null, 4) + "\n",
        "utf8",
    );
    return { root, configPath, baselinePath };
}

const readText = (path) => readFileSync(path, "utf8");

function runAbsorb(tree, args) {
    return spawnSync(process.execPath, [SCRIPT, "--config", tree.configPath, ...args], {
        cwd: tree.root,
        encoding: "utf8",
        windowsHide: true,
    });
}

test("absorb: 不给 --only 也不给 --all ⇒ 拒绝（旧行为会把该树所有增长一次吸收）", () => {
    const tree = setupAbsorbTree(
        { "a.py": 150, "b.py": 160 },
        {
            "src/a.py": { lines: 120, bytes: 240 },
            "src/b.py": { lines: 130, bytes: 260 },
        },
    );
    const before = readText(tree.baselinePath);
    const result = runAbsorb(tree, ["--write-baseline"]);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /拒绝全量重写基线/);
    assert.match(result.stderr, /--only/);
    assert.equal(readText(tree.baselinePath), before, "拒写时基线必须逐字节不变");
});

test("absorb: --all 缺 --reason ⇒ 用法错 exit 2", () => {
    const tree = setupAbsorbTree({ "a.py": 150 }, { "src/a.py": { lines: 120, bytes: 240 } });
    const result = runAbsorb(tree, ["--write-baseline", "--all"]);
    assert.equal(result.status, 2);
    assert.match(result.stderr, /--all 必须配 --reason/);
});

test("absorb: --only 与 --all 同时给 ⇒ 矛盾 exit 2", () => {
    const tree = setupAbsorbTree({ "a.py": 150 }, { "src/a.py": { lines: 120, bytes: 240 } });
    const result = runAbsorb(tree, ["--write-baseline", "--only", "src/a.py", "--all"]);
    assert.equal(result.status, 2);
    assert.match(result.stderr, /互斥/);
});

test("absorb: --only 1 条 ⇒ 只有该条变化，其余条目逐字节相同", () => {
    const tree = setupAbsorbTree(
        { "a.py": 150, "b.py": 160 },
        {
            "src/a.py": { lines: 120, bytes: 240 },
            "src/b.py": { lines: 130, bytes: 260 },
        },
    );
    const before = JSON.parse(readText(tree.baselinePath));
    const result = runAbsorb(tree, ["--write-baseline", "--only", "src/a.py"]);
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /ABSORB-MANIFEST mode=only selected=1 changed=1/);
    assert.match(result.stdout, /ENTRY raise\s+src\/a\.py\s+120\/240 -> 150\/300/);
    assert.match(result.stdout, /CHANGED_COUNT=1/);
    const after = JSON.parse(readText(tree.baselinePath));
    assert.deepEqual(after.files["src/a.py"], { lines: 150, bytes: 300 });
    assert.equal(
        JSON.stringify(after.files["src/b.py"]),
        JSON.stringify(before.files["src/b.py"]),
        "未点名条目必须逐字节不变",
    );
});

test("absorb: 逗号分隔等价于重复给 --only", () => {
    const tree = setupAbsorbTree(
        { "a.py": 150, "b.py": 160 },
        {
            "src/a.py": { lines: 120, bytes: 240 },
            "src/b.py": { lines: 130, bytes: 260 },
        },
    );
    const result = runAbsorb(tree, ["--write-baseline", "--only", "src/a.py,src/b.py"]);
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /CHANGED_COUNT=2/);
});

test("absorb: 点名不存在的条目 ⇒ E_ONLY_UNKNOWN exit 1（禁止静默忽略）", () => {
    const tree = setupAbsorbTree({ "a.py": 150 }, { "src/a.py": { lines: 120, bytes: 240 } });
    const before = readText(tree.baselinePath);
    const result = runAbsorb(tree, [
        "--write-baseline",
        "--only",
        "src/a.py",
        "--only",
        "src/nope.py",
    ]);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /E_ONLY_UNKNOWN/);
    assert.match(result.stderr, /src\/nope\.py/);
    assert.equal(readText(tree.baselinePath), before, "拒写时基线必须逐字节不变");
});

test("absorb: --only 抬高跨 error 线 ⇒ E_ABSORB_OVER_ERROR 拒绝 + exit 1", () => {
    const tree = setupAbsorbTree(
        { "huge.py": 250 },
        { "src/huge.py": { lines: 240, bytes: 480 } },
    );
    const before = readText(tree.baselinePath);
    const result = runAbsorb(tree, ["--write-baseline", "--only", "src/huge.py"]);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /E_ABSORB_OVER_ERROR/);
    assert.match(result.stderr, /src\/huge\.py/);
    assert.match(result.stdout, /BLOCKED/);
    assert.equal(readText(tree.baselinePath), before, "拒写时基线必须逐字节不变");
});

test("absorb: --all 同样受 error 线约束（旧行为会整批吸收）", () => {
    const tree = setupAbsorbTree(
        { "huge.py": 250, "ok.py": 150 },
        {
            "src/huge.py": { lines: 240, bytes: 480 },
            "src/ok.py": { lines: 140, bytes: 280 },
        },
    );
    const before = readText(tree.baselinePath);
    const result = runAbsorb(tree, ["--write-baseline", "--all", "--reason", "整批试验"]);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /E_ABSORB_OVER_ERROR/);
    assert.match(result.stdout, /REASON 整批试验/);
    assert.equal(readText(tree.baselinePath), before);
});

test("absorb: 收窄跨 error 线的存量条目允许（棘轮往下压，不受 error 线约束）", () => {
    const tree = setupAbsorbTree(
        { "huge.py": 190 },
        { "src/huge.py": { lines: 240, bytes: 480 } },
    );
    const result = runAbsorb(tree, ["--write-baseline", "--only", "src/huge.py"]);
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /ENTRY tighten\s+src\/huge\.py\s+240\/480 -> 190\/380/);
    assert.doesNotMatch(result.stdout, /BLOCKED/);
    const after = JSON.parse(readText(tree.baselinePath));
    assert.deepEqual(after.files["src/huge.py"], { lines: 190, bytes: 380 });
});

test("absorb: 实际改写 0 条 ⇒ E_ABSORB_EMPTY exit 1（不算成功）", () => {
    const tree = setupAbsorbTree({ "a.py": 150 }, { "src/a.py": { lines: 150, bytes: 300 } });
    const before = readText(tree.baselinePath);
    const result = runAbsorb(tree, ["--write-baseline", "--only", "src/a.py"]);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /E_ABSORB_EMPTY/);
    assert.match(result.stdout, /ENTRY same\s+src\/a\.py/);
    assert.equal(readText(tree.baselinePath), before);
});

test("absorb: 清单必须带「旧值→新值」与阈值分区（over-warn / within-warn）", () => {
    const tree = setupAbsorbTree(
        { "mid.py": 150, "small.py": 90 },
        {
            "src/mid.py": { lines: 140, bytes: 280 },
            "src/small.py": { lines: 80, bytes: 160 },
        },
    );
    const result = runAbsorb(tree, ["--write-baseline", "--only", "src/mid.py,src/small.py"]);
    assert.equal(result.status, 0, result.stderr);
    assert.match(
        result.stdout,
        /ENTRY raise\s+src\/mid\.py\s+140\/280 -> 150\/300\s+error 200\/8000\s+over-warn/,
    );
    assert.match(
        result.stdout,
        /ENTRY raise\s+src\/small\.py\s+80\/160 -> 90\/180\s+error 200\/8000\s+within-warn/,
    );
});

test("absorb: $exempt 在 --only 下冻结（不许顺手加豁免换绿）", () => {
    const root = mkdtempSync(join(tmpdir(), "file-size-exempt-"));
    mkdirSync(join(root, "src"), { recursive: true });
    writeFileSync(join(root, "src", "a.py"), "x\n".repeat(150));
    writeFileSync(join(root, "src", "types.d.py"), "x\n".repeat(900));
    const configPath = writeConfig(root, {
        repoRoot: ".",
        scanRoots: ["src"],
        includeExtensions: [".py"],
        excludeDirs: [],
        defaultThresholds: ABSORB_THRESHOLDS,
        prefixThresholds: [],
        exemptExtensions: [".d.py"],
        baseline: "file-size-baseline.json",
    });
    const baselinePath = join(root, "file-size-baseline.json");
    writeFileSync(
        baselinePath,
        JSON.stringify(
            { files: { "src/a.py": { lines: 120, bytes: 240 } }, $exempt: {} },
            null,
            4,
        ) + "\n",
        "utf8",
    );
    const before = JSON.parse(readText(baselinePath));
    assert.equal(before.$exempt["src/types.d.py"], undefined);
    const result = spawnSync(
        process.execPath,
        [SCRIPT, "--config", configPath, "--write-baseline", "--only", "src/a.py"],
        { cwd: root, encoding: "utf8", windowsHide: true },
    );
    assert.equal(result.status, 0, result.stderr);
    const after = JSON.parse(readText(baselinePath));
    assert.deepEqual(after.$exempt, before.$exempt, "--only 不得顺手改写 $exempt");
});

test("absorb: 只读判定带 --only ⇒ E_FLAGS_IGNORED exit 2（不静默忽略）", () => {
    const tree = setupAbsorbTree({ "a.py": 150 }, { "src/a.py": { lines: 120, bytes: 240 } });
    const before = readText(tree.baselinePath);
    const result = runAbsorb(tree, ["--only", "src/a.py"]);
    assert.equal(result.status, 2);
    assert.match(result.stderr, /E_FLAGS_IGNORED/);
    assert.equal(readText(tree.baselinePath), before);
});

test("absorb: --only 命中已消失的条目且不给 --prune ⇒ 原样保留（只增不删）", () => {
    const root = mkdtempSync(join(tmpdir(), "file-size-gone-"));
    mkdirSync(join(root, "src"), { recursive: true });
    writeFileSync(join(root, "src", "a.py"), "x\n".repeat(150));
    const configPath = writeConfig(root, {
        repoRoot: ".",
        scanRoots: ["src"],
        includeExtensions: [".py"],
        excludeDirs: [],
        defaultThresholds: ABSORB_THRESHOLDS,
        prefixThresholds: [],
        exemptExtensions: [],
        baseline: "file-size-baseline.json",
    });
    const baselinePath = join(root, "file-size-baseline.json");
    writeFileSync(
        baselinePath,
        JSON.stringify(
            {
                files: {
                    "src/a.py": { lines: 120, bytes: 240 },
                    "src/gone.py": { lines: 300, bytes: 600 },
                },
                $exempt: {},
            },
            null,
            4,
        ) + "\n",
        "utf8",
    );
    const result = spawnSync(
        process.execPath,
        [SCRIPT, "--config", configPath, "--write-baseline", "--only", "src/gone.py"],
        { cwd: root, encoding: "utf8", windowsHide: true },
    );
    // 只点名了一个「消失」条目 ⇒ 0 命中 ⇒ 拒绝，且没有把它删掉。
    assert.equal(result.status, 1);
    assert.match(result.stderr, /E_ABSORB_EMPTY/);
    assert.match(result.stdout, /ENTRY skip-missing\s+src\/gone\.py/);
    const after = JSON.parse(readText(baselinePath));
    assert.deepEqual(after.files["src/gone.py"], { lines: 300, bytes: 600 });
});

test("absorb: --only 点名消失条目 + --prune ⇒ 收账删除该条", () => {
    const root = mkdtempSync(join(tmpdir(), "file-size-gone2-"));
    mkdirSync(join(root, "src"), { recursive: true });
    writeFileSync(join(root, "src", "a.py"), "x\n".repeat(150));
    const configPath = writeConfig(root, {
        repoRoot: ".",
        scanRoots: ["src"],
        includeExtensions: [".py"],
        excludeDirs: [],
        defaultThresholds: ABSORB_THRESHOLDS,
        prefixThresholds: [],
        exemptExtensions: [],
        baseline: "file-size-baseline.json",
    });
    const baselinePath = join(root, "file-size-baseline.json");
    writeFileSync(
        baselinePath,
        JSON.stringify(
            {
                files: {
                    "src/a.py": { lines: 150, bytes: 300 },
                    "src/gone.py": { lines: 300, bytes: 600 },
                },
                $exempt: {},
            },
            null,
            4,
        ) + "\n",
        "utf8",
    );
    const result = spawnSync(
        process.execPath,
        [
            SCRIPT,
            "--config",
            configPath,
            "--write-baseline",
            "--only",
            "src/gone.py",
            "--prune",
        ],
        { cwd: root, encoding: "utf8", windowsHide: true },
    );
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /ENTRY drop\s+src\/gone\.py/);
    const after = JSON.parse(readText(baselinePath));
    assert.equal(after.files["src/gone.py"], undefined);
    assert.deepEqual(after.files["src/a.py"], { lines: 150, bytes: 300 });
});

test("absorb: --allow-over-error 默认关闭 —— 不给它仍拒写跨 error 条目", () => {
    const tree = setupAbsorbTree(
        { "huge.py": 250 },
        { "src/huge.py": { lines: 240, bytes: 480 } },
    );
    const before = readText(tree.baselinePath);
    const result = runAbsorb(tree, [
        "--write-baseline",
        "--only",
        "src/huge.py",
        "--reason",
        "只写理由不开开关",
    ]);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /E_ABSORB_OVER_ERROR/);
    assert.equal(readText(tree.baselinePath), before);
});

test("absorb: --allow-over-error 缺 --reason ⇒ 用法错 exit 2", () => {
    const tree = setupAbsorbTree(
        { "huge.py": 250 },
        { "src/huge.py": { lines: 240, bytes: 480 } },
    );
    const result = runAbsorb(tree, [
        "--write-baseline",
        "--only",
        "src/huge.py",
        "--allow-over-error",
    ]);
    assert.equal(result.status, 2);
    assert.match(result.stderr, /--allow-over-error 必须配 --reason/);
});

test("absorb: --allow-over-error 只能配 --only（禁止给整批重写开口子）", () => {
    const tree = setupAbsorbTree({ "a.py": 150 }, { "src/a.py": { lines: 120, bytes: 240 } });
    const result = runAbsorb(tree, [
        "--write-baseline",
        "--all",
        "--allow-over-error",
        "--reason",
        "x",
    ]);
    assert.equal(result.status, 2);
    assert.match(result.stderr, /只能与 --only 同用/);
});

test("absorb: --allow-over-error 显式放行时打 OVERRIDE 与 WARN，且只影响点名项", () => {
    const tree = setupAbsorbTree(
        { "huge.py": 250, "other.py": 160 },
        {
            "src/huge.py": { lines: 240, bytes: 480 },
            "src/other.py": { lines: 150, bytes: 300 },
        },
    );
    const result = runAbsorb(tree, [
        "--write-baseline",
        "--only",
        "src/huge.py",
        "--allow-over-error",
        "--reason",
        "Lead 明确指示吸收的超 error 单项",
    ]);
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /OVERRIDE/);
    assert.match(result.stderr, /E_ABSORB_OVER_ERROR_OVERRIDE/);
    const after = JSON.parse(readText(tree.baselinePath));
    assert.deepEqual(after.files["src/huge.py"], { lines: 250, bytes: 500 });
    // 未点名的条目不得被顺带抬高
    assert.deepEqual(after.files["src/other.py"], { lines: 150, bytes: 300 });
});
