import assert from "node:assert/strict";
import { test } from "node:test";

import { evaluateEntries } from "./check-no-internal-terms.mjs";
import {
    findInternalTerms,
    validateCopyExceptions,
    validateWhitelist,
} from "../src/lib/userTerminology.ts";

test("placeholder names are not visible terms", () => {
    assert.deepEqual(findInternalTerms("Use {provider} / {principal}"), []);
});

test("injected internal terms are detected", () => {
    const families = new Set(
        findInternalTerms("Runtime 不可达，grant preset、切片与 background job").map(
            (hit) => hit.family,
        ),
    );
    assert.ok(families.has("runtime"));
    assert.ok(families.has("grant"));
    assert.ok(families.has("slice"));
    assert.ok(families.has("job"));
});

test("Chinese internal terms and camel-case API type ids are detected", () => {
    const families = new Set(
        findInternalTerms("运行时不可用；apiTypeId 与幂等键冲突").map((hit) => hit.family),
    );
    assert.ok(families.has("runtime"));
    assert.ok(families.has("api_type"));
    assert.ok(families.has("idempotency"));
});

test("whitelist is limited to folded technical-details keys", () => {
    const nonFold = validateWhitelist([
        {
            path: "chat.sendFailed",
            family: "provider",
            location: "technical-details",
            reason: "not allowed",
            ownerTask: "task-2285",
        },
    ]);
    assert.equal(nonFold.length, 1);
    const folded = validateWhitelist([
        {
            path: "errors.technicalDetail",
            family: "provider",
            location: "technical-details",
            reason: "raw diagnostic only",
            ownerTask: "task-2285",
        },
    ]);
    assert.deepEqual(folded, []);
});

test("non-fold hit cannot bypass the gate", () => {
    const result = evaluateEntries(
        [{ path: "chat.sendFailed", locale: "zh-Hans", text: "Provider 连接失败" }],
        [
            {
                path: "chat.sendFailed",
                family: "provider",
                location: "technical-details",
                reason: "wrong scope",
                ownerTask: "task-2285",
            },
        ],
    );
    assert.equal(result.hits.length, 1);
    assert.equal(result.whitelistErrors.length, 1);
});

test("folded technical-details key can be whitelisted by locale-free path", () => {
    const result = evaluateEntries(
        [
            {
                path: "zh-Hans.chat.approvalTechnicalDetails",
                locale: "zh-Hans",
                text: "Provider 原始错误",
            },
        ],
        [
            {
                path: "chat.approvalTechnicalDetails",
                family: "provider",
                location: "technical-details",
                reason: "raw diagnostic only",
                ownerTask: "task-2285",
            },
        ],
    );
    assert.equal(result.hits.length, 0);
    assert.equal(result.whitelisted, 1);
    assert.deepEqual(result.whitelistErrors, []);
});

test("copy exceptions are exact and cannot be used for a different path", () => {
    const exceptions = [
        {
            path: "onboarding.providerWizardMcpRuntimeChecking",
            family: "runtime",
            match: "运行时",
            reason: "Node.js product term",
            ownerTask: "task-2285",
        },
    ];
    assert.deepEqual(validateCopyExceptions(exceptions), []);
    const accepted = evaluateEntries(
        [
            {
                path: "zh-Hans.onboarding.providerWizardMcpRuntimeChecking",
                locale: "zh-Hans",
                text: "正在检查 Node.js 运行时…",
            },
        ],
        [],
        exceptions,
    );
    assert.equal(accepted.hits.length, 0);
    assert.equal(accepted.excepted, 1);
    const rejected = evaluateEntries(
        [
            {
                path: "zh-Hans.onboarding.providerWizardOther",
                locale: "zh-Hans",
                text: "正在检查 Node.js 运行时…",
            },
        ],
        [],
        exceptions,
    );
    assert.equal(rejected.hits.length, 1);
});
