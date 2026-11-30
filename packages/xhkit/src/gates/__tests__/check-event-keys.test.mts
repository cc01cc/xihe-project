#!/usr/bin/env node
/**
 * task-1660 / check:event-keys 自测 —— 结构判据的正反例。
 *
 * 门不再按手写 domain 白名单猜语义，所以这里没有「改名不够多」的用例：
 * 每个用例断言一条结构判据（SSOT 在位 / owner+kind / 重复 / 跨模块冲突 /
 * alias 窗口与过期 / wire 裸写两档 / 债务棘轮只减不增）。
 *
 * 除 case 12 外全部走临时 fixture，因此在任何 checkout 上都能稳定跑。
 */
import assert from "node:assert/strict";
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";
import { test } from "node:test";

import { A03_ROOT } from "../../paths.mts";
import {
    SSOT_FILES,
    bareId,
    buildBaseline,
    evaluate,
    readSsot,
    scanBareWrites,
} from "../check-event-keys.mts";

const NO_SEMANTICS = { groups: [] };
const NO_BASELINE = { entries: {} };
const TODAY = "2026-12-01";

function makeRoot(files = {}) {
    const root = mkdtempSync(path.join(os.tmpdir(), "event-keys-"));
    for (const [module, text] of Object.entries(files)) {
        const rel = SSOT_FILES[module];
        if (!rel) throw new Error(`unknown SSOT module: ${module}`);
        writeAt(root, rel, text);
    }
    return root;
}

function writeAt(root, rel, text) {
    const abs = path.join(root, rel);
    mkdirSync(path.dirname(abs), { recursive: true });
    writeFileSync(abs, text, "utf8");
}

/** 把若干 key 包成一个 Java SSOT 正文。 */
function javaKeys(...triples) {
    return [
        "public final class EventKeys {",
        ...triples.map(([key, owner, kind]) => `    static final EventKey K = EventKey.of("${key}", "${owner}", "${kind}");`),
        "}",
    ].join("\n");
}

/**
 * fixture 只铺一个模块的 SSOT，其余三个入口必然报 `ssot-missing`。
 * 断言单条判据时先滤掉它，避免用例之间互相污染。
 */
function withoutMissing(red) {
    return red.filter((item) => item.rule !== "ssot-missing");
}

function withRoot(files, fn) {
    const root = makeRoot(files);
    try {
        return fn(root);
    } finally {
        rmSync(root, { recursive: true, force: true });
    }
}

test("case 1: one declared key with owner+kind is clean; no domain whitelist consulted", () => {
    withRoot({ control_plane: javaKeys(["done", "chat", "sse"]) }, (root) => {
        const ssot = readSsot(root, NO_SEMANTICS, TODAY);
        assert.equal(ssot.declarations.has("done"), true);
        assert.deepEqual(
            ssot.structural.map((item) => item.rule),
            [],
        );
        const result = evaluate({ ssot, bare: [], baseline: NO_BASELINE, today: TODAY });
        assert.deepEqual(withoutMissing(result.red), []);
    });
});

test("case 2: every missing SSOT entry point is RED per module", () => {
    withRoot({ control_plane: javaKeys(["done", "chat", "sse"]) }, (root) => {
        const ssot = readSsot(root, NO_SEMANTICS, TODAY);
        assert.equal(ssot.missing.length, 3);
        const result = evaluate({ ssot, bare: [], baseline: NO_BASELINE, today: TODAY });
        assert.equal(result.red.filter((item) => item.rule === "ssot-missing").length, 3);
    });
});

