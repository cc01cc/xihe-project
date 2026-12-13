/**
 * check-gate-docs-sync 自检。
 *
 * 重点是**反证**：把门改成「扫不到就算绿」必须被这些用例抓住。
 * 夹具全部落在 `os.tmpdir()`，禁止读写生产 `src/**` 与真实文档。
 */
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { test } from "node:test";

import {
    checkHardcodedCounts,
    collectMarkdown,
    evaluate,
    parseLintChain,
    runCli,
} from "./check-gate-docs-sync.mjs";

const RUNNER_REAL = path.join(import.meta.dirname, "lint-gates.mjs");

/** 造一个最小 ui 根：package.json + scripts/lint-gates.mjs + AGENTS.md + docs/。 */
function writeFixture({
    gates = [{ id: "file-size", command: "node scripts/check-x.mjs" }],
    agentsDoc,
    extraDocs = {},
    runnerSource,
    scriptNames,
}) {
    const uiRoot = fs.mkdtempSync(path.join(os.tmpdir(), "xh-gate-docs-"));
    const scriptsDir = path.join(uiRoot, "scripts");
    const docsDir = path.join(uiRoot, "docs");
    fs.mkdirSync(scriptsDir, { recursive: true });
    fs.mkdirSync(docsDir, { recursive: true });

    const lint = ["node scripts/lint-gates.mjs"]
        .concat(gates.map((g) => '--gate "' + g.id + "=" + g.command + '"'))
        .join(" ");
    fs.writeFileSync(
        path.join(uiRoot, "package.json"),
        JSON.stringify({ name: "fixture-ui", scripts: { lint } }, null, 2) + "\n",
        "utf8",
    );
    fs.writeFileSync(
        path.join(scriptsDir, "lint-gates.mjs"),
        runnerSource ??
            'log("════ lint-gates 汇总（共 " + rows.length + " 门，全部执行，无短路）════");',
        "utf8",
    );
    for (const name of scriptNames ?? ["check-x.mjs"]) {
        fs.writeFileSync(path.join(scriptsDir, name), "// gate\n", "utf8");
    }
    if (agentsDoc !== undefined) {
        fs.writeFileSync(path.join(uiRoot, "AGENTS.md"), agentsDoc, "utf8");
    }
    for (const [name, body] of Object.entries(extraDocs)) {
        fs.writeFileSync(path.join(docsDir, name), body, "utf8");
    }
    return { uiRoot, scriptsDir, docsDir };
}

/** 夹具统一按「只扫这个根」调用，避免碰真实仓库。 */
function evalFixture(uiRoot, extra = {}) {
    return evaluate({
        uiRoot,
        a03Root: uiRoot,
        workspaceRoot: uiRoot,
        scriptDirs: [path.join(uiRoot, "scripts")],
        ...extra,
    });
}

const GOOD_DOC = [
    "# UI 包指南",
    "",
    "`pnpm run lint` = `node scripts/lint-gates.mjs`，串起 `package.json` 里声明的全部 gate；",
    "**门数与清单以 `pnpm lint` 末尾 `共 N 门` 汇总行为准**（N 由清单推导，别在文档里抄数）。",
    '单跑某一道：`node scripts/lint-gates.mjs --gate "file-size=node scripts/check-x.mjs"`。',
    "",
].join("\n");

test("① 文档写死「5 道 gate / 5 道全绿」⇒ exit 1 并点名", () => {
    const { uiRoot } = writeFixture({
        agentsDoc:
            "`pnpm run lint` 串 **5 道 gate**；**判据：5 道全绿**。单跑用 `node scripts/check-x.mjs`。\n",
    });
    const r = evalFixture(uiRoot);
    assert.equal(r.exit, 1);
    assert.deepEqual(r.report.codes, ["E_HARDCODED_GATE_COUNT"]);
    const hit = r.report.findings[0];
    assert.ok(hit.where.endsWith("AGENTS.md:1"), hit.where);
    assert.match(hit.detail, /5 道 gate/);
    assert.match(hit.detail, /5 道全绿/);
});

