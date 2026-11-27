#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-i18n-consumers.mjs
// sha256: 663438f6bc322a5653f7d76d7bed8bd079631fe4577f12204bf7b3b834861e7d  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * check-i18n-consumers.mjs —— i18n **跨语言消费方清单门**（task-1047）
 *
 * ## 它防的那件事（第 3 次发生的代价）
 * task-1027 把 `packages/ui/src/i18n/index.ts` 的文案拆进 `messages/<域>.ts`，口径是「UI 内部
 * import 已统一、键清单 sha256 不变」——**清单维度少了一列**：读这些文本文件的**非 UI 消费方**
 * （CP 的 Java 测试、仓内 Node 门脚本）。结果两处静默失效，且都不是「新增了域文件」：
 *   - `SessionTitleDefaultTitleConsistencyTest` 仍只读 `index.ts`，抽取为空 ⇒ 靠 `size >= 2` 才暴露；
 *   - `A03-xihe/scripts/i18n-scan.mjs`（挂在 `mise run lint` 聚合里）直接 **exit 2**。
 * 所以这道门的判据不是「文案对不对」，而是**「谁在读 i18n、读的是哪一面」有没有登记对**。
 *
 * ## 五条判据（都可红；每条都有正反分支自测）
 *   A **域集合双向一致**：`src/i18n/messages/**` 递归扫出的全部域单元与清单登记的域单元，
 *     两个方向的差集都要点名。新增域文件不登记 ⇒ exit 1；清单登记了盘上不存在的域 ⇒ exit 1。
 *   B **消费方路径必须存在**：清单里每条 `consumers[].path` 必须在盘上找得到（防清单腐烂）。
 *   C **扫描面自证（区分「扫到 0 条命中」与「根本没扫到东西」）**：`messages/` 缺失、递归后 0 个
 *     `.ts`、清单 0 个域单元、或清单 0 个消费方 ⇒ **exit 2 fail-closed**，绝不回显成绿。
 *     这条是 task-1035 修过的同一假绿形态，也是本卡的存在理由。
 *   D **禁止硬编码单文件**：`scanRoots` 只能是目录，任何以 `.ts` 结尾的扫描根 ⇒ exit 2
 *     （写死单个域文件 = task-1031 落盘当天门就失效的那类假绿）。
 *   E **每个消费方的读取面必须仍能取到它依赖的锚点键**：`consumers[].readTargets` 声明它实际读
 *     哪些路径（目录按递归展开、文件取自身），`consumers[].keyHint` 是它依赖的锚点键；锚点键在
 *     展开后的读取面里 0 命中 ⇒ **exit 1 并指名是哪个消费方、读了哪些面**。
 *     **为什么光有 A 不够**：上面两处失效的域集合都没变（A 恒绿），坏的是「消费方还盯着已经被
 *     搬空的旧读取面」。实测 `index.ts` 只剩 **2** 条叶子字面量，键都在 `messages/**` 的 **6,802** 条里。
 *     只有 E 能把「读取面过期」这一类判红——这也是本卡要求的「门必须能区分扫到 0 与没扫到」。
 *
 * ## 递归口径（Lead 2026-11-25 硬要求）
 * 域单元 id = 文件相对 `messages/` 的路径去掉 `.ts`，分隔符归一为 `/`。
 * ⇒ `messages/workspace.ts` → `workspace`；task-1031 拆分后 `messages/settings/general.ts`
 *   → `settings/general`。子目录天然在扫描面里，**不需要**为此改本脚本（自测 T4/T9 钉住这点）。
 *
 * ## 用法
 *   node internal/A03-xihe/scripts/check-i18n-consumers.mjs                 # 真树判定
 *   node internal/A03-xihe/scripts/check-i18n-consumers.mjs --json          # 机读
 *   node internal/A03-xihe/scripts/check-i18n-consumers.mjs --selftest      # 内存夹具，无仓依赖
 *   node internal/A03-xihe/scripts/check-i18n-consumers.mjs --root <one 根> --manifest <path>
 * 退出码：0 = 全绿；1 = A/B/E 红项；2 = 结构错误（C/D 或树、清单不可读）——**fail-closed**。
 */
