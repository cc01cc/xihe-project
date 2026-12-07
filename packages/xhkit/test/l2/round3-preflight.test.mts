import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const HERE = fileURLToPath(new URL(".", import.meta.url));
const PREFLIGHT = resolve(HERE, "../../src/l2/round3-preflight.mts");
const A03 = resolve(HERE, "../../../..");

function runPreflight(args) {
    const result = spawnSync(process.execPath, [PREFLIGHT, ...args], {
        cwd: A03,
        encoding: "utf8",
        windowsHide: true,
    });
    return result;
}

function cleanTreeCheck(result) {
    return result.json.checks.find((check) => check.id === "clean-tree");
}

/**
 * dirty 夹具必须自带 .git：preflight 的 clean-tree 判据读的是传入 --root 的实时
 * `git status`。测试不能假设主树上恰好有别的 lane WIP —— clean checkout 上那会把
 * 判据本身测成「不可判定」而不是「能拦 dirty」。
 */
function makeDirtyRepo() {
    const dir = mkdtempSync(join(tmpdir(), "round3-preflight-dirty-"));
    mkdirSync(join(dir, "packages"), { recursive: true });
    writeFileSync(join(dir, "mise.toml"), "[tasks]\n", "utf8");
    writeFileSync(join(dir, "README.md"), "fixture\n", "utf8");
    const git = (args) =>
        spawnSync("git", ["-C", dir, ...args], { encoding: "utf8", windowsHide: true });
    assert.equal(git(["init", "-q"]).status, 0);
    assert.equal(git(["add", "README.md", "mise.toml"]).status, 0);
    const commit = git([
        "-c",
        "user.name=preflight-test",
        "-c",
        "user.email=preflight-test@example.invalid",
        "commit",
        "-q",
        "-m",
        "fixture",
    ]);
    assert.equal(commit.status, 0, commit.stderr);
    writeFileSync(join(dir, "lane-wip.txt"), "other lane WIP\n", "utf8");
    const head = git(["rev-parse", "HEAD"]).stdout.trim();
    return { dir, head, entries: ["?? lane-wip.txt"] };
}

test("preflight: dirty 主树默认仍阻断 clean-tree", () => {
    const fixture = makeDirtyRepo();
    try {
        const result = runPreflight(["--expect-sha", fixture.head, "--root", fixture.dir, "--json"]);
        assert.notEqual(result.status, 0, result.stderr);
        const parsed = JSON.parse(result.stdout);
        assert.equal(parsed.mode, "main-tree");
        const cleanTree = cleanTreeCheck({ json: parsed });
        assert.equal(cleanTree.ok, false);
        assert.match(cleanTree.detail, /DIRTY/);
        assert.match(cleanTree.detail, /lane-wip\.txt/);
    } finally {
        rmSync(fixture.dir, { recursive: true, force: true });
    }
});

test("preflight: baseline 必须逐行精确匹配，多一行也失败", () => {
    const fixture = makeDirtyRepo();
    const { head, entries } = fixture;
    const dir = mkdtempSync(join(tmpdir(), "round3-preflight-baseline-"));
    try {
        const exact = join(dir, "exact.json");
        writeFileSync(exact, JSON.stringify({ head, entries }), "utf8");
        const exactResult = runPreflight([
            "--expect-sha",
            head,
            "--root",
            fixture.dir,
            "--baseline-file",
            exact,
            "--json",
        ]);
        const parsed = JSON.parse(exactResult.stdout);
        assert.equal(parsed.mode, "dirty-baseline");
        assert.equal(cleanTreeCheck({ json: parsed }).ok, true);

        // 反证 1：baseline 多登记一行 → 该行在当前树「已消失」，必须失败（不容忍过期条目）。
        const extraLine = join(dir, "extra.json");
        writeFileSync(
            extraLine,
            JSON.stringify({ head, entries: [...entries, "?? extra-untracked.txt"] }),
            "utf8",
        );
        const extraResult = runPreflight([
            "--expect-sha",
            head,
            "--root",
            fixture.dir,
            "--baseline-file",
            extraLine,
            "--json",
        ]);
        const extraParsed = JSON.parse(extraResult.stdout);
        assert.equal(cleanTreeCheck({ json: extraParsed }).ok, false);
        assert.match(cleanTreeCheck({ json: extraParsed }).detail, /已消失/);

        // 反证 2：baseline 少登记一行 → 当前树出现未登记 WIP，同样必须失败。
        const missingLine = join(dir, "missing.json");
        writeFileSync(
            missingLine,
            JSON.stringify({ head, entries: entries.slice(1) }),
            "utf8",
        );
        const missingResult = runPreflight([
            "--expect-sha",
            head,
            "--root",
            fixture.dir,
            "--baseline-file",
            missingLine,
            "--json",
        ]);
        const missingParsed = JSON.parse(missingResult.stdout);
        assert.equal(cleanTreeCheck({ json: missingParsed }).ok, false);
        assert.match(cleanTreeCheck({ json: missingParsed }).detail, /未登记 WIP/);
    } finally {
        rmSync(dir, { recursive: true, force: true });
        rmSync(fixture.dir, { recursive: true, force: true });
    }
});

