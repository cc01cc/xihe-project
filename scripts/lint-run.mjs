#!/usr/bin/env node
// task-33（Lead 2026-11-18 裁）：mise lint 的 keep-going 聚合执行器 —— **免窗预备件**。
// 方案档：one/internal/A03-xihe/evidence/2026-11-18-mise-lint-keepgoing/README.md §4.2。
//
// 为什么需要它（实测，非推测）：mise 的并行 depends **首个失败即中止**。现行 mise run lint
// 在 30 门里只起 12 门、只完成 5 门、**18 门从未开始**，墙钟 3.25 s 自杀；中止时 mise 还会
// 打出「process could not be terminated」把在跑的门连带杀。被跳过的 18 门含 check:types
// （A03-xihe/AGENTS.md 明文「每个 verify 窗必跑」）、check:commit-msg、check:trace、
// check:md-tables、check:ports —— 而 mise 只报「N 个 task failed」，**不报「我跳过了哪些」**。
// 这正是 D-1457-S1「被并行 depends 首个失败掐掉」与 D-1074「门是绿的但没在守」同族。
//
// 怎么治（复用成熟机制，**零复制**，不自造第二套聚合语义）：
//   ① 委托 mise 自己的 --continue-on-error（-c）恒跑完所有门、jobs=4 控并发、逐门报退出；
//   ② 退出码聚合与逐门退出解析**直接 import validate-run.mjs 的 aggregateExit / parseTaskExits**
//      （task-176 已实装并在产线跑），不在本文件重写 2 > 1 > 0；
//   ③ 多任务分隔符必须 ::: （写空格会被当成「第一个 task + 其余作参数」⇒ 只跑首门就结束，
//      坑同 validate-run.mjs:79-80）。
//
// 接线状态（重要）：**本文件当前无人引用** —— mise.toml 一字节未改（改 [tasks.lint] 的
// depends/run 属 T2 窗口类，见方案档 §4.1）。落地顺序按 l2-window-protocol §22.2 表 C
// 「工具脚本本身可直提，但它的接入点（mise/.github）属表 B ⇒ 拆成两条提交」：
//   本卡（task-33，免窗）＝ 只落这个 runner；
//   task-30（W2 窗内）＝ 把 [tasks.lint] 的 depends 整行换成 run = "node scripts/lint-run.mjs"。
// ⇒ 本文件此刻是**零行为变化**的：没有任何入口调用它，改动不影响现行 mise run lint。
//
// 跑法：node scripts/lint-run.mjs                # 跑全部门（keep-going）+ 逐门 PASS/FAIL 表（门数随 LINT_GATES 变，以 --list 为准）
//       node scripts/lint-run.mjs --selftest     # 纯函数自检（不碰真实门）
//       node scripts/lint-run.mjs --list         # 只打印门清单（供与 mise.toml depends 对账）
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

// 零复制复用：validate-run.mjs 的聚合口径与逐门退出解析（:46 / :68，均已 export）。
import { aggregateExit, parseTaskExits } from "./validate-run.mjs";

const ROOT = fileURLToPath(new URL("..", import.meta.url));

/**
 * 门清单**唯一真源** = `packages/devkit-core/gates.registry.json`（task-1146）。
 *
 * 迁移前的 54 个门名硬编码在本文件里，与真实执行文件没有任何机器可读关联：改名/删脚本时
 * `--list` 照常输出，只有运行时才红。现在：
 *   - 门 id、mode、executor、mise 定义文件全部来自 registry；
 *   - `--list` 行数 = registry 条目数 + 1（汇总行），`--list --json` 输出机器可消费数组；
 *   - 孤儿双向检查：registry 指向不存在的 executor ⇒ 红；磁盘 check*.mjs 未登记 ⇒ 红；
 *   - `[tasks.lint].depends` 必须与 registry.preGates 完全一致（防同一门被执行两次）。
 *
 * 新增门只改 registry（外加对应的 mise 任务定义），不再改本文件。
 * ⚠️ 有产物依赖的门**不得**加进 registry.gates（方案档 §6 反例保护）：
 *   check:api-docs（消费 gen:api-docs 产物，先写后查）、check:mock-baseline（需新鲜报告）。
 */
const REGISTRY_REL = "packages/devkit-core/gates.registry.json";
const REGISTRY_PATH = path.join(ROOT, REGISTRY_REL);
const MISE_TOML_PATH = path.join(ROOT, "mise.toml");
const WORKSPACE_ROOT = path.resolve(ROOT, "..");
const EXECUTOR_KINDS = Object.freeze(["script", "package-script", "tool"]);
const GATE_MODES = Object.freeze(["enforce", "report-only"]);

export function readRegistry(file = REGISTRY_PATH) {
    return JSON.parse(fs.readFileSync(file, "utf8"));
}

function checkExecutor(where, ex, root) {
    const problems = [];
    if (!ex || typeof ex !== "object") return [where + ".executor 缺失"];
    if (!EXECUTOR_KINDS.includes(ex.kind)) {
        problems.push(where + ".executor.kind 非法：" + JSON.stringify(ex.kind) + "（只允许 " + EXECUTOR_KINDS.join(" / ") + "）");
    }
    if (typeof ex.file !== "string" || !ex.file.trim()) {
        problems.push(where + ".executor.file 缺失");
        return problems;
    }
    const abs = path.resolve(root, ex.file);
    if (!fs.existsSync(abs)) {
        problems.push(where + " 的 executor.file 不存在：" + ex.file);
        return problems;
    }
    if (ex.kind === "package-script") {
        let pkg;
        try {
            pkg = JSON.parse(fs.readFileSync(abs, "utf8"));
        } catch {
            problems.push(where + " 的 executor.file 不是合法 JSON：" + ex.file);
            return problems;
        }
        const scripts = (pkg && pkg.scripts) || {};
        for (const name of ex.args || []) {
            if (!scripts[name]) problems.push(where + " 的 package 脚本不存在：" + ex.file + "#" + name);
        }
    }
    return problems;
}

/**
 * registry 结构性校验（schema / id 唯一 / mode 枚举 / executor 可解析 / preGates 不重复执行）。
 * executor.file 与 owner 同口径：一律相对 **one 工作区根**（registry.meta.pathBase）。
 */