import { existsSync, readFileSync, readdirSync, statSync } from "node:fs";
import { dirname, join, relative, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const ONE_ROOT = resolve(HERE, "..", "..", "..");
const EXIT = Object.freeze({ OK: 0, RED: 1, STRUCTURE: 2 });

/** i18n 域文件的**目录**扫描根（相对 A03 仓根；判据 D 要求它必须是目录）。 */
export const MESSAGES_SCAN_ROOT = "packages/ui/src/i18n/messages";
/** 聚合入口（拆分前后都要读：拆分后提供 import 顺序，拆分前自己就是字面量源）。 */
export const I18N_INDEX_FILE = "packages/ui/src/i18n/index.ts";
/**
 * 默认清单落点。**为什么不放在 scripts/**：本卡写域只有门脚本、脚本自测与证据目录
 * （`cards/active/task-1047.md` frontmatter `write_scopes`），新增 `scripts/i18n-consumers.json`
 * 就是越界写。清单是「消费方事实的快照」，与同目录 `consumers.md` 同源，落证据目录 ——
 * 沿用既有先例（`check-i18n-fixture-copies.mjs` 的基线就读
 * `internal/A03-xihe/evidence/2026-11-13-i18n-fixture-copies/baseline-len6.json`）。
 */
// task-1333：清单随副本落在 HERE/evidence（上游为 HERE/../evidence，下沉一层后会指到 scripts/evidence）。
export const DEFAULT_MANIFEST = join(
    HERE,
    "evidence",
    "2026-11-25-i18n-cross-language-consumers",
    "consumers.json",
);

/** 递归列出 `.ts`（含任意深度子目录）；传单文件则取自身。不存在/不可读 ⇒ null（fail-closed）。 */
export function walkTs(absPath) {
    let st;
    try {
        st = statSync(absPath);
    } catch {
        return null;
    }
    if (st.isFile()) return absPath.endsWith(".ts") ? [absPath] : [];
    if (!st.isDirectory()) return null;
    const out = [];
    const walk = (dir) => {
        let entries;
        try {
            entries = readdirSync(dir, { withFileTypes: true });
        } catch {
            return;
        }
        for (const entry of entries) {
            const full = join(dir, entry.name);
            if (entry.isDirectory()) {
                walk(full);
                continue;
            }
            if (entry.isFile() && entry.name.endsWith(".ts")) out.push(full);
        }
    };
    walk(absPath);
    return out.sort();
}

/** 域单元 id：相对 `messages/` 去扩展名，分隔符归一为 `/`。 */
export function domainId(absPath, messagesDirAbs) {
    return relative(messagesDirAbs, absPath)
        .split(sep)
        .join("/")
        .replace(/\.ts$/, "");
}

/**
 * 展开消费方声明的读取面。每项先在 one 根解析，再在 A03 仓根解析（清单两种写法都允许）；
 * 目录递归、文件取自身。返回 { files, deadTargets }。
 */
export function expandReadTargets({ oneRoot, a03Root, targets }) {
    const files = [];
    const deadTargets = [];
    for (const raw of targets ?? []) {
        const viaOne = walkTs(resolve(oneRoot, raw));
        const viaA03 = viaOne === null ? walkTs(resolve(a03Root, raw)) : null;
        if (viaOne !== null) files.push(...viaOne);
        else if (viaA03 !== null) files.push(...viaA03);
        else deadTargets.push(raw);
    }
    return { files: [...new Set(files)].sort(), deadTargets };
}

/**
 * 纯判据：接内存树 + 清单，返回 { criteria, domains, failClosed }。
 * 拆成纯函数是为了让 --selftest 完全脱栈地跑正反例。
 * `readFiles(targets)` 由调用方注入（夹具给 Map<路径, 文本>，真树给磁盘读取）——
 * 判据 B/E 必须留在纯函数里，否则自测测不到它们（把 IO 判定塞进 CLI 层 = 无覆盖的判据）。
 */
export function judge({ manifest, domainFiles, messagesDirExists, consumerExists = () => true, readFiles = () => [] }) {
    const criteria = [];

    // D 扫描根必须是目录（禁止把路径硬编码成单个 *.ts）
    const badRoots = (manifest.scanRoots ?? []).filter((r) => /\.ts$/.test(String(r)));
    criteria.push({
        id: "D",
        name: "清单扫描根必须是目录（禁止硬编码单个 .ts）",
        pass: badRoots.length === 0,
        findings: badRoots.map((r) => ({ path: String(r) })),
    });

    // C 扫描面自证（先算；红即 fail-closed，不再判 A/B/E）
    const structural = [];
    if (!messagesDirExists) structural.push({ path: MESSAGES_SCAN_ROOT, why: "目录不存在" });
    if (messagesDirExists && domainFiles.length === 0)
        structural.push({ path: MESSAGES_SCAN_ROOT, why: "递归扫到 0 个 .ts（根本没扫到东西，不是扫到 0 条命中）" });
    if ((manifest.domains ?? []).length === 0) structural.push({ path: "(manifest)", why: "清单没有登记任何域单元" });
    if ((manifest.consumers ?? []).length === 0) structural.push({ path: "(manifest)", why: "清单没有登记任何消费方" });
    criteria.push({
        id: "C",
        name: "扫描面自证（抽取为空即红，不当全绿）",
        pass: structural.length === 0,
        findings: structural,
    });
    if (structural.length > 0 || badRoots.length > 0) return { criteria, domains: domainFiles, failClosed: true };

    // A 域集合双向一致
    const onDisk = new Set(domainFiles);
    const declared = new Set(manifest.domains.map((d) => d.id));
    const unregistered = [...onDisk].filter((id) => !declared.has(id)).sort();
    const staleDeclared = [...declared].filter((id) => !onDisk.has(id)).sort();
    criteria.push({
        id: "A",
        name: "messages/** 域单元与清单双向一致",
        pass: unregistered.length === 0 && staleDeclared.length === 0,
        findings: [
            ...unregistered.map((id) => ({ id, why: "盘上有、清单没登记 ⇒ 新增域文件未登记消费方" })),
            ...staleDeclared.map((id) => ({ id, why: "清单登记了、盘上不存在 ⇒ 清单已腐烂" })),
        ],
    });

    // B 消费方路径必须存在
    const deadConsumers = (manifest.consumers ?? [])
        .filter((c) => !c.path || !consumerExists(c.path))
        .map((c) => ({ id: c.id ?? "(no id)", path: c.path || "(空路径)" }));
    criteria.push({
        id: "B",
        name: "清单登记的消费方文件必须存在",
        pass: deadConsumers.length === 0,
        findings: deadConsumers,
    });

    // E 消费方的读取面必须仍能取到它依赖的锚点键
    const staleReads = [];
    for (const consumer of manifest.consumers ?? []) {
        if (!consumer.keyHint) {
            staleReads.push({ id: consumer.id ?? "(no id)", why: "未声明 keyHint ⇒ 无法证明它读得到东西" });
            continue;
        }
        const { files, deadTargets } = expandReadTargetsFor(consumer, readFiles);
        if (deadTargets.length > 0)
            staleReads.push({ id: consumer.id, why: "读取面不存在：" + deadTargets.join(", ") });
        if (files.length === 0) {
            staleReads.push({ id: consumer.id, why: "读取面展开后 0 个文件（没扫到东西）" });
            continue;
        }
        const hit = files.some((f) => f.text.includes(consumer.keyHint));
        if (!hit)
            staleReads.push({
                id: consumer.id,
                why: `锚点键 "${consumer.keyHint}" 在它声明的读取面里 0 命中（面已过期/键已搬走）`,
                readTargets: (consumer.readTargets ?? []).join(", "),
                filesScanned: files.length,
            });
    }
    criteria.push({
        id: "E",
        name: "消费方读取面必须仍能取到锚点键（防「盯着被搬空的旧入口」）",
        pass: staleReads.length === 0,
        findings: staleReads,
    });

    return { criteria, domains: domainFiles, failClosed: false };
}

/** judge() 内部用：把 readFiles(targets) 归一成 [{path,text}]。 */
function expandReadTargetsFor(consumer, readFiles) {
    const listed = readFiles(consumer.readTargets ?? []) ?? [];
    const files = listed.filter((f) => typeof f?.text === "string");
    const deadTargets = listed.filter((f) => f && typeof f.text !== "string" && f.dead).map((f) => f.path);
    return { files, deadTargets };
}

function parseArgs(argv) {
    const opts = { json: false, selftest: false, root: ONE_ROOT, manifest: DEFAULT_MANIFEST };
    for (let i = 0; i < argv.length; i += 1) {
        const a = argv[i];
        if (a === "--json") opts.json = true;
        else if (a === "--selftest") opts.selftest = true;
        else if (a === "--root") opts.root = resolve(String(argv[++i] ?? ""));
        else if (a.startsWith("--root=")) opts.root = resolve(a.slice(7));
        else if (a === "--manifest") opts.manifest = resolve(String(argv[++i] ?? ""));
        else if (a.startsWith("--manifest=")) opts.manifest = resolve(a.slice(11));
        else if (a === "--help" || a === "-h") opts.help = true;
        else return { error: "未知参数：" + a };
    }
    return opts;
}

/** 内存夹具（--selftest）：9 例，覆盖五条判据的正反分支 + 子目录递归。 */
function selftest() {
    const rows = [];
    const check = (name, pass, detail) => rows.push({ name, pass, detail });
    const baseManifest = () => ({
        scanRoots: [MESSAGES_SCAN_ROOT],
        domains: [{ id: "workspace", consumers: ["cp-session-title"] }, { id: "settings", consumers: ["i18n-scan"] }],
        consumers: [
            { id: "cp-session-title", path: "A.java", readTargets: ["messages"], keyHint: "sessionDefaultTitle" },
            { id: "i18n-scan", path: "B.mjs", readTargets: ["messages"], keyHint: "workspace" },
        ],
    });
    /** 夹具的读取面：messages 目录 = 两个域文件的文本。 */
    const readFilesFor = (texts) => (targets) => {
        const t = targets.join("|");
        if (t.includes("gone")) return [{ path: "gone", dead: true }];
        if (t.includes("empty")) return [];
        return Object.entries(texts).map(([path, text]) => ({ path, text }));
    };
    const goodTexts = { workspace: 'sessionDefaultTitle: "x"', settings: 'workspace: { a: "b" }' };
    /**
     * 夹具默认必须注入 consumerExists：`judge` 的默认值是 `() => true`（真树侧由 CLI 注入 existsSync），
     * 不注入就等于夹具自己把判据 B 短路掉 —— 第一次跑 T8 正是这样假绿的（B findings 空）。
     */
    const filesExist = (manifest) => {
        const known = new Set((manifest.consumers ?? []).map((c) => c.path).filter(Boolean));
        return (p) => known.has(p) && p !== "gone.java";
    };
    const baseCall = (over = {}) => {
        const manifest = over.manifest ?? baseManifest();
        return judge({
            manifest,
            domainFiles: ["workspace", "settings"],
            messagesDirExists: true,
            readFiles: readFilesFor(goodTexts),
            consumerExists: filesExist(manifest),
            ...over,
            manifest,
        });
    };

    const clean = baseCall();
    check("T1 清单完整 ⇒ 全绿且非 fail-closed", clean.failClosed === false && clean.criteria.every((c) => c.pass), clean.criteria.map((c) => c.id + ":" + c.pass).join(","));

    const added = baseCall({ domainFiles: ["workspace", "settings", "brandNew"] });
    const a1 = added.criteria.find((c) => c.id === "A");
    check("T2 新增域文件不登记 ⇒ A 红并指名", !a1.pass && a1.findings.some((f) => f.id === "brandNew"), JSON.stringify(a1.findings));

    const stale = baseCall({ domainFiles: ["workspace"] });
    const a2 = stale.criteria.find((c) => c.id === "A");
    check("T3 清单登记了盘上不存在的域 ⇒ A 红（腐烂）", !a2.pass && a2.findings.some((f) => f.id === "settings"), JSON.stringify(a2.findings));

    const nested = baseCall({ domainFiles: ["workspace", "settings/general"] });
    const a3 = nested.criteria.find((c) => c.id === "A");
    check("T4 域文件改成子目录 messages/settings/general.ts ⇒ 仍被扫到并判为未登记", !a3.pass && a3.findings.some((f) => f.id === "settings/general"), JSON.stringify(a3.findings));

    const empty = baseCall({ domainFiles: [] });
    check("T5 messages 全空 ⇒ C 红且 fail-closed", empty.failClosed === true && !empty.criteria.find((c) => c.id === "C").pass, JSON.stringify(empty.criteria.find((c) => c.id === "C").findings));

    const missingDir = baseCall({ domainFiles: [], messagesDirExists: false });
    check("T6 messages 目录不存在 ⇒ C 红且 fail-closed", missingDir.failClosed === true, JSON.stringify(missingDir.criteria.find((c) => c.id === "C").findings));

    const hardCoded = baseCall({
        manifest: { ...baseManifest(), scanRoots: ["packages/ui/src/i18n/messages/workspace.ts"] },
    });
    check("T7 扫描根写成单个 .ts ⇒ D 红且 fail-closed", hardCoded.failClosed === true && !hardCoded.criteria.find((c) => c.id === "D").pass, JSON.stringify(hardCoded.criteria.find((c) => c.id === "D").findings));

    const mDead = baseManifest();
    mDead.consumers = [{ ...mDead.consumers[0], path: "gone.java" }, mDead.consumers[1]];
    const deadB = baseCall({ manifest: mDead });
    const b8 = deadB.criteria.find((c) => c.id === "B");
    check("T8 登记的消费方路径盘上不存在 ⇒ B 红并指名", !b8.pass && b8.findings.some((f) => f.id === "cp-session-title"), JSON.stringify(b8.findings));

    // E：消费方只读聚合入口（task-1027 后的真实形态）⇒ 锚点键取不到 ⇒ 必须红
    const mStaleRead = baseManifest();
    mStaleRead.consumers = [{ id: "cp-session-title", path: "A.java", readTargets: ["index-only"], keyHint: "sessionDefaultTitle" }];
    const staleE = judge({
        manifest: mStaleRead,
        domainFiles: ["workspace"],
        messagesDirExists: true,
        readFiles: () => [{ path: "index-only.ts", text: 'export const messages = { "zh-CN": { workspace: workspaceMessages } };' }],
    });
    const e9 = staleE.criteria.find((c) => c.id === "E");
    check("T9 消费方仍读被搬空的旧入口 ⇒ E 红（A 此时恒绿，只有 E 抓得到）", !e9.pass && e9.findings.some((f) => f.id === "cp-session-title"), JSON.stringify(e9.findings));

    // E：读取面展开后一个文件都没有 ⇒ 红（不是「命中 0 条所以绿」）
    const mEmptyTargets = baseManifest();
    mEmptyTargets.consumers = [{ id: "cp-session-title", path: "A.java", readTargets: ["empty"], keyHint: "sessionDefaultTitle" }];
    const emptyTargets = baseCall({ manifest: mEmptyTargets });
    const e10 = emptyTargets.criteria.find((c) => c.id === "E");
    check("T10 读取面展开后 0 个文件 ⇒ E 红（没扫到 ≠ 扫到 0 条）", !e10.pass, JSON.stringify(e10.findings));

    return rows;
}

function main() {
    const opts = parseArgs(process.argv.slice(2));
    if (opts.error) {
        process.stderr.write("[check-i18n-consumers] " + opts.error + "\n");
        process.stderr.write("用法：node check-i18n-consumers.mjs [--json] [--selftest] [--root <one 根>] [--manifest <path>]\n");
        return EXIT.STRUCTURE;
    }
    if (opts.help) {
        process.stdout.write("用法：node check-i18n-consumers.mjs [--json] [--selftest] [--root <one 根>] [--manifest <path>]\n");
        process.stdout.write("退出码：0 全绿 / 1 A、B、E 红项 / 2 结构错误（含扫描面为空 ⇒ fail-closed）\n");
        return EXIT.OK;
    }
    if (opts.selftest) {
        const rows = selftest();
        const bad = rows.filter((r) => !r.pass);
        for (const r of rows) process.stdout.write(`${r.pass ? " PASS" : " FAIL"} ${r.name}${r.pass ? "" : " ⇒ " + r.detail}\n`);
        process.stdout.write(`[check-i18n-consumers] selftest ${rows.length - bad.length}/${rows.length} PASS\n`);
        return bad.length === 0 ? EXIT.OK : EXIT.RED;
    }

    let manifest;
    try {
        manifest = JSON.parse(readFileSync(opts.manifest, "utf8"));
    } catch (error) {
        process.stderr.write(`[check-i18n-consumers] 读不到清单 ${opts.manifest}：${error.message}\n`);
        return EXIT.STRUCTURE;
    }

    const a03Root = join(opts.root, "A03-xihe");
    if (!existsSync(a03Root)) {
        process.stderr.write("[check-i18n-consumers] E_TREE: A03 仓根不存在 " + a03Root + "\n");
        return EXIT.STRUCTURE;
    }
    const messagesDir = join(a03Root, MESSAGES_SCAN_ROOT);
    const abs = walkTs(messagesDir);
    const domainFiles = abs === null ? [] : abs.map((p) => domainId(p, messagesDir));

    const consumerExists = (p) => existsSync(resolve(opts.root, p)) || existsSync(resolve(a03Root, p));
    // E 的读取面：真树按磁盘展开（目录递归 / 文件取自身）
    const readFiles = (targets) => {
        const { files, deadTargets } = expandReadTargets({ oneRoot: opts.root, a03Root, targets });
        const rows = files.map((f) => {
            try {
                return { path: relative(opts.root, f).split(sep).join("/"), text: readFileSync(f, "utf8") };
            } catch {
                return { path: f, dead: true };
            }
        });
        return [...rows, ...deadTargets.map((p) => ({ path: p, dead: true }))];
    };

    const result = judge({ manifest, domainFiles, messagesDirExists: abs !== null, consumerExists, readFiles });

    if (opts.json) {
        process.stdout.write(
            JSON.stringify({ root: opts.root, domains: result.domains, failClosed: result.failClosed, criteria: result.criteria }, null, 2) + "\n",
        );
    } else {
        process.stdout.write(`[check-i18n-consumers] 树口径：${a03Root}\n`);
        process.stdout.write(`[check-i18n-consumers] messages/** 递归扫到 ${result.domains.length} 个域单元；清单 ${manifest.domains?.length ?? 0} 条 / 消费方 ${manifest.consumers?.length ?? 0} 个\n`);
        for (const c of result.criteria) {
            process.stdout.write(`${c.pass ? " PASS" : " FAIL"} ${c.id} ${c.name}\n`);
            for (const f of c.findings.slice(0, 20)) process.stdout.write(`        ${JSON.stringify(f)}\n`);
            if (c.findings.length > 20) process.stdout.write(`        …另 ${c.findings.length - 20} 条\n`);
        }
    }

    if (result.failClosed) {
        if (!opts.json) process.stderr.write("[check-i18n-consumers] 结构红 ⇒ exit 2（fail-closed，不当全绿）\n");
        return EXIT.STRUCTURE;
    }
    const red = result.criteria.filter((c) => !c.pass);
    if (!opts.json) process.stdout.write(`[check-i18n-consumers] 红项 ${red.length} 条\n`);
    return red.length === 0 ? EXIT.OK : EXIT.RED;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
    process.exit(main());
}
