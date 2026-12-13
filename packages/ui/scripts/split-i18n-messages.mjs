#!/usr/bin/env node
// 把 `src/i18n/index.ts` 里 `messages` 的两个 locale 块按 32 个顶层域切成
// `src/i18n/messages/<域>.ts`，`index.ts` 只留聚合 import 与 createI18n。

// 纯结构搬移：用 TypeScript 编译器 API 取每个顶层属性的源码切片（含其前导注释），
// 逐字节写入域文件 —— 键名、值、locale 名一律不改。域文件里的属性顺序与缩进保持原样。

// 用法：
//   node scripts/split-i18n-messages.mjs                 # 只打印计划（不落盘）
//   node scripts/split-i18n-messages.mjs --write         # 执行拆分
//   node scripts/split-i18n-messages.mjs --write --evidence <dir>
//     → 额外写 keys-before.txt / keys-after.txt / keys-diff.txt，并断言逐字节相同
//   node scripts/split-i18n-messages.mjs --shard settings --write
//   node scripts/split-i18n-messages.mjs --shard settings --check
//     → 大域拆分：把单根大域（settings / workspace）按 `messages/<域>.shards.json` 的语义族
//       清单切成平铺兄弟分片；--check 校验分片与清单/源文件三向一致（不落盘）。
//   node scripts/split-i18n-messages.mjs --shard settings --write-manifest
//     → 清单回填：分片文件里已存在、清单尚未登记的键，按文件顺序补进所属组，并重算
//       expectedLeaves。键只能跟着它已经在的分片走，不做语义猜测；清单里的键在分片里
//       消失则直接报错（丢键不是漂移）。
//   node scripts/split-i18n-messages.mjs --shard settings --drop <file>:<key,...> --write
//     → 从**清单**删掉指定分片的键并重算 expectedLeaves，再从该分片源文件里删掉
//       两 locale 的同名属性；每键都必须先在源文件里消失（删不存在/已删的键直接报错）。
//       「键在清单里消失」不是漂移，所以不走 --write-manifest（那条路径会把它回填）。

//   node scripts/split-i18n-messages.mjs --shard all --check
//     → 对 `messages/*.shards.json` 全部域逐个跑 --check；任一域 findings>0 即 exit 1。
//   node scripts/split-i18n-messages.mjs --shard settings --split <目标>:<源>:<点路径> --write
//     → 从已落盘分片再拆一个子树到新分片。格式 `<目标文件>:<源文件>:<点路径>`；
//       目标必须已在清单里登记，源文件必须是清单里的既有分片，点路径必须在该分片的 zh/en
//       两个 locale 下都存在且形状相同。写入后源分片删除该子树、目标分片生成同根外壳；
//       之后仍需 `--shard <domain> --write-manifest` 重算叶子数。
//   node scripts/split-i18n-messages.mjs --selftest
//     → 正反夹具，钉住生成器只写规范 locale 根键（`zh-Hans` / `en`），
//       旧值 `zh-CN` / `en-US` 一律拒绝。根键规范化靠这里防复发。

// 可复跑：若 `index.ts` 已无域字面量（已是聚合入口），直接走「已拆分」校验，不重写文件。
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { pathToFileURL } from "node:url";
import ts from "typescript";
import {
    I18N_DIR,
    INDEX_PATH,
    LOCALES,
    MESSAGES_DIR,
    extractDomains,
    flattenFromIndexSource,
    renderDomainFile,
    renderIndex,
    renderShardFile,
    ZH,
    EN,
} from "./lib/i18n-split/core.mjs";
import { planSplit } from "./lib/i18n-split/shard.mjs";
import { countPerDomain, runShardMode, syncShardManifest } from "./lib/i18n-split/sync.mjs";