export function registryProblems(reg, { workspaceRoot = WORKSPACE_ROOT } = {}) {
    if (!reg || typeof reg !== "object" || Array.isArray(reg)) return ["registry 不是对象"];
    const problems = [];
    if (reg.schema !== "devkit-gates/2") problems.push("schema 必须是 devkit-gates/2，实际 " + JSON.stringify(reg.schema));
    const gates = Array.isArray(reg.gates) ? reg.gates : null;
    if (!gates) return problems.concat("gates 必须是数组");
    if (gates.length === 0) problems.push("gates 为空（空清单不允许冒充绿）");
    const seen = new Set();
    for (let i = 0; i < gates.length; i += 1) {
        const g = gates[i] || {};
        const at = "gates[" + i + "]";
        if (typeof g.id !== "string" || !g.id.trim()) problems.push(at + ".id 缺失");
        else if (seen.has(g.id)) problems.push(at + ".id 重复：" + g.id);
        else seen.add(g.id);
        if (!GATE_MODES.includes(g.mode)) {
            problems.push(at + "(" + g.id + ").mode 非法：" + JSON.stringify(g.mode) + "（只允许 " + GATE_MODES.join(" / ") + "）");
        }
        problems.push(...checkExecutor(at + "(" + g.id + ")", g.executor, workspaceRoot));
    }
    for (const g of reg.localGates || []) problems.push(...checkExecutor("localGates(" + g.id + ")", g.executor, workspaceRoot));
    const pre = reg.preGates || [];
    if (!Array.isArray(pre)) problems.push("preGates 必须是数组");
    for (const id of pre) if (seen.has(id)) problems.push("preGates 里的 " + id + " 同时出现在 gates ⇒ 会被执行两次");
    if (!reg.scan || !Array.isArray(reg.scan.dirs) || reg.scan.dirs.length === 0) problems.push("scan.dirs 必须是非空数组");
    return problems;
}

/**
 * 取包含 idx 的**同行**字符串字面量（返回去引号后的文本与其起始下标）；拿不到 ⇒ null。
 * task-1282：判「某个 .mjs 字符串是不是 import 说明符」需要知道引号边界，
 * 否则会把 `// 详见 check-x.mjs` 这种裸提及当成调用（同 `check-test-global-state.mjs:81` 的教训）。
 */
function literalAt(line, idx) {
    let q = null;
    let start = -1;
    for (let i = 0; i < line.length; i += 1) {
        const c = line[i];
        if (q) {
            if (c === "\\") { i += 1; continue; }
            if (c === q) {
                if (idx > start && idx < i) return { text: line.slice(start + 1, i), start };
                q = null;
                continue;
            }
            continue;
        }
        if (c === "'" || c === '"' || c === "`") { q = c; start = i; }
    }
    if (q && idx > start) return { text: line.slice(start + 1), start };
    return null;
}

/**
 * 「一句 import 的左邻动词」——与 task-1270 的 `audit-gate-executors.mjs:427` **同一组正则**，
 * 两处判据必须一致（卡面要求 3）：同一语义在两个工具里一个修了一个没修，就是本轮 P0 的成因。
 */
