import assert from "node:assert/strict";
import { existsSync } from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { E2E_COMMANDS } from "../src/e2e.mts";
import { L2_COMMANDS } from "../src/l2.mts";
import { PERF_COMMANDS } from "../src/perf.mts";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const src = path.join(root, "src");
const cli = path.join(src, "cli.mts");

function run(args) {
    return spawnSync(process.execPath, [cli, ...args], {
        cwd: root,
        encoding: "utf8",
        windowsHide: true,
    });
}

test("domain commands point at package-owned scripts", () => {
    for (const commands of [E2E_COMMANDS, PERF_COMMANDS, L2_COMMANDS]) {
        for (const command of Object.values(commands)) {
            assert.ok(existsSync(path.join(src, command.script)), command.script);
        }
    }
});

test("tool help is discoverable without running a probe", () => {
    for (const name of ["e2e", "perf", "l2"]) {
        const result = run([name, "--help"]);
        assert.equal(result.status, 0, result.stderr);
        assert.match(result.stdout, new RegExp(`xhkit ${name} <command>`));
    }
});

test("l2 batch-plan reads the shared config without starting a stack", () => {
    const result = run(["l2", "batch-plan", "--list", "--json"]);
    assert.equal(result.status, 0, result.stderr);
    const rows = JSON.parse(result.stdout);
    assert.ok(Array.isArray(rows));
    assert.ok(rows.some((row) => row.batch === "smoke"));
});

test("log help is forwarded to the package-owned implementation", () => {
    const result = run(["log", "--help"]);
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /xhkit log/);
});

test("unknown tool command is a usage error", () => {
    const result = run(["perf", "missing"]);
    assert.equal(result.status, 4);
    assert.match(result.stderr, /未知命令/);
});
