/**
 * cpBuild **双 verdict** 的单一实现（task-94 / D-…）：
 *
 *   verdict       —— **commit 维度**：running 与 head 的关系
 *                    `fresh | behind | ahead | diverged | dirty | missing | unverified`
 *   treeVerdict   —— **子树维度**：被比较子树的内容是否一致
 *                    `equal | differs | unverified`（+ `subtrees` 说明比的是哪几棵）
 *
 * **两个词表不是同一层的同一件事（task-69，可证伪）**：
 *   上面 7 值是**本模块的输出词表**（`commitVerdictOf` 自己算出）；它的**输入**是
 *   `packages/xhkit/src/lib/cp-build-info.mts` 的 cpBuild 对象，该对象的 `verdict` 字段是 **5 值 JSON
 *   字段契约**（`fresh | stale | dirty | missing | unverified`，见该文件 `cpBuildStatus` 的
 *   字段表「Field names are a contract」，喂 `mise run dev:status -- --json` / `ports.mjs status --json`）。
 *   `commitVerdictOf` 只显式吃 `missing` / `dirty` / `unverified` 三种；`stale` **没有分支**，
 *   因此落进后面的 running/head 祖先比较，被细化为 `behind` / `ahead` / `diverged`（判不了则
 *   `unverified`）⇒ **本模块从不输出 `stale`**。「两套词表」是分层设计，不是漏网值。
 *
 *   可证伪（[实测] task-69）：临时加一行 `if (src === "stale") return "stale"` ⇒
 *   `node --test cp-verdict.test.mjs` 立刻 4 红 2 绿（`tests 6 / pass 2 / fail 4`），红的正是喂
 *   `verdict: "stale"` 的 6 处用例（`cp-verdict.test.mjs:112/:127/:146/:150/:174/:183`，它们要求
 *   输出 behind / ahead / diverged / unverified）；还原后 6/6 绿。
 *
 * 为什么必须拆两个字段（[实测] 2026-11-11 22:0x 起连续 4 小时复现）：
 *   同一次巡检里 `xh-monitor` 报 `CP构建 fresh (tree-equal)`、`dev-stack status` 报 `stale=true behind=14`。
 *   两者**都对**：一个看子树哈希（代码是否变了），一个看 commit 相等（提交号是否一致）。
 *   但一个词 `fresh` 同时承担两种含义 ⇒ 读者只能自己推，等于把判据的最后一公里外包给人。
 *   本模块把两件事拆成两个字段，并给一句人话结论（`summary`）。
 *
 * **不可互推**（写进协议文档的那条）：
 *   - `verdict=behind` **不**推出"跑的是旧代码"（可能只改了 ui/scripts/docs ⇒ treeVerdict=equal）；
 *   - `treeVerdict=equal` **不**推出 `verdict=fresh`（提交号确实落后，回滚/复现需要知道）。
 *
 * 失败姿态（与既有 fail-open 一致，**不因本模块放宽任何门**）：
 *   - 读不出 build-info ⇒ `missing`；读不出某侧 commit/子树 ⇒ `unverified`；
 *   - `unverified` **不是** fresh：消费侧按"未确认新鲜"处理（继续按落后告警），不是静默放过。
 */

import { createHash } from "node:crypto";

/** 与 CP 构建身份相关的子树。栈跑的 CP 代码就是 `packages/control-plane`。 */
export const CP_SUBTREES = Object.freeze(["packages/control-plane"]);

export const COMMIT_VERDICTS = Object.freeze([
    "fresh",
    "behind",
    "ahead",
    "diverged",
    "dirty",
    "missing",
    "unverified",
]);

export const TREE_VERDICTS = Object.freeze(["equal", "differs", "unverified"]);

/**
 * 子树哈希的唯一实现：`git ls-tree -r <rev> -- <subtree>` 的**原始字节** sha256。
 * 必须哈希 git 写出的原始字节（含结尾换行）—— 用 utf8 解码再 trim 会改字节，算出的值
 * 无法与 jar sidecar 的 `sourceTreeSha256` 或人手上的命令对上。
 *
 * @param {{cwd: string, rev: string, subtree?: string, run: (cmd: string) => Buffer|string}} args
 *        `run` 只接受一条命令字符串、返回 stdout 的原始字节（同步）；抛错即视为读不出。
 * @returns {{sha: string|null, reason: string|null}}
 */
export function subtreeShaOf({ cwd, rev, subtree = CP_SUBTREES[0], run }) {
    if (!rev || !/^[0-9a-f]{7,40}$/i.test(rev)) return { sha: null, reason: "bad-rev" };
    let out;
    try {
        out = run(`git -C "${cwd}" ls-tree -r ${rev} -- ${subtree}`);
    } catch (e) {
        return { sha: null, reason: `git-failed: ${e?.message ?? e}` };
    }
    if (!out || !out.length) return { sha: null, reason: "empty-output" };
    return { sha: createHash("sha256").update(out).digest("hex"), reason: null };
}

/**
 * commit 维度判定。**只按 commit 相等/祖先关系**，不看内容。
 *
 * @param {object} cpBuild  dev-stack 的 cpBuild 对象（含 `verdict`/`runningCommit`/`headCommit`/`behind`）
 * @param {{isAncestor?: (a: string, b: string) => boolean|null}} deps
 *        `isAncestor(a,b)` 返回 `a` 是否为 `b` 的祖先；`null` = 判不了（git 失败/rev 不在库）。
 */
