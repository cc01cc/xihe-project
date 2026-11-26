import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { after, describe, it } from "node:test";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GATE = path.join(HERE, "check-devkit-adoption.mjs");
const tmpDirs = [];

function fixture() {
    const base = fs.mkdtempSync(path.join(os.tmpdir(), "xh-devkit-adoption-"));
    tmpDirs.push(base);
    const root = path.join(base, "A03-xihe");
    fs.mkdirSync(path.join(root, "scripts"), { recursive: true });
    fs.mkdirSync(path.join(root, "packages", "ui", "scripts"), { recursive: true });
    const legacy = path.join(root, "scripts", "devkit-adoption-legacy.txt");
    fs.writeFileSync(legacy, "# fixture\n# frozen=0\n", "utf8");
    return { base, root, legacy };
}

function run(root, extra = []) {
    const result = spawnSync(process.execPath, [GATE, "--root", root, ...extra], {
        encoding: "utf8",
        windowsHide: true,
    });
    return { code: result.status, out: (result.stdout ?? "") + (result.stderr ?? ""), stdout: result.stdout ?? "" };
}

function writeProbe(root, name, { lines = 150, argv = true, devkit = false } = {}) {
    const body = [];
    if (devkit) body.push("import { parse } from '../packages/devkit-core/src/kernel/index.mjs';");
    if (argv) body.push("const args = process.argv.slice(2);");
    while (body.length < lines) body.push(`// filler line ${body.length}`);
    const file = path.join(root, "scripts", name);
    fs.writeFileSync(file, `${body.join("\n")}\n`, "utf8");
    return file;
}

after(() => {
    for (const dir of tmpDirs) fs.rmSync(dir, { recursive: true, force: true });
});

describe("check-devkit-adoption", () => {
    it("空扫描集 ⇒ exit 2（空集不当绿）", () => {
        const { root } = fixture();
        const { code, out } = run(root);
        assert.equal(code, 2, out);
        assert.match(out, /E_EMPTY_SCAN/);
    });

    it("150 行 + process.argv + 不 import devkit ⇒ exit 1 并点名该路径", () => {
        const { root } = fixture();
        writeProbe(root, "sloppy.mjs");
        const { code, out } = run(root);
        assert.equal(code, 1, out);
        assert.match(out, /A03-xihe\/scripts\/sloppy\.mjs/);
        assert.match(out, /scanned=1/);
    });

    it("同样形状但 import devkit ⇒ exit 0", () => {
        const { root } = fixture();
        writeProbe(root, "clean.mjs", { devkit: true });
        const { code, out } = run(root);
        assert.equal(code, 0, out);
        assert.match(out, /new=0/);
    });

    it("不到 120 行或不用 process.argv ⇒ 不算违规（只判三条同时成立）", () => {
        const { root } = fixture();
        writeProbe(root, "short.mjs", { lines: 20 });
        writeProbe(root, "no-argv.mjs", { argv: false });
        const { code, out } = run(root);
        assert.equal(code, 0, out);
        assert.match(out, /flagged=0/);
    });

    it("冻结存量后 ⇒ exit 0，新增 0；修好存量 ⇒ stale 提示删除该行", () => {
        const { root, legacy } = fixture();
        const file = writeProbe(root, "legacy.mjs");
        const frozen = run(root, ["--freeze", "--reason", "fixture 初次冻结"]);
        assert.equal(frozen.code, 0, frozen.out);
        assert.match(fs.readFileSync(legacy, "utf8"), /# frozen=1/);
        assert.equal(run(root).code, 0);

        fs.writeFileSync(file, "// fixed\n", "utf8");
        const { code, out } = run(root);
        assert.equal(code, 0, out);
        assert.match(out, /stale=1/);
        assert.match(out, /STALE A03-xihe\/scripts\/legacy\.mjs/);
    });

    it("legacy 条目数超过 frozen 上限 ⇒ exit 1（清单只许收缩）", () => {
        const { root, legacy } = fixture();
        fs.writeFileSync(
            legacy,
            [
                "# fixture",
                "# frozen=0",
                `${"a".repeat(64)}  A03-xihe/scripts/ghost.mjs`,
            ].join("\n") + "\n",
            "utf8",
        );
        writeProbe(root, "other.mjs", { devkit: true });
        const { code, out } = run(root);
        assert.equal(code, 1, out);
        assert.match(out, /E_LEGACY_GROWTH/);
    });

    it("冻结清单不存在 ⇒ exit 2（fail-closed，不冒充绿）", () => {
        const { root, legacy } = fixture();
        writeProbe(root, "clean.mjs", { devkit: true });
        const { code, out } = run(root, ["--legacy", path.join(root, "scripts", "missing-legacy.txt")]);
        assert.equal(code, 2, out);
        assert.match(out, /E_LEGACY/);
        void legacy;
    });

    it("--json 自报可解析，scanned>0 且报告面完整", () => {
        const { root } = fixture();
        writeProbe(root, "sloppy.mjs");
        const { code, out, stdout } = run(root, ["--json"]);
        assert.equal(code, 1, out);
        const json = JSON.parse(stdout);
        assert.equal(json.scanned, 1);
        assert.equal(json.new, 1);
        assert.equal(json.schema, "xh-devkit-adoption/v1");
    });

    it("扫描根缺失只 WARN 并计入 missingRoots（独立 clone 不静默减少面）", () => {
        const { root } = fixture();
        writeProbe(root, "sloppy.mjs");
        const { out } = run(root);
        assert.match(out, /WARN 扫描根不存在/);
        assert.match(out, /missingRoots=1/);
    });
});