test("② 改成引用来源的写法 ⇒ exit 0（同一夹具只差文档措辞）", () => {
    const { uiRoot } = writeFixture({ agentsDoc: GOOD_DOC });
    const r = evalFixture(uiRoot);
    assert.equal(r.exit, 0, JSON.stringify(r.report.findings));
    assert.equal(r.report.findings.length, 0);
    assert.equal(r.report.gates, 1);
});

test("③ 文档引用不存在的 gate id ⇒ 红；改名后的门必须被抓到", () => {
    const { uiRoot } = writeFixture({
        agentsDoc:
            '跑 `node scripts/lint-gates.mjs --gate "gone-gate=node scripts/check-x.mjs"` 单验这道门。\n',
    });
    const r = evalFixture(uiRoot);
    assert.equal(r.exit, 1);
    assert.ok(r.report.codes.includes("E_GATE_REF_UNRESOLVED"));
    assert.match(r.report.findings[0].detail, /gone-gate/);
});

test("④ 文档引用的门脚本被改名 ⇒ 红（引用真实性，不看清单）", () => {
    const { uiRoot } = writeFixture({
        agentsDoc: "单独跑门：`node scripts/check-renamed-away.mjs`，它替代旧的长度检查。\n",
    });
    const r = evalFixture(uiRoot);
    assert.equal(r.exit, 1);
    const f = r.report.findings.find((x) => x.code === "E_GATE_REF_UNRESOLVED");
    assert.ok(f, "改名的门脚本必须被点名");
    assert.match(f.detail, /check-renamed-away\.mjs/);
});

test("⑤ 扫描面为空 ⇒ E_NOTHING_CHECKED exit 1（不许「没扫到」算绿）", () => {
    const { uiRoot } = writeFixture({ agentsDoc: GOOD_DOC });
    const r = evalFixture(uiRoot, { scan: [] });
    assert.equal(r.exit, 1);
    assert.deepEqual(r.report.codes, ["E_NOTHING_CHECKED"]);
    assert.equal(r.report.scannedDocs, 0);
});

test("⑥ lint 链为空 ⇒ E_NOTHING_CHECKED exit 1（门清单塌了不是全绿）", () => {
    const { uiRoot } = writeFixture({ gates: [], agentsDoc: GOOD_DOC });
    const r = evalFixture(uiRoot);
    assert.equal(r.exit, 1);
    assert.deepEqual(r.report.codes, ["E_NOTHING_CHECKED"]);
    assert.equal(r.report.gates, 0);
});

test("⑦ 链里 `node <path>` 指向不存在的脚本 ⇒ 红（清单在、实现没了）", () => {
    const { uiRoot } = writeFixture({
        gates: [{ id: "file-size", command: "node scripts/check-deleted.mjs" }],
        agentsDoc: GOOD_DOC,
        scriptNames: [],
    });
    const r = evalFixture(uiRoot);
    assert.equal(r.exit, 1);
    const f = r.report.findings.find((x) => x.code === "E_CHAIN_COMMAND_MISSING");
    assert.ok(f, JSON.stringify(r.report.findings));
    assert.match(f.detail, /check-deleted\.mjs/);
});

test("⑧ runner 把 N 写死 ⇒ 红（引用来源也会拿到假 N）", () => {
    const { uiRoot } = writeFixture({
        agentsDoc: GOOD_DOC,
        runnerSource: 'log("════ lint-gates 汇总（共 17 门，全部执行，无短路）════");',
    });
    const r = evalFixture(uiRoot);
    assert.equal(r.exit, 1);
    assert.ok(r.report.codes.includes("E_RUNNER_SUMMARY_LITERAL"));
    assert.equal(r.report.runnerDerivesCount, false);
});

