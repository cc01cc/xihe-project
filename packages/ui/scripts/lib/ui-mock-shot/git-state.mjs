/**
 * ui-mock-shot 的脏树判定与 dirty-proof 读取。
 *
 * <p>由 `ui-mock-shot.mjs` 拆分而来。
 */
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import process from "node:process";
import { uiRoot } from "./base.mjs";

export const MOCK_APP_TOKEN = "mock-token";

export const sha = (buf) => createHash("sha256").update(buf).digest("hex").slice(0, 16);

/** 工作树脏：默认拒绝出图（不是警告，是拦下）。 */
export class DirtyTreeError extends Error {
    constructor(git) {
        const paths = git.dirtyPaths.map((item) => "  - " + item).join("\n");
        super(
            [
                "工作树有未提交改动，拒绝出图（commit " + String(git.commit).slice(0, 12) + "）：",
                paths,
                "",
                "原因：图必须钉在 commit sha 上；脏树拍的图事后无法证明对应哪条提交。",
                "先提交再拍。若脏改动确实不影响像素（比如别处的 WIP），加 --allow-dirty 并配 --dirty-proof <json>：",
                "  每个脏路径都要有一条可复算命令 + 它的实际输出，脚本会把两者一起写进 manifest.dirtyNonRendering。",
                "  「已忽略」不是证明；能跑的命令才是。",
            ].join("\n"),
        );
        this.name = "DirtyTreeError";
    }
}

export function fail(code, message) {
    process.stderr.write("[ui-mock-shot] " + message + "\n");
    process.exitCode = code;
}

/**
 * 脏检查范围 = 整个 UI 包（pathspec 相对 uiRoot，即 `git -C packages/ui` 的 cwd）。
 * 为什么不只盯 preview/mock 与 scripts：影响像素的东西远不止这两个目录 —— 样式、vendor 组件、
 * vite 配置改一行都能让图变，只盯 mock 会漏掉它们，于是"干净"变成一句假话。
 */
export const GIT_SCOPE = ["."];

/**
 * 读 HEAD 与工作树脏路径。为什么用 git 而不自造快照：脏路径必须与人看到的 git status 逐条一致，
 * 否则"这图是不是脏树拍的"就永远对不上账。不在 git 仓库里（比如拷出去单跑）返回 commit: null。
 */
export function gitState() {
    const run = (args) => {
        const res = spawnSync("git", ["-C", uiRoot].concat(args), { encoding: "utf8" });
        if (res.error || res.status !== 0) {
            return { ok: false, output: String(res.stderr || res.error || "").trim() };
        }
        return { ok: true, output: String(res.stdout).trim() };
    };
    const head = run(["rev-parse", "HEAD"]);
    if (!head.ok) {
        return {
            commit: null,
            dirtyPaths: [],
            gitError: head.output || "git 不可用",
            repoRoot: null,
        };
    }
    const toplevel = run(["rev-parse", "--show-toplevel"]);
    const repoRoot = toplevel.ok ? toplevel.output : null;
    const status = run(["status", "--porcelain", "-uall", "--"].concat(GIT_SCOPE));
    if (!status.ok) {
        return { commit: head.output, dirtyPaths: [], gitError: status.output, repoRoot };
    }
    const dirtyPaths = status.output
        .split("\n")
        .map((line) => line.trim())
        .filter(Boolean)
        .map((line) => line.replace(/^[A-Z?!]{1,2}\s+/, ""));
    return { commit: head.output, dirtyPaths, gitError: null, repoRoot };
}

/**
 * 脏树交付的**证据层**：每个脏路径都要给一条可复算命令，脚本亲自跑、把输出写进 manifest。
 *
 * 为什么不是"允许 --allow-dirty 就完事"：那条门的目的是「这图确实代表这个 commit」，
 * 干净树只是达成手段之一。脏改动若确实不进渲染图（别处 WIP、e2e 用例、未跟踪文件），
 * 用「命令 + 实际输出」证明它不进，比"等树干净"更强也更快 —— 但它必须**可复算**，
 * 所以这里跑的是命令本身，而不是相信我写在 reason 里的话。
 *
 * 证明文件格式（JSON 数组）：
 *   [{ "path": "packages/ui/x.ts", "reason": "为什么不影响像素",
 *      "command": ["git", "grep", "-n", "…", "--", "packages/ui/src/preview"],
 *      "expect": "empty" }]      // expect 可选：empty = 期望无输出（如"0 命中"）
 */
