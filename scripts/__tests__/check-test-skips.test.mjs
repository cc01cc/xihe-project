#!/usr/bin/env node
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";
import { test } from "node:test";

import { compare, countText } from "../check-test-skips.mjs";

test("countText ignores comments and counts skip/fixme/only/todo", () => {
    const text = [
        "// test.skip('commented')",
        "test.skip(condition, 'why')",
        "test.fixme('later')",
        "test.only('narrow')",
        "test.todo('todo')",
    ].join("\n");
    assert.deepEqual(countText(text, "js"), { skip: 1, fixme: 1, only: 1, todo: 1 });
});

test("compare treats only as a hard failure even if the baseline allows it", () => {
    const violations = compare(
        { "ui-e2e": { skip: 1, fixme: 0, only: 1, todo: 0 } },
        { layers: { "ui-e2e": { skip: 5, fixme: 0, only: 1, todo: 0 } } },
    );
    assert.equal(violations.length, 1);
    assert.equal(violations[0].kind, "only");
    assert.equal(violations[0].hard, "only");
});

test("CLI blocks new skips and requires a reviewed widen reason", () => {
    const root = mkdtempSync(path.join(os.tmpdir(), "test-skips-"));
    try {
        const source = path.join(root, "packages", "ui", "src", "a.spec.ts");
        mkdirSync(path.dirname(source), { recursive: true });
        writeFileSync(source, "test.skip(cond, 'why')\n", "utf8");
        const script = path.join(import.meta.dirname, "..", "check-test-skips.mjs");
        const run = (args) => spawnSync(process.execPath, [script, "--repo-root", root, ...args], { encoding: "utf8" });

        const missing = run([]);
        assert.equal(missing.status, 1);
        assert.match(missing.stderr, /GROWTH ui-unit\.skip/);

        assert.equal(run(["--update-baseline"]).status, 0);
        assert.equal(run([]).status, 0);

        writeFileSync(source, "test.skip(cond, 'why')\ntest.skip(cond, 'again')\n", "utf8");
        const grown = run([]);
        assert.equal(grown.status, 1);
        assert.match(grown.stderr, /actual=2 baseline=1/);

        assert.equal(run(["--update-baseline"]).status, 1);
        const widened = run(["--update-baseline", "--allow-widen", "fixture"]);
        assert.equal(widened.status, 0, widened.stderr);
        assert.equal(run([]).status, 0);
    } finally {
        rmSync(root, { recursive: true, force: true });
    }
});
