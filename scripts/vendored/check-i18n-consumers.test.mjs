#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-i18n-consumers.test.mjs
// sha256: 635c4ada5d89e2cf40aa370ddfe5e848be8e51e9b24136e252d6a8e51d5ebe65  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * check-i18n-consumers.test.mjs —— 门本体（task-1047）的正反分支自测。
 *
 * 两层：
 *   ① `judge()` 纯函数分支（含 --selftest 同源用例的等价断言）；
 *   ② **CLI 端到端反证**：在临时目录里造一棵假 A03 树（`<tmp>/A03-xihe/packages/ui/src/i18n/**`），
 *      用 `--root <tmp> --manifest <tmp>/consumers.json` 跑真进程，核 exit 码与点名内容。
 * 第 ② 层是必须的：只测纯函数会漏掉「路径解析 / 递归展开 / fail-closed 退出码」这一段，
 * 而这一段正是 task-1027、task-1035 两次假绿出事的地方。
 *
 * 夹具全部落在 `one/.tmp/`，**不碰真实 `packages/ui/src/**`**（Lead 硬要求）。
 * 跑法：`node --test internal/A03-xihe/scripts/check-i18n-consumers.test.mjs`
 */
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { test } from "node:test";

import { MESSAGES_SCAN_ROOT, domainId, walkTs } from "./check-i18n-consumers.mjs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const ONE = resolve(HERE, "..", "..", "..");
const GATE = join(HERE, "check-i18n-consumers.mjs");
const TMP = join(ONE, ".tmp", "task-1047-i18n-consumers");

const WS_LEAF = 'sessionDefaultTitle: "\u672a\u547d\u540d\u4f1a\u8bdd",\n';
const SETTINGS_LEAF = 'containerMain: "\u4e3b\u680f",\n';
const AGGREGATE_ONLY = 'import { messages as workspaceMessages } from "./messages/workspace";\nexport const messages = { "zh-CN": { workspace: workspaceMessages } };\n';

/** 造一棵最小 A03 树：index.ts（聚合，无叶子）+ messages/<域>.ts。 */
function makeTree(caseName, { domains, index = AGGREGATE_ONLY }) {
    const root = join(TMP, caseName);
    rmSync(root, { recursive: true, force: true });
    const messages = join(root, "A03-xihe", "packages", "ui", "src", "i18n", "messages");
    mkdirSync(messages, { recursive: true });
    writeFileSync(join(root, "A03-xihe", "packages", "ui", "src", "i18n", "index.ts"), index, "utf8");
    for (const [rel, text] of Object.entries(domains)) {
        const full = join(messages, rel);
        mkdirSync(dirname(full), { recursive: true });
        writeFileSync(full, text, "utf8");
    }
    // 消费方文件本身也要存在（判据 B 按盘上判定）
    const consumerPath = join(root, "A03-xihe", "packages", "control-plane", "Consumer.java");
    mkdirSync(dirname(consumerPath), { recursive: true });
    writeFileSync(consumerPath, "class Consumer {}\n", "utf8");
    return root;
}

function manifestFor(domains, consumers) {
    return {
        scanRoots: [MESSAGES_SCAN_ROOT],
        domains: domains.map((id) => ({ id, consumers: ["cp-consumer"] })),
        consumers,
    };
}

const CP_CONSUMER = {
    id: "cp-consumer",
    path: "A03-xihe/packages/control-plane/Consumer.java",
    readTargets: ["A03-xihe/packages/ui/src/i18n/messages"],
    keyHint: "sessionDefaultTitle",
};

function runGate(root, manifestPath) {
    const r = spawnSync("node", [GATE, "--root", root, "--manifest", manifestPath], {
        encoding: "utf8",
        cwd: ONE,
    });
    return { exit: r.status, out: (r.stdout || "") + (r.stderr || "") };
}

test("domainId keeps one nesting level (messages/x.ts vs messages/x/y.ts)", () => {
    const messages = join(TMP, "id-probe", "messages");
    mkdirSync(join(messages, "settings"), { recursive: true });
    assert.equal(domainId(join(messages, "workspace.ts"), messages), "workspace");
    assert.equal(domainId(join(messages, "settings", "general.ts"), messages), "settings/general");
});

