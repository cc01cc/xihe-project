#!/usr/bin/env node

import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import { computeExpectedTestClasses } from "../../src/l2/lib/test-class-set.mts";

test("support configs and Javadoc mentions are not expected test classes", (t) => {
    const repoRoot = mkdtempSync(join(tmpdir(), "xhkit-test-class-set-"));
    t.after(() => rmSync(repoRoot, { recursive: true, force: true }));
    const testRoot = join(repoRoot, "packages/control-plane/src/test/java/example/support");
    mkdirSync(testRoot, { recursive: true });

    writeFileSync(join(testRoot, "RealTest.java"), [
        "package example.support;",
        "import org.junit.jupiter.api.Test;",
        "class RealTest {",
        "    @Test",
        "    void runs() {}",
        "}",
    ].join("\n"));
    writeFileSync(join(testRoot, "TestEgressConfiguration.java"), [
        "package example.support;",
        "@TestConfiguration",
        "class TestEgressConfiguration {}",
    ].join("\n"));
    writeFileSync(join(testRoot, "JavadocMention.java"), [
        "package example.support;",
        "/** Uses {@code @TestConfiguration}; this is prose, not a test. */",
        "class JavadocMention {}",
    ].join("\n"));

    const result = computeExpectedTestClasses({ repoRoot });

    assert.deepEqual(result.expected, ["example.support.RealTest"]);
    assert.deepEqual(result.excludedSupport.map((file) => file.split("/").at(-1)), [
        "JavadocMention.java",
        "TestEgressConfiguration.java",
    ]);
});