const IMPORT_HEADS = [/\bfrom\s*$/u, /\brequire\s*\(\s*$/u, /\bimport\s*\(\s*$/u, /\bimport\s+$/u];

/**
 * 该文件的正文里是否**真的 import 了** `name`（basename 精确等于，不做 endsWith）。
 *
 * 三道闸全部沿用 task-1270 的口径，防把注释/文档里的字符串重新引进判据：
 *   ① 注释形状行（`*` / `/*` / `//` 开头）不算 —— 剥注释在含不平衡引号的夹具里会失步；
 *   ② 裸 `import type` 不算 —— 编译期整体擦除，不执行模块体；行内 `import { type X }` 照旧算；
 *   ③ 字符串左邻必须是 import 动词，且**按 basename 精确等于** ——
 *      `check-x.test.mjs`、`check-x-ext.mjs` 都不算 `check-x.mjs`。
 * 动态 `import("…")` 由 `import\s*\($` 覆盖。命中 ⇒ 返回命中行号（1 基），否则 null。
 */
export function importHostOf(file, name) {
    let text;
    try {
        text = fs.readFileSync(file, "utf8");
    } catch {
        return null;
    }
    const lines = text.split(/\r?\n/);
    for (let ln = 0; ln < lines.length; ln += 1) {
        const line = lines[ln];
        if (!line.includes(name)) continue;
        const head0 = line.trimStart();
        if (head0.startsWith("*") || head0.startsWith("/*") || head0.startsWith("//")) continue;
        if (/^\s*import\s+type\s/u.test(line)) continue;
        for (const m of line.matchAll(new RegExp(name.replace(/\./g, "\\."), "g"))) {
            const lit = literalAt(line, m.index);
            if (!lit) continue;
            const spec = lit.text.trim();
            if (spec.slice(spec.lastIndexOf("/") + 1) !== name) continue;
            if (IMPORT_HEADS.some((re) => re.test(line.slice(0, lit.start)))) return ln + 1;
            let decided = false;
            for (let back = ln - 1; back >= 0 && ln - back <= 2; back -= 1) {
                const prev = lines[back].trim();
                if (!prev) continue;
                decided = true;
                if (IMPORT_HEADS.some((re) => re.test(prev))) return ln + 1;
                break;
            }
            if (decided) continue;
        }
    }
    return null;
}

/**
 * 反向孤儿：scan.dirs 下的 check*.mjs 必须**被某道门执行**，否则要么登记为 executor、
 * 要么在 scan.exempt 里点名理由。
 *
 * task-1282 补第三类覆盖来源。改前「已被覆盖」只有两类：`executor.file` 与 `commands` 文本，
 * **完全不看 ESM import** ⇒ `check-length-gates.mjs:24` 用 import 把
 * `check-shrink-carriers.mjs` 导进来真跑，反向孤儿却查不到宿主，把一个在跑的门报成孤儿，
 * 并让聚合器在校验阶段 exit 1 ⇒ **56 道门一道都没跑**（P0）。
 * 这是 task-1270 在 `audit-gate-executors.mjs` 修过的同一漏洞的第二处。
 *
 * ⚠ 宿主集合必须是**全部** scan.dirs 下的脚本，而不只是「已登记 executor 文件」：
 * 被 import 的子门自己往往没有独立 mise 任务（这正是它成为反向孤儿的原因）。
 * 若只扫 executor 文件，`A import B`、`B import C` 时 C 会因 B 尚未覆盖而漏判（传递链断裂）。
 * 因此分两轮：先按登记/直接 import 定覆盖集，再对仍未覆盖者查「是否被任一已覆盖脚本 import」。
 *
 * 命中 import 复用 ⇒ 返回的 problem 列表里不含它，但**必须能解释为什么不报**（不许静默）：
 * 复用关系写进 `via`（第三返回值 / `--verbose` 输出），供人与门核对。
 */
export function reverseOrphans(reg, { workspaceRoot = WORKSPACE_ROOT, report = false } = {}) {
    const covered = new Set();
    const addBase = (f) => {
        if (typeof f === "string" && f.trim()) covered.add(path.basename(f));
    };
    // 宿主候选：登记 executor 的**实际路径**（executor.file 相对 one 根，与 registryProblems 同口径）
    const hostFiles = new Map();
    for (const g of [...(reg.gates || []), ...(reg.localGates || [])]) {
        const ef = g && g.executor && g.executor.file;
        addBase(ef);
        if (typeof ef === "string" && ef.trim()) {
            const base = path.basename(ef);
            if (/^check.*\.mjs$/.test(base) && !hostFiles.has(base)) {
                hostFiles.set(base, path.resolve(workspaceRoot, ef));
            }
        }
        for (const c of (g && g.commands) || []) {
            for (const m of String(c).matchAll(/([A-Za-z0-9_.-]+\.mjs)/g)) addBase(m[1]);
        }
    }
    const exempt = new Set((reg.scan && reg.scan.exempt ? reg.scan.exempt : []).map((e) => e && e.file));

    // 候选门脚本（scan.dirs 下的 check*.mjs，排除 *.test.mjs）与其绝对路径
    const candidates = [];
    const missingDirs = [];
    for (const dir of (reg.scan && reg.scan.dirs) || []) {
        const abs = path.resolve(workspaceRoot, dir);
        if (!fs.existsSync(abs)) {
            missingDirs.push(dir);
            continue;
        }
        for (const f of fs.readdirSync(abs)) {
            if (!/^check.*\.mjs$/.test(f) || f.endsWith(".test.mjs")) continue;
            candidates.push({ dir, file: f, abs: path.join(abs, f) });
        }
    }

    for (const c of candidates) if (!hostFiles.has(c.file)) hostFiles.set(c.file, c.abs);

    /** 在**已覆盖的宿主**里找 import 了 name 的那个（宿主必须自身可达，否则链是虚的）。 */
    const findHost = (name) => {
        for (const [host, abs] of hostFiles) {
            if (host === name) continue;
            if (!covered.has(host) && !exempt.has(host)) continue;
            const line = importHostOf(abs, name);
            if (line) return { host, line };
        }
        return null;
    };

    // 不动点循环：每轮把「被已覆盖脚本 import」的候选转为已覆盖，直到没有新增。
    // 为什么必须迭代而不是一遍扫：`A(登记) import B`、`B import C` 时，
    // 单遍扫描会因 B 当时还未覆盖而漏判 C（传递链断裂），把真在跑的子门报成孤儿 ——
    // 那正是本卡要修的失效形态，不能在修法里复活。
    // 每一次命中都写进 via：卡面要求「不许静默」，所以**任何**因 import 免报的门都要能报出宿主。
    const via = [];
    let grew = true;
    while (grew) {
        grew = false;
        for (const c of candidates) {
            if (covered.has(c.file) || exempt.has(c.file)) continue;
            const found = findHost(c.file);
            if (found) {
                covered.add(c.file);
                via.push({ file: c.file, dir: c.dir, host: found.host, line: found.line });
                grew = true;
            }
        }
    }

    const problems = missingDirs.map((d) => "scan.dirs 不存在：" + d);
    for (const c of candidates) {
        if (covered.has(c.file) || exempt.has(c.file)) continue;
        problems.push("反向孤儿：" + c.dir + "/" + c.file + " 既不是任何门的 executor、不被任何已覆盖脚本 import，也不在 scan.exempt（要么接线，要么在 registry 里点名理由）");
    }
    if (report) return { problems, via };
    return problems;
}

/** `[tasks.lint].depends` 必须与 registry.preGates 一致，且不得与 gates 重叠（否则同一门跑两遍）。 */
export function miseDependsProblems(reg, file = MISE_TOML_PATH) {
    if (!fs.existsSync(file)) return ["mise.toml 不存在：" + file];
    const text = fs.readFileSync(file, "utf8").replace(/\r/g, "");
    const i = text.indexOf("[tasks.lint]");
    if (i < 0) return ["mise.toml 里没有 [tasks.lint] 段"];
    const next = text.indexOf("\n[tasks.", i + 5);
    const block = next < 0 ? text.slice(i) : text.slice(i, next);
    const m = block.match(/^\s*depends\s*=\s*\[([\s\S]*?)\]/m);
    const depends = m ? [...m[1].matchAll(/"([^"]+)"/g)].map((x) => x[1]) : [];
    const pre = reg.preGates || [];
    const problems = [];
    if ([...depends].sort().join(",") !== [...pre].sort().join(",")) {
        problems.push("[tasks.lint].depends 与 registry.preGates 不一致：mise=[" + depends.join(", ") + "] registry=[" + pre.join(", ") + "]");
    }
    const gateIds = new Set((reg.gates || []).map((g) => g.id));
    for (const d of depends) {
        if (gateIds.has(d)) problems.push("[tasks.lint].depends 含聚合器内的门 " + d + " ⇒ 会被执行两次");
    }
    return problems;
}

/**
 * registry 校验总入口：结构 + 反向孤儿 + mise depends 对齐。
 *
 * `opts.report=true` ⇒ 返回 `{problems, via}`（`via` 是「经 import 复用而被覆盖」的清单）。
 * 默认仍返回纯数组，保持既有调用方与 selftest 的返回形状不变。
 * 之所以要把 `via` 透出来：task-1282 的「不许静默」要求的就是这里 ——
 * 只让门变绿、不告诉读者它为什么不再报，等于把校验器变成黑箱。
 */
export function registryAllProblems(reg, opts = {}) {
    const ro = reverseOrphans(reg, { ...opts, report: true });
    const problems = [
        ...registryProblems(reg, opts),
        ...ro.problems,
        ...miseDependsProblems(reg, opts.miseFile),
    ];
    return opts.report ? { problems, via: ro.via } : problems;
}

let REGISTRY = null;
let REGISTRY_ERROR = null;
try {
    REGISTRY = readRegistry();
} catch (error) {
    REGISTRY_ERROR = error;
}

/** 派生的 mise 门清单（顺序 = registry.gates 顺序）。空数组 ⇒ 调用方按用法错误 exit 2。 */
export const LINT_GATES = REGISTRY ? REGISTRY.gates.map((g) => g.id) : [];

/**
 * 组装 mise 参数。空清单 ⇒ null（调用方按用法错误 exit 2，**绝不返回绿**）。
 * ::: 与 -c 都是必需的：少了 -c 就回到首红中止，少了 ::: 就只跑第一门。
 */
export function buildMiseArgs(gates) {
    if (!Array.isArray(gates) || gates.length === 0) return null;
    return ["run", "-c", "-o", "prefix", ...gates.flatMap((g, i) => (i === 0 ? [g] : [":::", g]))];
}

/* ============================================================================
 * 本地门（task-1114）：不经 mise 的「进程内直跑」门。
 *
 * 为什么需要这条通道（[实测] 2026-11-25）：`task-board-gen --check` 是一道**真红门**
 * （当时 exit 1 `index-drift:lanes,laneQueues`），但 `rg` 在 `A03-xihe/mise.toml` 与
 * `internal/A03-xihe/scripts/gate-owner-registry.json` 两处**零命中** ⇒ 它从来没人跑，
 * 板就这样腐化了 3.7 天（92 卡 vs 实值 478、`sectionFreshness` 整段缺失、三处监控信号 unknown）。
 * 这正是 §3.2「门恒红且无人跑」；本卡的接法不能只写文档说「记得刷新」。
 *
 * 为什么不加进 `LINT_GATES`：那张表是 **mise 任务名**清单（`LINT_GATES` 会被 `buildMiseArgs`
 * 拼成 `mise run ...`，并作为 `xh-mise-jobs-readings.mjs` 的启动证据判据面）。本门没有 mise 任务
 * （`A03-xihe/mise.toml` 不在本卡写域，加任务属越权改动）⇒ 硬塞进去会让 mise 报
 * 「没有这个 task」而把整轮 lint 判红。所以走独立的本地门通道，判据与展示口径与 mise 门完全一致
 * （同一张汇总表、同一个 `aggregateExit`、同样逐门点名）。
 *
 * 约束：本地门**必须**是秒级的只读命令；有产物依赖或耗时的门不许加进来（同 `LINT_GATES` 的注释）。
 * ========================================================================== */
export const LOCAL_GATES = Object.freeze(
    (REGISTRY && REGISTRY.localGates ? REGISTRY.localGates : []).map((g) => ({
        name: g.id,
        cwdFromRoot: g.cwd || ".",
        // registry 的 executor.file 相对 one 根；本地门从 A03 根执行 ⇒ 转成 A03 根的相对路径。
        argv:
            g.executor && g.executor.kind === "script"
                ? [path.relative(ROOT, path.resolve(WORKSPACE_ROOT, g.executor.file)).replace(/\\/g, "/"), ...(g.executor.args || [])]
                : [],
        why: g.why || "",
    })),
);

/**
 * 「门自己跑不起来」的判据：这些是**环境/代码错误**（不是「判据不通过」），必须与判定失败分开记。
 * 实测必要（2026-11-25）：node 对 `MODULE_NOT_FOUND` / `SyntaxError` 都返回 exit 1，与本门
 * 「漂移 ⇒ 1」撞码 ⇒ 读表的人会把「门坏了」当成「板漂移」，反之亦然（§3.2「测不到 ≠ 没通过」）。
 */
const GATE_ERROR_SIGNS = /(Cannot find module|\bMODULE_NOT_FOUND\b|SyntaxError|ENOENT|EACCES|ERR_MODULE)/;

/**
 * 跑本地门。返回与 mise 门同形的 row 列表（`{name, exit}`）+ 逐门输出。
 * spawnSync 自身失败（找不到 node）⇒ 该门记 2（环境错误），**不冒充 0**（同 mise 通道口径）。
 */
export function runLocalGates({ root = ROOT, gates = LOCAL_GATES, spawn = spawnSync, nodeBin = process.execPath, log = (s) => process.stdout.write(s) } = {}) {
    const rows = [];
    for (const gate of gates) {
        const cwd = path.resolve(root, gate.cwdFromRoot ?? ".");
        const started = Date.now();
        const r = spawn(nodeBin, gate.argv, { cwd, encoding: "utf8", maxBuffer: 64 * 1024 * 1024, windowsHide: true });
        const elapsedMs = Date.now() - started;
        const out = (r.stdout ?? "") + (r.stderr ?? "");
        // 「门跑不起来」⇒ 2（环境/代码错误），与「判据不通过 ⇒ 1」分开。
        // 判据（[实测] 2026-11-25）：node 对 MODULE_NOT_FOUND / SyntaxError 都返回 1，与本门
        // 「板漂移 ⇒ 1」撞码；只看 exit 会把「门坏了」读成「板漂移」。两者都记 2 才是可操作的读数。
        const broken = Boolean(r.error) || GATE_ERROR_SIGNS.test(out);
        const exit = broken ? 2 : (r.status ?? 2);
        if (r.error) log(`[${gate.name}] 启动失败：${r.error.message}\n`);
        else
            log(
                `[${gate.name}] exit=${exit} (${elapsedMs}ms)${broken ? "  ⇒ 门本身跑不起来（环境/代码错误，非判据失败）" : ""}\n` +
                    `${out}${out.endsWith("\n") || out === "" ? "" : "\n"}`,
            );
        rows.push({ name: gate.name, exit, elapsedMs });
    }
    return rows;
}

/**
 * 子 mise 的环境：必须显式把计时打开（task-52 的修法本体）。
 * 实测单变量（同一条 `mise run -c -o prefix check:ports`，2026-11-19 05:0x 本机）：
 *   MISE_TASK_TIMINGS 未设 ⇒ 1 行 Finished in ｜ =1 ⇒ 1 行 ｜ =true ⇒ 1 行 ｜ =0 ⇒ **0 行**（整条计时消失，退出码不受影响）。
 * 而外层 `mise run lint` 给 task 子进程注入的正是 MISE_TASK_TIMINGS=0（直跑时该键根本不存在，
 * 嵌套时 env 里多出 9 个 MISE_* 键，这是唯一影响计时的一个）⇒ 「B 档只报 1/30」不是解析问题，是**上游按设计关掉了**，
 * 所以修在这里：调用方自己声明要计时，不指望上游默认值。
 */
export function childEnv(base = process.env) {
    return { ...base, MISE_TASK_TIMINGS: "1" };
}

/**
 * 逐门耗时（本文件新增，不是复制）：mise 的 -o prefix 会把每个 task 自己的
 * 「Finished in Xms / X.XXs」加上 [task] 前缀。上报率是既成事实（现行 28/30 上报），
 * 不上报不等于红 —— 表里以 exit 码为准；缺失分两种写法见 formatTable（未上报 / 无计时）。
 */
export function parseTaskTimings(output) {
    const ms = {};
    for (const line of output.split(/\r?\n/)) {
        const m = line.match(/^\[([^\]]+)\] Finished in ([0-9.]+)(ms|s)/);
        if (!m) continue;
        const v = Number(m[2]) * (m[3] === "s" ? 1000 : 1);
        if (ms[m[1]] === undefined || v > ms[m[1]]) ms[m[1]] = v;
    }
    return ms;
}

/** 逐门 PASS/FAIL 表（全量可见，不是只给聚合码）。 */
export function formatTable(rows, timings, gates, elapsedMs) {
    const lines = [];
    lines.push("════════ lint-gates 汇总（共 " + gates.length + " 门，keep-going，全部执行）════════");
    let reported = 0;
    // 「没报」和「测不到」是两件事，必须写成两个不同的词（同 task-58 的 skip ≠ 0 命中）：
    // 整通道一行 Finished in 都没有 ⇒ 上游把计时关了（测不到）；有行但这门缺 ⇒ 这门自己没报。
    // 两者都写光杆「—」就等于让读表的人替我们猜，历史事故是拿猜的结果当验收依据。
    const available = Object.keys(timings).length > 0;
    for (const row of rows) {
        const t = timings[row.name];
        if (t !== undefined) reported += 1;
        const cost = t !== undefined
            ? (t >= 1000 ? (t / 1000).toFixed(1) + "s" : Math.round(t) + "ms")
            : available ? "未上报" : "无计时";
        lines.push("  " + (row.exit === 0 ? "PASS" : "FAIL") + "  " + row.name.padEnd(26) + " exit=" + row.exit + "  " + cost);
    }
    lines.push(
        "  墙钟 " + (elapsedMs / 1000).toFixed(1) + "s ｜ 上报计时 " + reported + "/" + gates.length + " 门" +
        (available ? "" : " ⇒ **测不到**：子 mise 一行 Finished in 都没产（已按 task-52 强制 MISE_TASK_TIMINGS=1，仍无 ⇒ 上游行为又变了，别把这轮当「没有慢门」读）"),
    );
    return { text: lines.join("\n"), reported, available };
}

function runSelftest() {
    let fail = 0;
    const check = (ok, label, detail) => {
        console.log((ok ? "PASS  " : "FAIL  ") + label + (detail ? "  [" + detail + "]" : ""));
        if (!ok) fail += 1;
    };

    // ① 空清单不是绿：buildMiseArgs ⇒ null，执行侧 exit 2
    check(buildMiseArgs([]) === null, "空清单 ⇒ 不产出可执行参数");
    check(buildMiseArgs(undefined) === null, "缺清单 ⇒ 不产出可执行参数");

    // ② keep-going 的形态必须在参数里（少了 -c 就退回首红中止）
    const args = buildMiseArgs(["a", "b", "c"]);
    check(args.includes("-c"), "参数含 -c（continue-on-error）", args.join(" "));
    check(args.filter((x) => x === ":::").length === 2, "三门之间用 ::: 连接（不能用空格）");
    check(args[0] === "run", "首参是 run");

    // ③ 反向：合成一段「首门红、后门照跑」的 mise -c 输出 ⇒ 解析必须把后门列为绿（0）
    const synth = [
        "[lint:ui] Finished in 100ms",
        "[lint:agent] exited with status 1",
        "[check:types] Finished in 2.5s",
        "ERROR 1 task(s) failed:",
        "[lint:agent] exited with status 1",
    ].join("\n");
    const gateList = ["lint:ui", "lint:agent", "check:types", "check:ports"];
    const rows = parseTaskExits(synth, gateList);
    const byName = Object.fromEntries(rows.map((r) => [r.name, r.exit]));
    check(byName["lint:agent"] === 1, "首门红 ⇒ 记为 FAIL", "exit=" + byName["lint:agent"]);
    check(byName["check:types"] === 0, "首门红之后，后门仍算跑过且绿（未被短路）", "exit=" + byName["check:types"]);
    check(byName["check:ports"] === 0, "更后面的门也在表里（跑了几门=" + rows.length + "）");
    check(rows.length === gateList.length, "门清单里有几门就出几行（全量可见）", "rows=" + rows.length);

    // ④ 聚合口径来自 validate-run.mjs（同一实现，不复制）：2 > 1 > 0
    check(aggregateExit([0, 0]) === 0, "全绿 ⇒ 0");
    check(aggregateExit([1, 0]) === 1, "判定失败 ⇒ 1");
    check(aggregateExit([1, 2]) === 2, "环境/用法错误压过判定失败 ⇒ 2");

    // ④b task-128：多门同时红 ⇒ 仍把全部门列出、聚合非 0（keep-going 的验收两条）
    const twoRed = [
        "[lint:ui] exited with status 1",
        "[lint:agent] exited with status 1",
        "[check:types] Finished in 1.0s",
    ].join("\n");
    const rowsTwoRed = parseTaskExits(twoRed, ["lint:ui", "lint:agent", "check:types"]);
    check(rowsTwoRed.length === 3, "多门同时红：门清单里有几门就出几行（未被首红截断）", "rows=" + rowsTwoRed.length);
    check(rowsTwoRed.filter((r) => r.exit !== 0).length === 2, "多门同时红：两门都记为 FAIL");
    check(aggregateExit(rowsTwoRed.map((r) => r.exit)) === 1, "多门同时红：聚合仍是非 0 的 1（不是 0，也不是 2）");
    const allGreen = ["[a] Finished in 1ms", "[b] Finished in 2ms", "[c] Finished in 3ms"].join("\n");
    const rowsGreen = parseTaskExits(allGreen, ["a", "b", "c"]);
    check(rowsGreen.every((r) => r.exit === 0), "全绿：逐门 exit 都是 0", "rows=" + rowsGreen.length);
    check(aggregateExit(rowsGreen.map((r) => r.exit)) === 0, "全绿：聚合 exit 0");

    // ⑤ 耗时解析口径：缺失不等于 0
    const timings = parseTaskTimings(synth);
    check(timings["check:types"] === 2500, "Finished in 2.5s ⇒ 2500ms", String(timings["check:types"]));
    check(timings["lint:agent"] === undefined, "未上报耗时的门不记为 0（缺失≠绿）");

    // ⑥ 表必须把红门点名，且给出「其余门跑过了」的计数
    const t = formatTable(rows, timings, gateList, 1234);
    check(t.text.includes("FAIL  lint:agent"), "表里点名红门");
    check(t.text.includes("共 4 门"), "表里给出门总数");
    check(t.reported === 2, "上报计时数如实（2/4）", "reported=" + t.reported);

    // ⑦ 嵌套计时修法本体：childEnv 必须把上游关掉的计时重新声明为「要」
    const ce = childEnv({ MISE_TASK_TIMINGS: "0", PATH: "keep" });
    check(ce.MISE_TASK_TIMINGS === "1", "上游注入 =0 也强制成 1（B 档 1/30 的根因）", "got=" + ce.MISE_TASK_TIMINGS);
    check(ce.PATH === "keep", "其余环境原样继承，不重造 env");

    // ⑧ 两种缺失分开写：测不到 ≠ 没报（负例 = 老版一律写 —，读表人分不清）
    const none = formatTable(rows, {}, gateList, 1000);
    check(none.available === false, "整通道无计时 ⇒ available=false");
    check(none.text.includes("无计时") && none.text.includes("测不到"), "无计时写成「无计时 + 测不到」", none.text.split("\n").pop().slice(0, 40));
    const part = formatTable(rows, { "lint:ui": 100 }, gateList, 1000);
    check(part.available === true && part.text.includes("未上报"), "有能力但个别门缺 ⇒ 写「未上报」");
    check(!part.text.includes("无计时"), "有计时能力时不得冒充「测不到」");

    // ⑨ task-1114：本地门通道 —— 必须真的执行命令、exit 透传、且红门进聚合
    {
        // 桩「node」：按 argv 里的脚本名返回预设 exit（不触碰真实门）
        const fakeSpawn = (bin, argv) => {
            const name = argv[argv.length - 1] ?? "";
            const code = name === "--check" ? 1 : 0;
            return { status: code, stdout: `[stub] ${name} exit=${code}\n`, stderr: "", error: null, pid: 1, output: null, signal: null };
        };
        const fake = [{ name: "check:fixture-local", cwdFromRoot: "..", argv: ["--check"] }];
        const got = runLocalGates({ gates: fake, spawn: fakeSpawn, log: () => {} });
        check(got.length === 1 && got[0].name === "check:fixture-local", "本地门：逐门出 row 且沿用门名");
        check(got[0].exit === 1, "本地门：exit 原样透传（1 不得被改成 0）", "exit=" + got[0].exit);

        const spawnFail = () => ({ status: null, stdout: "", stderr: "", error: new Error("ENOENT"), pid: 0, output: null, signal: null });
        const broken = runLocalGates({ gates: fake, spawn: spawnFail, log: () => {} });
        check(broken[0].exit === 2, "本地门：spawn 失败 ⇒ 2（环境错误不冒充绿）", "exit=" + broken[0].exit);

        // 红门必须进聚合：本地红 + mise 全绿 ⇒ overall 仍非 0
        check(aggregateExit([1, 0]) === 1, "本地门红必须压过 mise 全绿（聚合口径与 mise 同源）");
        // task-1625：check:task-board 已随 D-1976 退役；本地门通道执行/透传/失败/聚合判据仍保留，
        // 只把「必须存在某道真实门」的反向锁删除，否则删门时 selftest 会阻止退役。
        check(
            LOCAL_GATES.every((g) => g.name !== "check:task-board" && !g.argv.some((a) => a.endsWith("task-board-gen.mjs"))),
            "LOCAL_GATES 不得复活已退役的 check:task-board（task-1625 / D-1976）",
            LOCAL_GATES.map((g) => `${g.name}:${g.argv.join(" ")}`).join(" | ") || "(empty)",
        );
    }

    // ⑩ task-1146：registry 是唯一门清单 —— 结构/单向孤儿/反向孤儿/mise 对齐四类都要有负例
    {
        check(REGISTRY !== null, "registry 可读", REGISTRY ? REGISTRY.gates.length + " gates" : String(REGISTRY_ERROR && REGISTRY_ERROR.message));
        check(Array.isArray(LINT_GATES) && LINT_GATES.length === REGISTRY.gates.length, "LINT_GATES 与 registry.gates 同长（派生而非硬编码）", LINT_GATES.length + "/" + REGISTRY.gates.length);
        check(miseDependsProblems(REGISTRY).length === 0, "mise [tasks.lint].depends 与 registry.preGates 一致", (REGISTRY.preGates || []).join(","));

        const clone = () => JSON.parse(JSON.stringify(REGISTRY));
        const badMode = clone();
        badMode.gates[0].mode = "off";
        check(registryProblems(badMode).some((p) => p.includes("mode 非法")), "非法 mode（off）⇒ 结构校验点名（不允许第四种模式）");

        const dup = clone();
        dup.gates.push(JSON.parse(JSON.stringify(dup.gates[0])));
        check(registryProblems(dup).some((p) => p.includes("id 重复")), "重复 id ⇒ 结构校验点名");

        const noExec = clone();
        noExec.gates[0].executor = { kind: "script", file: "scripts/__does_not_exist__.mjs", args: [] };
        check(registryProblems(noExec).some((p) => p.includes("executor.file 不存在")), "executor.file 不存在 ⇒ 结构校验点名（反证 A 的单元版）");

        const badPkg = clone();
        badPkg.gates.find((g) => g.id === "lint:ui").executor = { kind: "package-script", file: "A03-xihe/packages/ui/package.json", args: ["__no_such_script__"] };
        check(registryProblems(badPkg).some((p) => p.includes("package 脚本不存在")), "package-script 指向不存在的脚本 ⇒ 点名");

        // 反向孤儿：临时目录里放一个未登记的 check-__probe__.mjs ⇒ 必须点名；登记进 exempt 后回绿
        const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "lint-registry-"));
        fs.mkdirSync(path.join(tmp, "gates"), { recursive: true });
        fs.writeFileSync(path.join(tmp, "gates", "check-__probe__.mjs"), "// probe\n", "utf8");
        const probeReg = clone();
        probeReg.scan = { dirs: ["gates"], exempt: [] };
        const hit = reverseOrphans(probeReg, { workspaceRoot: tmp });
        check(hit.length === 1 && hit[0].includes("check-__probe__.mjs"), "反向孤儿：未登记 check-__probe__.mjs ⇒ 点名", hit.join(" | "));
        probeReg.scan.exempt = [{ file: "check-__probe__.mjs", reason: "selftest fixture" }];
        check(reverseOrphans(probeReg, { workspaceRoot: tmp }).length === 0, "反向孤儿：登记进 scan.exempt ⇒ 回绿");
        fs.writeFileSync(path.join(tmp, "gates", "check-__probe__.test.mjs"), "// test\n", "utf8");
        check(reverseOrphans(probeReg, { workspaceRoot: tmp }).length === 0, "反向孤儿：*.test.mjs 不算门（不误报）");
        fs.rmSync(tmp, { recursive: true, force: true });

        // ⑩-b task-1282：第三类覆盖来源（ESM import 复用）的四条判据。
        // 立卡原因：check-shrink-carriers 被 check-length-gates 用 import 真跑，
        // 但 reverseOrphans 只看 executor.file / commands，不看 import ⇒ 把在跑的门报成孤儿，
        // 聚合器在校验段 exit 1 ⇒ 57 门一道都没跑。task-1270 在 audit-gate-executors 修过同一漏洞，
        // 这里是第二处未修。四条里「无宿主 ⇒ 仍红」「注释不算」「传递链」缺一不可：
        // 少了它们，这条修复本身就会变成一个新的假绿门。
        {
            const mkTmp = () => fs.mkdtempSync(path.join(os.tmpdir(), "lint-import-"));
            const gateOf = (dir, name, body) => {
                fs.writeFileSync(path.join(dir, "gates", name), body, "utf8");
            };
            const regFor = (dirs, executorFile) => {
                const r = clone();
                r.scan = { dirs, exempt: [] };
                if (executorFile) {
                    r.gates = [{ id: "host-gate", mode: "enforce", category: "test", executor: { kind: "script", file: executorFile, args: [] } }];
                    r.localGates = [];
                }
                return r;
            };

            // (a) import 复用 ⇒ 覆盖，且必须能报出宿主与行号（不许静默）
            const t1 = mkTmp();
            fs.mkdirSync(path.join(t1, "gates"), { recursive: true });
            gateOf(t1, "check-host.mjs", 'import fs from "node:fs";\nimport { evaluate } from "./check-child.mjs";\nexport const run = () => evaluate(fs);\n');
            gateOf(t1, "check-child.mjs", "export const evaluate = () => 0;\n");
            const r1 = reverseOrphans(regFor(["gates"], "gates/check-host.mjs"), { workspaceRoot: t1, report: true });
            check(r1.problems.length === 0, "import 复用 ⇒ 子门不再报反向孤儿", r1.problems.join(" | "));
            check(
                r1.via.length === 1 && r1.via[0].file === "check-child.mjs" && r1.via[0].host === "check-host.mjs" && r1.via[0].line === 2,
                "import 复用必须报出宿主与行号（不许静默通过）",
                JSON.stringify(r1.via),
            );

            // (b) 无宿主 ⇒ 仍红（判据不放宽）
            const t2 = mkTmp();
            fs.mkdirSync(path.join(t2, "gates"), { recursive: true });
            gateOf(t2, "check-host.mjs", 'import fs from "node:fs";\nexport const run = () => fs;\n');
            gateOf(t2, "check-orphan.mjs", "export const evaluate = () => 0;\n");
            const r2 = reverseOrphans(regFor(["gates"], "gates/check-host.mjs"), { workspaceRoot: t2 });
            check(r2.length === 1 && r2[0].includes("check-orphan.mjs"), "无宿主 import ⇒ 仍报反向孤儿（判据未放宽）", r2.join(" | "));

            // (c) 注释掉的 import 不算宿主：否则「把宿主那句注释掉」会假装还在覆盖 = 新的假绿
            const t3 = mkTmp();
            fs.mkdirSync(path.join(t3, "gates"), { recursive: true });
            gateOf(t3, "check-host.mjs", 'import fs from "node:fs";\n// import { evaluate } from "./check-child.mjs";\nexport const run = () => fs;\n');
            gateOf(t3, "check-child.mjs", "export const evaluate = () => 0;\n");
            const r3 = reverseOrphans(regFor(["gates"], "gates/check-host.mjs"), { workspaceRoot: t3 });
            check(r3.length === 1 && r3[0].includes("check-child.mjs"), "注释里的 import 不算宿主 ⇒ 仍报孤儿", r3.join(" | "));

            // (d) 传递链 A(登记) → B → C 必须全部覆盖：单遍扫描会因 B 当时未覆盖而漏判 C
            const t4 = mkTmp();
            fs.mkdirSync(path.join(t4, "gates"), { recursive: true });
            gateOf(t4, "check-a.mjs", 'import { b } from "./check-b.mjs";\nexport const run = () => b;\n');
            gateOf(t4, "check-b.mjs", 'import { c } from "./check-c.mjs";\nexport const b = () => c;\n');
            gateOf(t4, "check-c.mjs", "export const c = () => 0;\n");
            const r4 = reverseOrphans(regFor(["gates"], "gates/check-a.mjs"), { workspaceRoot: t4, report: true });
            check(r4.problems.length === 0, "传递链 A→B→C ⇒ 全部覆盖（不动点迭代，非单遍）", r4.problems.join(" | "));

            // (e) basename 精确等于：check-child-extra.mjs 不得被当成 check-child.mjs 的宿主
            const t5 = mkTmp();
            fs.mkdirSync(path.join(t5, "gates"), { recursive: true });
            gateOf(t5, "check-host.mjs", 'import { x } from "./check-child-extra.mjs";\nexport const run = () => x;\n');
            gateOf(t5, "check-child.mjs", "export const evaluate = () => 0;\n");
            gateOf(t5, "check-child-extra.mjs", "export const x = () => 0;\n");
            const r5 = reverseOrphans(regFor(["gates"], "gates/check-host.mjs"), { workspaceRoot: t5 });
            check(r5.length === 1 && r5[0].includes("check-child.mjs"), "basename 精确等于：近似名不得当宿主", r5.join(" | "));

            for (const d of [t1, t2, t3, t4, t5]) fs.rmSync(d, { recursive: true, force: true });
        }

        // 负例必须真的与现行 `[tasks.lint].depends` 不同；现行 depends 为空时，把 preGates
        // 也置空就不再是漂移夹具（task-1625 复核时发现该断言已退化为恒 FAIL）。
        const preMiss = clone();
        preMiss.preGates = ["__selftest_pre_gate_probe__"];
        check(miseDependsProblems(preMiss).some((p) => p.includes("不一致")), "preGates 与 mise depends 漂移 ⇒ 点名");
        check(miseDependsProblems(REGISTRY).every((p) => !p.includes("两次")), "preGates 与 gates 无重叠（不被执行两次）");
    }

    console.log(fail === 0 ? "selftest: ALL PASS" : "selftest: " + fail + " FAIL");
    return fail === 0 ? 0 : 1;
}

