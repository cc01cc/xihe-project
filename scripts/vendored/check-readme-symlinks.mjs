#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-readme-symlinks.mjs
// sha256: ca6f2f2a3dfc1c481232fe1c0f4023cecb34bc8d1eb05661764cf711da447384  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * check-readme-symlinks.mjs —— 包根 README symlink 一致性门（task-99，依据 task-89 候选 A）
 *
 * ## 它解决的问题（不许再退回去）
 * A03-xihe 四个包根 README（packages/{agent,control-plane,runtime,ui}/README.md）自 2026-07-01 起
 * 是 **git mode 120000 的 symlink**，指向 ../../docs/i18n/zh-Hans/packages/<pkg>/README.md
 * （约定出处：A03-xihe/AGENTS.md「sync-readmes.sh 只管包 README symlink」 + workspace AGENTS.md
 * 「core.symlinks=true」；它们由 scripts/sync-readmes.sh 创建，而那个脚本没有门）。
 *
 * task-89 实测的**看不见的退化**：仓库在 core.symlinks=false 的检出（Windows 默认安装）里
 * checkout 出来的不是 link，而是「内容是目标路径的普通文本文件」，而 **git status 依然为空**
 * —— 于是「README 还能读、git 也说干净」，只有真去 readlink 才发现它已经不是 link 了。
 * 因此判据 B **必须同时读 git 的 index blob 与磁盘 readlink**，只读文件内容是假绿（task-99 卡面纪律二）。
 *
 * ## 判据（三条，缺一即红）
 * A **集合相等**：git index 里 mode 120000 的路径集合，恰等于四个包根 README（多一个 / 少一个都红）。
 * B **链接是真的**：四条路径在 index 里 mode 必须是 120000；index blob 内容 = 磁盘 readlink 的目标
 *   （两侧归一化反斜杠后逐字比对）；磁盘节点必须 lstat().isSymbolicLink()；目标必须解析到
 *   存在、是普通文件、且非空的文件。
 * C **双语目标都在**：blob 目标里含 /zh-Hans/ 段，把它换成 /en/ 得到的英文册必须同样存在且非空。
 *   （README 是对外入口，缺一侧等于一半读者点进去是 404。）
 *
 * ## 用法
 * node internal/A03-xihe/scripts/check-readme-symlinks.mjs                 # 门（真树）
 * node internal/A03-xihe/scripts/check-readme-symlinks.mjs --json          # 机读
 * node internal/A03-xihe/scripts/check-readme-symlinks.mjs --root <dir>    # 换 one 根（默认本文件上三级）
 * node internal/A03-xihe/scripts/check-readme-symlinks.mjs --selftest      # 三夹具（正 1 / 反 2），不碰产品树
 *
 * ## 退出码（fail-closed）
 * 0 = 三条判据全过
 * 1 = 有红点（集合不符 / 退化普通文件 / blob 与 readlink 不一致 / 目标缺失或为空 / 缺英文册）
 * 2 = 用法或环境错误（不是 git 仓、git 不可用、夹具建不出 symlink）——**判不了不许当全绿**
 *
 * ## 接线
 * A03-xihe/mise.toml 的 check:readme-symlinks（**report-only，不塞 validate**；卡面 task-99 四）。
 *
 * @module check-readme-symlinks
 */
