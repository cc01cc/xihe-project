import assert from "node:assert/strict";
import { mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const cli = path.join(root, "src", "cli.mts");

function run(args, cwd = root) {
    return spawnSync(process.execPath, [cli, ...args], {
        cwd,
        encoding: "utf8",
        windowsHide: true,
    });
}

function fixture(command) {
    const dir = mkdtempSync(path.join(tmpdir(), "xhkit-"));
    const registry = path.join(dir, "gates.registry.json");
    writeFileSync(
        registry,
        JSON.stringify({
            schema: "devkit-gates/2",
            gates: [
                {
                    id: "fixture",
                    mode: "enforce",
                    category: "test",
                    miseFile: "mise.toml",
                    dir: ".",
                    command,
                },
            ],
        }),
        "utf8",
    );
    return { dir, registry };
}

test("gate list --json is machine readable", () => {
    const result = run(["gate", "list", "--json"]);
    assert.equal(result.status, 0, result.stderr);
    const body = JSON.parse(result.stdout);
    assert.equal(body.schema, "devkit-gates/2");
    assert.ok(body.gates.length > 0);
    assert.ok(body.gates.every((gate) => typeof gate.id === "string"));
});

test("gate run executes a passing registry command", () => {
    const { dir, registry } = fixture('node -e "process.exit(0)"');
    const result = run(
        ["gate", "run", "fixture", "--registry", registry, "--workspace-root", dir, "--json"],
        dir,
    );
    assert.equal(result.status, 0, result.stderr);
    assert.equal(JSON.parse(result.stdout).exit, 0);
});

test("gate run returns 1 for a failing gate", () => {
    const { dir, registry } = fixture('node -e "process.exit(1)"');
    const result = run(
        ["gate", "run", "fixture", "--registry", registry, "--workspace-root", dir, "--json"],
        dir,
    );
    assert.equal(result.status, 1);
    assert.equal(JSON.parse(result.stdout).results[0].code, 1);
});

test("unknown gate is a usage error", () => {
    const { dir, registry } = fixture('node -e "process.exit(0)"');
    const result = run(
        ["gate", "run", "missing", "--registry", registry, "--workspace-root", dir],
        dir,
    );
    assert.equal(result.status, 4);
    assert.match(result.stderr, /未知门/);
});
