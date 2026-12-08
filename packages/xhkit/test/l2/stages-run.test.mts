import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, existsSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { spawnSync } from "node:child_process";

import { HOST_STAGES, STAGE_COMMANDS, STAGE_ORDER, type StageName } from "../../src/l2/stages.mts";
import { executeStages, type StageRunDependencies, type StageRunOptions } from "../../src/l2/stages-run.mts";

function makeRepo(dirty = false) {
    const dir = mkdtempSync(join(tmpdir(), "stages-run-"));
    const git = (args: string[]) =>
        spawnSync("git", ["-C", dir, ...args], { encoding: "utf8", windowsHide: true });
    assert.equal(git(["init", "-q"]).status, 0);
    writeFileSync(join(dir, "README.md"), "fixture\n", "utf8");
    assert.equal(git(["add", "README.md"]).status, 0);
    const commit = git([
        "-c", "user.name=stages-run-test",
        "-c", "user.email=stages-run-test@example.invalid",
        "commit", "-q", "-m", "fixture",
    ]);
    assert.equal(commit.status, 0, commit.stderr);
    if (dirty) writeFileSync(join(dir, "lane-wip.txt"), "other lane WIP\n", "utf8");
    const head = git(["rev-parse", "HEAD"]).stdout.trim();
    return { dir, head };
}

function makeOptions(runDir: string, head: string, overrides: Partial<StageRunOptions> = {}): StageRunOptions {
    return {
        runDir,
        run: 1,
        stages: [...STAGE_ORDER],
        only: null,
        from: null,
        stack: null,
        head,
        headSource: "git",
        requireClean: true,
        ...overrides,
    };
}

function deps(overrides: Partial<StageRunDependencies> = {}): StageRunDependencies {
    return {
        run: (stage: StageName) => ({ exit: 0, seconds: 1 }),
        probeStack: () => ({ healthy: true, detail: "reuse" }),
        startStack: () => ({ exit: 0, seconds: 1 }),
        checkResidual: () => ({ ok: true, detail: "clean" }),
        ...overrides,
    };
}

test("full run writes canonical results with all six steps and no cache", () => {
    const repo = makeRepo();
    const runDir = join(repo.dir, "run");
    try {
        const result = executeStages(repo.dir, makeOptions(runDir, repo.head), deps());
        assert.equal(result.complete, true);
        const canonical = join(runDir, "run1-results.json");
        assert.ok(existsSync(canonical));
        const payload = JSON.parse(readFileSync(canonical, "utf8"));
        assert.equal(payload.head, repo.head);
        assert.equal(payload.headSource, "git");
        assert.equal(payload.complete, true);
        for (const stage of STAGE_ORDER) {
            const step = payload.steps.find((entry: { name: string }) => entry.name === stage);
            assert.ok(step, `缺少 ${stage}`);
            assert.equal(step.cached, false);
            assert.equal(step.exit, 0);
            assert.equal(step.command, STAGE_COMMANDS[stage].join(" "));
            assert.equal(typeof step.log, "string");
        }
        assert.equal(payload.steps.some((step: { name: string }) => step.name === "stack"), false);
    } finally {
        rmSync(repo.dir, { recursive: true, force: true });
    }
});

test("partial run never writes canonical results", () => {
    const repo = makeRepo();
    const runDir = join(repo.dir, "run");
    try {
        executeStages(
            repo.dir,
            makeOptions(runDir, repo.head, { stages: ["build", "typecheck"], only: ["build", "typecheck"] }),
            deps(),
        );
        assert.equal(existsSync(join(runDir, "run1-results.json")), false);
        assert.ok(existsSync(join(runDir, "run1-partial-build-typecheck.json")));
    } finally {
        rmSync(repo.dir, { recursive: true, force: true });
    }
});

test("dirty worktree is rejected before writing results", () => {
    const repo = makeRepo(true);
    const runDir = join(repo.dir, "run");
    try {
        assert.throws(
            () => executeStages(repo.dir, makeOptions(runDir, repo.head), deps()),
            /工作树不干净/u,
        );
        assert.equal(existsSync(runDir), false, "dirty rejection must not create the run dir");
        assert.equal(existsSync(join(runDir, "run1-results.json")), false);
    } finally {
        rmSync(repo.dir, { recursive: true, force: true });
    }
});

test("head override is recorded as override", () => {
    const repo = makeRepo();
    const runDir = join(repo.dir, "run");
    try {
        const result = executeStages(
            repo.dir,
            makeOptions(runDir, "deadbeef", { headSource: "override" }),
            deps(),
        );
        assert.equal(result.head, "deadbeef");
        assert.equal(result.headSource, "override");
    } finally {
        rmSync(repo.dir, { recursive: true, force: true });
    }
});