import { execFileSync } from "node:child_process";
import { existsSync, lstatSync, mkdirSync, readlinkSync, rmSync, statSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
/** one 根（本文件在 internal/A03-xihe/scripts/ 下）。 */
const ONE = resolve(HERE, "..", "..", "..");

export const EXIT = Object.freeze({ OK: 0, RED: 1, USAGE: 2 });

/** 四条包根 README 与它们应有的 zh-Hans 目标（相对 A03-xihe）。卡面 task-99 一。 */
export const EXPECTED = Object.freeze([
    { path: "packages/agent/README.md", target: "../../docs/i18n/zh-Hans/packages/agent/README.md" },
    { path: "packages/control-plane/README.md", target: "../../docs/i18n/zh-Hans/packages/control-plane/README.md" },
    { path: "packages/runtime/README.md", target: "../../docs/i18n/zh-Hans/packages/runtime/README.md" },
    { path: "packages/ui/README.md", target: "../../docs/i18n/zh-Hans/packages/ui/README.md" },
]);

/** Windows 的 readlink 返回反斜杠、git blob 里是正斜杠 ⇒ 比对前统一成正斜杠并去尾随斜杠。 */
export function normLink(text) {
    return String(text ?? "").trim().replace(/\\/g, "/").replace(/\/+$/, "");
}

function git(repo, args) {
    return execFileSync("git", ["-C", repo, ...args], { encoding: "utf8", maxBuffer: 16 * 1024 * 1024 });
}

/**
 * 判据核心（纯函数：index 事实 + 磁盘事实 + 目标事实 ⇒ 结论）。
 * selftest 与真树都走这里，避免「自测一套逻辑、产品另一套」。
 */
export function judge(input) {
    const expected = input.expected ?? EXPECTED;
    const indexed = input.indexed ?? [];
    const links = input.links ?? [];
    const reds = [];
    const push = (rule, detail) => reds.push({ rule, detail });

    // 判据 A：index 里 mode 120000 的集合必须恰等于四条
    const symlinkPaths = new Set(indexed.filter((e) => e.mode === "120000").map((e) => e.path));
    for (const p of symlinkPaths) {
        if (!expected.some((e) => e.path === p)) push("A 集合相等", "多出一条 120000：" + p + "（不是包根 README 却建成了 link）");
    }
    for (const e of expected) {
        if (!symlinkPaths.has(e.path)) {
            const found = indexed.find((i) => i.path === e.path);
            push("A 集合相等", "少了一条 120000：" + e.path + "（index 里" + (found ? " mode=" + found.mode : "没有这条路径") + "）");
        }
    }

    // 判据 B / C：逐条核 link 真实性 + 双语目标
    for (const e of expected) {
        const link = links.find((l) => l.path === e.path);
        if (indexed.some((i) => i.path === e.path) === false) {
            push("B 链接是真的", e.path + "：index 里没有这条路径，无从核 link");
            continue;
        }
        if (!link) {
            push("B 链接是真的", e.path + "：收集阶段没有取到磁盘事实");
            continue;
        }
        if (link.indexMode !== "120000") push("B 链接是真的", e.path + "：index mode=" + link.indexMode + "（要求 120000）");
        if (link.blobTarget === null) {
            push("B 链接是真的", e.path + "：读不到 index blob（" + String(link.blobError ?? "未知错误") + "）");
        } else if (link.diskIsSymlink === false) {
            push("B 链接是真的", e.path + "：磁盘上不是 symlink（退化成了" + (link.diskIsFile ? "普通文件" : "其它节点") + "；core.symlinks=false 检出后就是这种形态，git status 依然干净）");
        } else if (link.diskTarget === null) {
            push("B 链接是真的", e.path + "：磁盘 readlink 读不到（" + String(link.diskError ?? "未知错误") + "）");
        } else if (normLink(link.blobTarget) !== normLink(link.diskTarget)) {
            push("B 链接是真的", e.path + "：index blob 目标与本机 readlink 不一致（blob=" + normLink(link.blobTarget) + " / disk=" + normLink(link.diskTarget) + "）");
        }
        if (link.blobTarget !== null && normLink(link.blobTarget) !== normLink(e.target)) {
            push("B 链接是真的", e.path + "：blob 目标不是约定值（实得 " + normLink(link.blobTarget) + "，应为 " + e.target + "）");
        }
        for (const t of link.targets ?? []) {
            if (!t.exists) push(t.locale === "zh" ? "B 链接是真的" : "C 双语目标都在", e.path + " → " + t.locale + " 目标不存在：" + t.path);
            else if (!t.isFile) push(t.locale === "zh" ? "B 链接是真的" : "C 双语目标都在", e.path + " → " + t.locale + " 目标不是普通文件：" + t.path);
            else if (t.size === 0) push(t.locale === "zh" ? "B 链接是真的" : "C 双语目标都在", e.path + " → " + t.locale + " 目标是空文件：" + t.path);
        }
        if ((link.targets ?? []).length === 0) push("B 链接是真的", e.path + "：解析不出任何目标（blob 内容为空？）");
        if ((link.targets ?? []).length === 1) push("C 双语目标都在", e.path + "：blob 目标里没有 /zh-Hans/ 段，推不出英文册位置（" + normLink(link.blobTarget ?? "") + "）");
    }

    return {
        ok: reds.length === 0,
        reds,
        counts: { indexed: indexed.length, expected: expected.length, symlinks: symlinkPaths.size, checked: links.length },
    };
}

/** 从真树（或夹具仓）收集事实：index 全量 mode/路径/sha + 四条 link 的 blob 与磁盘状态 + 双语目标实测。 */
export function collect(repo) {
    if (!existsSync(repo)) throw new Error("仓根不存在：" + repo);
    try {
        git(repo, ["rev-parse", "--git-dir"]);
    } catch (e) {
        throw new Error("不是 git 仓：" + repo + "（" + String(e && e.message ? e.message : e).split("\n")[0] + "）");
    }

    const indexed = [];
    for (const line of git(repo, ["ls-files", "-s"]).split("\n")) {
        if (!line.trim()) continue;
        // 形如：100644 <sha> <stage> TAB <path>（路径可能含空格 ⇒ 只按第一个 tab 切）
        const tab = line.indexOf("\t");
        if (tab < 0) continue;
        const meta = line.slice(0, tab).split(/\s+/);
        indexed.push({ mode: meta[0], sha: meta[1], stage: meta[2], path: line.slice(tab + 1) });
    }

    const links = [];
    for (const e of EXPECTED) {
        const abs = join(repo, e.path);
        const entry = indexed.find((i) => i.path === e.path) ?? null;
        const link = {
            path: e.path,
            indexMode: entry ? entry.mode : null,
            blobTarget: null,
            blobError: null,
            diskIsSymlink: null,
            diskIsFile: null,
            diskTarget: null,
            diskError: null,
            targets: [],
        };
        if (entry) {
            try {
                link.blobTarget = git(repo, ["cat-file", "-p", entry.sha]);
            } catch (err) {
                link.blobError = String(err && err.message ? err.message : err).split("\n")[0];
            }
        }
        try {
            const st = lstatSync(abs);
            link.diskIsSymlink = st.isSymbolicLink();
            link.diskIsFile = st.isFile();
            if (link.diskIsSymlink) {
                try {
                    link.diskTarget = readlinkSync(abs);
                } catch (err) {
                    link.diskError = String(err && err.message ? err.message : err).split("\n")[0];
                }
            }
        } catch (err) {
            link.diskIsSymlink = false;
            link.diskError = String(err && err.message ? err.message : err).split("\n")[0];
        }
        const basis = link.blobTarget ?? e.target;
        for (const locale of ["zh", "en"]) {
            const norm = normLink(basis);
            if (locale === "en" && !norm.includes("/zh-Hans/")) continue;
            const rel = locale === "zh" ? norm : norm.replace("/zh-Hans/", "/en/");
            link.targets.push(measureTarget(resolve(repo, e.path, "..", rel), locale));
        }
        links.push(link);
    }
    return { indexed, links };
}

function measureTarget(abs, locale) {
    try {
        const st = statSync(abs);
        return { locale, path: abs, exists: true, isFile: st.isFile(), size: st.size };
    } catch {
        return { locale, path: abs, exists: false, isFile: false, size: 0 };
    }
}

export function renderText(result, repo) {
    const out = [];
    out.push("[readme-symlinks] repo=" + repo);
    out.push("  A 集合相等：index 120000 " + result.counts.symlinks + " 条 / 期望 " + result.counts.expected + " 条（index 共 " + result.counts.indexed + " 条路径）");
    out.push("  B/C 逐条核：" + result.counts.checked + " 条 link（blob 目标 × 磁盘 readlink × zh/en 目标存在性）");
    for (const r of result.reds) out.push("  RED [" + r.rule + "] " + r.detail);
    out.push(result.ok ? "[readme-symlinks] PASS exit 0（三条判据全过）" : "[readme-symlinks] FAIL exit 1（红点 " + result.reds.length + " 条）");
    return out.join("\n");
}

/** 真环境跑一次（默认 one 根 ⇒ repo = <root>/A03-xihe）。退出码口径见文件头。 */
export function run(opts = {}) {
    const root = resolve(opts.root ?? ONE);
    const repo = resolve(opts.repo ?? join(root, "A03-xihe"));
    let facts;
    try {
        facts = collect(repo);
    } catch (e) {
        return { exit: EXIT.USAGE, error: String(e && e.message ? e.message : e) };
    }
    const result = judge(facts);
    return { exit: result.ok ? EXIT.OK : EXIT.RED, result, repo };
}

// ─────────────────────────────────────────────────────────────────────────────
// 自测：在临时目录建真 git 仓（正 1 + 反 2），不碰产品树。
// 反例成对才有判据：只有正例的门无法证明它会红。
// ─────────────────────────────────────────────────────────────────────────────
function writeFixtureRepo(dir) {
    mkdirSync(dir, { recursive: true });
    for (const e of EXPECTED) {
        const zh = resolve(dir, e.path, "..", e.target);
        mkdirSync(dirname(zh), { recursive: true });
        writeFileSync(zh, "# " + e.path + " (zh)\n", "utf8");
        const en = zh.replace(/[/\\]zh-Hans[/\\]/, "/en/");
        mkdirSync(dirname(en), { recursive: true });
        writeFileSync(en, "# " + e.path + " (en)\n", "utf8");
        const abs = join(dir, e.path);
        mkdirSync(dirname(abs), { recursive: true });
        symlinkSync(normLink(e.target), abs, "file");
    }
    git(dir, ["init", "-q"]);
    git(dir, ["add", "-A"]);
}

export function selftest() {
    const bad = [];
    const dir = join(tmpdir(), "readme-symlinks-selftest-" + process.pid + "-" + Date.now());
    try {
        // 正 1：四条 link 齐 + 双语目标齐 ⇒ 绿
        const good = join(dir, "good");
        writeFixtureRepo(good);
        const r1 = run({ root: dir, repo: good });
        if (r1.exit !== EXIT.OK) {
            const why = r1.error ?? (r1.result.reds.map((r) => "[" + r.rule + "] " + r.detail).join("；") || "");
            bad.push("正 1（四条 link 齐 + 双语目标齐）应绿，实得 exit " + r1.exit + " → " + why);
        }

        // 反 1：把一条 link 换成「内容=目标路径串的普通文件」（core.symlinks=false 检出的真实形态）⇒ 必须红
        const degraded = join(dir, "degraded");
        writeFixtureRepo(degraded);
        const victim1 = join(degraded, EXPECTED[3].path);
        rmSync(victim1, { force: true });
        writeFileSync(victim1, normLink(EXPECTED[3].target), "utf8");
        git(degraded, ["add", "-A"]);
        const r2 = run({ root: dir, repo: degraded });
        if (r2.exit !== EXIT.RED) bad.push("反 1（link 退化成普通文件）应红，实得 exit " + r2.exit);
        else if (!r2.result.reds.some((r) => r.detail.includes(EXPECTED[3].path))) {
            bad.push("反 1 红点没点名 " + EXPECTED[3].path + "（实际：" + r2.result.reds.map((r) => r.detail).join("；") + "）");
        }

        // 反 2：把一条 link 换成实体文件（= 移出 120000 集合）⇒ 必须红，且归到判据 A
        const moved = join(dir, "moved");
        writeFixtureRepo(moved);
        const victim2 = join(moved, EXPECTED[0].path);
        rmSync(victim2, { force: true });
        writeFileSync(victim2, "# real file, not a symlink\n", "utf8");
        git(moved, ["add", "-A"]);
        const r3 = run({ root: dir, repo: moved });
        if (r3.exit !== EXIT.RED) bad.push("反 2（link 换成实体文件）应红，实得 exit " + r3.exit);
        else if (!r3.result.reds.some((r) => r.rule.startsWith("A") && r.detail.includes(EXPECTED[0].path))) {
            const got = r3.result.reds.map((r) => "[" + r.rule + "] " + r.detail).join("；");
            bad.push("反 2 没有一条判据 A 的红点点名 " + EXPECTED[0].path + "（实际：" + got + "）");
        }
    } catch (e) {
        bad.push("夹具运行异常：" + String(e && e.message ? e.message : e).split("\n")[0]);
    } finally {
        rmSync(dir, { recursive: true, force: true });
    }
    return bad;
}

/** --flag value 与 --flag=value 两种形态都认（task-121 的教训：只认一种会让调用方静默回落默认值）。 */
function parseArg(argv, flag) {
    for (let i = 0; i < argv.length; i += 1) {
        if (argv[i].startsWith(flag + "=")) return argv[i].slice(flag.length + 1);
        if (argv[i] === flag) {
            const next = argv[i + 1];
            return next !== undefined && !next.startsWith("--") ? next : undefined;
        }
    }
    return undefined;
}

function main(argv) {
    if (argv.includes("--selftest")) {
        const bad = selftest();
        for (const b of bad) console.error("  FAIL " + b);
        console.log(bad.length ? "[readme-symlinks] selftest FAIL（" + bad.length + " 项不符 / 3 例）" : "[readme-symlinks] selftest OK（3 例：正 1 / 反 2，全部在临时 git 仓里实跑）");
        return bad.length ? EXIT.RED : EXIT.OK;
    }
    const ran = run({ root: parseArg(argv, "--root"), repo: parseArg(argv, "--repo") });
    if (ran.error) {
        console.error("[readme-symlinks] exit 2：" + ran.error);
        return ran.exit;
    }
    if (argv.includes("--json")) console.log(JSON.stringify({ ...ran.result, repo: ran.repo }, null, 2));
    else console.log(renderText(ran.result, ran.repo));
    return ran.exit;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    process.exitCode = main(process.argv.slice(2));
}
