import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import {
    HOST_SHARD_PORT_BASES,
    HostShardError,
    allShardPortLists,
    assignSpecsToShards,
    checkPortBlock,
    hostPortsForBase,
    isolateShardOutputArgs,
    mergeHostShardReports,
    parseShardSelection,
    planHostShard,
    sanitizeShardToken,
    shardPortBase,
    type PortBindVerdict,
} from "../../src/l2/host-shard.mts";

const root = resolve(process.cwd(), ".tmp", "test-host-shard");

function freeProbe(busy: number[] = []) {
    const busySet = new Set(busy);
    return async (port: number): Promise<PortBindVerdict> =>
        busySet.has(port) ? { state: "in-use", port } : { state: "free", port };
}

test("shard selection accepts i/n and refuses out-of-range values", () => {
    assert.deepEqual(parseShardSelection("3/4"), { index: 3, count: 4 });
    assert.equal(parseShardSelection(""), null);
    assert.throws(() => parseShardSelection("0/4"), HostShardError);
    assert.throws(() => parseShardSelection("5/4"), HostShardError);
    assert.throws(() => parseShardSelection("1/5"), HostShardError);
    assert.throws(() => parseShardSelection("nope"), HostShardError);
});

test("four shards have non-overlapping ports, data roots, artifacts and PG projects", () => {
    const plans = [1, 2, 3, 4].map((index) =>
        planHostShard({
            selection: { index, count: 4 },
            group: "w3-4",
            baseDataRoot: root,
            baseArtifactDir: root,
            runStamp: "20261208-abc",
        }),
    );
    const portBlocks = plans.map((plan) => plan.portBase);
    assert.deepEqual(portBlocks, [...HOST_SHARD_PORT_BASES]);
    assert.equal(new Set(plans.map((plan) => plan.dataRoot)).size, 4);
    assert.equal(new Set(plans.map((plan) => plan.artifactDir)).size, 4);
    assert.equal(new Set(plans.map((plan) => plan.pgProjectName)).size, 4);
    for (let index = 0; index < plans.length; index += 1) {
        for (let other = index + 1; other < plans.length; other += 1) {
            const a = new Set(allShardPortLists(4)[index]);
            const b = allShardPortLists(4)[other];
            assert.equal(b.some((port) => a.has(port)), false);
        }
    }
    // 27339 is OS-reserved; no shard block may include it.
    for (const plan of plans) {
        const block = new Set(allShardPortLists(4)[plan.index - 1]);
        assert.equal(block.has(27339), false);
    }
});

test("a busy fixed block is named, never silently shifted", async () => {
    const verdict = await checkPortBlock({
        portBase: 27100,
        probe: freeProbe([27104]),
    });
    assert.equal(verdict.ok, false);
    assert.deepEqual(verdict.busy, [27104]);
    assert.equal(shardPortBase({ index: 1 }), 27100);
    assert.throws(() => shardPortBase({ index: 1, requestedBase: 12630 }), HostShardError);
    assert.throws(() => shardPortBase({ index: 1, requestedBase: 27330 }), HostShardError);
});

test("same shard rerun keeps its slot but gets a fresh run root", () => {
    const first = planHostShard({
        selection: { index: 2, count: 4 },
        group: "w3-4",
        baseDataRoot: root,
        baseArtifactDir: root,
        runStamp: "first",
    });
    const rerun = planHostShard({
        selection: { index: 2, count: 4 },
        group: "w3-4",
        baseDataRoot: root,
        baseArtifactDir: root,
        runStamp: "second",
    });
    assert.equal(first.portBase, rerun.portBase);
    assert.equal(first.dataRoot, rerun.dataRoot);
    assert.equal(first.artifactDir, rerun.artifactDir);
    assert.notEqual(first.runId, rerun.runId);
    assert.notEqual(first.runIdPrefix, rerun.runIdPrefix);
    assert.notEqual(first.hostRoot, rerun.hostRoot);
    assert.notEqual(first.pgProjectName, rerun.pgProjectName);
    assert.equal(first.pgProjectName.startsWith("xihe-e2e-host-"), true);
});

