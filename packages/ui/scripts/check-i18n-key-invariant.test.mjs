/**
 * check-i18n-key-invariant 自检（task-1059）。
 *
 * 反证的重点不是「键数变了」，而是**浅合并丢键这个具体形态**：
 * 两个平铺域文件写同一个顶层键（`settings`），叶子被整棵覆盖 ⇒ 门 exit 1 并点名丢失的叶子。
 */
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { test } from "node:test";

import {
    buildBaseline,
    compareBaseline,
    computeInventory,
    decideWriteBaseline,
    runCli,
    validateBaseline,
} from "./check-i18n-key-invariant.mjs";

/** 造一棵最小 i18n 树：`index.ts` 按 key 顺序 import `messages/<name>.ts`。 */
function writeTree(domains) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "xh-i18n-inv-"));
    const messagesDir = path.join(dir, "messages");
    fs.mkdirSync(messagesDir, { recursive: true });
    const imports = [];
    for (const [name, body] of Object.entries(domains)) {
        imports.push(`import { messages as ${name}Messages } from "./messages/${name}";`);
        fs.writeFileSync(
            path.join(messagesDir, `${name}.ts`),
            `export const messages = ${JSON.stringify(body, null, 4)};\n`,
            "utf8",
        );
    }
    fs.writeFileSync(path.join(dir, "index.ts"), imports.join("\n") + "\n", "utf8");
    return dir;
}

/** 两个 locale 同构：把 zh-CN 的子树复制到 en-US。 */
const both = (subtree) => ({ "zh-CN": subtree, "en-US": subtree });

/** 新建一个临时目录并在其中给出 JSON 路径（避免深层嵌套调用）。 */
function tempJsonPath(name = "base.json") {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "xh-i18n-base-"));
    return path.join(dir, name);
}

/**
 * 健康树的基线（两个域各占不同顶层键）× 正常合并，或碰撞前的期望并集。
 * 这里直接手写期望，避免用被测函数生成基线自证。
 */
function healthyCollisionBaseline() {
    return {
        locales: ["en-US", "zh-CN"],
        total: 6,
        unique: 3,
        keys: ["settings.a.x", "settings.a.y", "settings.a.z"],
        multiplicity: {},
    };
}

test("① 同 locale 同顶层键的两个平铺文件 ⇒ 红并点名被覆盖的叶子（浅合并丢键）", async () => {
    const dir = writeTree({
        alpha: both({ settings: { a: { x: "1", y: "2" } } }),
        beta: both({ settings: { a: { z: "3" } } }),
    });

    const inventory = await computeInventory(dir);
    // 浅合并：beta 的 settings 整棵覆盖 alpha 的 settings ⇒ 只剩 z
    assert.deepEqual(inventory.keys, ["settings.a.z"]);
    assert.equal(inventory.total, 2);

    const diff = compareBaseline(healthyCollisionBaseline(), inventory);
    assert.equal(diff.ok, false);
    assert.equal(diff.error, "E_TOP_LEVEL_COLLISION");
    assert.equal(diff.collisions.length, 2); // zh-CN::settings 与 en-US::settings
    const lostKeys = diff.lost.map((item) => item.key).sort();
    assert.deepEqual(lostKeys, ["settings.a.x", "settings.a.y"]);
    assert.ok(diff.lost.every((item) => item.actual === 0));
});

test("①b 碰撞文件排在前面、只吞掉自己那批新键 ⇒ 基线比对看不见，但碰撞检测必须红", async () => {
    // beta 先写 settings，alpha 后写 settings ⇒ beta 的新键被 alpha 覆盖，且 beta 的键从未进基线
    const dir = writeTree({
        beta: both({ settings: { probe: "new" } }),
        alpha: both({ settings: { a: { x: "1" } } }),
    });
    const healthy = {
        locales: ["en-US", "zh-CN"],
        total: 2,
        unique: 1,
        keys: ["settings.a.x"],
        multiplicity: {},
    };
    const inventory = await computeInventory(dir);
    const diff = compareBaseline(healthy, inventory);
    assert.equal(diff.ok, false);
    assert.equal(diff.error, "E_TOP_LEVEL_COLLISION");
    assert.equal(diff.lost.length, 0); // 基线里没有 settings.probe ⇒ 多重集合比对看不见
    assert.deepEqual(
        diff.collisions.map((item) => item.root),
        ["settings", "settings"],
    );
});

