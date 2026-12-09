#!/usr/bin/env node
/** task-2109: fixtures for the test duration budget gate (no runner needed). */
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";
import { test } from "node:test";

const SCRIPT = path.join(import.meta.dirname, "check-test-budget.mts");

interface Fixture {
    dir: string;
    artifacts: string;
    baseline: string;
    registry: string;
    cleanup: () => void;
}

function fixture(files: Record<string, string | Record<string, unknown>>, registry: Record<string, unknown> = { entries: [] }): Fixture {
    const dir = mkdtempSync(path.join(os.tmpdir(), "test-budget-"));
    const artifacts = path.join(dir, "artifacts");
    mkdirSync(artifacts, { recursive: true });
    for (const [name, body] of Object.entries(files)) {
        const target = path.join(artifacts, name);
        mkdirSync(path.dirname(target), { recursive: true });
        writeFileSync(target, typeof body === "string" ? body : JSON.stringify(body), "utf8");
    }
    const baseline = path.join(dir, "baseline.json");
    const registryPath = path.join(dir, "slow-suite.json");
    writeFileSync(registryPath, JSON.stringify(registry), "utf8");
    return {
        dir,
        artifacts,
        baseline,
        registry: registryPath,
        cleanup: () => rmSync(dir, { recursive: true, force: true }),
    };
}

function run(fx: Fixture, extra: string[] = []) {
    return spawnSync(process.execPath, [
        SCRIPT,
        "--artifacts", fx.artifacts,
        "--baseline", fx.baseline,
        "--slow-registry", fx.registry,
        ...extra,
    ], { encoding: "utf8", windowsHide: true });
}

function playwright(tests: Array<{ title: string; duration: number; status?: string }>) {
    return {
        suites: [{
            title: "demo.spec.ts",
            file: "demo.spec.ts",
            specs: tests.map((item) => ({
                title: item.title,
                file: "demo.spec.ts",
                tests: [{ results: [{ duration: item.duration, status: item.status ?? "passed" }] }],
            })),
        }],
    };
}

function vitest(tests: Array<{ title: string; duration: number; status?: string }>) {
    return {
        testResults: [{
            name: "src/demo.spec.ts",
            assertionResults: tests.map((item) => ({
                ancestorTitles: ["demo"],
                title: item.title,
                duration: item.duration,
                status: item.status ?? "passed",
            })),
        }],
    };
}

test("30s boundary warns but does not fail", () => {
    const fx = fixture({ "playwright.json": playwright([{ title: "over-thirty", duration: 30_001 }]) });
    try {
        const result = run(fx, ["--layer", "ui-mock"]);
        assert.equal(result.status, 0, result.stderr);
        assert.match(result.stdout, /TEST_OVER_30S/);
    } finally {
        fx.cleanup();
    }
});

test("60s boundary fails without @slow", () => {
    const fx = fixture({ "playwright.json": playwright([{ title: "over-sixty", duration: 60_001 }]) });
    try {
        const result = run(fx, ["--layer", "ui-mock"]);
        assert.equal(result.status, 1);
        assert.match(result.stderr, /TEST_OVER_60S/);
        assert.match(result.stderr, /missing slow registry entry/);
    } finally {
        fx.cleanup();
    }
});

test("@slow with owner, reason and expiry passes", () => {
    const fx = fixture(
        { "playwright.json": playwright([{ title: "@slow long case", duration: 90_000 }]) },
        {
            entries: [{
                test: "*@slow long case*",
                owner: "ui-e2e",
                reason: "provider download",
                expires: "2099-12-31",
            }],
        },
    );
    try {
        const result = run(fx, ["--layer", "ui-real"]);
        assert.equal(result.status, 0, result.stderr);
        assert.doesNotMatch(result.stderr, /TEST_OVER_60S/);
    } finally {
        fx.cleanup();
    }
});