test("preflight: --snapshot-root 与 --baseline-file 互斥", () => {
    const result = runPreflight([
        "--expect-sha",
        "HEAD",
        "--root",
        A03,
        "--snapshot-root",
        A03,
        "--baseline-file",
        "baseline.json",
        "--json",
    ]);
    assert.equal(result.status, 2);
    assert.match(result.stderr, /mutually exclusive/);
});

test("preflight: --snapshot-root 用快照自身的 clean-tree，而不是主树 WIP", () => {
    const dir = mkdtempSync(join(tmpdir(), "round3-snapshot-"));
    try {
        const init = spawnSync(
            "git",
            [
                "-c",
                "user.name=preflight-test",
                "-c",
                "user.email=preflight-test@example.invalid",
                "init",
                dir,
            ],
            { encoding: "utf8", windowsHide: true },
        );
        assert.equal(init.status, 0, init.stderr);
        writeFileSync(join(dir, "README.md"), "snapshot\n", "utf8");
        const add = spawnSync("git", ["-C", dir, "add", "README.md"], {
            encoding: "utf8",
            windowsHide: true,
        });
        assert.equal(add.status, 0, add.stderr);
        const commit = spawnSync(
            "git",
            [
                "-c",
                "user.name=preflight-test",
                "-c",
                "user.email=preflight-test@example.invalid",
                "-C",
                dir,
                "commit",
                "-m",
                "snapshot",
            ],
            { encoding: "utf8", windowsHide: true },
        );
        assert.equal(commit.status, 0, commit.stderr);
        const head = spawnSync("git", ["-C", dir, "rev-parse", "HEAD"], {
            encoding: "utf8",
            windowsHide: true,
        }).stdout.trim();
        const result = runPreflight([
            "--expect-sha",
            head,
            "--snapshot-root",
            dir,
            "--json",
        ]);
        const parsed = JSON.parse(result.stdout);
        assert.equal(parsed.mode, "snapshot");
        assert.equal(parsed.root, dir);
        const cleanTree = cleanTreeCheck({ json: parsed });
        assert.equal(cleanTree.ok, true);
        assert.match(cleanTree.detail, /snapshot working tree clean/);
    } finally {
        rmSync(dir, { recursive: true, force: true });
    }
});

test("preflight: 无 .git 归档快照必须显式声明 --snapshot-head", () => {
    const dir = mkdtempSync(join(tmpdir(), "round3-archive-"));
    try {
        // 归档快照仍需 A03 顶层目录形状；只靠 README 的空目录会在入口校验被拒。
        mkdirSync(join(dir, "packages"), { recursive: true });
        writeFileSync(join(dir, "mise.toml"), "[tasks]\n", "utf8");
        writeFileSync(join(dir, "README.md"), "archive\n", "utf8");
        const head = "0123456789abcdef0123456789abcdef01234567";
        const missing = runPreflight([
            "--expect-sha",
            head,
            "--snapshot-root",
            dir,
            "--json",
        ]);
        const missingParsed = JSON.parse(missing.stdout);
        const missingSha = missingParsed.checks.find((check) => check.id === "target-sha");
        assert.equal(missingSha.ok, false);
        assert.match(missingSha.detail, /需 --snapshot-head/);

        const declared = runPreflight([
            "--expect-sha",
            head.slice(0, 12),
            "--snapshot-root",
            dir,
            "--snapshot-head",
            head,
            "--json",
        ]);
        const declaredParsed = JSON.parse(declared.stdout);
        const declaredSha = declaredParsed.checks.find((check) => check.id === "target-sha");
        const declaredTree = cleanTreeCheck({ json: declaredParsed });
        assert.equal(declaredSha.ok, true);
        assert.equal(declaredTree.ok, true);
        assert.match(declaredTree.detail, /immutable snapshot/);
    } finally {
        rmSync(dir, { recursive: true, force: true });
    }
});