test("spec assignment is stable, complete and disjoint", () => {
    const specs = Array.from({ length: 10 }, (_, index) => `e2e/real/spec-${index}.spec.ts`);
    const first = assignSpecsToShards(specs, 4);
    const second = assignSpecsToShards([...specs].reverse(), 4);
    assert.deepEqual(first, second);
    assert.equal(first.length, 4);
    assert.equal(first.flat().length, 10);
    assert.equal(new Set(first.flat()).size, 10);
    assert.throws(() => assignSpecsToShards([], 4), HostShardError);
    assert.throws(() => assignSpecsToShards(specs, 5), HostShardError);
});

test("merged reports require every shard exactly once and no duplicate specs", () => {
    const complete = mergeHostShardReports([
        { shard: 1, tests: 2, passed: 2, failed: 0, skipped: 0, durationMs: 100, specs: ["a"] },
        { shard: 2, tests: 1, passed: 1, failed: 0, skipped: 0, durationMs: 200, specs: ["b"] },
    ], 2);
    assert.equal(complete.complete, true);
    assert.equal(complete.tests, 3);
    assert.equal(complete.durationMs, 300);

    const partial = mergeHostShardReports([
        { shard: 1, tests: 2, passed: 1, failed: 1, skipped: 0, durationMs: 100, specs: ["a"] },
    ], 4);
    assert.equal(partial.complete, false);
    assert.deepEqual(partial.missingShards, [2, 3, 4]);

    const overlap = mergeHostShardReports([
        { shard: 1, tests: 1, passed: 1, failed: 0, skipped: 0, durationMs: 1, specs: ["a"] },
        { shard: 2, tests: 1, passed: 1, failed: 0, skipped: 0, durationMs: 1, specs: ["a"] },
    ], 2);
    assert.equal(overlap.complete, false);
    assert.deepEqual(overlap.duplicateSpecs, ["a"]);
});

test("port maps and group tokens stay in the e2e block", () => {
    assert.deepEqual(hostPortsForBase(27100), {
        ui: 27100,
        cp: 27101,
        agent: 27102,
        runtime: 27103,
        pg: 27104,
        fakeOAuth: 27110,
        fakeMcp: 27111,
        fakeLlm: 27112,
    });
    assert.equal(sanitizeShardToken(" W3 / Nightly "), "w3-nightly");
    assert.throws(() => sanitizeShardToken("///"), HostShardError);
});

test("shard mode isolates explicit Playwright output directories", () => {
    const artifactDir = resolve(root, "artifact");
    assert.deepEqual(
        isolateShardOutputArgs(["--output", "test-results/lane", "a.spec.ts"], { artifactDir }),
        ["--output", resolve(artifactDir, "test-results/lane"), "a.spec.ts"],
    );
    assert.deepEqual(
        isolateShardOutputArgs(["--output=../escape", "a.spec.ts"], { artifactDir }),
        [`--output=${resolve(artifactDir, "test-results", "escape")}`, "a.spec.ts"],
    );
    assert.deepEqual(
        isolateShardOutputArgs(["--output", "x"], { artifactDir, enabled: false }),
        ["--output", "x"],
    );
});

test("the planner prints four disjoint commands for the checked-in keypath", () => {
    const repoRoot = resolve(fileURLToPath(new URL(".", import.meta.url)), "../../../..");
    const result = spawnSync(
        process.execPath,
        ["packages/xhkit/src/l2/host-shard-plan.mts", "--keypath=config/w3-keypath.txt", "--group=w3-plan-check", "--json"],
        { cwd: repoRoot, encoding: "utf8", windowsHide: true },
    );
    assert.equal(result.status, 0, result.stderr);
    const payload = JSON.parse(result.stdout);
    assert.equal(payload.shards.length, 4);
    const specs = payload.shards.flatMap((shard: { specs: string[] }) => shard.specs);
    assert.equal(new Set(specs).size, 27);
    const commands = payload.shards.map((shard: { command: string }) => shard.command);
    assert.equal(new Set(commands).size, 4);
    for (const shard of payload.shards) {
        assert.equal(shard.specs.length > 0, true);
    }
});

