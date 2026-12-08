import assert from "node:assert/strict";
import { test } from "node:test";

import { resolveHostStageTimeoutMs } from "./stages-run.mts";

test("host stage timeout defaults to 120 minutes", () => {
    assert.equal(resolveHostStageTimeoutMs(undefined), 120 * 60 * 1000);
    assert.equal(resolveHostStageTimeoutMs(""), 120 * 60 * 1000);
});

test("host stage timeout accepts a positive minute override", () => {
    assert.equal(resolveHostStageTimeoutMs("60"), 60 * 60 * 1000);
    assert.equal(resolveHostStageTimeoutMs(" 90 "), 90 * 60 * 1000);
});

test("host stage timeout rejects invalid values", () => {
    assert.equal(resolveHostStageTimeoutMs("0"), 120 * 60 * 1000);
    assert.equal(resolveHostStageTimeoutMs("-5"), 120 * 60 * 1000);
    assert.equal(resolveHostStageTimeoutMs("abc"), 120 * 60 * 1000);
});