test("⑨ 带时刻的历史运行读数不得误伤（否则作者会去删证据）", () => {
    const lines = [
        "- [实测] `pnpm run lint` 在 HEAD 上仍 exit 1，共 3 门红：`oxlint`、`file-size`。",
        "- 本机实测（2026-11-20 22:42Z 起，develop）：**31/31 门全部执行**、墙钟 **42.9 s**。",
    ];
    const { findings } = checkHardcodedCounts({
        docs: lines.map((_, i) => path.join(os.tmpdir(), "xh-gate-docs-nonexistent-" + i + ".md")),
        rootForRel: os.tmpdir(),
    });
    // 不存在的文件被跳过 ⇒ 这里只验证「空集不报错」，真实文本走 ⑨b
    assert.equal(findings.length, 0);

    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "xh-gate-docs-hist-"));
    const md = path.join(dir, "history.md");
    fs.writeFileSync(md, lines.join("\n") + "\n", "utf8");
    const real = checkHardcodedCounts({ docs: [md], rootForRel: dir });
    assert.deepEqual(real.findings, [], "历史实测读数不得判红：" + JSON.stringify(real.findings));
    assert.equal(real.evidenceCountLines, 2, "两条运行读数都该被登记为可审阅的放行");

    // 但借同一外形下验收结论必须红
    const bad = path.join(dir, "bad.md");
    fs.writeFileSync(bad, "- `pnpm run lint` 共 18 门全绿，可作为卡面验收口径。\n", "utf8");
    const badRes = checkHardcodedCounts({ docs: [bad], rootForRel: dir });
    assert.equal(badRes.findings.length, 1);
    assert.equal(badRes.findings[0].code, "E_HARDCODED_GATE_COUNT");
});

test("⑩ --check-count 两源互校：申报数 != 链条目数 ⇒ 红", () => {
    const { uiRoot } = writeFixture({ agentsDoc: GOOD_DOC });
    assert.equal(evalFixture(uiRoot, { checkCount: "1" }).exit, 0);
    const mismatch = evalFixture(uiRoot, { checkCount: "99" });
    assert.equal(mismatch.exit, 1);
    assert.ok(mismatch.report.codes.includes("E_COUNT_SOURCE_MISMATCH"));
    assert.equal(evalFixture(uiRoot, { checkCount: "abc" }).exit, 2);
});

test("⑪ CLI 退出码与参数：未知参数 exit 2，--json 出结构化报告", () => {
    const { uiRoot } = writeFixture({ agentsDoc: GOOD_DOC });
    const out = [];
    const origLog = console.log;
    const origErr = console.error;
    console.log = (...a) => out.push(a.join(" "));
    console.error = (...a) => out.push(a.join(" "));
    try {
        assert.equal(runCli(["--bogus-flag"]), 2);
        assert.equal(
            runCli([
                "--ui-root",
                uiRoot,
                "--a03-root",
                uiRoot,
                "--workspace-root",
                uiRoot,
                "--script-dir",
                path.join(uiRoot, "scripts"),
                "--json",
            ]),
            0,
        );
    } finally {
        console.log = origLog;
        console.error = origErr;
    }
    const json = JSON.parse(out.find((l) => l.trim().startsWith("{")));
    assert.equal(json.gates, 1);
    assert.equal(json.findings.length, 0);
});

test("⑫ 门名解析口径：链上申报的文件名不算未引用（防 self-inconsistent 误报）", () => {
    const chain = parseLintChain(
        'node scripts/lint-gates.mjs --gate "a=node scripts/check-a.mjs" --gate "b=oxlint ."',
    );
    assert.equal(chain.length, 2);
    assert.deepEqual(chain[1], { id: "b", command: "oxlint ." });

    const { uiRoot } = writeFixture({
        gates: [
            { id: "a", command: "node scripts/check-a.mjs" },
            { id: "b", command: "oxlint ." },
        ],
        agentsDoc: "门 `check-a.mjs` 由 `pnpm run lint` 串跑；`oxlint` 只要求 `0 error`。\n",
        scriptNames: ["check-a.mjs"],
    });
    const r = evalFixture(uiRoot);
    assert.equal(r.exit, 0, JSON.stringify(r.report.findings));
});