export function loadDirtyProofs(proofPath, dirtyPaths, repoRoot) {
    const normalize = (value) => String(value).replace(/\\/g, "/").replace(/^\.\//, "");
    const wanted = dirtyPaths.map(normalize);
    let entries = [];
    if (proofPath) {
        const raw = fs.readFileSync(proofPath, "utf8");
        entries = JSON.parse(raw);
        if (!Array.isArray(entries)) throw new Error("--dirty-proof 必须是 JSON 数组");
    }
    const byPath = new Map(entries.map((item) => [normalize(item.path), item]));
    const missing = wanted.filter((item) => !byPath.has(item));
    if (missing.length > 0) {
        throw new Error(
            [
                "以下未提交路径没有「不影响渲染」的证明，拒绝把它们当成可忽略：",
                ...missing.map((item) => "  - " + item),
                "",
                "给 --dirty-proof <json> 补上每条：{ path, reason, command: [argv…], expect? }",
                "「已忽略」不是证明；能跑的命令 + 它的实际输出才是。",
            ].join("\n"),
        );
    }
    const stale = [...byPath.keys()].filter((item) => !wanted.includes(item));
    if (stale.length > 0) {
        process.stderr.write(
            "[ui-mock-shot] 警告: 证明里有 " +
                stale.length +
                " 条已不再脏（" +
                stale.join(", ") +
                "）\n",
        );
    }
    return wanted.map((item) => {
        const proof = byPath.get(item);
        const argv = Array.isArray(proof.command) ? proof.command : null;
        if (!argv || argv.length === 0) {
            throw new Error(
                '证明缺少 command（argv 数组，例如 ["git","grep","-n","x","--","packages/ui/src/preview"]）：' +
                    item,
            );
        }
        const cwd = repoRoot ?? uiRoot;
        const res = spawnSync(argv[0], argv.slice(1), { cwd, encoding: "utf8", timeout: 60000 });
        const output = String((res.stdout ?? "") + (res.stderr ?? "")).trim();
        const record = {
            path: item,
            reason: proof.reason ?? null,
            // 把声明写进证据：expect 为 empty 时「output 为空」本身就是结论（如 grep 0 命中、exit=1），
            // 不是「没跑出东西」。缺这一列，读 manifest 的人分不清「通过」与「没证据」。
            expect: proof.expect ?? null,
            command: argv
                .map((part) => (part.includes(" ") ? JSON.stringify(part) : part))
                .join(" "),
            cwd: path.relative(cwd, cwd) || ".",
            exit: res.status,
            output: output.slice(0, 4000),
        };
        if (proof.expect === "empty" && output.length > 0) {
            throw new Error(
                "脏路径 " +
                    item +
                    " 的证明命令**有输出**，与 expect: empty 矛盾（命令：" +
                    record.command +
                    "）：\n" +
                    record.output,
            );
        }
        if (proof.expect === "nonempty" && output.length === 0) {
            throw new Error(
                "脏路径 " + item + " 的证明命令无输出，与 expect: nonempty 矛盾：" + record.command,
            );
        }
        process.stdout.write(
            "[ui-mock-shot] 脏路径证明 " +
                item +
                " → exit=" +
                res.status +
                " output=" +
                (output.length === 0 ? "(空)" : output.split("\n").length + " 行") +
                "\n",
        );
        return record;
    });
}

/**
 * `--extra-shot <id>:<name>:<path>[;<field>=<value>…]`：**临时加拍**一镜，不进 SHOTS 常量。
 *
 * <p>为什么要这个口子：SHOTS 是**交付批次**的定义（改它 = 改批次身份与证据包清单），
 * 而真实需求里常出现「某张卡只要一张页面的初始态」—— 那种图必须仍由本执行器拍（真路由 + 真组件
 * + 双拍比 sha + manifest），不能退化成手拍。所以临时镜头走参数、manifest 里带 `adHoc: true`。</p>
 *
 * <p>临时镜头**也能声明焦点步骤** —— `focus=` / `tab=` /
 * `expectFocus=`，语义与 SHOTS 里的同名字段完全一致（同一套 focusPlan 校验、同一套失败不沉默）。
 * 为什么必须有：没有它，拍一张焦点调样例就只剩「临时改 SHOTS 再回退」这条路，而**在产品脚本里
 * 做临时改再回退，比多一个正式参数危险得多**（回退漏一步就留下一条假镜头）。</p>
 *
 * <p>写法：字段用 `;` 分隔、`key=value`；**值里的 `:` 不会被拆坏**（`focus=:focus-visible`、
 * `expectFocus=a[href^="http:"]` 都行）。示例：<br>
 * `--extra-shot 't40:focus:/workspace/<uuid>/session/<sid>:focus=[data-testid=chat-input];tab=2'`</p>
 */