test("② 键集合不变 ⇒ 绿（同一棵树重复计算）", async () => {
    const dir = writeTree({
        alpha: both({ nav: { home: "Home", help: "Help" } }),
        beta: both({ settings: { title: "Settings" } }),
    });
    const inventory = await computeInventory(dir);
    const baseline = buildBaseline(inventory);
    const diff = compareBaseline(baseline, inventory);
    assert.equal(diff.ok, true);
    assert.deepEqual(diff.lost, []);
    assert.deepEqual(diff.added, []);
});

test("③ 基线为空 / locale 数为 0 ⇒ E_BASELINE_EMPTY 且 exit 1", async () => {
    assert.equal(validateBaseline({}), "E_BASELINE_EMPTY");
    assert.equal(validateBaseline({ locales: [], keys: ["a"], total: 1 }), "E_BASELINE_EMPTY");
    assert.equal(validateBaseline({ locales: ["zh-CN"], keys: [], total: 0 }), "E_BASELINE_EMPTY");

    // 空 locale 树：门必须区分「扫到 0 条命中」与「根本没扫到东西」
    const emptyDir = writeTree({ empty: { "zh-CN": {}, "en-US": {} } });
    const emptyInventory = await computeInventory(emptyDir);
    assert.equal(emptyInventory.total, 0);
    assert.equal(await runCli(["--i18n-dir", emptyDir, "--json"]), 1);

    // 基线文件存在但为空 ⇒ exit 1（不是「无基线即通过」）
    const dir = writeTree({ alpha: both({ nav: { home: "Home" } }) });
    const emptyBaseline = tempJsonPath();
    fs.writeFileSync(emptyBaseline, "{}\n", "utf8");
    assert.equal(await runCli(["--i18n-dir", dir, "--baseline", emptyBaseline, "--json"]), 1);
});

test("④ --write-baseline 在丢键场景默认拒绝静默覆盖，--allow-key-loss 才写", async () => {
    const previous = healthyCollisionBaseline();
    const dir = writeTree({
        alpha: both({ settings: { a: { x: "1", y: "2" } } }),
        beta: both({ settings: { a: { z: "3" } } }),
    });
    const inventory = await computeInventory(dir);

    const refused = decideWriteBaseline(previous, inventory);
    assert.equal(refused.write, false);
    assert.equal(refused.error, "E_REFUSE_SILENT_OVERWRITE");
    assert.deepEqual(refused.lost.map((item) => item.key).sort(), ["settings.a.x", "settings.a.y"]);

    const allowed = decideWriteBaseline(previous, inventory, { allowKeyLoss: true });
    assert.equal(allowed.write, true);
    assert.equal(allowed.error, null);

    // CLI 层：真实文件不允许被静默改写
    const basePath = tempJsonPath();
    fs.writeFileSync(basePath, JSON.stringify(previous, null, 4) + "\n", "utf8");
    const before = fs.readFileSync(basePath, "utf8");
    assert.equal(await runCli(["--i18n-dir", dir, "--baseline", basePath, "--write-baseline"]), 1);
    assert.equal(fs.readFileSync(basePath, "utf8"), before);
});

test("⑤ 真实树与入库基线一致（基线就是对 HEAD 的断言）", async () => {
    const inventory = await computeInventory();
    const baseline = JSON.parse(
        fs.readFileSync(path.join(import.meta.dirname, "i18n-key-baseline.json"), "utf8"),
    );
    const diff = compareBaseline(baseline, inventory);
    assert.equal(diff.ok, true, "真实树键集合与基线漂移：确认改动无误后跑 --write-baseline");
    assert.ok(inventory.total > 0);
    assert.ok(inventory.unique > 0);
});