test("case 3: alias inside its window is YELLOW; past retireAfter it is RED and un-baselined", () => {
    const semantics = {
        groups: [
            {
                canonical: "run_completed",
                aliases: [{ key: "chat_run_finished", retireAfter: "2026-11-19" }],
            },
        ],
    };
    withRoot(
        {
            control_plane: javaKeys(
                ["run_completed", "run", "sse"],
                ["chat_run_finished", "run", "sse"],
            ),
        },
        (root) => {
            const window = readSsot(root, semantics, "2026-11-05");
            assert.deepEqual(
                window.structural.map((item) => item.rule),
                ["alias-in-migration-window"],
            );
            const windowRed = evaluate({ ssot: window, bare: [], baseline: NO_BASELINE, today: "2026-11-05" }).red;
            assert.deepEqual(withoutMissing(windowRed), [], "迁移窗口内的 alias 不得报 RED");

            const expired = readSsot(root, semantics, TODAY);
            assert.equal(expired.structural[0].rule, "alias-retired");
            const result = evaluate({ ssot: expired, bare: [], baseline: NO_BASELINE, today: TODAY });
            const structuralRed = withoutMissing(result.red);
            assert.equal(structuralRed.length, 1);
            assert.equal(structuralRed[0].rule, "alias-retired");
            // 过期 alias 不能靠基线豁免藏起来。
            const attempt = evaluate({
                ssot: expired,
                bare: [],
                baseline: { entries: { "alias|chat_run_finished": {} } },
                today: TODAY,
            });
            assert.equal(withoutMissing(attempt.red).length, 1);
        },
    );
});

test("case 4: an expired alias already removed from SSOT is caught in business code", () => {
    const semantics = {
        groups: [
            {
                canonical: "run_completed",
                aliases: [{ key: "chat_run_finished", retireAfter: "2026-11-19" }],
            },
        ],
    };
    withRoot({ control_plane: javaKeys(["run_completed", "run", "sse"]) }, (root) => {
        writeAt(
            root,
            "packages/control-plane/src/main/java/x/Producer.java",
            '        logger.info("[LIFECYCLE] service=cp event=chat_run_finished runId={}", id);\n',
        );
        const ssot = readSsot(root, semantics, TODAY);
        assert.equal(ssot.declarations.has("chat_run_finished"), false);
        assert.deepEqual(
            ssot.structural.map((item) => item.rule),
            ["alias-retired"],
        );
        assert.match(ssot.structural[0].detail, /仍在代码里出现/);
    });
});

test("case 5: blank owner/kind and an unregistered kind are RED", () => {
    withRoot(
        {
            control_plane: javaKeys(
                ["run_started", "run", ""],
                ["run_updated", "", "sse"],
                ["run_closed", "run", "websocket"],
            ),
        },
        (root) => {
            const rules = readSsot(root, NO_SEMANTICS, TODAY).structural.map((item) => item.rule).sort();
            assert.deepEqual(rules, ["missing-owner-kind", "missing-owner-kind", "unknown-kind"]);
        },
    );
});

test("case 6: same-module duplicate key with a different owner is RED", () => {
    withRoot(
        { control_plane: javaKeys(["run_failed", "run", "sse"], ["run_failed", "approval", "sse"]) },
        (root) => {
            const structural = readSsot(root, NO_SEMANTICS, TODAY).structural;
            assert.ok(structural.some((item) => item.rule === "duplicate-key"));
        },
    );
});

test("case 7: cross-module conflict only when owners differ; shared platform owner is clean", () => {
    const conflicting = withRoot(
        {
            control_plane: javaKeys(["file_changed", "workspace", "sse"]),
            ui: `export const EventKeys = {\n    FILE_CHANGED: eventKey("file_changed", "runtime", "workspace_event"),\n};`,
        },
        (root) => readSsot(root, NO_SEMANTICS, TODAY),
    );
    assert.ok(conflicting.structural.some((item) => item.rule === "cross-module-conflict"));

    const shared = withRoot(
        {
            control_plane: javaKeys(["heartbeat", "platform", "sse"]),
            runtime: 'pub const HEARTBEAT: EventKey = event_key("heartbeat", "platform", "channel_event");',
        },
        (root) => readSsot(root, NO_SEMANTICS, TODAY),
    );
    assert.deepEqual(
        shared.structural.map((item) => item.rule),
        [],
    );
});

test("case 8: strict-tier bare write is RED, and the same site under its baseline id is not", () => {
    withRoot({ control_plane: javaKeys(["run_checkpoint", "chat", "sse"]) }, (root) => {
        writeAt(
            root,
            "packages/control-plane/src/main/java/x/Checkpoint.java",
            '        sse.send(sessionId, "run_checkpoint", payload);\n',
        );
        const ssot = readSsot(root, NO_SEMANTICS, TODAY);
        const bare = scanBareWrites(root, new Set(ssot.declarations.keys()));
        assert.equal(bare.length, 1);
        assert.equal(bare[0].key, "run_checkpoint");

        const open = evaluate({ ssot, bare, baseline: NO_BASELINE, today: TODAY });
        const bareRed = withoutMissing(open.red);
        assert.equal(bareRed.length, 1);
        assert.equal(bareRed[0].rule, "bare-write-of-declared-key");

        const baselined = evaluate({ ssot, bare, baseline: buildBaseline(bare), today: TODAY });
        assert.deepEqual(
            baselined.red.filter((item) => item.rule.startsWith("bare-write")),
            [],
        );
        assert.deepEqual(baselined.retiredDebt, []);
    });
});