test("walkTs recurses into subdirectories and returns null for a missing dir", () => {
    const root = makeTree("walk", {
        domains: { "workspace.ts": WS_LEAF, "settings/general.ts": SETTINGS_LEAF },
    });
    const messages = join(root, "A03-xihe", "packages", "ui", "src", "i18n", "messages");
    const found = walkTs(messages).map((p) => domainId(p, messages));
    assert.deepEqual(found, ["settings/general", "workspace"], "nested domain file must be visible");
    assert.equal(walkTs(join(root, "does-not-exist")), null, "missing dir must be null (fail-closed), not []");
});

test("R1 complete manifest on a clean tree => exit 0", () => {
    const root = makeTree("r1-green", {
        domains: { "workspace.ts": WS_LEAF, "settings.ts": SETTINGS_LEAF },
    });
    const mp = join(root, "consumers.json");
    writeFileSync(mp, JSON.stringify(manifestFor(["workspace", "settings"], [CP_CONSUMER]), null, 2), "utf8");
    const { exit, out } = runGate(root, mp);
    assert.equal(exit, 0, out);
    assert.match(out, /红项 0 条|PASS E/, out);
});

test("R2 new domain file not registered => exit 1 and names it", () => {
    const root = makeTree("r2-unregistered", {
        domains: { "workspace.ts": WS_LEAF, "brandNew.ts": WS_LEAF },
    });
    const mp = join(root, "consumers.json");
    writeFileSync(mp, JSON.stringify(manifestFor(["workspace"], [CP_CONSUMER]), null, 2), "utf8");
    const { exit, out } = runGate(root, mp);
    assert.equal(exit, 1, out);
    assert.match(out, /brandNew/, "must name the unregistered domain");
});

test("R3 registered path that does not exist => exit 1 and names the consumer", () => {
    const root = makeTree("r3-dead-path", { domains: { "workspace.ts": WS_LEAF } });
    const dead = { ...CP_CONSUMER, path: "A03-xihe/packages/control-plane/Gone.java" };
    const mp = join(root, "consumers.json");
    writeFileSync(mp, JSON.stringify(manifestFor(["workspace"], [dead]), null, 2), "utf8");
    const { exit, out } = runGate(root, mp);
    assert.equal(exit, 1, out);
    assert.match(out, /cp-consumer/, "must name the consumer with the dead path");
});

test("R4 domain file moved into a subdirectory is still covered (task-1031 shape)", () => {
    // settings.ts -> settings/general.ts: the gate must SEE the new id, not silently lose it.
    const root = makeTree("r4-nested", {
        domains: { "workspace.ts": WS_LEAF, "settings/general.ts": SETTINGS_LEAF },
    });
    const mp = join(root, "consumers.json");
    // manifest still claims the flat `settings` => both directions must report
    writeFileSync(mp, JSON.stringify(manifestFor(["workspace", "settings"], [CP_CONSUMER]), null, 2), "utf8");
    const { exit, out } = runGate(root, mp);
    assert.equal(exit, 1, out);
    assert.match(out, /settings\/general/, "nested id must be reported as unregistered");
    assert.match(out, /"settings"/, "stale flat id must be reported as rotted");
});

test("R5 empty messages tree => exit 2 (not a pass)", () => {
    const root = makeTree("r5-empty", { domains: {} });
    const mp = join(root, "consumers.json");
    writeFileSync(mp, JSON.stringify(manifestFor(["workspace"], [CP_CONSUMER]), null, 2), "utf8");
    const { exit, out } = runGate(root, mp);
    assert.equal(exit, 2, out);
    assert.match(out, /fail-closed/, out);
});

test("R6 hard-coded single .ts scan root => exit 2", () => {
    const root = makeTree("r6-hardcoded", { domains: { "workspace.ts": WS_LEAF } });
    const mp = join(root, "consumers.json");
    const manifest = manifestFor(["workspace"], [CP_CONSUMER]);
    manifest.scanRoots = ["packages/ui/src/i18n/messages/workspace.ts"];
    writeFileSync(mp, JSON.stringify(manifest, null, 2), "utf8");
    const { exit, out } = runGate(root, mp);
    assert.equal(exit, 2, out);
    assert.match(out, /扫描根|D /, out);
});