export function selftest() {
    const bad = [];
    const expect = (name, ok, detail) => {
        if (!ok) bad.push(name + (detail ? "：" + detail : ""));
    };
    const legacyKey = /"(?:zh-CN|en-US)"\s*:/;

    const domainFile = renderDomainFile(' a: "x",', ' a: "x",');
    expect("renderDomainFile 不写旧根键", !legacyKey.test(domainFile), domainFile);
    expect("renderDomainFile 写 zh-Hans", domainFile.includes(`"${ZH}": {`), domainFile);
    expect("renderDomainFile 写 en", domainFile.includes(`"${EN}": {`), domainFile);

    const indexFile = renderIndex('export const i18n = createI18n({ locale: "zh-Hans" });\n', [
        "errors",
    ]);
    expect("renderIndex 不写旧根键", !legacyKey.test(indexFile), indexFile);
    expect(
        "renderIndex 合并读新键",
        indexFile.includes(`errorsMessages["${ZH}"]`) &&
            indexFile.includes(`errorsMessages["${EN}"]`),
        indexFile,
    );

    const shard = renderShardFile(
        { domain: "settings", root: "settings" },
        { file: "settings-overview", family: "overview", keys: ["a"] },
        { [ZH]: new Map([["a", ' a: "x",']]), [EN]: new Map([["a", ' a: "x",']]) },
    );
    expect("renderShardFile 不写旧根键", !legacyKey.test(shard), shard);
    expect("renderShardFile 写 zh-Hans", shard.includes(`"${ZH}": {`), shard);
    expect("renderShardFile 写 en", shard.includes(`"${EN}": {`), shard);

    let rejected = false;
    try {
        extractDomains('const messages = { "zh-CN": { a: "x" }, "en-US": { a: "x" } };');
    } catch {
        rejected = true;
    }
    expect("旧根键源必须被拒绝（不留双向兼容）", rejected);

    /* 子树拆分的正反夹具（临时目录，不碰产品树）。 */
    const splitTmp = fs.mkdtempSync(path.join(os.tmpdir(), "xh-shard-split-"));
    try {
        const dir = path.join(splitTmp, "messages");
        fs.mkdirSync(dir);
        const manifestPath = path.join(dir, "settings.shards.json");
        const manifest = {
            $comment: "fixture",
            domain: "settings",
            root: "settings",
            expectedLeaves: 2,
            groups: [
                { file: "settings-a", family: "a", keys: ["a"] },
                { file: "settings-b", family: "b", keys: ["b"] },
            ],
        };
        const sourceText =
            'export const i18nRoot = "settings";\n' +
            "export const shardMessages = {\n" +
            `    "${ZH}": {\n        a: { x: "甲" },\n        b: { y: "乙" },\n    },\n` +
            `    "${EN}": {\n        a: { x: "A" },\n        b: { y: "B" },\n    },\n` +
            "};\n";
        const targetText =
            'export const i18nRoot = "settings";\n' +
            "export const shardMessages = {\n" +
            `    "${ZH}": {\n    },\n` +
            `    "${EN}": {\n    },\n` +
            "};\n";
        fs.writeFileSync(manifestPath, JSON.stringify(manifest, null, 4) + "\n", "utf8");
        fs.writeFileSync(path.join(dir, "settings-a.ts"), sourceText, "utf8");
        fs.writeFileSync(path.join(dir, "settings-b.ts"), targetText, "utf8");
        const planned = planSplit(manifest, "settings-b:settings-a:b", dir);
        expect("拆出后源分片不再声明 b", !planned.sourceAfter.includes("b:"), planned.sourceAfter);
        expect(
            "拆出后目标分片同根保留 b",
            planned.targetAfter.includes("b:") && planned.targetAfter.includes("i18nRoot"),
            planned.targetAfter,
        );
        expect(
            "拆出后目标分片可解析",
            ts.createSourceFile("x.ts", planned.targetAfter, ts.ScriptTarget.Latest, true)
                .parseDiagnostics.length === 0,
            planned.targetAfter,
        );
    } finally {
        fs.rmSync(splitTmp, { recursive: true, force: true });
    }

    /* 清单回填正反两向（临时目录，不碰产品树）。 */
    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "xh-shard-manifest-"));
    try {
        const dir = path.join(tmp, "messages");
        fs.mkdirSync(dir);
        const manifestPath = path.join(dir, "settings.shards.json");
        const manifest = {
            $comment: "fixture",
            domain: "settings",
            root: "settings",
            expectedLeaves: 2,
            groups: [
                { file: "settings-a", family: "a", keys: ["a"] },
                { file: "settings-b", family: "b", keys: ["c"] },
            ],
        };
        const shardText = (keys) =>
            "export const shardMessages = {\n" +
            `    "${ZH}": {${keys.map((key) => ` ${key}: "x",`).join("")}\n    },\n` +
            `    "${EN}": {${keys.map((key) => ` ${key}: "x",`).join("")}\n    },\n};\n`;
        fs.writeFileSync(manifestPath, JSON.stringify(manifest, null, 4) + "\n", "utf8");
        fs.writeFileSync(path.join(dir, "settings-a.ts"), shardText(["a", "b"]), "utf8");
        fs.writeFileSync(path.join(dir, "settings-b.ts"), shardText(["c"]), "utf8");

        const synced = syncShardManifest("settings", dir);
        expect("回填只补缺失键", synced.appended.length === 1, JSON.stringify(synced.appended));
        expect(
            "回填键落在它已存在的分片组",
            synced.appended[0]?.file === "settings-a" && synced.appended[0]?.key === "b",
            JSON.stringify(synced.appended),
        );
        expect("回填重算 expectedLeaves", synced.afterLeaves === 3, String(synced.afterLeaves));
        const written = JSON.parse(fs.readFileSync(manifestPath, "utf8"));
        expect(
            "回填后清单键序稳定（新键追加在组尾）",
            JSON.stringify(written.groups[0].keys) === JSON.stringify(["a", "b"]),
            JSON.stringify(written.groups[0].keys),
        );
        expect(
            "回填后清单 expectedLeaves",
            written.expectedLeaves === 3,
            String(written.expectedLeaves),
        );

        written.groups[0].keys = ["a", "b", "ghost"];
        fs.writeFileSync(manifestPath, JSON.stringify(written, null, 4) + "\n", "utf8");
        let lostRejected = false;
        try {
            syncShardManifest("settings", dir);
        } catch {
            lostRejected = true;
        }
        expect("清单登记但分片缺失的键必须报错（真丢键不静默抹登记）", lostRejected);
    } finally {
        fs.rmSync(tmp, { recursive: true, force: true });
    }

    return bad;
}

