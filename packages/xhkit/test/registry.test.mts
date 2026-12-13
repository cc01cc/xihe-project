import assert from "node:assert/strict";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { loadRegistry, commandsOf, resolveExecutorPath, validateExecutorFiles } from "../src/registry.mts";
import { selectGates } from "../src/gate.mts";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const repoRoot = path.resolve(root, "..", "..");

test("real gate registry loads and has unique gate ids", () => {
    const registry = loadRegistry(path.join(root, "gates.registry.json"), repoRoot);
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
        repoRoot,
    );
    assert.equal(problems.length, 1);
    assert.match(problems[0], /executor\.file 不存在/);
});

test("executor paths resolve relative to repo root", () => {
    const file = "packages/xhkit/src/gates/validate-openapi.mts";
    const resolved = resolveExecutorPath(repoRoot, file);
    assert.equal(resolved, path.resolve(repoRoot, file));
});