test("@slow with expired registry fails", () => {
    const fx = fixture(
        { "playwright.json": playwright([{ title: "@slow stale case", duration: 90_000 }]) },
        {
            entries: [{
                test: "*stale case*",
                owner: "ui-e2e",
                reason: "old exemption",
                expires: "2020-01-01",
            }],
        },
    );
    try {
        const result = run(fx, ["--layer", "ui-real"]);
        assert.equal(result.status, 1);
        assert.match(result.stderr, /expired/);
    } finally {
        fx.cleanup();
    }
});

test("vitest JSON is parsed", () => {
    const fx = fixture({ "vitest.json": vitest([{ title: "over-thirty", duration: 31_000 }]) });
    try {
        const result = run(fx, ["--layer", "ui-unit"]);
        assert.equal(result.status, 0, result.stderr);
        assert.match(result.stdout, /TEST_OVER_30S/);
    } finally {
        fx.cleanup();
    }
});

test("junit XML attributes and failure bodies are parsed", () => {
    const xml = [
        "<testsuite name=\"DemoTest\">",
        "<testcase classname=\"DemoTest\" name=\"fast\" time=\"0.5\"/>",
        "<testcase classname=\"DemoTest\" name=\"slow\" time=\"65.0\"><failure message=\"x\"/></testcase>",
        "</testsuite>",
    ].join("");
    const fx = fixture({ "surefire/TEST-Demo.xml": xml });
    try {
        const result = run(fx, ["--layer", "cp"]);
        assert.equal(result.status, 1);
        assert.match(result.stderr, /TEST_OVER_60S/);
        assert.match(result.stdout, /records=2/);
    } finally {
        fx.cleanup();
    }
});

test("pytest JSON is parsed", () => {
    const payload = {
        tests: [
            { nodeid: "tests/test_demo.py::test_fast", duration: 0.2, outcome: "passed" },
            { nodeid: "tests/test_demo.py::test_slow", duration: 61.0, outcome: "passed" },
        ],
    };
    const fx = fixture({ "pytest.json": payload });
    try {
        const result = run(fx, ["--layer", "agent"]);
        assert.equal(result.status, 1);
        assert.match(result.stderr, /TEST_OVER_60S/);
    } finally {
        fx.cleanup();
    }
});

test("rust libtest NDJSON is parsed", () => {
    const lines = [
        JSON.stringify({ type: "test", event: "ok", name: "fast", exec_time: 0.1 }),
        JSON.stringify({ type: "test", event: "ok", name: "slow", exec_time: 62.0 }),
    ].join("\n");
    const fx = fixture({ "cargo.ndjson": lines });
    try {
        const result = run(fx, ["--layer", "runtime"]);
        assert.equal(result.status, 1);
        assert.match(result.stderr, /TEST_OVER_60S/);
    } finally {
        fx.cleanup();
    }
});

test("require-artifacts fails when nothing exists", () => {
    const fx = fixture({});
    try {
        rmSync(fx.artifacts, { recursive: true, force: true });
        const result = run(fx, ["--require-artifacts"]);
        assert.equal(result.status, 1);
        assert.match(result.stderr, /no test artifacts/);
    } finally {
        fx.cleanup();
    }
});

test("missing artifacts is NOT_EVALUATED, never a pass", () => {
    const fx = fixture({});
    try {
        rmSync(fx.artifacts, { recursive: true, force: true });
        const result = run(fx);
        assert.equal(result.status, 0);
        assert.match(result.stdout, /NOT_EVALUATED/);
        assert.match(result.stdout, /not a pass/);
    } finally {
        fx.cleanup();
    }
});

test("spec over 5 minutes warns", () => {
    const tests = Array.from({ length: 7 }, (_, index) => ({ title: `case-${index}`, duration: 45_000 }));
    const fx = fixture({ "playwright.json": playwright(tests) });
    try {
        const result = run(fx, ["--layer", "ui-mock"]);
        assert.equal(result.status, 0, result.stderr);
        assert.match(result.stdout, /SPEC_OVER_5MIN/);
    } finally {
        fx.cleanup();
    }
});

