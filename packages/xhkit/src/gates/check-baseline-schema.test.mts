import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFileSync, spawnSync } from "node:child_process";
import { after, describe, it } from "node:test";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GATE = path.join(HERE, "check-baseline-schema.mts");
const tmpDirs = [];

function fixture() {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), "xh-baseline-schema-"));
    tmpDirs.push(root);
    const legacy = path.join(root, "packages/xhkit/src/gates/baseline-schema-legacy.txt");
    fs.mkdirSync(path.dirname(legacy), { recursive: true });
    fs.writeFileSync(legacy, "# fixture\n# frozen=0\n", "utf8");
    return { root, legacy };
}

/** 真 git 仓库夹具：`.gitignore` 忽略 `**\/target*\/`，用于验证原生 check-ignore 口径。 */
function gitFixture() {
    const { root, legacy } = fixture();
    fs.writeFileSync(path.join(root, ".gitignore"), "**/target*/\n", "utf8");
    execFileSync("git", ["init", "-q"], { cwd: root, windowsHide: true });
    return { root, legacy };
}

function run(root, extra = []) {
    const result = spawnSync(process.execPath, [GATE, "--root", root, ...extra], {
        encoding: "utf8",
        windowsHide: true,
    });
    return { code: result.status, out: (result.stdout ?? "") + (result.stderr ?? "") };
}

function writeBaseline(root, name, content) {
    const file = path.join(root, name);
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, typeof content === "string" ? content : `${JSON.stringify(content, null, 2)}\n`, "utf8");
    return file;
}

const compliant = {
    schema: "xh-baseline/v1",
    generatedAt: "2026-11-26T00:00:00Z",
    entries: [],
};

after(() => {
    for (const dir of tmpDirs) fs.rmSync(dir, { recursive: true, force: true });
});