test("case 9: an undeclared strict literal is new debt; a closed site reports shrinkable debt", () => {
    withRoot({ agent: 'DONE = EventKey("done", "chat", "agent_event")' }, (root) => {
        writeAt(
            root,
            "packages/agent/src/xihe_agent/api/chat.py",
            '            yield render_sse("session_finished", payload)\n',
        );
        const ssot = readSsot(root, NO_SEMANTICS, TODAY);
        const bare = scanBareWrites(root, new Set(ssot.declarations.keys()));
        assert.equal(bare.length, 1);
        const result = evaluate({ ssot, bare, baseline: NO_BASELINE, today: TODAY });
        const bareRed = withoutMissing(result.red);
        assert.equal(bareRed.length, 1);
        assert.equal(bareRed[0].rule, "undeclared-wire-literal");

        const stale = evaluate({
            ssot,
            bare: [],
            baseline: { entries: { [bareId(bare[0])]: { key: "session_finished" } } },
            today: TODAY,
        });
        assert.deepEqual(stale.retiredDebt, [bareId(bare[0])]);
        assert.deepEqual(withoutMissing(stale.red), []);
    });
});

test("case 10: declaredOnly tier ignores DTO discriminators and typeof guards", () => {
    withRoot({ ui: `export const EventKeys = {\n    TOKEN: eventKey("token", "chat", "sse"),\n};` }, (root) => {
        writeAt(
            root,
            "packages/ui/src/features/workspace/stores/credential.ts",
            [
                '    if (credential.kind === "token") return true;',
                '    if (typeof parsed.event === "string") return parsed.event;',
                '    return row.kind === "key_pair";',
            ].join("\n"),
        );
        writeAt(
            root,
            "packages/ui/src/features/workspace/stores/workspace.ts",
            '        if (event.kind === "token") return "event";\n',
        );
        // `} else if (frame.event === "x")` 不在行首：锚在行首会漏检真实消费点。
        writeAt(
            root,
            "packages/ui/src/features/workspace/chat/useUserChannelSSE.ts",
            ['    if (a) return;', '    else if (frame.event === "token") handle();'].join("\n"),
        );
        const ssot = readSsot(root, NO_SEMANTICS, TODAY);
        const bare = scanBareWrites(root, new Set(ssot.declarations.keys()));
        assert.deepEqual(
            bare.map((item) => `${item.surface}|${item.location.split("/").pop()}`),
            // 输出按 `module|key|location` 排序：chat/ 在 stores/ 之前。
            ["ui_frame_event|useUserChannelSSE.ts:2", "ui_event_kind|workspace.ts:1"],
        );
    });
});

test("case 11: dynamic event values never become keys", () => {
    withRoot({ control_plane: javaKeys(["done", "chat", "sse"]) }, (root) => {
        writeAt(
            root,
            "packages/control-plane/src/main/java/x/Dynamic.java",
            [
                '        logger.info("service=cp event={} runId={}", name, id);',
                "        sse.send(id, \"done\", p);",
            ].join("\n"),
        );
        const ssot = readSsot(root, NO_SEMANTICS, TODAY);
        const bare = scanBareWrites(root, new Set(ssot.declarations.keys()));
        assert.deepEqual(
            bare.map((item) => item.key),
            ["done"],
        );
    });
});

test("case 12: the real four-module SSOT parses with no structural RED", () => {
    const ssot = readSsot(A03_ROOT, NO_SEMANTICS, TODAY);
    assert.deepEqual(ssot.missing, [], `四模块事件常量入口必须都在：${ssot.missing.join(", ")}`);
    assert.ok(ssot.declarations.size >= 30, `声明数异常少：${ssot.declarations.size}`);
    assert.deepEqual(
        ssot.structural.map((item) => `${item.rule}:${item.key}`),
        [],
        "SSOT 不能有重复/冲突/缺 owner-kind 的声明",
    );
});
