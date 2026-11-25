import assert from "node:assert/strict";
import { mkdtempSync, mkdirSync, writeFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const SCRIPT = fileURLToPath(new URL("./check-length-gates.mjs", import.meta.url));

function configFor() {
    return {
        repoRoot: ".",
        fileSizeProfiles: {
            agent: {
                scanRoots: ["packages/agent/src"],
                includeExtensions: [".py"],
                defaultThresholds: { errorLines: 900, errorBytes: 48_000 },
                baseline: { files: {}, $exempt: {} },
            },
            runtime: {
                scanRoots: ["packages/runtime/src"],
                includeExtensions: [".rs"],
                defaultThresholds: { errorLines: 1000, errorBytes: 48_000 },
                baseline: { files: {}, $exempt: {} },
            },
        },
        modules: [
            {
                id: "ui",
                displayName: "UI",
                checks: [
                    {
                        kind: "js-module",
                        path: "packages/ui/scripts/check-file-size.mjs",
                        requiredExports: ["THRESHOLDS", "evaluate", "buildBaseline"],
                    },
                    {
                        kind: "package-script",
                        path: "packages/ui/package.json",
                        script: "lint",
                        contains: "check-file-size.mjs",
                    },
                ],
            },
            {
                id: "control-plane",
                displayName: "CP",
                checks: [
                    {
                        kind: "text",
                        path: "packages/control-plane/checkstyle.xml",
                        all: [
                            "<module name=\"FileLength\">",
                            "<module name=\"LineLength\">",
                            "<module name=\"MethodLength\">",
                        ],
                    },
                    {
                        kind: "text",
                        path: "packages/control-plane/checkstyle-test.xml",
                        all: ["<module name=\"FileLength\">"],
                    },
                ],
            },
            {
                id: "agent",
                displayName: "Agent",
                checks: [
                    {
                        kind: "text",
                        path: "packages/agent/pyproject.toml",
                        section: "[tool.ruff]",
                        all: ["\"C901\"", "\"PLR0915\""],
                    },
                    { kind: "file-size-profile", profile: "agent" },
                ],
            },
            {
                id: "runtime",
                displayName: "Runtime",
                checks: [
                    {
                        kind: "toml-lints-clippy",
                        path: "packages/runtime/Cargo.toml",
                        lint: "too_many_lines",
                    },
                    {
                        kind: "text",
                        path: "packages/runtime/clippy.toml",
                        all: ["too-many-lines-threshold"],
                    },
                    { kind: "file-size-profile", profile: "runtime" },
                ],
            },
        ],
    };
}

function writeTree(root, config) {
    const dirs = [
        "packages/ui/scripts",
        "packages/control-plane",
        "packages/agent",
        "packages/runtime",
    ];
    for (const dir of dirs) mkdirSync(join(root, dir), { recursive: true });

    writeFileSync(
        join(root, "packages/ui/scripts/check-file-size.mjs"),
        "export const THRESHOLDS = {};\nexport function evaluate() {}\nexport function buildBaseline() {}\n",
    );
    writeFileSync(
        join(root, "packages/ui/package.json"),
        JSON.stringify({ scripts: { lint: "node scripts/check-file-size.mjs" } }),
    );
    writeFileSync(
        join(root, "packages/control-plane/checkstyle.xml"),
        "<module name=\"FileLength\"></module>\n<module name=\"LineLength\"></module>\n<module name=\"MethodLength\"></module>\n",
    );
    writeFileSync(
        join(root, "packages/control-plane/checkstyle-test.xml"),
        "<module name=\"FileLength\"></module>\n",
    );
    writeFileSync(
        join(root, "packages/agent/pyproject.toml"),
        "[tool.ruff]\nlint.select = [\"E\", \"C901\", \"PLR0915\"]\n\n[tool.mypy]\nstrict = false\n",
    );
    writeFileSync(
        join(root, "packages/runtime/Cargo.toml"),
        "[package]\nname = \"demo\"\n\n[lints.clippy]\nall = \"warn\"\ntoo_many_lines = \"warn\"\n\n[dev-dependencies]\n",
    );
    writeFileSync(
        join(root, "packages/runtime/clippy.toml"),
        "too-many-lines-threshold = 1000\n",
    );

    const configPath = join(root, "length-gates.config.json");
    writeFileSync(configPath, JSON.stringify(config, null, 2));
    return configPath;
}

function run(root, configPath) {
    return spawnSync(process.execPath, [SCRIPT, "--config", configPath, "--root", root], {
        cwd: root,
        encoding: "utf8",
        windowsHide: true,
    });
}

test("all four gates present ⇒ PASS", () => {
    const root = mkdtempSync(join(tmpdir(), "length-gates-ok-"));
    const configPath = writeTree(root, configFor());
    const result = run(root, configPath);
    assert.equal(result.status, 0, result.stdout + result.stderr);
    assert.match(result.stdout, /PASS length-gates: 9 项 \/ 4 模块/);
});

test("removing the CP FileLength gate ⇒ red naming CP + file", () => {
    const root = mkdtempSync(join(tmpdir(), "length-gates-cp-"));
    const configPath = writeTree(root, configFor());
    writeFileSync(
        join(root, "packages/control-plane/checkstyle.xml"),
        "<module name=\"LineLength\"></module>\n<module name=\"MethodLength\"></module>\n",
    );
    const result = run(root, configPath);
    assert.equal(result.status, 1);
    assert.match(result.stdout, /FAIL  CP :: packages\/control-plane\/checkstyle\.xml :: 缺少 <module name="FileLength">/);
});

test("removing the Agent C901 selector ⇒ red", () => {
    const root = mkdtempSync(join(tmpdir(), "length-gates-agent-"));
    const configPath = writeTree(root, configFor());
    writeFileSync(
        join(root, "packages/agent/pyproject.toml"),
        "[tool.ruff]\nlint.select = [\"E\", \"PLR0915\"]\n\n[tool.mypy]\nstrict = false\n",
    );
    const result = run(root, configPath);
    assert.equal(result.status, 1);
    assert.match(result.stdout, /FAIL  Agent :: packages\/agent\/pyproject\.toml :: 缺少 "C901"/);
});

test("removing the Runtime too_many_lines lint ⇒ red", () => {
    const root = mkdtempSync(join(tmpdir(), "length-gates-rt-"));
    const configPath = writeTree(root, configFor());
    writeFileSync(
        join(root, "packages/runtime/Cargo.toml"),
        "[package]\nname = \"demo\"\n\n[lints.clippy]\nall = \"warn\"\n\n[dev-dependencies]\n",
    );
    const result = run(root, configPath);
    assert.equal(result.status, 1);
    assert.match(result.stdout, /FAIL  Runtime :: packages\/runtime\/Cargo\.toml :: 缺少 lint too_many_lines/);
});

test("removing the UI file-size wiring ⇒ red", () => {
    const root = mkdtempSync(join(tmpdir(), "length-gates-ui-"));
    const configPath = writeTree(root, configFor());
    writeFileSync(
        join(root, "packages/ui/package.json"),
        JSON.stringify({ scripts: { lint: "node scripts/lint-gates.mjs" } }),
    );
    const result = run(root, configPath);
    assert.equal(result.status, 1);
    assert.match(result.stdout, /FAIL  UI :: packages\/ui\/package\.json :: scripts\.lint 未包含 check-file-size\.mjs/);
});

test("removing a module entry ⇒ red naming the module", () => {
    const root = mkdtempSync(join(tmpdir(), "length-gates-mod-"));
    const config = configFor();
    config.modules = config.modules.filter((module) => module.id !== "runtime");
    const configPath = writeTree(root, config);
    const result = run(root, configPath);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /缺少模块 runtime/);
});

test("unreadable config ⇒ exit 2 (cannot judge)", () => {
    const root = mkdtempSync(join(tmpdir(), "length-gates-nocfg-"));
    const result = spawnSync(
        process.execPath,
        [SCRIPT, "--config", join(root, "missing.json"), "--root", root],
        { encoding: "utf8", windowsHide: true },
    );
    assert.equal(result.status, 2);
    assert.match(result.stderr, /读不到配置/);
});

test("config without modules ⇒ exit 2 (cannot judge)", () => {
    const root = mkdtempSync(join(tmpdir(), "length-gates-empty-"));
    const configPath = join(root, "empty.json");
    writeFileSync(configPath, JSON.stringify({ modules: [] }));
    const result = run(root, configPath);
    assert.equal(result.status, 2);
    assert.match(result.stderr, /配置没有 modules/);
});