export function commitVerdictOf(cpBuild, { isAncestor = () => null } = {}) {
    const src = cpBuild?.verdict ?? null;
    if (!cpBuild || src === "missing") return "missing";
    if (src === "dirty") return "dirty"; // dev-stack 判「commit 对但构建时树脏」，与内容无关
    if (src === "unverified") return "unverified";
    const running = cpBuild.runningCommit ?? null;
    const head = cpBuild.headCommit ?? null;
    if (!running || !head) return "unverified";
    if (running === head) return "fresh";
    const rh = isAncestor(running, head); // running 是 head 的祖先 ⇒ 落后
    if (rh === true) return "behind";
    const hr = isAncestor(head, running); // head 是 running 的祖先 ⇒ 领先
    if (hr === true) return "ahead";
    if (rh === false && hr === false) return "diverged";
    // 祖先关系判不了：**不猜**。`unverified` 一律按"未确认新鲜"处理（保持原告警路径）。
    return "unverified";
}

/**
 * 子树维度判定。
 *
 * @param {object} cpBuild
 * @param {{subtreeSha?: (rev: string) => {sha: string|null, reason?: string|null}, subtrees?: string[]}} deps
 */
export function treeVerdictOf(cpBuild, { subtreeSha = () => ({ sha: null, reason: "no-hasher" }), subtrees = CP_SUBTREES } = {}) {
    const running = cpBuild?.runningCommit ?? null;
    const head = cpBuild?.headCommit ?? null;
    if (!cpBuild || cpBuild.verdict === "missing" || !running || !head) {
        return { verdict: "unverified", subtrees: [...subtrees], treeSha: null, reason: "no-commit" };
    }
    if (running === head) {
        // 同一 commit ⇒ 子树必然一致，不必花 git 调用；reason 写清"凭什么"。
        return { verdict: "equal", subtrees: [...subtrees], treeSha: null, reason: "same-commit" };
    }
    const a = subtreeSha(running);
    if (!a || !a.sha) return { verdict: "unverified", subtrees: [...subtrees], treeSha: null, reason: a?.reason ?? "unreadable-running" };
    const h = subtreeSha(head);
    if (!h || !h.sha) return { verdict: "unverified", subtrees: [...subtrees], treeSha: a.sha, reason: h?.reason ?? "unreadable-head" };
    return {
        verdict: a.sha === h.sha ? "equal" : "differs",
        subtrees: [...subtrees],
        treeSha: a.sha,
        reason: a.sha === h.sha ? "subtree-sha-match" : "subtree-sha-differ",
    };
}

/**
 * 一句话人话结论 —— 读者不需要自己把两个维度推一遍。
 * 措辞按「代码是否当前」优先、提交号关系作补充，因为读者真正关心的是"跑的是不是当前代码"。
 */
export function verdictSummaryOf({ verdict, treeVerdict, behind = null, ahead = null, subtrees = CP_SUBTREES }) {
    const sub = subtrees.join(" + ");
    const n = Number.isInteger(behind) ? behind : null;
    const m = Number.isInteger(ahead) ? ahead : null;
    switch (verdict) {
        case "fresh":
            return "CP 代码为当前版本（commit 与 HEAD 相同）";
        case "dirty":
            return "commit 与 HEAD 相同，但构建时工作树是脏的 ⇒ 构建内容不可复现，建议重建";
        case "missing":
            return "无 build-info（旧构建/未构建）⇒ 无法判定构建身份";
        case "ahead":
            return `${sub} 与 HEAD 一致（${m ?? "?"} 个提交领先）⇒ 跑的是当前分支之外的提交`;
        case "diverged":
            return `running 与 HEAD 已分叉 ⇒ 无法用"落后几个提交"描述，需重建或重新定位`;
        case "unverified":
            return "无法判定（build-info 或子树哈希读不出）⇒ 按「未确认新鲜」处理，不得当作 fresh";
        case "behind":
            if (treeVerdict === "equal") {
                return `CP 代码为当前版本（${sub} 子树一致），仅提交号落后 ${n ?? "?"} 个提交`;
            }
            if (treeVerdict === "differs") {
                return `CP 代码已落后且 ${sub} 子树内容已变（落后 ${n ?? "?"} 个提交）⇒ 跑的是旧 CP 代码，需重建`;
            }
            return `提交号落后 ${n ?? "?"} 个提交，${sub} 子树一致性未能验证 ⇒ 按落后处理`;
        default:
            return `未知 verdict=${verdict}`;
    }
}

/**
 * 一次算齐两个维度 + 结论。消费侧（xh-monitor / dev-stack）**只调这个**，避免两处各拼一遍。
 * @returns {{verdict: string, treeVerdict: string, subtrees: string[], treeSha: string|null,
 *            treeReason: string|null, behind: number|null, ahead: number|null, summary: string}}
 */
export function cpVerdictsOf(cpBuild, deps = {}) {
    const verdict = commitVerdictOf(cpBuild, deps);
    const tree = treeVerdictOf(cpBuild, deps);
    const behind = Number.isInteger(cpBuild?.behind) ? cpBuild.behind : null;
    const ahead = Number.isInteger(cpBuild?.ahead) ? cpBuild.ahead : null;
    return {
        verdict,
        treeVerdict: tree.verdict,
        subtrees: tree.subtrees,
        treeSha: tree.treeSha,
        treeReason: tree.reason,
        behind,
        ahead,
        summary: verdictSummaryOf({ verdict, treeVerdict: tree.verdict, behind, ahead, subtrees: tree.subtrees }),
    };
}

/**
 * 消费侧该不该为这个 cpBuild 报"可能跑了旧代码"。
 * 唯一的降级条件：**提交号只是落后 + 被比较子树一致**（其余一律照旧告警）。
 * 这条规则写在库里，是为了让两个消费方不可能各自放宽一次。
 */
export function isStaleWorthWarning({ verdict, treeVerdict }) {
    if (verdict === "fresh") return false;
    return !(verdict === "behind" && treeVerdict === "equal");
}
