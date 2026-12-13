#!/usr/bin/env node
/**
 * `check-i18n-key-invariant` 的判据单测。
 *
 * <p>门从「基线快照比对」改成「源码派生 + 用法抽取」之后，这里盯的是**新判据本身**：
 * 语言一致性怎么判、注释里的举例为什么不算调用、不存在的键能不能点名到行、测试夹具为什么
 * 排除在扫描面外。判定阈值只有一条：判据坏了必须自己先红。</p>
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

import {
    deriveKeys,
    judge,
    nearestKey,
    scanText,
    stripComments,
} from "./check-i18n-key-invariant.mjs";

test("① 语言一致：每键出现 2 次即绿，出现 1 次即点名", () => {
    const balanced = deriveKeys(["chat.a", "chat.a", "chat.b", "chat.b"]);
    assert.equal(balanced.parity.length, 0);
    assert.equal(balanced.keys.size, 2);

    const lopsided = deriveKeys(["chat.a", "chat.a", "chat.b"]);
    assert.deepEqual(lopsided.parity, [{ key: "chat.b", count: 1 }]);
});

test("② 注释剥离：HTML / 块 / 整行注释里的 t(…) 不算调用", () => {
    const html = `<!-- 由调用方传 t("chat.input.*Hint") -->`;
    const block = `/* 例：t("chat.exampleOnly") */`;
    const line = `// t("chat.alsoExample")`;
    const live = `t("chat.realKey")`;
    const clean = stripComments([html, block, line].join("\n"));
    assert.ok(!clean.includes("chat.input.*Hint"));
    assert.ok(!clean.includes("chat.exampleOnly"));
    assert.ok(!clean.includes("chat.alsoExample"));
    assert.equal(stripComments(live).includes("chat.realKey"), true);
});

test("③ 用法抽取：字面量调用带行号，动态拼键只计数", () => {
    const text = [
        `const a = t("chat.realKey");`,
        // 反引号样本不带插值：既是「动态拼键」形态，又不触发 no-template-curly-in-string。
        "const b = t(`chat.fixedKey`);",
        `const c = t(key);`,
    ].join("\n");
    const { literals, dynamic } = scanText(text);
    assert.equal(literals.length, 1);
    assert.equal(literals[0].key, "chat.realKey");
    assert.equal(literals[0].line, 1);
    assert.equal(dynamic, 2);
});

test("④ 近似键提示：前缀足够长才给建议，否则不瞎猜", () => {
    const keys = new Set(["chat.sendButton", "chat.sendButtonTooltip"]);
    assert.equal(nearestKey("chat.sendButtom", keys), "chat.sendButton");
    assert.equal(nearestKey("zzz", keys), null);
});

test("⑤ 真实判定：不存在的键 ⇒ 红且点名到文件与行号", async () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "i18n-key-case-"));
    try {
        fs.writeFileSync(
            path.join(dir, "probe.ts"),
            `export const x = t("chat.__definitelyNotAKey");\n`,
        );
        const result = await judge({ srcDir: dir });
        assert.equal(result.code, "E_UNKNOWN_I18N_KEY");
        assert.equal(result.findings.length, 1);
        assert.equal(result.findings[0].key, "chat.__definitelyNotAKey");
        assert.equal(result.findings[0].line, 1);
        assert.equal(path.basename(result.findings[0].file), "probe.ts");
    } finally {
        fs.rmSync(dir, { recursive: true, force: true });
    }
});

test("⑥ 真实判定：注释举例与测试夹具都不进判据，真空扫描有自己的错码", async () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "i18n-key-case-"));
    try {
        fs.writeFileSync(path.join(dir, "note.vue"), `<!-- 例：t("chat.input.*Hint") -->\n`);
        fs.writeFileSync(path.join(dir, "fixture.spec.ts"), `const m = t("chat.__nope");\n`);
        const result = await judge({ srcDir: dir });
        assert.equal(result.code, "E_NOTHING_SCANNED", "扫描面没有产品调用时必须报真空，不是绿");
    } finally {
        fs.rmSync(dir, { recursive: true, force: true });
    }
});
