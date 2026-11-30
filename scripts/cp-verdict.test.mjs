#!/usr/bin/env node
/**
 * task-94 自测：cpBuild **双 verdict**（commit 维度 / 子树维度）用**真 git 仓库**造夹具。
 *
 * 为什么用临时仓库而不是手写 sha：子树一致性判据的全部内容就是
 * `git ls-tree -r <rev> -- packages/control-plane` 的原始字节 sha256 —— 用假的 sha 断言
 * 只能证明"比较了两个字符串"，证明不了"这个比较就是 git 的真实行为"。
 * 夹具全在 os.tmpdir() 下，**不碰任何真栈**，跑完即删。
 *
 * 五例对应五种真实形态：
 *   ① fresh（同 commit）
 *   ② behind + treeVerdict=equal（落后但 CP 子树没变 —— 本次要拆开的那个词）
 *   ③ behind + treeVerdict=differs（落后且 CP 变了 —— 真 stale，必须继续告警）
 *   ④ ahead / diverged（提交号关系不是"落后"）
 *   ⑤ dirty / missing / unverified（构建身份本身不可判定 ⇒ 不得当作 fresh）
 */
import assert from "node:assert/strict";
import { execSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { test } from "node:test";
import {
    COMMIT_VERDICTS,
    CP_SUBTREES,
    TREE_VERDICTS,
    commitVerdictOf,
    cpVerdictsOf,
    isStaleWorthWarning,
    subtreeShaOf,
    treeVerdictOf,
    verdictSummaryOf,
} from "./cp-verdict.mjs";

const git = (dir, args) => execSync(`git -C "${dir}" ${args}`, { stdio: ["ignore", "pipe", "pipe"] }).toString().trim();
const runRaw = (cmd) => execSync(cmd, { stdio: ["ignore", "pipe", "ignore"], maxBuffer: 64 * 1024 * 1024 });

function makeRepo() {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "cpv-"));
    git(dir, "init -q -b main");
    git(dir, "config user.email test@example.invalid");
    git(dir, "config user.name test");
    git(dir, "config commit.gpgsign false");
    return dir;
}

function commit(dir, msg, files = {}) {
    for (const [rel, content] of Object.entries(files)) {
        const abs = path.join(dir, rel);
        fs.mkdirSync(path.dirname(abs), { recursive: true });
        fs.writeFileSync(abs, content, "utf8");
    }
    git(dir, "add -A");
    git(dir, "commit -q --allow-empty -m " + JSON.stringify(msg));
    return git(dir, "rev-parse HEAD");
}

/** 与生产同形的依赖：真 git 祖先判定 + 真子树哈希（失败归 null，不抛）。 */
function depsFor(dir) {
    const isAncestor = (a, b) => {
        try {
            execSync(`git -C "${dir}" merge-base --is-ancestor ${a} ${b}`, { stdio: "ignore" });
            return true;
        } catch (e) {
            return e?.status === 1 ? false : null; // 1 = 不是祖先；其它 = 判不了
        }
    };
    const subtreeSha = (rev) => {
        try {
            return subtreeShaOf({ cwd: dir, rev, run: runRaw });
        } catch (e) {
            return { sha: null, reason: `run-failed: ${e?.message ?? e}` };
        }
    };
    return { isAncestor, subtreeSha };
}

const withRepo = (fn) => {
    const dir = makeRepo();
    try {
        return fn(dir, depsFor(dir));
    } finally {
        fs.rmSync(dir, { recursive: true, force: true });
    }
};

test("task-94 词表：commit 维度与子树维度是两套独立词表，不可互推", () => {
    assert.deepEqual([...COMMIT_VERDICTS], ["fresh", "behind", "ahead", "diverged", "dirty", "missing", "unverified"]);
    assert.deepEqual([...TREE_VERDICTS], ["equal", "differs", "unverified"]);
    assert.deepEqual([...CP_SUBTREES], ["packages/control-plane"]);
    // 旧词 `fresh (tree-equal)` 必须从两套词表里彻底消失（它是本次要拆的那个"一词两义"）
    for (const w of [...COMMIT_VERDICTS, ...TREE_VERDICTS]) {
        assert.ok(!w.includes("tree-equal"), `词表里不得再出现 tree-equal（实际 ${w}）`);
    }
});

test("task-94 ①：同 commit ⇒ verdict=fresh + treeVerdict=equal(same-commit)", () => withRepo((dir, deps) => {
    const c1 = commit(dir, "init", { "packages/control-plane/A.java": "a\n" });
    const cpv = cpVerdictsOf({ verdict: "fresh", runningCommit: c1, headCommit: c1, behind: 0 }, deps);
    assert.equal(cpv.verdict, "fresh");
    assert.equal(cpv.treeVerdict, "equal");
    assert.deepEqual(cpv.subtrees, ["packages/control-plane"]);
    assert.equal(cpv.treeReason, "same-commit");
    assert.match(cpv.summary, /当前版本/u);
    assert.equal(isStaleWorthWarning(cpv), false);
}));

