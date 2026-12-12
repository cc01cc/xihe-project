import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";
import { fileURLToPath } from "node:url";

import { displayWidth, extractCommentLines, scanCommentText } from "./check-comment-hygiene.mts";

const SCRIPT = fileURLToPath(new URL("./check-comment-hygiene.mts", import.meta.url));
const roots: string[] = [];

after(() => {
    for (const root of roots) rmSync(root, { recursive: true, force: true });
});

function makeRepo(files: Record<string, string>): string {
    const root = mkdtempSync(path.join(os.tmpdir(), "comment-hygiene-"));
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
    const result = spawnSync(
        process.execPath,
        [SCRIPT, "--root", root, "--baseline", path.join(root, "base.json"), ...args],
        { encoding: "utf8", timeout: 60_000, windowsHide: true },
    );
    return { status: result.status ?? 2, stdout: result.stdout };
}

test("displayWidth counts CJK as two columns", () => {
    assert.equal(displayWidth("abc"), 3);
    assert.equal(displayWidth("中a"), 3);
    assert.equal(displayWidth("注"), 2);
});

test("extractCommentLines reads line, block and docstring comments", () => {
    const java = extractCommentLines(
        "Sample.java",
        ["/**", " * one line", " */", "class Sample {}", "// trailing"].join("\n"),
    );
    assert.deepEqual(
        java.map((comment) => comment.content),
        ["one line", "trailing"],
    );
    const python = extractCommentLines("sample.py", ['"""', "line one", '"""', "# second"].join("\n"));
    assert.deepEqual(
        python.map((comment) => comment.content),
        ["line one", "second"],
    );
    const sql = extractCommentLines("sample.sql", "-- first\nSELECT 1;").map((comment) => comment.content);
    assert.deepEqual(sql, ["first"]);
});

test("width rule allows a long URL but flags long prose", () => {
    const urlComment = `// see https://example.com/${"a".repeat(140)}`;
    const proseComment = `// ${"word ".repeat(40)}`;
    const urlScan = scanCommentText("a.ts", urlComment);
    const proseScan = scanCommentText("a.ts", proseComment);
    assert.deepEqual(urlScan.entries, []);
    assert.equal(proseScan.entries[0].rule, "width");
});

test("todo rule requires an owner and a reason", () => {
    const todo = "TO" + "DO";
    const owned = scanCommentText("a.ts", `// ${todo}(alice): rotate the key`);
    const unowned = scanCommentText("a.ts", `// ${todo} rotate the key`);
    assert.deepEqual(owned.entries, []);
    assert.equal(unowned.entries[0].rule, "todo");
});

test("block rule counts long uninterrupted comment runs", () => {
    const lines = Array.from({ length: 30 }, (_, index) => `// line ${index + 1}`);
    const scan = scanCommentText("a.ts", lines.join("\n"));
    assert.equal(scan.entries[0].rule, "block");
});

test("ledger and design-code rules flag private identifiers", () => {
    const ledger = scanCommentText("a.ts", "// see " + "task-" + "1234 and " + "BL-" + "77");
    assert.equal(ledger.entries[0].rule, "ledger");
    assert.equal(ledger.entries[0].count, 1);
    const design = scanCommentText("a.ts", "// " + "D28-" + "15 says marked only");
    assert.equal(design.entries[0].rule, "design-code");
});

test("private-path rule flags workspace paths", () => {
    const scan = scanCommentText("a.ts", "// evidence lives in internal/" + "A03-xihe/docs/x.md");
    assert.equal(scan.entries[0].rule, "private-path");
});

test("history rule ignores inline code but flags narrative", () => {
    const codeOnly = scanCommentText("a.ts", "// `" + "LegacySliceBoundary" + "` explains the cut");
    assert.deepEqual(codeOnly.entries, []);
    const narrative = scanCommentText("a.ts", "// legacy path kept for compatibility");
    assert.equal(narrative.entries[0].rule, "history");
});

test("empty and commented-code rules flag dead comment lines", () => {
    const empty = scanCommentText("a.ts", "//\nconst x = 1;");
    assert.equal(empty.entries[0].rule, "empty");
    const dead = scanCommentText("a.ts", "// if (ready) { start(); }");
    assert.equal(dead.entries[0].rule, "commented-code");
});

test("--path filters the report and refuses to rewrite the global baseline", () => {
    const root = makeRepo({ "a.ts": "// TODO a\n", "b.ts": "// TODO b\n" });
    const filtered = run(root, "--path", "a.ts");
    assert.equal(filtered.status, 0);
    assert.match(filtered.stdout, /scanned=1/);
    const refused = run(root, "--path", "a.ts", "--write-baseline");
    assert.equal(refused.status, 2);
});

test("gate seeds a baseline, then rejects a new comment violation", () => {
    const root = makeRepo({ "a.ts": "// clean\n" });
    assert.equal(run(root, "--write-baseline").status, 0);
    writeFileSync(path.join(root, "a.ts"), "// TODO fix this\n");
    execFileSync("git", ["-C", root, "add", "a.ts"], { windowsHide: true });
    const failed = run(root);
    assert.equal(failed.status, 1);
    assert.match(failed.stdout, /E_COMMENT_GROWTH/);
});

test("gate allows a shrink-only baseline rewrite", () => {
    const root = makeRepo({ "a.ts": "// TODO fix this\n" });
    assert.equal(run(root, "--write-baseline").status, 0);
    writeFileSync(path.join(root, "a.ts"), "// clean\n");
    execFileSync("git", ["-C", root, "add", "a.ts"], { windowsHide: true });
    assert.equal(run(root, "--write-baseline").status, 0);
    assert.equal(run(root).status, 0);
});