function parseArgs(argv) {
    const options = {
        write: false,
        evidence: null,
        source: null,
        shard: null,
        check: false,
        i18nDir: null,
        selftest: false,
        writeManifest: false,
        drop: null,
        split: null,
        normalizeShard: null,
    };
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (arg === "--write") options.write = true;
        else if (arg === "--write-manifest") options.writeManifest = true;
        else if (arg === "--split") options.split = argv[++i];
        else if (arg === "--normalize-shard") options.normalizeShard = argv[++i];
        else if (arg === "--drop") options.drop = argv[++i];
        else if (arg === "--check") options.check = true;
        else if (arg === "--selftest") options.selftest = true;
        else if (arg === "--shard") options.shard = argv[++i];
        else if (arg === "--i18n-dir") options.i18nDir = path.resolve(argv[++i]);
        else if (arg === "--evidence") options.evidence = path.resolve(argv[++i]);
        else if (arg === "--source") options.source = path.resolve(argv[++i]);
        else if (arg === "--help" || arg === "-h") options.help = true;
        else throw new Error(`未知参数：${arg}`);
    }
    return options;
}

async function loadAfterKeys() {
    const mod = await import(pathToFileURL(path.join(I18N_DIR, "flatten-keys.ts")).href);
    return mod.flattenI18nKeys(I18N_DIR);
}

