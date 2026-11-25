#!/usr/bin/env node
/**
 * `scripts/check-i18n-fixture-copies.mjs` 的自测（task-1047）。
 *
 * <p>这个门在 task-1027/1031 把 `src/i18n/index.ts` 拆成 `messages/<域>.ts` 之后**静默失明**：
 * 它只读 `index.ts`，真源叶子值从数千塌到 33，于是基线里的 29 个 (a) 真坑全部被报成
 * 「已不再是 (a)，可收账」。门没有变好，是瞎了 —— 而且红的是绿，属于 §3.2 假绿形态。</p>
 *
 * <p>所以这里用隔离目录证明三件事：
 *   1. 拆分形态（聚合入口 + `messages/**`）下真源值集仍是完整量级；
 *   2. 域文件落进 `messages/<域>/<子>.ts` 子目录后**仍然被扫**（目录通配，不是平铺白名单）；
 *   3. 真源值集塌缩/为空 ⇒ exit 2（不许把「根本没扫到」当成「没有副本」）。</p>
 *
 * 跑法：`node --test scripts/check-i18n-fixture-copies.test.mjs`
 */
import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { spawnSync } from "node:child_process";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const SCRIPT = fileURLToPath(new URL("./check-i18n-fixture-copies.mjs", import.meta.url));
const TS_REAL = fileURLToPath(new URL("../packages/ui/node_modules/typescript", import.meta.url));

/** 隔离 UI 根：`package.json` + `node_modules/typescript`（junction，删除时不伤真包）。 */
function makeUiRoot(t, { indexSource, domains = {}, specs = {} }) {
    const uiRoot = mkdtempSync(join(tmpdir(), "i18n-copies-"));
    t.after(() => rmSync(uiRoot, { recursive: true, force: true }));
    writeFileSync(join(uiRoot, "package.json"), '{ "name": "fixture-ui", "type": "module" }\n');
    mkdirSync(join(uiRoot, "node_modules"), { recursive: true });
    symlinkSync(TS_REAL, join(uiRoot, "node_modules", "typescript"), "junction");
    mkdirSync(join(uiRoot, "src/i18n"), { recursive: true });
    if (indexSource !== undefined) writeFileSync(join(uiRoot, "src/i18n/index.ts"), indexSource);
    for (const [rel, content] of Object.entries(domains)) {
        const target = join(uiRoot, "src/i18n/messages", rel);
        mkdirSync(join(target, ".."), { recursive: true });
        writeFileSync(target, content);
    }
    for (const [rel, content] of Object.entries(specs)) {
        const target = join(uiRoot, rel);
        mkdirSync(join(target, ".."), { recursive: true });
        writeFileSync(target, content);
    }
    return uiRoot;
}

/** 生成足够过 MIN_REAL_VALUES 地板的叶子值，并按需追加可被副本命中的锚点键。 */
function domainModule(localeValues) {
    const body = {};
    for (const [locale, pairs] of Object.entries(localeValues)) {
        const subtree = {};
        for (let i = 0; i < pairs.count; i++) subtree["k" + i] = "文案" + String(i).padStart(4, "0");
        Object.assign(subtree, pairs.extra);
        body[locale] = subtree;
    }
    return "export const messages = " + JSON.stringify(body, null, 4) + ";\n";
}

function run(uiRoot, ...args) {
    const result = spawnSync(process.execPath, [SCRIPT, "--ui-root", uiRoot, "--json", ...args], {
        encoding: "utf8",
        windowsHide: true,
    });
    return { status: result.status, stdout: result.stdout, stderr: result.stderr };
}

const SPLIT_INDEX = `import { createI18n } from "vue-i18n";
import { messages as workspaceMessages } from "./messages/workspace";

export const messages = {
    "zh-CN": { ...workspaceMessages["zh-CN"] },
    "en-US": { ...workspaceMessages["en-US"] },
};

export const i18n = createI18n({ legacy: false, locale: "zh-CN", fallbackLocale: "en-US", messages });
`;

const COPY_SPEC = `const { t } = { t: () => "" };
createI18n({ messages: { "zh-CN": { workspace: { sessionDefaultTitle: "未命名会话" } } } });
expect(wrapper.text()).toContain("未命名会话");
`;

