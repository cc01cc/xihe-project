import assert from "node:assert/strict";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { loadRegistry, commandsOf, resolveExecutorPath, validateExecutorFiles } from "../src/registry.mts";
import { selectGates } from "../src/gate.mts";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const workspaceRoot = path.resolve(root, "..", "..", "..");

test("real gate registry loads and has unique gate ids", () => {
    const registry = loadRegistry(path.join(root, "..", "devkit-core", "gates.registry.json"), workspaceRoot);
    assert.equal(registry.schema, "devkit-gates/2");
    assert.ok(registry.gates.length > 0);
    assert.equal(new Set(registry.gates.map((gate) => gate.id)).size, registry.gates.length);
    assert.ok(registry.gates.every((gate) => commandsOf(gate).length > 0));
    const aggregate = selectGates(registry, [], true);
    assert.ok(aggregate.length < registry.gates.length);
    assert.ok(aggregate.every((gate) => gate.aggregate !== false));
});

test("missing executor files are rejected", () => {
    const problems = validateExecutorFiles(
        {
            schema: "devkit-gates/2",
            gates: [
                {
                    id: "check:missing",
                    mode: "enforce",
                    command: "node missing.mjs",
                    executor: { kind: "script", file: "missing.mjs" },
                },
            ],
        },
        workspaceRoot,
    );
    assert.equal(problems.length, 1);
    assert.match(problems[0], /executor\.file 不存在/);
});

test("snapshot layout: A03-root can also serve as workspaceRoot", () => {
    // `round3-preflight --snapshot-root` passes an A03 checkout whose parent is not
    // the `one/` workspace. Registry paths still start with `A03-xihe/`; both
    // layouts must resolve to the same file.
    const file = "A03-xihe/packages/xhkit/src/gates/validate-openapi.mts";
    const standard = resolveExecutorPath(workspaceRoot, file);
    const snapshot = resolveExecutorPath(path.resolve(workspaceRoot, "A03-xihe"), file);
    assert.equal(standard, snapshot);
});
