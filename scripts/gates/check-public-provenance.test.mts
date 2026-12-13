import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";
import { fileURLToPath } from "node:url";

import { scanFilename, scanText } from "./check-public-provenance.mts";

const SCRIPT = fileURLToPath(new URL("./check-public-provenance.mts", import.meta.url));
const roots: string[] = [];

after(() => {
    for (const root of roots) rmSync(root, { recursive: true, force: true });
});

function makeRepo(files: Record<string, string>): string {
    const root = mkdtempSync(path.join(os.tmpdir(), "public-provenance-"));
    roots.push(root);
    execFileSync("git", ["init", "-q", root], { windowsHide: true });
    for (const [name, content] of Object.entries(files)) {
        writeFileSync(path.join(root, name), content);
        execFileSync("git", ["-C", root, "add", name], { windowsHide: true });
    }
    execFileSync("git", ["-C", root, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "init"], {
        windowsHide: true,
    });
    return root;
}

function run(root: string, ...args: string[]): { status: number; stdout: string } {
    const result = spawnSync(process.execPath, [SCRIPT, "--root", root, "--baseline", path.join(root, "base.json"), ...args], {
        encoding: "utf8",
        timeout: 60_000,
        windowsHide: true,
    });
    return { status: result.status ?? 2, stdout: result.stdout };
}

test("scanText counts each provenance family without printing match text", () => {
    const plan = ["PLAN", "1234"].join("-");
    const decision = ["D", "2043"].join("-");
    const task = ["task", "999"].join("-");
    const privatePath = ["one", "internal", "A03-xihe", "evidence"].join("/");
    const machinePath = ["H:", "zeogit", "one"].join("/");
    const scan = scanText(
        [
            `// ${plan} keeps ${decision} and ${task} together`,
            `// path ${privatePath}`,
            `// machine ${machinePath}`,
        ].join("\n"),
        "sample.ts",
    );
    const rules = Object.fromEntries(scan.entries.map((entry) => [entry.rule, entry.count]));
    assert.equal(rules["ledger:PLAN"], 1);
    assert.equal(rules["ledger:D"], 1);
    assert.equal(rules["ledger:task"], 1);
    assert.equal(rules["path:private"], 1);
    assert.equal(rules["path:machine"], 1);
});

test("scanText ignores prose that merely resembles an identifier", () => {
    const scan = scanText("const data = { day: 'D1' };\nconst plan = 'planning';\n", "sample.ts");
    assert.deepEqual(scan.entries, []);
});

test("scanText counts private design codes as their own families", () => {
    const scan = scanText(`// ${"D28-" + "15"} and ${"P-189-" + "1"}\n`, "sample.ts");
    const rules = Object.fromEntries(scan.entries.map((entry) => [entry.rule, entry.count]));
    assert.equal(rules["design:D"], 1);
    assert.equal(rules["design:P"], 1);
});

test("scanFilename flags ledger identifiers in file names", () => {
    const scan = scanFilename("packages/ui/e2e/mock/plan" + "0659-actor-badge.spec.ts");
    assert.equal(scan.entries[0].rule, "filename:ledger");
    assert.equal(scan.entries[0].count, 1);
    assert.deepEqual(scanFilename("packages/ui/e2e/mock/actor-badge.spec.ts").entries, []);
});

test("gate seeds a baseline, then rejects a new identifier", () => {
    const root = makeRepo({ "a.ts": "// clean\n" });
    assert.equal(run(root, "--write-baseline").status, 0);
    writeFileSync(path.join(root, "a.ts"), `// clean\n// ${"PLAN-" + "4321"} leaked\n`);
    execFileSync("git", ["-C", root, "add", "a.ts"], { windowsHide: true });
    const failed = run(root);
    assert.equal(failed.status, 1);
    assert.match(failed.stdout, /E_PROVENANCE_GROWTH/);
});

test("gate rejects growth while rewriting unless explicitly allowed", () => {
    const root = makeRepo({ "a.ts": "// clean\n" });
    assert.equal(run(root, "--write-baseline").status, 0);
    writeFileSync(path.join(root, "a.ts"), `// clean\n// ${"task-" + "4321"} leaked\n`);
    execFileSync("git", ["-C", root, "add", "a.ts"], { windowsHide: true });
    assert.equal(run(root, "--write-baseline", "--allow-new").status, 2);
    assert.equal(run(root, "--write-baseline", "--allow-new", "--reason", "fixture").status, 0);
    assert.equal(run(root).status, 0);
});

test("gate reports a structural error when the tree is not a git checkout", () => {
    const root = mkdtempSync(path.join(os.tmpdir(), "public-provenance-plain-"));
    roots.push(root);
    writeFileSync(path.join(root, "a.txt"), "text");
    const failed = spawnSync(process.execPath, [SCRIPT, "--root", root, "--baseline", path.join(root, "base.json")], {
        encoding: "utf8",
        timeout: 60_000,
        windowsHide: true,
    });
    assert.equal(failed.status, 2);
    assert.match(failed.stdout, /E_NOT_GIT_TRACKED_TREE/);
});
