import assert from "node:assert/strict";
import { existsSync } from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { E2E_COMMANDS } from "../src/e2e.mts";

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
    for (const command of Object.values(E2E_COMMANDS)) {
        assert.ok(existsSync(path.join(src, command.script)), command.script);
    }
});

test("e2e help is discoverable without running a probe", () => {
    const result = run(["e2e", "--help"]);
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /xhkit e2e <command>/);
});

test("unknown tool command is a usage error", () => {
    const result = run(["e2e", "missing"]);
    assert.equal(result.status, 4);
    assert.match(result.stderr, /未知命令/);
});