describe("check-baseline-schema", () => {
    it("空扫描集 ⇒ exit 2（空集不当绿）", () => {
        const { root } = fixture();
        const { code, out } = run(root);
        assert.equal(code, 2, out);
        assert.match(out, /E_EMPTY_SCAN/);
    });

    it("缺 schema ⇒ exit 1 并点名", () => {
        const { root } = fixture();
        writeBaseline(root, "config/old-baseline.json", { generatedAt: "2026-11-01", entries: [] });
        const { code, out } = run(root);
        assert.equal(code, 1, out);
        assert.match(out, /config\/old-baseline\.json/);
        assert.match(out, /schema 不是/);
    });

    it("schema 合规但缺 generatedAt / entries ⇒ 仍不合规", () => {
        const { root } = fixture();
        writeBaseline(root, "a-baseline.json", { schema: "xh-baseline/v1", entries: [] });
        writeBaseline(root, "b-baseline.json", { schema: "xh-baseline/v1", generatedAt: "2026-11-26" });
        const { code, out } = run(root);
        assert.equal(code, 1, out);
        assert.match(out, /generatedAt 缺失/);
        assert.match(out, /entries 缺失/);
    });

    it("完整 schema ⇒ exit 0", () => {
        const { root } = fixture();
        writeBaseline(root, "scripts/ok-baseline.json", compliant);
        const { code, out } = run(root);
        assert.equal(code, 0, out);
        assert.match(out, /total=1 compliant=1 legacy=0 new=0/);
    });

    it("冻结存量后 ⇒ exit 0；修好存量 ⇒ stale 提示删除该行", () => {
        const { root, legacy } = fixture();
        const file = writeBaseline(root, "scripts/old-baseline.json", { generatedAt: "2026-11-01", entries: [] });
        const frozen = run(root, ["--freeze", "--reason", "fixture 初次冻结"]);
        assert.equal(frozen.code, 0, frozen.out);
        assert.match(fs.readFileSync(legacy, "utf8"), /# frozen=1/);
        assert.equal(run(root).code, 0);

        writeBaseline(root, "scripts/old-baseline.json", compliant);
        const { code, out } = run(root);
        assert.equal(code, 0, out);
        assert.match(out, /stale=1/);
        void file;
    });

    it("合法 JSON 但不是对象（数组）⇒ 判不合规", () => {
        const { root } = fixture();
        writeBaseline(root, "scripts/array-baseline.json", "[]\n");
        const { code, out } = run(root);
        assert.equal(code, 1, out);
        assert.match(out, /顶层不是 JSON 对象/);
    });

    it("JSON 解析失败 ⇒ 判不合规并点名原因", () => {
        const { root } = fixture();
        writeBaseline(root, "scripts/broken-baseline.json", "{ not json\n");
        const { code, out } = run(root);
        assert.equal(code, 1, out);
        assert.match(out, /JSON 解析失败/);
    });

    it("legacy 条目数超过 frozen 上限 ⇒ exit 1（清单只许收缩）", () => {
        const { root, legacy } = fixture();
        fs.writeFileSync(legacy, ["# fixture", "# frozen=0", `${"b".repeat(64)}  ghost-baseline.json`].join("\n") + "\n", "utf8");
        writeBaseline(root, "scripts/ok-baseline.json", compliant);
        const { code, out } = run(root);
        assert.equal(code, 1, out);
        assert.match(out, /E_LEGACY_GROWTH/);
    });

    it("target/ 与 .local/ 派生目录剪枝（构建产物不进判据面）", () => {
        const { root } = fixture();
        writeBaseline(root, "packages/cp/target/baseline.json", { generatedAt: "2026-11-01" });
        writeBaseline(root, ".local/scratch-baseline.json", { generatedAt: "2026-11-01" });
        writeBaseline(root, "scripts/ok-baseline.json", compliant);
        const { code, out } = run(root);
        assert.equal(code, 0, out);
        assert.match(out, /total=1/);
    });

    it("gitignored 构建产物 ⇒ 跳过并打印跳过计数与样例（原生 check-ignore）", () => {
        const { root } = gitFixture();
        // 未跟踪且被 **/target*/ 忽略 ⇒ 视为构建产物，跳过
        const ignored = "packages/cp/target-lint/cp-architecture/baseline.json";
        writeBaseline(root, ignored, { generatedAt: "2026-11-01", entries: [] });
        // 在库内的合规 baseline ⇒ 仍被扫描
        writeBaseline(root, "scripts/ok-baseline.json", compliant);
        const { code, out } = run(root);
        assert.equal(code, 0, out);
        assert.match(out, /跳过 1 个被 gitignore 的候选/);
        assert.match(out, /packages\/cp\/target-lint\/cp-architecture\/baseline\.json/);
        assert.match(out, /skipped=1/);
        assert.match(out, /total=1 compliant=1/);
    });

    it("已跟踪的畸形 baseline ⇒ 仍被检查并点名（tracked 不被 ignore 豁免）", () => {
        const { root } = gitFixture();
        // 被忽略目录下的构建产物：跳过
        writeBaseline(root, "packages/cp/target-lint/cp-architecture/baseline.json", { generatedAt: "2026-11-01" });
        writeBaseline(root, "scripts/ok-baseline.json", compliant);
        // 一个已跟踪、畸形、且路径同样命中 **/target*/ 的 baseline：check-ignore 不把它判为 ignored ⇒ 仍须红并点名
        const trackedBad = "packages/cp/target-lint/tracked-bad-baseline.json";
        writeBaseline(root, trackedBad, { generatedAt: "2026-11-01", entries: [] });
        execFileSync("git", ["add", "-f", trackedBad], { cwd: root, windowsHide: true });
        const { code, out } = run(root);
        assert.equal(code, 1, out);
        assert.match(out, /packages\/cp\/target-lint\/tracked-bad-baseline\.json/);
        assert.match(out, /新增 1 个不合规 baseline/);
    });
});