test("suite over 10 minutes warns and over 20 minutes fails", () => {
    const warn = fixture({ "playwright.json": playwright([{ title: "case", duration: 1_000 }]) });
    try {
        const result = run(warn, ["--layer", "ui-mock", "--stage-seconds", "700"]);
        assert.equal(result.status, 0, result.stderr);
        assert.match(result.stdout, /SUITE_OVER_10MIN/);
    } finally {
        warn.cleanup();
    }
    const fail = fixture({ "playwright.json": playwright([{ title: "case", duration: 1_000 }]) });
    try {
        const result = run(fail, ["--layer", "ui-mock", "--stage-seconds", "1300"]);
        assert.equal(result.status, 1);
        assert.match(result.stderr, /SUITE_OVER_20MIN/);
    } finally {
        fail.cleanup();
    }
});

test("playwright stats.duration is used instead of summing parallel tests", () => {
    const payload = {
        stats: { duration: 700_000 },
        suites: [{
            title: "demo.spec.ts",
            file: "demo.spec.ts",
            specs: [{ title: "case", file: "demo.spec.ts", tests: [{ results: [{ duration: 1_000, status: "passed" }] }] }],
        }],
    };
    const fx = fixture({ "playwright.json": payload });
    try {
        const result = run(fx, ["--layer", "ui-mock"]);
        assert.equal(result.status, 0, result.stderr);
        assert.match(result.stdout, /SUITE_OVER_10MIN/);
        assert.match(result.stdout, /elapsed/);
    } finally {
        fx.cleanup();
    }
});

test("junit parallel suites use wall-clock interval instead of summing class times", () => {
    const xml = [
        "<testsuite name=\"A\" time=\"700\" timestamp=\"2026-12-09T00:00:00Z\">",
        "<testcase classname=\"A\" name=\"a\" time=\"1\"/>",
        "</testsuite>",
        "<testsuite name=\"B\" time=\"700\" timestamp=\"2026-12-09T00:00:00Z\">",
        "<testcase classname=\"B\" name=\"b\" time=\"1\"/>",
        "</testsuite>",
    ].join("");
    const fx = fixture({ "surefire/TEST-Parallel.xml": xml });
    try {
        const result = run(fx, ["--layer", "cp"]);
        assert.equal(result.status, 0, result.stderr);
        assert.match(result.stdout, /SUITE_OVER_10MIN/);
        assert.doesNotMatch(result.stderr, /SUITE_OVER_20MIN/);
    } finally {
        fx.cleanup();
    }
});

test("baseline regression fails and can only ratchet down", () => {
    const fx = fixture({ "playwright.json": playwright([{ title: "case", duration: 5_000 }]) });
    try {
        writeFileSync(fx.baseline, JSON.stringify({ schema: 1, suites: { "ui-mock": 1 } }), "utf8");
        const regression = run(fx, ["--layer", "ui-mock"]);
        assert.equal(regression.status, 1);
        assert.match(regression.stderr, /BASELINE_REGRESSION/);

        writeFileSync(fx.baseline, JSON.stringify({ schema: 1, suites: { "ui-mock": 60 } }), "utf8");
        const update = run(fx, ["--layer", "ui-mock", "--update-baseline"]);
        assert.equal(update.status, 0, update.stderr);
        const raising = run(fx, ["--layer", "ui-mock", "--update-baseline"]);
        assert.equal(raising.status, 0, raising.stderr);
        writeFileSync(fx.baseline, JSON.stringify({ schema: 1, suites: { "ui-mock": 1 } }), "utf8");
        const raise = run(fx, ["--layer", "ui-mock", "--update-baseline"]);
        assert.equal(raise.status, 1);
        assert.match(raise.stderr, /baseline can only go down/);
    } finally {
        fx.cleanup();
    }
});

