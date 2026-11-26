import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { after, describe, it } from "node:test";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GATE = path.join(HERE, "check-baseline-schema.mjs");
const tmpDirs = [];

function fixture() {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), "xh-baseline-schema-"));
    tmpDirs.push(root);
    fs.mkdirSync(path.join(root, "scripts"), { recursive: true });
    const legacy = path.join(root, "scripts", "baseline-schema-legacy.txt");
    fs.writeFileSync(legacy, "# fixture\n# frozen=0\n", "utf8");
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
});