test("R7 consumer stuck on the emptied aggregate => E red although A is green", () => {
    // This is the task-1027 shape: domain set unchanged, but the consumer reads index.ts only.
    const root = makeTree("r7-stale-face", { domains: { "workspace.ts": WS_LEAF } });
    const mp = join(root, "consumers.json");
    const stale = { ...CP_CONSUMER, readTargets: ["A03-xihe/packages/ui/src/i18n/index.ts"] };
    writeFileSync(mp, JSON.stringify(manifestFor(["workspace"], [stale]), null, 2), "utf8");
    const { exit, out } = runGate(root, mp);
    assert.equal(exit, 1, out);
    assert.match(out, / PASS A/, "A must stay green here — only E can catch this drift");
    assert.match(out, /FAIL E/, out);
    assert.match(out, /0 命中/, out);
});

test("R8 declared readTarget does not exist => E red and names the dead target", () => {
    // Covers the deadTargets branch of expandReadTargets: a manifest that points at a path which
    // was renamed away must not read as "0 hits, therefore fine".
    const root = makeTree("r8-dead-target", { domains: { "workspace.ts": WS_LEAF } });
    const mp = join(root, "consumers.json");
    const stale = { ...CP_CONSUMER, readTargets: ["A03-xihe/packages/ui/src/i18n/gone-dir"] };
    writeFileSync(mp, JSON.stringify(manifestFor(["workspace"], [stale]), null, 2), "utf8");
    const { exit, out } = runGate(root, mp);
    assert.equal(exit, 1, out);
    assert.match(out, /FAIL E/, out);
    assert.match(out, /读取面不存在|0 个文件/, out);
});

test("gate on the real workspace tree is green with all 8 consumers passing", () => {
    // task-1047 修完 i18n-scan / check-i18n-fixture-copies 的读取面后，真树必须全绿。
    // 这条只证明「现在没坏」，它本身可能被「大家都被改成读得到」糊过去，
    // 所以**必须**和下一条（把真清单里某条改回旧入口 ⇒ 仍能点名）成对读。
    const real = join(ONE, "internal/A03-xihe/evidence/2026-11-25-i18n-cross-language-consumers/consumers.json");
    const { exit, out } = runGate(ONE, real);
    assert.equal(exit, 0, out);
    assert.match(out, /PASS E/, out);
    assert.match(out, /红项 0 条/, out);
});

test("real manifest regressed to the emptied aggregate is still named by E", () => {
    // 反证（不削弱判据）：拿**真清单**改一处 —— 把 i18n-scan 的读取面退回只读 index.ts ——
    // 门必须立刻红并点名。证明上一条的绿来自「读取面确实接上了」，不是清单被写成永真。
    const real = join(ONE, "internal/A03-xihe/evidence/2026-11-25-i18n-cross-language-consumers/consumers.json");
    const manifest = JSON.parse(readFileSync(real, "utf8"));
    const target = manifest.consumers.find((c) => c.id === "i18n-scan");
    assert.ok(target, "真清单必须仍有 i18n-scan 这一行");
    target.readTargets = ["A03-xihe/packages/ui/src/i18n/index.ts"];
    const mp = join(TMP, "r11-regressed-manifest.json");
    mkdirSync(TMP, { recursive: true });
    writeFileSync(mp, JSON.stringify(manifest, null, 2), "utf8");
    const { exit, out } = runGate(ONE, mp);
    assert.equal(exit, 1, out);
    assert.match(out, /FAIL E/, out);
    assert.match(out, /i18n-scan/, out);
});

test("selftest cases all pass", () => {
    const r = spawnSync("node", [GATE, "--selftest"], { encoding: "utf8", cwd: ONE });
    const out = (r.stdout || "") + (r.stderr || "");
    assert.equal(r.status, 0, out);
    assert.match(out, /selftest 10\/10 PASS/, out);
});

test.after(() => {
    rmSync(TMP, { recursive: true, force: true });
});