test("task-94 ②：落后但 CP 子树没变 ⇒ verdict=behind + treeVerdict=equal（旧写法会压成 fresh）", () => withRepo((dir, deps) => {
    const c1 = commit(dir, "cp", { "packages/control-plane/A.java": "a\n" });
    // 只动 ui：CP 子树内容不变 —— 这正是连续 4 小时那个假信号的真实形态
    const c2 = commit(dir, "ui only", { "packages/ui/B.vue": "b\n" });
    const cpv = cpVerdictsOf({ verdict: "stale", runningCommit: c1, headCommit: c2, behind: 1 }, deps);
    assert.equal(cpv.verdict, "behind", "commit 维度必须如实报落后");
    assert.equal(cpv.treeVerdict, "equal", "子树维度必须如实报一致");
    assert.equal(cpv.behind, 1);
    assert.match(cpv.summary, /CP 代码为当前版本/u);
    assert.match(cpv.summary, /仅提交号落后 1 个提交/u);
    // 降级的唯一条件命中 ⇒ 不该报"可能跑了旧代码"
    assert.equal(isStaleWorthWarning(cpv), false);
    // 反证：旧写法把 running≠head 压成 verdict=fresh 是错的（本卡要消灭的一词两义）
    assert.notEqual(cpv.verdict, "fresh");
}));

test("task-94 ③：落后且 CP 子树变了 ⇒ verdict=behind + treeVerdict=differs（真 stale 必须继续告警）", () => withRepo((dir, deps) => {
    const c1 = commit(dir, "cp", { "packages/control-plane/A.java": "a\n" });
    const c2 = commit(dir, "cp change", { "packages/control-plane/A.java": "a2\n" });
    const cpv = cpVerdictsOf({ verdict: "stale", runningCommit: c1, headCommit: c2, behind: 1 }, deps);
    assert.equal(cpv.verdict, "behind");
    assert.equal(cpv.treeVerdict, "differs");
    assert.match(cpv.summary, /旧 CP 代码/u);
    assert.equal(isStaleWorthWarning(cpv), true, "内容真的变了 ⇒ 必须继续告警（不许为消告警放宽）");
    // 子树哈希确实不同（不是靠 commit 号推的）
    const a = deps.subtreeSha(c1).sha;
    const b = deps.subtreeSha(c2).sha;
    assert.ok(a && b && a !== b);
}));

test("task-94 ④：ahead 与 diverged 是两个词 —— 都不能被描述成'落后'", () => withRepo((dir, deps) => {
    const c1 = commit(dir, "cp", { "packages/control-plane/A.java": "a\n" });
    const c2 = commit(dir, "main 前进", { "packages/ui/B.vue": "b\n" });
    // 从 c1 拉一条分支，造分叉
    git(dir, "checkout -q -b side " + c1);
    const c3 = commit(dir, "side 提交", { "packages/control-plane/A.java": "side\n" });
    git(dir, "checkout -q main");

    const diverged = cpVerdictsOf({ verdict: "stale", runningCommit: c3, headCommit: c2, behind: 1 }, deps);
    assert.equal(diverged.verdict, "diverged");
    assert.match(diverged.summary, /已分叉/u);

    const ahead = cpVerdictsOf({ verdict: "stale", runningCommit: c2, headCommit: c1, behind: 0 }, deps);
    assert.equal(ahead.verdict, "ahead");
    assert.match(ahead.summary, /领先/u);
    // 两种都不是"落后" ⇒ 不得走 tree-equal 的降级路径
    assert.equal(isStaleWorthWarning(diverged), true);
    assert.equal(isStaleWorthWarning(ahead), true);
}));

test("task-94 ⑤：dirty / missing / unverified 各自独立，且 unverified 不当作 fresh", () => withRepo((dir, deps) => {
    const c1 = commit(dir, "cp", { "packages/control-plane/A.java": "a\n" });

    const dirty = cpVerdictsOf({ verdict: "dirty", runningCommit: c1, headCommit: c1, dirty: true }, deps);
    assert.equal(dirty.verdict, "dirty");
    assert.match(dirty.summary, /工作树是脏的/u);
    assert.equal(isStaleWorthWarning(dirty), true);

    const missing = cpVerdictsOf({ verdict: "missing" }, deps);
    assert.equal(missing.verdict, "missing");
    assert.equal(missing.treeVerdict, "unverified");
    assert.equal(isStaleWorthWarning(missing), true);

    // running rev 在库里不存在 ⇒ 祖先关系**证明不了** ⇒ 只能说 unverified（不猜 behind、更不许说 fresh），
    // 但**告警路径保留**：判不了 ≠ 新鲜（fail-closed）。
    const bogus = "0".repeat(40);
    const unverifiable = cpVerdictsOf({ verdict: "stale", runningCommit: bogus, headCommit: c1, behind: 1 }, deps);
    assert.notEqual(unverifiable.verdict, "fresh", "祖先关系判不了也不许说 fresh");
    assert.equal(unverifiable.verdict, "unverified");
    assert.equal(unverifiable.treeVerdict, "unverified");
    assert.match(unverifiable.summary, /无法判定/u);
    assert.equal(isStaleWorthWarning(unverifiable), true);

    // 祖先关系不可知（isAncestor 一律 null）⇒ unverified，同样保持告警
    const unknownAncestry = cpVerdictsOf(
        { verdict: "stale", runningCommit: c1, headCommit: bogus, behind: 1 },
        { ...deps, isAncestor: () => null },
    );
    assert.equal(unknownAncestry.verdict, "unverified");
    assert.equal(isStaleWorthWarning(unknownAncestry), true);

    // 摘要函数对未知词也不许静默
    assert.match(verdictSummaryOf({ verdict: "wat", treeVerdict: "unverified" }), /未知 verdict=wat/u);
}));
