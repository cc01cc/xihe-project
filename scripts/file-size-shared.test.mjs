import assert from "node:assert/strict";
import { mkdtempSync, mkdirSync, writeFileSync } from "node:fs";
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
} from "./file-size-shared.mjs";

const SCRIPT = fileURLToPath(new URL("./file-size-shared.mjs", import.meta.url));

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
    });
    assert.equal(before.status, 1);
    assert.match(before.stderr, /FAIL file-size\[demo\]/);

    const wrote = spawnSync(
        process.execPath,
        [SCRIPT, "--config", configPath, "--write-baseline"],
        { cwd: root, encoding: "utf8" },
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
    });
    assert.equal(green.status, 0);
    assert.match(green.stdout, /PASS file-size\[demo\]/);

    writeFileSync(join(root, "src", "big.py"), "x\n".repeat(260));
    const grown = spawnSync(process.execPath, [SCRIPT, "--config", configPath], {
        cwd: root,
        encoding: "utf8",
    });
    assert.equal(grown.status, 1);
    assert.match(grown.stdout, /基线内变大/);
});