test("split locale keeps the real value set at full size", (t) => {
    const uiRoot = makeUiRoot(t, {
        indexSource: SPLIT_INDEX,
        domains: { "workspace.ts": domainModule({ "zh-CN": { count: 600, extra: { sessionDefaultTitle: "未命名会话" } } }) },
        specs: { "src/views/__tests__/Copy.spec.ts": COPY_SPEC },
    });

    const result = run(uiRoot, "--baseline", join(uiRoot, "missing-baseline.json"));
    assert.equal(result.status, 1, result.stdout + result.stderr);
    const report = JSON.parse(result.stdout);
    assert.ok(
        report.realValues >= 600,
        "真源叶子值必须来自 messages/**，实测 " + report.realValues + "（拆分后只读 index.ts 会塌到 33）",
    );
    assert.deepEqual(
        report.newBeyondBaseline,
        ["src/views/__tests__/Copy.spec.ts"],
        "锚点值命中后必须判 (a) 真坑",
    );
});

test("domain files nested under messages/<域>/ are still scanned", (t) => {
    // task-1031 会把大域二次拆进子目录；只认平铺 messages/*.ts 的门会在这里再次失明。
    const uiRoot = makeUiRoot(t, {
        indexSource: SPLIT_INDEX,
        domains: { "settings/appearance.ts": domainModule({ "zh-CN": { count: 600, extra: { sessionDefaultTitle: "未命名会话" } } }) },
        specs: { "src/views/__tests__/Copy.spec.ts": COPY_SPEC },
    });

    const result = run(uiRoot, "--baseline", join(uiRoot, "missing-baseline.json"));
    assert.equal(result.status, 1, result.stdout + result.stderr);
    const report = JSON.parse(result.stdout);
    assert.ok(report.realValues >= 600, "子目录域文件必须计入扫描面，实测 " + report.realValues);
    assert.equal(report.newBeyondBaseline.length, 1);
});

test("a collapsed i18n source exits 2 instead of reporting all-clear", (t) => {
    // 只有聚合入口、没有任何域文件 ⇒ 抽取面塌缩。这必须是结构问题（2），不是「门过了」（0）。
    const uiRoot = makeUiRoot(t, {
        indexSource: `import { createI18n } from "vue-i18n";
const messages = { "zh-CN": { a: "甲" }, "en-US": { a: "A" } };
export const i18n = createI18n({ legacy: false, locale: "zh-CN", fallbackLocale: "en-US", messages });
`,
    });

    const result = run(uiRoot);
    assert.equal(result.status, 2, "近空真源必须红，否则「没扫到」与「没副本」不可区分");
    assert.match(result.stderr, /抽取面失效|找不到任何 i18n 源/);
});

test("an existing baseline keeps the ratchet semantics (only growth is a failure)", (t) => {
    const uiRoot = makeUiRoot(t, {
        indexSource: SPLIT_INDEX,
        domains: { "workspace.ts": domainModule({ "zh-CN": { count: 600, extra: { sessionDefaultTitle: "未命名会话" } } }) },
        specs: { "src/views/__tests__/Copy.spec.ts": COPY_SPEC },
    });
    const baseline = join(uiRoot, "baseline.json");
    writeFileSync(
        baseline,
        JSON.stringify({ ruler: "cjk4", aCount: 1, files: ["src/views/__tests__/Copy.spec.ts"] }, null, 2),
    );

    const result = run(uiRoot, "--baseline", baseline);
    assert.equal(result.status, 0, result.stdout + result.stderr);
    const report = JSON.parse(result.stdout);
    assert.deepEqual(report.newBeyondBaseline, []);
    assert.equal(report.tierCounts.a, 1);
});

test("a fixture value that no longer matches the real source drops out of tier (a)", (t) => {
    // 反证「副本值改了就不算真坑」——证明它比的是真源值集，不是硬编码名单。
    const uiRoot = makeUiRoot(t, {
        indexSource: SPLIT_INDEX,
        domains: { "workspace.ts": domainModule({ "zh-CN": { count: 600, extra: {} } }) },
        specs: { "src/views/__tests__/Copy.spec.ts": COPY_SPEC },
    });

    const result = run(uiRoot, "--baseline", join(uiRoot, "missing-baseline.json"));
    assert.equal(result.status, 0, result.stdout + result.stderr);
    const report = JSON.parse(result.stdout);
    assert.equal(report.tierCounts.a, 0);
    assert.deepEqual(report.newBeyondBaseline, []);
});