test("host failure stops before host-approval", () => {
    const repo = makeRepo();
    const runDir = join(repo.dir, "run");
    try {
        const result = executeStages(
            repo.dir,
            makeOptions(runDir, repo.head),
            deps({
                run: (stage) => ({ exit: HOST_STAGES.has(stage) ? 2 : 0, seconds: 1 }),
            }),
        );
        assert.equal(result.complete, false);
        const names = result.steps.map((step) => step.name);
        assert.ok(!names.includes("host-approval"));
        const canonical = join(runDir, "run1-results.json");
        assert.equal(existsSync(canonical), true, "a full run that fails must still replace the latest canonical");
        const payload = JSON.parse(readFileSync(canonical, "utf8"));
        assert.equal(payload.complete, false);
        assert.equal(payload.partial, false);
        assert.equal(payload.nextFrom, "host-e2e");
        assert.equal(payload.steps.some((step: { name: string }) => step.name === "stack"), false);
        assert.equal(readdirSync(runDir).some((name) => name.startsWith("run1-partial-")), false);
    } finally {
        rmSync(repo.dir, { recursive: true, force: true });
    }
});

test("partial result does not bind a canonical run number", () => {
    const repo = makeRepo();
    const runDir = join(repo.dir, "run");
    try {
        mkdirSync(runDir, { recursive: true });
        writeFileSync(join(runDir, "run2-results.json"), "{}\n", "utf8");
        assert.equal(existsSync(join(runDir, "run3-results.json")), false);
    } finally {
        rmSync(repo.dir, { recursive: true, force: true });
    }
});

test("all six stages with --only still cannot write canonical results", () => {
    const repo = makeRepo();
    const runDir = join(repo.dir, "run");
    try {
        const result = executeStages(
            repo.dir,
            makeOptions(runDir, repo.head, {
                stages: [...STAGE_ORDER],
                only: [...STAGE_ORDER],
            }),
            deps(),
        );
        assert.equal(result.complete, false);
        assert.equal(result.partial, true);
        assert.equal(existsSync(join(runDir, "run1-results.json")), false);
    } finally {
        rmSync(repo.dir, { recursive: true, force: true });
    }
});

test("default host stages neither probe nor start a dev stack", () => {
    const repo = makeRepo();
    const runDir = join(repo.dir, "run");
    let probes = 0;
    let starts = 0;
    try {
        const result = executeStages(
            repo.dir,
            makeOptions(runDir, repo.head),
            deps({
                probeStack: () => {
                    probes += 1;
                    return { healthy: true, detail: "reuse" };
                },
                startStack: () => {
                    starts += 1;
                    return { exit: 0, seconds: 1 };
                },
            }),
        );
        assert.equal(result.complete, true);
        assert.equal(probes, 0);
        assert.equal(starts, 0);
        assert.equal(result.steps.some((step) => step.name === "stack"), false);
    } finally {
        rmSync(repo.dir, { recursive: true, force: true });
    }
});

test("explicit --stack reuses a healthy stack and records one stack step", () => {
    const repo = makeRepo();
    const runDir = join(repo.dir, "run");
    let probes = 0;
    try {
        const result = executeStages(
            repo.dir,
            makeOptions(runDir, repo.head, { stack: "2" }),
            deps({
                probeStack: (stackId) => {
                    assert.equal(stackId, "2");
                    probes += 1;
                    return { healthy: true, detail: "reuse" };
                },
            }),
        );
        assert.equal(result.complete, true);
        assert.equal(probes, 1);
        const stackSteps = result.steps.filter((step) => step.name === "stack");
        assert.equal(stackSteps.length, 1);
        assert.equal(stackSteps[0]?.exit, 0);
        assert.equal(stackSteps[0]?.verdict, "PASS");
    } finally {
        rmSync(repo.dir, { recursive: true, force: true });
    }
});

test("explicit unhealthy stack is started and a failure stops the run", () => {
    const repo = makeRepo();
    const runDir = join(repo.dir, "run");
    try {
        const result = executeStages(
            repo.dir,
            makeOptions(runDir, repo.head, { stack: "2" }),
            deps({
                probeStack: () => ({ healthy: false, detail: "no stack" }),
                startStack: (stackId) => {
                    assert.equal(stackId, "2");
                    return { exit: 4, seconds: 2 };
                },
            }),
        );
        const stack = result.steps.find((step) => step.name === "stack");
        assert.ok(stack);
        assert.equal(stack.cached, false);
        assert.equal(stack.exit, 4);
        assert.ok(!result.steps.some((step) => step.name === "host-e2e"));
    } finally {
        rmSync(repo.dir, { recursive: true, force: true });
    }
});
