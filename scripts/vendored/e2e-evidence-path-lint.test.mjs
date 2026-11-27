// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/e2e-evidence-path-lint.test.mjs
// sha256: 9c39d47344adf65b290eb638c552bae2f9d67fb15106c3694aec017c2c1cbb35  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
// e2e-evidence-path 门的验收：四种码逐个命中 + 两类「不许报红」的对照 + 基线只减不增。
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import {
    CODE,
    EXIT,
    lint,
    baselineKey,
    parseBaseline,
    scanText,
} from "./e2e-evidence-path-lint.mjs";

const HERE = dirname(fileURLToPath(import.meta.url));
const ONE_ROOT = resolve(HERE, "../../..");
const CLI = join(HERE, "e2e-evidence-path-lint.mjs");
const TMP_ROOT = join(ONE_ROOT, ".tmp");

const FIXTURE = [
    'await page.screenshot({ path: "H:/zeotmp/a.png" });',
    'await page.screenshot({ path: "internal/A03-xihe/evidence/a.png" });',
    'await page.screenshot({ path: "test-results/a.png" });',
    'await page.screenshot({ path: "../../../.tmp/x/a.png" });',
    "",
].join("\n");

const ALLOWED = [
    'await page.screenshot({ path: testInfo.outputPath("a.png") });',
    'await page.screenshot({ path: path.join(EVIDENCE_DIR, "a.png") });',
    'await page.screenshot({ path: `${EVIDENCE_DIR}/a.png` });',
    "await page.screenshot({ path: `test-results/plan-${width}.png` });",
    'await page.request.post("/v1/chat", { path: "/workspace/x" });',
    'const data = { hostPath: "H:/mock/alpha" };',
    'await page.fill("input", "H:/src/demo");',
    "",
].join("\n");

function git(repo, args) {
    return spawnSync("git", ["-C", repo, ...args], { encoding: "utf8" });
}

function makeRepo() {
    mkdirSync(TMP_ROOT, { recursive: true });
    const dir = mkdtempSync(join(TMP_ROOT, "e2e-evidence-path-"));
    const init = git(dir, ["init", "-q"]);
    assert.equal(init.status, 0, String(init.stderr));
    writeFileSync(join(dir, ".gitignore"), "test-results/\n", "utf8");
    mkdirSync(join(dir, "packages/ui/e2e/mock"), { recursive: true });
    writeFileSync(join(dir, "packages/ui/e2e/mock/fixture.spec.ts"), FIXTURE, "utf8");
    writeFileSync(join(dir, "packages/ui/e2e/mock/allowed.spec.ts"), ALLOWED, "utf8");
    mkdirSync(join(dir, "packages/ui/internal"), { recursive: true });
    writeFileSync(join(dir, "packages/ui/internal/stray.png"), "png", "utf8");
    return dir;
}

function withRepo(fn) {
    const dir = makeRepo();
    try {
        return fn(dir);
    } finally {
        rmSync(dir, { recursive: true, force: true });
    }
}

test("四种码逐个命中（机器绝对 / cwd 依赖 / 不持久 / stray）", () => {
    withRepo((repo) => {
        const r = lint({ repo, baselinePath: join(repo, "no-baseline.txt") });
        const codes = r.findings.map((f) => f.code);
        assert.ok(codes.includes(CODE.MACHINE_ABSOLUTE), "应命中机器绝对路径");
        assert.ok(codes.includes(CODE.CWD_DEPENDENT), "应命中 cwd 依赖");
        assert.ok(codes.includes(CODE.NOT_PERSISTED), "应命中不持久");
        assert.ok(codes.includes(CODE.STRAY), "应命中 stray 目录");
        assert.equal(codes.filter((c) => c === CODE.MACHINE_ABSOLUTE).length, 1);
        assert.equal(codes.filter((c) => c === CODE.CWD_DEPENDENT).length, 1);
        assert.equal(codes.filter((c) => c === CODE.NOT_PERSISTED).length, 2);
        assert.equal(r.fresh.length, 5, JSON.stringify(r.fresh, null, 2));
    });
});