test('⑫a 文档里的泛型占位 `--gate "id=命令"` 不算引用 ⇒ 不判红', () => {
    const { uiRoot } = writeFixture({
        gates: [{ id: "a", command: "node scripts/check-x.mjs" }],
        agentsDoc:
            '门清单以 `package.json` 的 `--gate "id=命令"` 为准；实例如 `--gate "a=node scripts/check-x.mjs"`。\n',
    });
    const r = evalFixture(uiRoot);
    assert.equal(r.exit, 0, JSON.stringify(r.report.findings));
    assert.equal(r.report.gateRefs, 2, "占位 id 不应进入被检引用数（2 = 实链 id + 文件名）");
});

test("⑫b 链上申报的脚本被删除 ⇒ (c1) 必须红（与 ⑫ 同一夹具只差文件存在性）", () => {
    const { uiRoot } = writeFixture({
        gates: [{ id: "a", command: "node scripts/check-a.mjs" }],
        agentsDoc: GOOD_DOC,
        scriptNames: [],
    });
    const r = evalFixture(uiRoot);
    assert.equal(r.exit, 1);
    assert.ok(r.report.codes.includes("E_CHAIN_COMMAND_MISSING"));
});

test("⑬ collectMarkdown 递归但不吃依赖目录", () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "xh-gate-docs-walk-"));
    fs.mkdirSync(path.join(dir, "sub", "node_modules", "pkg"), { recursive: true });
    fs.writeFileSync(path.join(dir, "top.md"), "# t\n", "utf8");
    fs.writeFileSync(path.join(dir, "sub", "deep.md"), "# d\n", "utf8");
    fs.writeFileSync(path.join(dir, "sub", "keep.txt"), "x", "utf8");
    fs.writeFileSync(path.join(dir, "sub", "node_modules", "pkg", "skip.md"), "# s\n", "utf8");
    const found = collectMarkdown(dir)
        .map((p) => path.relative(dir, p).replace(/\\/g, "/"))
        .sort();
    assert.deepEqual(found, ["sub/deep.md", "top.md"]);
});

test("⑭ 生产真实盘：AGENTS.md 不得写死门数，且门必须真的扫到东西", () => {
    const pkgPath = path.join(import.meta.dirname, "..", "package.json");
    const declared = parseLintChain(
        JSON.parse(fs.readFileSync(pkgPath, "utf8")).scripts.lint,
    ).length;
    const r = evaluate({ checkCount: String(declared) });
    assert.equal(r.exit, 0, "真实盘仍有漂移/未解析引用：" + JSON.stringify(r.report.findings));
    assert.ok(r.report.scannedDocs >= 40, "扫描面异常收缩：" + r.report.scannedDocs);
    // 2026-12 文档层收缩后，门名引用从 ~100 条降到个位数（`AGENTS.md` 明确不再抄门清单，
    // 只写「以末尾汇总行为准」）。所以这里不再用魔法阈值，真保护在检查器里：
    // 扫了文档却一条门引用都抽不到 ⇒ E_NOTHING_CHECKED（见 ⑮）。
    assert.ok(r.report.gateRefs >= 1, "门名引用面为空：" + r.report.gateRefs);
    assert.equal(r.report.runnerDerivesCount, true);
    assert.ok(fs.existsSync(RUNNER_REAL));
});

test("⑮ 文档非空但一条门引用都抽不到 ⇒ E_NOTHING_CHECKED exit 1（抽取面失效不算绿）", () => {
    const { uiRoot } = writeFixture({
        agentsDoc: "# UI 包指南\n\n这里只讲目录，不提任何门。\n",
    });
    const r = evalFixture(uiRoot);
    assert.equal(r.exit, 1);
    assert.deepEqual(r.report.codes, ["E_NOTHING_CHECKED"]);
    assert.match(r.report.message, /一条门引用都没抽到/);
});