async function main() {
    const options = parseArgs(process.argv.slice(2));
    if (options.selftest) {
        const bad = selftest();
        for (const item of bad) console.error("[split-i18n] 夹具不符：" + item);
        console.log(
            bad.length === 0
                ? `[split-i18n] selftest OK（根键 ${LOCALES.join(" / ")}）`
                : `[split-i18n] selftest FAIL ${bad.length}`,
        );
        if (bad.length > 0) process.exitCode = 1;
        return;
    }
    if (options.help) {
        console.log(
            "用法：node scripts/split-i18n-messages.mjs [--write] [--evidence <dir>]\n" +
                "      node scripts/split-i18n-messages.mjs --shard <domain> [--write|--check]\n" +
                "      node scripts/split-i18n-messages.mjs --shard <domain> --split <target:source:path> [--write]\n" +
                "      node scripts/split-i18n-messages.mjs --shard <domain> --normalize-shard <file> [--write]\n" +
                "      node scripts/split-i18n-messages.mjs --selftest",
        );
        return;
    }
    if (options.shard) {
        runShardMode(options);
        return;
    }

    const sourcePath = options.source ?? INDEX_PATH;
    const source = fs.readFileSync(sourcePath, "utf8");
    const extracted = extractDomains(source);

    if (!extracted) {
        const after = await loadAfterKeys();
        console.log(
            `[split-i18n] 已拆分：index.ts 无域字面量，扁平键 ${after.length} 条（跳过写入）`,
        );
        return;
    }

    const { domains, locales } = extracted;
    const rows = domains.map((domain) => ({
        domain,
        ...countPerDomain(locales[ZH].get(domain), locales[EN].get(domain)),
    }));
    for (const row of rows) {
        if (row.zh !== row.en) {
            throw new Error(`域 ${row.domain} 的 zh/en 叶子数不一致：${row.zh} vs ${row.en}`);
        }
    }
    const total = rows.reduce((sum, row) => sum + row.zh, 0);
    console.log(`[split-i18n] 域 ${domains.length} 个，zh 叶子 ${total} 条（每域 en 同数）`);
    for (const row of rows) {
        console.log(`  ${row.domain}: ${row.zh}`);
    }

    if (!options.write) {
        console.log("[split-i18n] 未传 --write，只打印计划。");
        return;
    }

    const before = flattenFromIndexSource(source);
    const beforeText = `${before.join("\n")}\n`;

    fs.mkdirSync(MESSAGES_DIR, { recursive: true });
    for (const domain of domains) {
        const content = renderDomainFile(locales[ZH].get(domain), locales[EN].get(domain));
        fs.writeFileSync(path.join(MESSAGES_DIR, `${domain}.ts`), content, "utf8");
    }
    fs.writeFileSync(INDEX_PATH, renderIndex(source, domains), "utf8");

    const after = await loadAfterKeys();
    const afterText = `${after.join("\n")}\n`;
    if (beforeText !== afterText) {
        throw new Error("拆分前后 flattenI18nKeys 输出不一致，停止（请检查生成器）");
    }
    console.log(
        `[split-i18n] 已写 ${domains.length} 个域文件；键清单逐字节一致（${after.length} 条）`,
    );

    if (options.evidence) {
        fs.mkdirSync(options.evidence, { recursive: true });
        fs.writeFileSync(path.join(options.evidence, "keys-before.txt"), beforeText, "utf8");
        fs.writeFileSync(path.join(options.evidence, "keys-after.txt"), afterText, "utf8");
        fs.writeFileSync(
            path.join(options.evidence, "keys-diff.txt"),
            beforeText === afterText ? "" : "DIFF\n",
            "utf8",
        );
        console.log(`[split-i18n] 证据：${options.evidence}`);
    }
}

// 只在作为 CLI 直接执行时跑 main —— 被 `import` 时不产生副作用，
// 否则导出的 `flattenFromIndexSource` 等纯函数无法在测试/反证脚本里复用。
if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
    await main();
}