test("反证：被测数据 / 路由 / outputPath / evidence 常量 / 模板插值 全部 0 命中", () => {
    withRepo((repo) => {
        const r = lint({ repo, baselinePath: join(repo, "no-baseline.txt") });
        const allowed = r.findings.filter((f) => f.file.endsWith("allowed.spec.ts"));
        assert.deepEqual(allowed, [], JSON.stringify(allowed, null, 2));
    });
});

test("反证：字符串与注释里的示例不算调用点", () => {
    const src = [
        '// page.screenshot({ path: "H:/x.png" });',
        'const s = "writeFileSync(\'out.json\', x);";',
        'const t = `page.screenshot({ path: "H:/y.png" })`;',
    ].join("\n");
    assert.deepEqual(scanText(src), []);
});

test("模板串里的盘符仍然报机器绝对路径（three-width-overflow 形态）", () => {
    const hits = scanText('await page.screenshot({ path: `H:/zeotmp/t56/bl341-${size.width}.png` });');
    assert.equal(hits.length, 1);
    assert.equal(hits[0].kind, "template");
});

test("行号指向 path 字面量所在行（task36 是 83 而不是调用点 82）", () => {
    const hits = scanText([
        "await page.screenshot({",
        '    path: "internal/A03-xihe/evidence/a.png",',
        "});",
    ].join("\n"));
    assert.equal(hits.length, 1);
    assert.equal(hits[0].line, 2);
});

test("基线：命中被基线吸收 ⇒ 0 新增；少一条基线条目 ⇒ stale", () => {
    withRepo((repo) => {
        const baselinePath = join(repo, "baseline.txt");
        const full = lint({ repo, baselinePath });
        const write = [full.findings.filter((f) => f.code !== CODE.STRAY).map((f) => baselineKey(f)).join("\n")].join("\n");
        writeFileSync(baselinePath, write + "\n", "utf8");
        const balanced = lint({ repo, baselinePath });
        assert.equal(balanced.fresh.filter((f) => f.code !== CODE.STRAY).length, 0);
        assert.equal(balanced.baselined.length, 4);
        assert.equal(balanced.fresh.filter((f) => f.code === CODE.STRAY).length, 1, "stray 不允许进基线");

        const keys = parseBaseline(readFileSync(baselinePath, "utf8"));
        writeFileSync(baselinePath, [...keys].slice(1).join("\n") + "\n", "utf8");
        const shrunk = lint({ repo, baselinePath });
        assert.equal(shrunk.stale.length, 0);
        assert.equal(shrunk.fresh.filter((f) => f.code !== CODE.STRAY).length, 1, "少一条基线条目 ⇒ 该条重新算新增");

        writeFileSync(baselinePath, [...keys].join("\n") + "\n" + "packages/ui/e2e/mock/ghost.spec.ts:99 " + CODE.NOT_PERSISTED + " ghost\n", "utf8");
        const staleRun = lint({ repo, baselinePath });
        assert.equal(staleRun.stale.length, 1, "基线里已不存在的条目应报 stale");
        assert.equal(staleRun.fresh.filter((f) => f.code !== CODE.STRAY).length, 0);
    });
});

test("CLI：新命中 exit 1 / --update-baseline 后（去掉 stray）exit 0 / JSON 可机读", () => {
    withRepo((repo) => {
        const baselinePath = join(repo, "baseline.txt");
        const before = spawnSync(process.execPath, [CLI, "--repo", repo, "--baseline", baselinePath, "--json"], { encoding: "utf8" });
        assert.equal(before.status, EXIT.VIOLATION, before.stdout + before.stderr);
        const parsed = JSON.parse(before.stdout);
        assert.equal(parsed.ok, false);
        assert.ok(parsed.new.some((f) => f.code === CODE.STRAY));

        const update = spawnSync(process.execPath, [CLI, "--repo", repo, "--baseline", baselinePath, "--update-baseline"], { encoding: "utf8" });
        assert.equal(update.status, EXIT.VIOLATION, "stray 仍在 ⇒ 即使写了基线也必须红");
        assert.doesNotMatch(readFileSync(baselinePath, "utf8"), new RegExp(CODE.STRAY));

        rmSync(join(repo, "packages/ui/internal"), { recursive: true, force: true });
        const after = spawnSync(process.execPath, [CLI, "--repo", repo, "--baseline", baselinePath], { encoding: "utf8" });
        assert.equal(after.status, EXIT.CLEAN, after.stdout + after.stderr);

        const ghost = spawnSync(process.execPath, [CLI, "--repo", join(repo, "nope")], { encoding: "utf8" });
        assert.equal(ghost.status, EXIT.USAGE);
    });
});