function main(argv) {
    if (argv.includes("--selftest")) return runSelftest();

    // task-1146：registry 是唯一门清单。校验不通过 ⇒ 一律 exit 1 并点名，不跑半套。
    // 这也让 `--list` 成为双向孤儿检查的执行者：registry 指向不存在的 executor、
    // 或磁盘上多出未登记的 check*.mjs，都在这里红。
    let via = [];
    const problems = REGISTRY
        ? (() => {
            const r = registryAllProblems(REGISTRY, { report: true });
            via = r.via;
            return r.problems;
        })()
        : ["无法读取 registry：" + REGISTRY_PATH + (REGISTRY_ERROR ? "（" + REGISTRY_ERROR.message + "）" : "")];
    // 不许静默：被 import 复用而免报的门，一律打印宿主与行号（谁覆盖了谁，读者可自行复核）。
    for (const v of via) {
        console.log(`lint-run: ${v.dir}/${v.file} 经 ${v.host}:${v.line} import 复用（未登记为独立门，故不报反向孤儿）`);
    }
    if (problems.length) {
        for (const p of problems) console.error("lint-run: " + p);
        console.error("lint-run: registry 校验失败 " + problems.length + " 项 ⇒ exit 1（不冒充绿）");
        return 1;
    }

    if (argv.includes("--list")) {
        if (argv.includes("--json")) {
            // 机器可消费数组：id / mode / category / executor。
            console.log(
                JSON.stringify(
                    REGISTRY.gates.map((g) => ({ id: g.id, mode: g.mode, category: g.category, executor: g.executor })),
                    null,
                    2,
                ),
            );
            return 0;
        }
        console.log(REGISTRY.gates.map((g) => g.id).join("\n"));
        console.log(REGISTRY.gates.length + " gates");
        return 0;
    }

    const args = buildMiseArgs(LINT_GATES);
    if (args === null) {
        // 空清单绝不冒充绿（同 validate-run.mjs 的 fail-closed 方向）。
        console.error("lint-run: 门清单为空 ⇒ 无门可跑，按用法错误 exit 2（不是绿）");
        return 2;
    }

    // task-1114：本地门先跑（秒级、只读）。它们与 mise 门同表汇总、同 aggregateExit 口径。
    // 顺序用意：本地门最便宜，先跑能把「门本身坏了」在 40s 的 mise 之前就暴露出来。
    const localRows = runLocalGates();
    const localNames = LOCAL_GATES.map((g) => g.name);
    const started = Date.now();
    const result = spawnSync("mise", args, {
        cwd: ROOT,
        env: childEnv(),
        stdio: ["ignore", "pipe", "pipe"],
        encoding: "utf8",
        maxBuffer: 256 * 1024 * 1024,
        // task-923：接进 check:spawn-hide 后本门成为自己的受检站点。Windows 下缺省不抑制
        // ⇒ 每次 mise run lint 都会闪一个新控制台并抢焦点（Node 24：`!!options.windowsHide`）。
        windowsHide: true,
    });
    const elapsedMs = Date.now() - started;
    // spawnSync 自身失败（找不到 mise）⇒ 2，不冒充 0 通过（同 validate-run.mjs:61-62）。
    const phaseExit = result.error ? 2 : (result.status ?? 2);
    const output = (result.stdout ?? "") + (result.stderr ?? "");
    process.stdout.write(output);
    if (result.error) console.error("lint-run: mise 启动失败：" + result.error.message);

    const rows = parseTaskExits(output, LINT_GATES);
    const { text } = formatTable([...localRows.map((r) => ({ name: r.name, exit: r.exit })), ...rows], parseTaskTimings(output), [...localNames, ...LINT_GATES], elapsedMs);
    console.log("");
    console.log(text);

    const allGates = [...localNames, ...LINT_GATES];
    const allRows = [...localRows, ...rows];
    const overall = aggregateExit([aggregateExit(localRows.map((r) => r.exit)), phaseExit]);
    const reds = allRows.filter((r) => r.exit !== 0);
    console.log(
        overall === 0
            ? "  ⇒ " + allGates.length + " 门全绿"
            : "  ⇒ " +
              reds.length +
              " 门红（" +
              reds.map((r) => r.name + "=" + r.exit).join(", ") +
              "）；其余 " +
              (allGates.length - reds.length) +
              " 门本轮**确实跑过了**",
    );
    return overall;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    process.exit(main(process.argv.slice(2)));
}
