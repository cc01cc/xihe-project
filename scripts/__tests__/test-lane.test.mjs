#!/usr/bin/env node
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";
import { test } from "node:test";

import {
    DEFAULT_REPO_ROOT,
    buildPlan,
    distribute,
    failedCpClasses,
    failedUiFiles,
    loadConfig,
    parseShard,
    validateLaneConfig,
} from "../test-lane.mjs";

const config = loadConfig(DEFAULT_REPO_ROOT);

test("shard parser accepts i/n and rejects out-of-range values", () => {
    assert.deepEqual(parseShard("2/4"), { index: 2, count: 4 });
    assert.equal(parseShard(""), null);
    for (const bad of ["0/4", "5/4", "1", "a/4", "1/0"]) {
        assert.throws(() => parseShard(bad), /--shard/);
    }
});

test("shard distribution covers every item exactly once", () => {
    const items = Array.from({ length: 101 }, (_, index) => `case-${index}`);
    const shards = distribute(items, 4);
    assert.equal(shards.length, 4);
    const flattened = shards.flat();
    assert.equal(flattened.length, items.length);
    assert.deepEqual(new Set(flattened), new Set(items));
    assert.ok(Math.max(...shards.map((shard) => shard.length)) - Math.min(...shards.map((shard) => shard.length)) <= 1);
});

test("checked-in lane config is valid", () => {
    assert.deepEqual(validateLaneConfig(DEFAULT_REPO_ROOT, config), []);
});

test("ui-unit p0 expands to explicit specs plus the JSON reporter", () => {
    const plan = buildPlan(DEFAULT_REPO_ROOT, config, "ui-unit", {
        profile: "p0",
        shard: null,
        resume: false,
    });
    assert.equal(plan.command, process.execPath);
    assert.ok(plan.args.includes("run"));
    assert.ok(plan.args.includes("src/views/auth/__tests__/LoginView.spec.ts"));
    assert.ok(plan.args.includes("--reporter=json"));
    assert.ok(plan.args.some((arg) => arg.startsWith("--outputFile=")));
});

test("ui-unit nightly shard maps to vitest --shard", () => {
    const plan = buildPlan(DEFAULT_REPO_ROOT, config, "ui-unit", {
        profile: "nightly",
        shard: parseShard("3/4"),
        resume: false,
    });
    assert.ok(plan.args.includes("--shard=3/4"));
});

test("cp nightly refuses to run without a shard", () => {
    assert.throws(
        () => buildPlan(DEFAULT_REPO_ROOT, config, "cp", { profile: "nightly", shard: null, resume: false }),
        /cp nightly requires --shard/,
    );
});

test("cp shard uses the existing cp-test-run wrapper", () => {
    const plan = buildPlan(DEFAULT_REPO_ROOT, config, "cp", {
        profile: "nightly",
        shard: parseShard("2/4"),
        resume: false,
    });
    assert.equal(plan.command, process.execPath);
    assert.ok(plan.args[0].endsWith("cp-test-run.mts"));
    assert.ok(plan.args[1].startsWith("-Dsurefire.includesFile="));
    assert.ok(plan.classes.length > 100);
});

test("cp fresh build isolates stale target/test-classes", () => {
    const plan = buildPlan(DEFAULT_REPO_ROOT, config, "cp", {
        profile: "p0",
        shard: null,
        resume: false,
        freshBuild: true,
    });
    assert.ok(plan.args.includes("-Dxihe.build.suffix=testlane"));
    assert.ok(plan.cpReports.endsWith("target-testlane\\surefire-reports"));
});

test("host p0 keeps the keypath and shard arguments", () => {
    const plan = buildPlan(DEFAULT_REPO_ROOT, config, "host", {
        profile: "p0",
        shard: parseShard("1/4"),
        resume: false,
    });
    assert.ok(plan.args.includes("--keypath=config/w3-keypath.txt"));
    assert.ok(plan.args.includes("--shard=1/4"));
});

test("CLI dry-run exits 0 and emits a plan", () => {
    const result = spawnSync(process.execPath, [
        path.join(DEFAULT_REPO_ROOT, "scripts", "test-lane.mjs"),
        "ui-unit", "--profile", "p0", "--dry-run", "--json",
    ], { encoding: "utf8" });
    assert.equal(result.status, 0, result.stderr);
    const payload = JSON.parse(result.stdout);
    assert.equal(payload.layer, "ui-unit");
    assert.equal(payload.profile, "p0");
});

test("resume reads failed UI files from the last JSON report", () => {
    const root = mkdtempSync(path.join(os.tmpdir(), "test-lane-ui-"));
    try {
        const report = path.join(root, "report.json");
        writeFileSync(report, JSON.stringify({
            testResults: [
                { name: "src/a.spec.ts", status: "passed", assertionResults: [{ status: "passed" }] },
                { name: "src/b.spec.ts", status: "failed", assertionResults: [{ status: "failed" }] },
            ],
        }), "utf8");
        assert.deepEqual(failedUiFiles(report), ["src/b.spec.ts"]);
    } finally {
        rmSync(root, { recursive: true, force: true });
    }
});

test("resume reads failed CP classes from Surefire XML", () => {
    const root = mkdtempSync(path.join(os.tmpdir(), "test-lane-cp-"));
    try {
        mkdirSync(root, { recursive: true });
        writeFileSync(path.join(root, "TEST-a.xml"), [
            "<testsuite>",
            "<testcase classname=\"com.example.ATest\" name=\"ok\"/>",
            "<testcase classname=\"com.example.BTest\" name=\"bad\"><failure/></testcase>",
            "</testsuite>",
        ].join(""), "utf8");
        assert.deepEqual(failedCpClasses(root), ["com.example.BTest"]);
    } finally {
        rmSync(root, { recursive: true, force: true });
    }
});
