#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-locale-entry.test.mjs
// sha256: ff93facf8f5245071d59e11ce8fb9c783a86a6560cfa3bbdc08eed92b14f8bbc  synced: 2026-11-27
// 改上游后重跑: node scripts/sync-vendored.mjs --repo A03-xihe --upstream-path internal/A03-xihe/scripts/check-locale-entry.test.mjs ｜ 正文与上游有差异：本副本保留无 devkit 依赖的手写参数解析（独立 clone 必须可跑）
/**
 * check-locale-entry.test.mjs —— task-158 判据执行者的**执行者级测试**。
 *
 * 由 `check-script-tests.mjs` 的 `listTestFiles()`（readdirSync 自动发现 `*.test.mjs`）收口，
 * 与 `check-motion-arbitrary-values.test.mjs` / `check-ui-overflow.test.mjs` 同形态：
 * 判据一旦被改松，这里先红。
 *
 * 覆盖（每条都对应卡面一条要求）：
 *   T1 只判「写」：复合/逻辑赋值为写；读取、`===`/`!==`/`=>`、`.length` 不是写（负向夹具）。
 *   T2 四类分档：entry / testFixture / bootPreapply / violation（排除路径只有 `src/i18n/locale.ts`）。
 *   T3 真树读数：exit 0，8 处命中分成 2/4/2/0，且 `.html` 必须在面内（census 漏面的回归钉）。
 *   T4 **反向夹具**：新建 `src/features/x/y.vue` 直写 locale ⇒ exit 1 并点名 `file:line`。
 *   T5 一致性判据能红：只改 locale.ts 的 `SUPPORTED_LOCALES`/别名（模拟「新增语言只加这张表」），
 *      index.html 不动 ⇒ 当场红；证明判据不是白名单。
 *   T6 「钉值必须真的钉」：删掉 preview-real.html 的 `setItem(xihe-language)` ⇒ 红
 *      （预览稿要 `--include-preview` 才评估，见 T10）。
 *   T7 面完整性：磁盘有 index.html 而清单没有 ⇒ 抛错（exit 2 的成因）。
 *   T8/T9 失败方向：入口 HTML 有写但 locale.ts 缺失 ⇒ exit 2；面不存在/为空 ⇒ exit 2。
 *   T10 预览稿默认 park（task-1498）：不进一致性、不算 violation；显式开关下才评估。
 *
 * @module check-locale-entry.test
 */
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import {
    existsSync,
    mkdirSync,
    mkdtempSync,
    readFileSync,
    rmSync,
    writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import {
    assertFaceCoversEntryHtml,
    classifyHit,
    ENTRY_FILE,
    EXIT,
    findWrites,
    isParkedPreview,
    listFace,
    run,
    selftest,
} from "./check-locale-entry.mjs";

const HERE = dirname(fileURLToPath(import.meta.url));
const ONE = resolve(HERE, "..", "..", "..");
const A03 = resolve(ONE, "A03-xihe");
const REAL_FACE = join(A03, "packages", "ui");
const HAS_A03 = existsSync(join(REAL_FACE, "package.json"));

const GATE = join(HERE, "check-locale-entry.mjs");
const LOCALES_FILE = "src/i18n/locales.ts";

/** 建一个一次性夹具面（%TEMP%，自建可重建 ⇒ 用完即删）。 */
function makeFace(files) {
    const dir = mkdtempSync(join(tmpdir(), "xh-locale-gate-"));
    for (const [rel, content] of Object.entries(files)) {
        const abs = join(dir, rel);
        mkdirSync(dirname(abs), { recursive: true });
        writeFileSync(abs, content, { encoding: "utf8" });
    }
    return dir;
}

function cleanup(dir) {
    rmSync(dir, { recursive: true, force: true });
}

test("T1 只判写：赋值/复合/逻辑赋值是写，读取与比较不是", () => {
    const writes = [
        'i18n.global.locale.value = "en";',
        "i18n.global.locale = ref;",
        'i18n.global.locale?.value = "en";',
        'document.documentElement.lang = "zh-CN";',
        'document.documentElement.lang += "x";',
        'document.documentElement.lang ||= "zh-CN";',
        'document.documentElement.lang ??= "zh-CN";',
    ];
    const notWrites = [
        "const l = i18n.global.locale.value;",
        'if (i18n.global.locale.value === "en") {',
        'if (i18n.global.locale.value !== "en") {',
        "const n = i18n.global.locale.value.length;",
        "const lang = document.documentElement.lang;",
        'if (document.documentElement.lang !== "zh-CN")',
        "const f = (document.documentElement.lang) => {};",
    ];
    for (const src of writes) {
        assert.ok(findWrites(src).length > 0, "应判为写：" + src);
    }
    for (const src of notWrites) {
        assert.deepEqual(findWrites(src), [], "不应判为写：" + src);
    }
    // 行号是 1-based，且同一行两处引用各自成条。
    const two = 'x();\ndocument.documentElement.lang = "zh-CN";';
    assert.equal(findWrites(two)[0].line, 2);
});

test("T2 四类分档：排除路径只有唯一入口本体，其余直写都算 violation", () => {
    assert.equal(classifyHit(ENTRY_FILE), "entry");
    assert.equal(classifyHit("src/components/settings/__tests__/A.spec.ts"), "testFixture");
    assert.equal(classifyHit("src/features/x/y.spec.ts"), "testFixture");
    assert.equal(classifyHit("index.html"), "bootPreapply");
    assert.equal(classifyHit("preview-real.html"), "bootPreapply");
    assert.equal(classifyHit("src/features/x/y.vue"), "violation");
    // 同目录的兄弟文件不算入口（排除按精确文件，不按目录/通配）。
    assert.equal(classifyHit("src/i18n/other.ts"), "violation");
    assert.deepEqual(selftest(), [], "内置夹具必须全符");
});

test("T3 真树：分桶与「独立逐文件重算」一致，violation=0，.html 在面内", async (t) => {
    if (!HAS_A03) {
        t.skip("A03 真树不在本 workspace（standalone one clone）⇒ 不冒充全绿");
        return;
    }
    const ran = await run({ face: REAL_FACE, faceSource: "git" });
    assert.equal(ran.result.error, null, "判定不应失败：" + ran.result.error);
    assert.equal(ran.exit, EXIT.OK);
    const b = ran.result.buckets;
    /* task-1063：原来这里把 2/4/2 写死。[实测] 工作树里 testFixture 已涨到 11 处
     * （7 个文件、跨 2026-10-10 … 2026-11-24 由 6 笔提交陆续加入，全部 git 已跟踪且工作树干净），
     * 所以那条「测试夹具四处」在 11-24 之后就是**过期常量**而不是判据 ⇒ 属台账/基线漂移，
     * 修法是「改成从数据源派生」（task-1045 口径），不是把 4 改成 11（那只会再次过期）。
     * 派生方式 = 用门的清单（listFace）+ 门的写点抽取（findWrites）逐文件自己数一遍，
     * 分档则用下面的**独立判据**，再与门的分桶做**集合相等**比较：
     * 门若漏收/错分任何一处，这里照样红（只比总数是弱判据，比集合才等于两处同口径）。 */
    const face = listFace(REAL_FACE, "git");
    /* 派生用的**独立分档判据**：按 `check-locale-entry.mjs` 文件头写明的四条规则在本测试内重写一遍，
     * 而不是复用被测的 `classifyHit` —— 复用会让本断言退化成「同一个函数跑两遍必相等」的循环自证
     * （§3.2：门要能证伪）。覆盖面如实标注（四组反证实测，见 evidence/counterproof-locale.txt）：
     *   A1 只把 `classifyHit` 改松、树内**没有**该档样本 ⇒ T3 **不红**，红的是 T2（既有的分档单测）。
     *      ⇒ 本断言不声称能单独抓住「空转的松判据」，那条由 T2 兜。
     *   A2 改松 + 树内出现一处 `src/i18n/` 直写 ⇒ T2 与 **T3 同时红**。
     *   A3 判据正常 + 出现同一处直写 ⇒ **T3 红**（门侧/本地判据都归 violation，与「violation=0」冲突）。
     *   B  新增一处普通夹具写点 ⇒ T3 **不红**（原常量版在这里会假红，本卡要修的正是它）。 */
    const localBucket = (relPath) => {
        const posix = relPath.replace(/\\/g, "/");
        if (posix === ENTRY_FILE) return "entry";
        if (posix.endsWith(".spec.ts") || posix.split("/").includes("__tests__")) return "testFixture";
        if (/\.html?$/i.test(posix)) {
            /* task-1498：预览稿默认 park（与门的默认口径同源，但判据在本测试内重写）。 */
            return /^preview[^/]*\.html?$/i.test(posix) ? "parked" : "bootPreapply";
        }
        return "violation";
    };
    const own = { entry: [], testFixture: [], bootPreapply: [], parked: [], violation: [] };
    for (const file of face.relPaths) {
        const text = readFileSync(join(REAL_FACE, file), "utf8");
        for (const hit of findWrites(text)) {
            own[localBucket(file)].push(file + ":" + hit.line);
            /* 两侧分档判据也要同口径，否则「集合相等」可能由两边同时错而成。 */
            const gateBucket =
                classifyHit(file) === "bootPreapply" && isParkedPreview(file)
                    ? "parked"
                    : classifyHit(file);
            assert.equal(gateBucket, localBucket(file),
                `classifyHit 与独立判据对 ${file} 分档不一致`);
        }
    }
    assert.ok(face.relPaths.length > 0, "面必须非空（空面不算通过）");
    assert.equal(own.violation.length, 0, `独立重算也必须看到 0 处违规，实得 ${own.violation.length} 处`);
    for (const bucket of Object.keys(own)) {
        const gate = b[bucket].map((h) => h.file + ":" + h.line).sort();
        assert.deepEqual(gate, own[bucket].sort(),
            `${bucket} 分桶必须与逐文件重算一致（门侧 ${gate.length} 处 / 重算 ${own[bucket].length} 处）`);
    }
    assert.ok(own.testFixture.length > 0, "重算必须真扫到夹具写点（空扫不是通过）");
    assert.equal(b.violation.length, 0);
    /* 只钉**文件集合**，不钉行号：本断言的意图是「面必须覆盖根目录 .html」（census 漏面的回归钉），
     * 行号不是判据的一部分。task-707 给 index.html 加注释与 switch 后写点必然从 :20 下移到 :54，
     * 当时钉行号会让「合法修复」变成红 ⇒ 记录为反例：断言只许钉住意图，不许钉比意图更多的量。 */
    assert.deepEqual(
        [...new Set(b.bootPreapply.map((h) => h.file))].sort(),
        ["index.html"],
        "面必须覆盖根目录 .html（census 读数错误的成因）",
    );
    assert.deepEqual(
        [...new Set(b.parked.map((h) => h.file))].sort(),
        ["preview-real.html"],
        "预览稿必须显式计入 parked，不许静默丢出扫描面",
    );
    for (const boot of b.bootPreapply) {
        assert.ok(Number.isInteger(boot.line) && boot.line > 0, `${boot.file} 命中应带正整数行号，实得 ${boot.line}`);
    }
    for (const boot of ran.result.boot) {
        assert.equal(boot.verdict, "consistent", boot.file + " 首屏前置应与 applyLocale 一致");
        assert.ok(boot.inputs >= 8, "输入域应从 locale.ts 推导出足够样本，实得 " + boot.inputs);
    }
    assert.equal(ran.result.violations.length, 0);
});

test("T4 反向夹具：新建 src/features/x/y.vue 直写 locale ⇒ exit 1 并点名 file:line", async () => {
    const face = makeFace({
        "src/features/x/y.vue": '<script setup lang="ts">\nconst a = 1;\ni18n.global.locale.value = "en-US";\n</script>\n',
    });
    try {
        const ran = await run({ face, faceSource: "walk" });
        assert.equal(ran.exit, EXIT.RED);
        assert.equal(ran.result.violations.length, 1);
        assert.equal(ran.result.violations[0].file, "src/features/x/y.vue");
        assert.equal(ran.result.violations[0].line, 3);
        // 出口也必须是 1（交付要求：夹具「真的红」而不只是内部状态）。
        const out = execFileSync(
            process.execPath,
            [GATE, "--root", face, "--face-source", "walk"],
            { encoding: "utf8" },
        ).toString();
        assert.match(out, /violation\s+1\s+处/);
    } catch (error) {
        // execFileSync 对非 0 退出码抛错：这正是期望的红。
        assert.equal(error.status, EXIT.RED, "CLI 必须 exit 1");
        assert.match(String(error.stdout), /RED src\/features\/x\/y\.vue:3/);
    } finally {
        cleanup(face);
    }
});

test("T5 一致性判据能红：只给 locale.ts 加语言（index.html 不动）⇒ 当场红", async (t) => {
    if (!HAS_A03) {
        t.skip("需要真树 index.html / locale.ts 作为变更底本");
        return;
    }
    const indexHtml = readFileSync(join(REAL_FACE, "index.html"), "utf8");
    const localeTs = readFileSync(join(REAL_FACE, ENTRY_FILE), "utf8");
    /* task-1440 起 SUPPORTED_LOCALES 常量在 `src/i18n/locales.ts`（SSOT），locale.ts 只 re-export；
     * 夹具面必须两片都放，否则加载阶段就 exit 2（判不了 = 红，但测不到一致性判据）。 */
    const localesTs = readFileSync(join(REAL_FACE, LOCALES_FILE), "utf8");
    const mutatedLocaleTs = localeTs
        .replace('case "en":', 'case "es-es":\n            return "es-ES";\n        case "en":');
    const mutatedLocalesTs = localesTs
        .replace(
            'SUPPORTED_LOCALES: readonly Locale[] = ["zh-Hans", "en"]',
            'SUPPORTED_LOCALES: readonly Locale[] = ["zh-Hans", "en", "es-ES"]',
        );
    assert.notEqual(mutatedLocaleTs, localeTs, "夹具前提：locale.ts 必须被改动（判据才有意义）");
    assert.notEqual(mutatedLocalesTs, localesTs, "夹具前提：SUPPORTED_LOCALES 必须真的加进去");
    const face = makeFace({
        "index.html": indexHtml,
        [ENTRY_FILE]: mutatedLocaleTs,
        [LOCALES_FILE]: mutatedLocalesTs,
    });
    try {
        const ran = await run({ face, faceSource: "walk" });
        assert.equal(ran.exit, EXIT.RED, "新增语言只加 SUPPORTED_LOCALES ⇒ 首屏前置映射必须红");
        assert.ok(
            ran.result.violations.some(
                (v) => v.kind === "consistency" && /es-es/.test(String(v.reason)),
            ),
            "红点必须点名 es-es 的映射不等：" + JSON.stringify(ran.result.violations),
        );
    } finally {
        cleanup(face);
    }
});

test("T6 钉值必须真的钉：删掉 preview-real.html 的 setItem ⇒ 红", async (t) => {
    if (!HAS_A03) {
        t.skip("需要真树 preview-real.html / locale.ts 作为变更底本");
        return;
    }
    const preview = readFileSync(join(REAL_FACE, "preview-real.html"), "utf8");
    const localeTs = readFileSync(join(REAL_FACE, ENTRY_FILE), "utf8");
    const localesTs = readFileSync(join(REAL_FACE, LOCALES_FILE), "utf8");
    const mutated = preview.replace('localStorage.setItem("xihe-language", "zh-CN");', "");
    assert.notEqual(mutated, preview, "夹具前提：必须确实删掉 setItem");
    const face = makeFace({
        "preview-real.html": mutated,
        [ENTRY_FILE]: localeTs,
        [LOCALES_FILE]: localesTs,
    });
    try {
        const ran = await run({ face, faceSource: "walk", includePreview: true });
        assert.equal(ran.exit, EXIT.RED, "钉值消失后不得再判绿");
        assert.ok(
            ran.result.boot.some((b) => b.verdict !== "consistent"),
            "boot 读数应显示不一致：" + JSON.stringify(ran.result.boot),
        );
    } finally {
        cleanup(face);
    }
});

test("T10 预览稿默认 park：不进一致性、不算 violation；--include-preview 才评估", async (t) => {
    if (!HAS_A03) {
        t.skip("需要 A03 真树");
        return;
    }
    const loose = await run({ face: REAL_FACE, faceSource: "git" });
    assert.equal(loose.exit, EXIT.OK, "运行层必须绿：" + JSON.stringify(loose.result.violations));
    assert.ok(
        loose.result.buckets.parked.some((h) => h.file === "preview-real.html"),
        "预览稿必须显式计入 parked：" + JSON.stringify(loose.result.buckets),
    );
    assert.ok(
        !loose.result.boot.some((b) => b.file === "preview-real.html"),
        "默认不评估预览稿的一致性",
    );
    const strict = await run({ face: REAL_FACE, faceSource: "git", includePreview: true });
    assert.equal(strict.result.buckets.parked.length, 0, "开关打开后 parked 必须清空（全部进入判定）");
    assert.ok(
        strict.result.boot.some((b) => b.file === "preview-real.html"),
        "开关打开后必须真的评估预览稿",
    );
    /* 不钉 strict.exit：预览稿迁移是 freeze ledger 另卡，迁移前这里本来就 RED；
     * 钉住「评估发生了」即可，迁移后本断言仍成立（verdict 变 consistent 更好）。 */
});

test("T7 面完整性：磁盘有 index.html 而清单没有 ⇒ 抛错（判不了不许当绿）", () => {
    const face = makeFace({ "index.html": "<html></html>" });
    try {
        assert.throws(
            () => assertFaceCoversEntryHtml([], face),
            /漏掉入口 HTML/,
        );
        assert.doesNotThrow(() => assertFaceCoversEntryHtml(["index.html"], face));
    } finally {
        cleanup(face);
    }
});

test("T8 入口 HTML 有 lang 写但 locale.ts 缺失 ⇒ exit 2", async () => {
    const face = makeFace({
        "index.html":
            '<html><head><script>document.documentElement.lang = localStorage.getItem("xihe-language") || "zh-CN";</script></head></html>',
    });
    try {
        const ran = await run({ face, faceSource: "walk" });
        assert.equal(ran.exit, EXIT.BAD_INPUT);
        assert.match(String(ran.result.error), /locale\.ts/);
    } finally {
        cleanup(face);
    }
});

test("T9 失败方向：面不存在 / 面里没有可扫文件 ⇒ exit 2", async () => {
    const missing = await run({ face: join(tmpdir(), "__xh_locale_no_such_face__"), faceSource: "walk" });
    assert.equal(missing.exit, EXIT.BAD_INPUT);
    assert.match(String(missing.result.error), /面不存在/);

    const empty = makeFace({ "notes.md": "# 只有文档，没有可扫扩展名\n" });
    try {
        const ran = await run({ face: empty, faceSource: "walk" });
        assert.equal(ran.exit, EXIT.BAD_INPUT);
        assert.match(String(ran.result.error), /没有任何可扫文件/);
    } finally {
        cleanup(empty);
    }
});