test("真树读数必须等于基线台账减去已修掉的条目（无新增、无静默漂移）", () => {
    /* task-1063：原来这里把 4/19/0 写死。[实测] 树里有一处 NOT_PERSISTED 已被修掉
     * （`packages/ui/e2e/real/usage-line.spec.ts:116`，基线文件里还留着它 ⇒ 门自己报 stale），
     * 于是「19」在修好那天就过期成假红（本条就是那种红）。写死数字只回答「今天有多少」，
     * 不回答「为什么变」⇒ 改成**从基线台账本身派生**（task-1045 口径）：
     *   期望 = 基线各码条数 − 本轮 stale 条数，并**另外**要求「基线外新增 = 0」。
     * 覆盖面如实说明（不夸大）：
     *   ✅ 有人新写一处落点 ⇒ `freshNonStray` 非空 ⇒ 红（这是原常量也有、且更强的那条：
     *      常量版只在数字变化时红，等量替换会漏；集合判据直接点名）；
     *   ✅ 有人修掉一处 ⇒ 等式两边同步下降 ⇒ 绿，不再因「基线没跟着收缩」而假红（本卡要修的正是这个）；
     *   ❌ 「修掉一处但没收缩基线」本断言**不判红**：门自己（`check:e2e-evidence-path`）
     *      对 stale 只打印提示、exit 0，基线收缩靠 `--update-baseline`，属那条门的职责，
     *      不在本测试里另立一套判据（避免两处口径打架）。 */
    const repo = resolve(ONE_ROOT, "A03-xihe");
    if (!existsSync(join(repo, "packages/ui/e2e"))) return;
    const baselinePath = join(HERE, "e2e-evidence-path-baseline.txt");
    assert.ok(existsSync(baselinePath), `基线台账必须存在，实得缺失：${baselinePath}`);
    const declared = {};
    for (const key of parseBaseline(readFileSync(baselinePath, "utf8"))) {
        const code = key.split(" ")[1];
        declared[code] = (declared[code] || 0) + 1;
    }
    const r = lint({ repo, baselinePath });
    const staleByCode = {};
    for (const key of r.stale) {
        const code = key.split(" ")[1];
        staleByCode[code] = (staleByCode[code] || 0) + 1;
    }
    const counts = {};
    for (const f of r.findings) counts[f.code] = (counts[f.code] || 0) + 1;
    for (const code of [CODE.MACHINE_ABSOLUTE, CODE.NOT_PERSISTED, CODE.CWD_DEPENDENT]) {
        const expected = (declared[code] || 0) - (staleByCode[code] || 0);
        assert.equal(counts[code] ?? 0, expected,
            `${code}：树内 ${counts[code] ?? 0} 处 / 基线登记 ${declared[code] || 0} 处 − 已修掉 ${staleByCode[code] || 0} 处`);
    }
    /* 派生值不得等于「什么都没扫到」：空基线或空扫描都说明判据失效。 */
    assert.ok(Object.values(declared).reduce((a, b) => a + b, 0) > 0, "基线台账必须非空");
    assert.ok(r.findings.length > 0, "真树必须扫到落点（0 命中要区分『修干净了』与『没扫到』）");
    const freshNonStray = r.fresh.filter((f) => f.code !== CODE.STRAY);
    assert.deepEqual(freshNonStray, [], `基线外新增落点必须为 0，实得 ${freshNonStray.length} 处`);
    /* stale 必须可见：它是「已修掉但基线没收缩」的点名，不允许被上面的等式吞掉。 */
    if (r.stale.length) {
        assert.ok(r.stale.every((k) => /^.+:\d+ \S+$/.test(k)), "stale 条目必须是 file:line CODE 形态");
    }
});
