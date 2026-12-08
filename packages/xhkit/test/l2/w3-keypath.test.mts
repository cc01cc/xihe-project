import assert from "node:assert/strict";
import { existsSync } from "node:fs";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import {
    W3KeypathError,
    loadW3Keypath,
    parseW3Keypath,
} from "../../src/l2/w3-keypath.mts";

const repoRoot = resolve(fileURLToPath(new URL(".", import.meta.url)), "../../../..");

function lines(count: number, name = "spec"): string {
    return Array.from({ length: count }, (_, index) => `e2e/real/${name}-${index}.spec.ts\t@host case ${index}`).join("\n");
}

test("the checked-in W3 keypath has 47 P0 cases over 27 existing specs", () => {
    const summary = loadW3Keypath(join(repoRoot, "config", "w3-keypath.txt"));
    assert.equal(summary.cases, 47);
    assert.equal(summary.specs.length, 27);
    for (const spec of summary.specs) {
        assert.equal(existsSync(join(repoRoot, "packages", "ui", spec)), true, spec);
    }
});

test("missing, empty, too-few and too-many keypaths fail closed", () => {
    assert.throws(
        () => loadW3Keypath("missing.txt", { exists: () => false }),
        (error: unknown) => error instanceof W3KeypathError && error.code === "missing",
    );
    assert.throws(
        () => parseW3Keypath("# only comments\n\n"),
        (error: unknown) => error instanceof W3KeypathError && error.code === "empty",
    );
    assert.throws(
        () => parseW3Keypath(lines(29)),
        (error: unknown) => error instanceof W3KeypathError && error.code === "too-few",
    );
    assert.throws(
        () => parseW3Keypath(lines(51)),
        (error: unknown) => error instanceof W3KeypathError && error.code === "too-many",
    );
    assert.equal(parseW3Keypath(lines(30)).length, 30);
    assert.equal(parseW3Keypath(lines(50)).length, 50);
});

test("invalid and duplicate entries are refused", () => {
    assert.throws(
        () => parseW3Keypath("e2e/mock/a.spec.ts\tcase"),
        (error: unknown) => error instanceof W3KeypathError && error.code === "invalid-line",
    );
    assert.throws(
        () => parseW3Keypath(`${lines(30)}\n${lines(30).split("\n")[0]}`),
        (error: unknown) => error instanceof W3KeypathError && error.code === "duplicate",
    );
});

