#!/usr/bin/env node
/**
 * tables.mts — 检查 Markdown 表格结构（GFM）
 *
 * 背景（2026-11-06 事故）：XH 台账曾在表头为 2 列的 `## 变更记录` 表里被追加了 3–4 列的 BL 行，
 * 且多处单元格内联代码里含未转义的 `|`（如 `` `(?:-|_)` ``、`` `following | detached` ``），
 * GFM 会把它们当列分隔符 ⇒ 整表错位、后续行退化成普通段落，页面渲染全乱。
 *
 * 用法：
 *   node packages/xhkit/src/checks/markdown/tables.mts             # 默认只扫 **git 跟踪**的 AGENTS.md / internal/**\/*.md / docs/**\/*.md / tools/**\/*.md / plans/**\/*.md（`plans/archive/` 除外）
 *   node packages/xhkit/src/checks/markdown/tables.mts <paths...>  # 指定文件或目录（**含 gitignored，一律照扫**；**不受排除面影响**）
 *   node packages/xhkit/src/checks/markdown/tables.mts --quiet     # 只压掉末尾汇总行
 *   node packages/xhkit/src/checks/markdown/tables.mts --json      # 结构化输出（{scope,enforce,scanned,problems,issues[]}）
 *   node packages/xhkit/src/checks/markdown/tables.mts --fix       # **机械转义**表格行 code span 内的裸 `|` ⇒ `\|`（幂等；**不改排除面**）
 *   node packages/xhkit/src/checks/markdown/tables.mts --enforce   # 显式阻断语义标记（判据不变：problems>0 ⇒ exit 1；SUGGEST 不阻断）
 *   node packages/xhkit/src/checks/markdown/tables.mts --selftest  # 检查器自测（正例 + 负例）
 * 退出码：0 无问题；1 有问题
 *
 * 2026-11-13（task-222）：默认面**加入 `tools/`**（此前只有 AGENTS.md/internal/docs ⇒ `tools/` 下的表格问题
 * 永远不会被本门看见；实测那 1 个 .md 的全仓唯一一处红是手工传路径才发现的）。`--enforce` 不改判据，
 * 它删掉的是「无 baseline，存量红，保持原样」这层许可：存量清到 0 之后，本门失败 = **新引入的问题**
 * （`D-1074`：开不了的门等于没有门）。
 *
 * 2026-11-13（task-235）：`plans/` **非归档面**加入默认面（清 0 后纳面：128 处 → 0 处，逐条处置见
 * `internal/A03-xihe/evidence/2026-11-13-md-tables-plans-surface/`）。`plans/archive/**` 走**排除面**而
 * 不是加白名单：排除面仍照扫、照报（汇总行 + `--json` 的 `excluded`），只是不计入 `problems` —— 因为
 * 那是历史归档（1021 处问题 / 327 文件，原文形态即证据，改写=篡改历史），纳入会让门**恒红**，恒红的
 * 信号等于没有信号（同 `D-1005 #4` 的救生包口径）。要审它请显式传路径：
 * `node packages/xhkit/src/checks/markdown/tables.mts plans/archive`（显式面不受排除影响）。
 *
 * 判据（2026-11-10 合并 task-110：并入 md-table-signals 的「逐行列数」判据，不建第二套门禁）：
 *   ① 单元格内联代码含未转义 `|`（含「列数巧合一致、内容错位」的情形 —— 那类只有本条能抓）
 *   ② 表格行缺少结尾 `|`
 *   ③ **逐行切分列数 ≠ 表头列数**：含**行首无 `|`** 的行（段落被粘进表格、整段被压成一行）
 *      —— 旧实现的表行只认 `^|`，这两类结构损坏会被整段跳过（2026-11-10 实证）。
 *
 * 默认域 = git 跟踪文件（2026-11-08 Lead 裁定）：私有/被忽略的镜像目录（`internal/new-api/`、
 * A01 的 `workspace/`）里也有 .md，但改了也提交不进去 ⇒ 让它们进计数就等于让全仓检查**永远红**；
 * 一个恒红的信号等于没有信号。
 * **fail-safe（宁可全红，不可假绿）**：git 不可用 / 不在仓库内 / `ls-files` 返回 0 个文件时
 * **退回全量 walk**——否则「扫 0 个文件 ⇒ 问题 0 处 ⇒ exit 0」本身就是一种恒绿假信号。
 *
 * 排除面（2026-11-12 task-291 / `D-1005 #4`，口径同 task-282 的 `md-emphasis`）：默认域里有一类
 * **不该被改**的存档面 —— `internal/A03-xihe/docs/evidence/tmp-rescue-<scope>/**` 是抢救出来的**原字节
 * 副本**（别人系统输出的会话转录），列数不符正是原文形态，**改它就等于改证据**。默认扫描面排除
 * 它，但**绝不静默**：汇总行打印 `排除面: <glob> ×N 文件（M 处问题未计入）`，`--json` 带
 * `excluded`。**显式传路径（位置参数）不受排除影响** —— 「排除 ≠ 删除/改」，`--path` 照扫是那条
 * 证据链的常驻入口。排除面清单只有 `EXCLUDE_SCOPES` 一处，每条带理由。
 *
 * 历史数字不可直接对比（2026-11-08）：本版补上了「表格数据行也要逐行受检」的覆盖洞，同仓红数
 * 由 8 处变 10 处是**变严所致**（新曝光 3 处真错），不是文档变差；同时消除了 2 处旧误报
 * （code span 内以 `\` 结尾的闭合反引号被当成转义 ⇒ span 永不闭合）。
 */
import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { tmpdir } from "node:os";
import { fileURLToPath } from "node:url";
import { parse } from "../../../../devkit-core/src/kernel/index.mts";

const CLI = parse(process.argv.slice(2), {
  strings: ["baseline", "baseline-inline", "write-baseline"],
  booleans: ["quiet", "json", "fix", "enforce", "selftest"],
});
const args = CLI.positionals;
const quiet = CLI.values.quiet === true;
const jsonOut = CLI.values.json === true;
const fixMode = CLI.values.fix === true;
const enforce = CLI.values.enforce === true;
const baselineArg = CLI.values.baseline === undefined ? "" : String(CLI.values.baseline);
const baselineInlineArg = CLI.values["baseline-inline"] === undefined ? "" : String(CLI.values["baseline-inline"]);
const writeBaselineArg = CLI.values["write-baseline"] === undefined ? "" : String(CLI.values["write-baseline"]);
const records = [];
// 统一出口：文本模式逐行打印（与原格式逐字一致），JSON 模式只收集。
const emit = (file, line, message, kind) => {
  records.push({ file, line, kind, message });
  if (!jsonOut) console.log(`${file}:${line} ${message}`);
};

const walk = (p, acc = []) => {
  const st = fs.statSync(p);
  if (st.isDirectory()) {
    for (const e of fs.readdirSync(p)) {
      if (e === "node_modules" || e === ".git" || e === "target") continue;
      walk(path.join(p, e), acc);
    }
  } else if (p.endsWith(".md")) acc.push(p);
  return acc;
};

// task-112（2026-11-20，接 task-104 / D-1843 的语料面注册制）：原先只覆盖 workspace 五根，
// 于是 research/（25 个 tracked .md）与各仓 spec/（A03-xihe / A08-xingshu / A11-telemetry /
// FB02-ember-works）天然出界、无任何结构门。登记面（A03-xihe/packages/devkit-core/gates.registry.json）
// 把这两类面点名之后按 LEAD 裁定「修门而非长期记账」补进来。新增根实测新增命中 2 处
// （research/blog-theme-study/argon-theme.md 两行列数不齐），已同批修复 ⇒ 问题 0 处。
// 缺任何一类都会让本门的分母假小 —— 加根时同步 devkit 的 gates 字段。
const DEFAULT_ROOTS = [
  "AGENTS.md",
  "internal",
  "docs",
  "tools",
  "plans",
  "research",
  "A03-xihe/spec",
  "A08-xingshu/spec",
  "A11-telemetry/spec",
  "FB02-ember-works/spec",
];
const fullWalk = (roots) => roots.filter((r) => fs.existsSync(r)).flatMap((r) => walk(r));

/**
 * 排除面（task-291 / `D-1005 #4`，口径与 `task-282` 的 `md-emphasis` 完全一致）。
 *
 * 三条不变式（改这里之前先读）：
 * 1. **只写一处**：清单只有本数组，每条**紧跟理由**；不许在别处再加第二份过滤；
 * 2. **只作用于默认扫描面**：过滤点在下面 `markExcluded()`，由默认两条分支（tracked / fallback-full）
 *    调用；**显式传路径一个都不排除** —— 显式路径是「我要审它」的意思；
 * 3. **不许静默**：汇总行打印 `排除面: <glob> ×N 文件（M 处问题未计入）`，`--json` 带 `excluded`。
 */
const EXCLUDE_SCOPES = [
  {
    glob: "internal/A03-xihe/docs/evidence/tmp-rescue-20261111/**",
    // task-291 / 281 分诊 C 档 6 处：`2026-11-11 .tmp 救生包`是**冻结的原字节副本**（Codex 会话转录 /
    // xh 预审工作副本，与正式归档面不同源）。列数不符正是原文形态（多格内容被压进 1 格 / 拼接表被压平），
    // **改写 = 伪造抢救记录**；而门若因此恒红，就会把「改写底稿」变成唯一变绿路径 ——
    // 一条会把人逼去做被禁止之事的门是负价值门。
    reason: "D-1005 #4：2026-11-11 .tmp 救生包 = 冻结的历史副本、非活文档（Codex 会话转录 / xh 预审工作副本，改写=伪造抢救记录）⇒ 不纳入表格结构门扫描面；边界：evidence/ 下我们自己写的分析报告不在此列，该修不该排除",
  },
  {
    glob: "plans/archive/**",
    // task-235（2026-11-13）单独判定：**历史归档不修、门也不计入**。理由三条 + 两条边界：
    // ① 它是「当时的事实」：归档 PLAN 的表格形态（多格被压进 1 格、拼接表被压平）就是历史证据，
    //    改写 = 篡改历史（与 D-1005 #4 同一判据）；
    // ② 实测 1021 处问题 / 327 文件（`plans/archive/` 下 7906 个跟踪 .md）⇒ 纳入即**恒红**，而恒红的
    //    门会把人逼去「改存档」或「绕过门」两条路（D-1074）；
    // ③ 归档面的收敛路径不是修表格，而是「归档 = 只读」，要修只能先解冻。
    // 边界 1：**排除 ≠ 看不见** —— 仍照扫、照报，进 `excluded`（汇总行**每次**打印 文件数/未计入问题数，
    //        不许静默；Lead 2026-11-13 收卡裁定，原文「排除面每次输出都必须照报文件数与问题数」）；
    // 边界 2：**显式传路径不受排除影响** —— 要审归档就 `node packages/xhkit/src/checks/markdown/tables.mts plans/archive`；
    //        `--fix` 同样拒改（存档副本不改写）；
    // 边界 3（Lead 2026-11-13 追加）：**将来若要纳面，必须先给出归档的收敛路径**，而且那不是
    //        「把 1021 处表格改绿」—— 那等于改历史证据。没有收敛路径之前，这里的判定不可被
    //        「历史清了就纳入」这类话推翻。
    reason: "task-235：plans/archive/** = 历史归档（1021 处问题 / 327 文件，原文形态即证据，改写=篡改历史）⇒ 不计入 problems；仍照扫照报（excluded），显式传路径可审、--fix 拒改",
  },
];

/** glob（相对 repo root，支持 `**` 与 `*`）→ 正则；仅供默认扫描面过滤用 */
const globToRegExp = (glob) => {
  const esc = glob
    .replace(/[.+^${}()|[\]\\]/g, "\\$&")
    .replaceAll("**", "\u0000")
    .replaceAll("*", "[^/]*")
    .replaceAll("\u0000", ".*");
  return new RegExp(`^${esc}$`);
};

/** 工作区根（排除面对照着它算相对路径；git 不可用时退回 cwd，与 fail-safe 同向） */
const REPO_ROOT = (() => {
  try {
    return execFileSync("git", ["rev-parse", "--show-toplevel"], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "ignore"],
      windowsHide: true,
    }).trim();
  } catch {
    return process.cwd();
  }
})();

/** 绝对/相对路径 → 工作区相对的 posix 路径（Windows 分隔符必须归一，否则 glob 永不命中） */
const relOf = (p) => path.relative(REPO_ROOT, path.resolve(p)).split(path.sep).join("/");

/** 该相对路径落在哪个排除 glob 里（未命中返回 null）；窗外的路径（`..` 开头）一律不排除 */
const excludeGlobOf = (relPath) => {
  if (relPath.startsWith("..")) return null;
  for (const scope of EXCLUDE_SCOPES) if (globToRegExp(scope.glob).test(relPath)) return scope.glob;
  return null;
};

// 默认域 = git 跟踪的 .md；显式传路径 ⇒ 一律扫（含 gitignored）。
// 返回 null 表示「git 不可用 / 非仓库 / 0 个跟踪文件」，调用方必须退回全量 walk（fail-safe）。
const gitTracked = () => {
  try {
    const out = execFileSync("git", ["ls-files", "-z", "--", ...DEFAULT_ROOTS], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "ignore"],
      maxBuffer: 64 * 1024 * 1024,
      windowsHide: true,
    });
    const md = out.split("\0").filter((f) => f.endsWith(".md") && fs.existsSync(f));
    return md.length ? md : null;
  } catch {
    return null;
  }
};

/** 被排除文件的相对路径 → 命中它的 glob（只有默认扫描面会填） */
const excludedByRel = new Map();
/** 每个排除 glob 的实测计数：文件数 / 未计入的问题数 / 未计入的建议数（供汇总行与 --json） */
const excludedStats = new Map(EXCLUDE_SCOPES.map((s) => [s.glob, { scope: s, files: 0, problems: 0, suggest: 0 }]));
/** 默认扫描面才调用：把落在排除面里的文件**标记**出来（不删不跳，后面按标记分流计数） */
const markExcluded = (list) => {
  for (const p of list) {
    const rel = relOf(p);
    const hit = excludeGlobOf(rel);
    if (!hit) continue;
    excludedByRel.set(rel, hit);
    excludedStats.get(hit).files++;
  }
};

let targets, skippedUntracked = 0, scope;
if (args.length) {
  targets = fullWalk(args);
  scope = "explicit"; // 显式路径 = 「我要审它」⇒ 排除面不生效（markExcluded 不调用）
} else {
  const tracked = gitTracked();
  if (tracked) {
    targets = tracked;
    // 注意：`跳过未跟踪` 用**排除前**的 tracked 数算，否则排除掉的 59 个会被错记成"未跟踪"
    skippedUntracked = fullWalk(DEFAULT_ROOTS).length - tracked.length;
    scope = "tracked";
  } else {
    targets = fullWalk(DEFAULT_ROOTS);
    scope = "fallback-full"; // git 不可用 / 非仓库 / 0 跟踪文件 ⇒ 宁红勿假绿
  }
  markExcluded(targets);
}

const pipes = (s) => s.split(/(?<!\\)\|/).length - 2; // 列数
// 代码跨度（code span）区间扫描：按 CommonMark 的反引号串配对（开/闭串长度相等）。
// 2026-11-08 修正：旧实现用「反引号奇偶计数 + 前一字符不是 `\`」判定，把 code span 内
// 以 `\` 结尾的内容（如 `H:\`）的**闭合反引号**当成被转义 ⇒ 该 span 永不闭合 ⇒ 该行后面
// 所有单元格分隔符都被误报成「代码内未转义 `|`」（`internal/A03-xihe/qa/2026-11-08.md:24`
// 实证误报 1 处）。反斜杠转义在 code span 内不生效（CommonMark），故 `\`` 在 span 内是
// 合法闭合串；只有 span **外**的 `\`` 才是字面反引号、不开启 span。
const codeSpans = (s) => {
  const spans = [];
  let i = 0;
  while (i < s.length) {
    if (s[i] !== "`" || s[i - 1] === "\\") { i++; continue; }
    let k = 0;
    while (s[i + k] === "`") k++;
    let j = i + k, close = -1;
    while (j < s.length) {
      if (s[j] !== "`") { j++; continue; }
      let m = 0;
      while (s[j + m] === "`") m++;
      if (m === k) { close = j; break; }
      j += m;
    }
    if (close === -1) { i += k; continue; } // 未闭合的反引号串按普通字符继续
    spans.push([i + k, close]);             // 内容区间 [起, 止)
    i = close + k;
  }
  return spans;
};
const inCodePipe = (s) => {
  const spans = codeSpans(s);
  if (!spans.length) return 0;
  let n = 0;
  for (let i = 0; i < s.length; i++) {
    if (s[i] !== "|" || s[i - 1] === "\\") continue;
    if (spans.some(([a, b]) => i >= a && i < b)) n++;
  }
  return n;
};

// ── 逐行切分列数（GFM 口径）──────────────────────────────────────────────────
// 与 `pipes()` 的分工：`pipes()` 只对「以 `|` 开头且以 `|` 结尾」的行成立，既有输出一律不改；
// 新增判据要覆盖**不以 `|` 开头**的行（段落/整段被粘进表格），故单独给一个口径：
// 未转义 `|` 数 + 1，再扣掉首/尾包裹竖线各 1。
const LEAD_PIPE = /^\s*\|/;
const TAIL_PIPE = /\|\s*$/;
const unescapedPipeCount = (s) => {
  let u = 0;
  for (let i = 0; i < s.length; i++) {
    if (s[i] !== "|") continue;
    let bs = 0;
    for (let j = i - 1; j >= 0 && s[j] === "\\"; j--) bs++;
    if (bs % 2 === 0) u++;
  }
  return u;
};
const cellsOf = (s) => unescapedPipeCount(s) + 1 - (LEAD_PIPE.test(s) ? 1 : 0) - (TAIL_PIPE.test(s) ? 1 : 0);
// GFM：表行在空行或**另一个块级结构**处结束（标题/引用/列表/HTML 注释/围栏）。
// 只有「非空、非块级、且含未转义 `|`」的行才算「继续这个表」——正是「段落被粘进表格」的形态。
const BLOCK_START = /^\s*(?:#{1,6}\s|>|[-*+]\s|\d+[.)]\s|<!--|```|~~~)/;
const isRowLine = (l) => {
  if (l.trim() === "" || BLOCK_START.test(l)) return false;
  return LEAD_PIPE.test(l) || unescapedPipeCount(l) > 0;
};

// ── 代码围栏遮罩（main scan 与 --fix 共用；2026-11-13 从主循环内联块提取，判据一字未改） ──
// 按 CommonMark：同字符、闭合长度 ≥ 开启长度。旧实现只认 ``` 且用布尔翻转 ⇒ 波浪号围栏完全不遮罩。
const fenceMask = (lines) => {
  const inFence = Array.from({ length: lines.length }, () => false);
  let openFence = null;
  for (let i = 0; i < lines.length; i++) {
    const m = lines[i].match(/^\s{0,3}(`{3,}|~{3,})/);
    if (openFence === null) {
      if (m) { openFence = { ch: m[1][0], len: m[1].length }; inFence[i] = true; } else inFence[i] = false;
    } else {
      inFence[i] = true;
      if (m && m[1][0] === openFence.ch && m[1].length >= openFence.len) openFence = null;
    }
  }
  return inFence;
};

// ── --fix 的机械改写：表格行 code span 内的裸 `|` ⇒ `\|` ──
// 判据与检测端**同一条件**（`s[i] === "|" && s[i-1] !== "\\"`），所以「修过」与「不再报」等价；
// 幂等（已有 `\|` 的不会被二次转义）。区间外一个字都不动 —— 补列/改段落/挪表格不在本模式职责内。
const escapeCodePipes = (line) => {
  const spans = codeSpans(line);
  if (!spans.length) return { line, n: 0 };
  let out = "", last = 0, n = 0;
  for (const [a, b] of spans) {
    out += line.slice(last, a);
    for (let i = a; i < b; i++) {
      if (line[i] === "|" && line[i - 1] !== "\\") { out += "\\|"; n++; }
      else out += line[i];
    }
    last = b;
  }
  out += line.slice(last);
  return { line: out, n };
};

// ── selftest：检查器自身的正例/负例（防「为了变绿把检查关掉」） ──────────────
// 用法：node packages/xhkit/src/checks/markdown/tables.mts --selftest
// 每个用例写一个临时 .md 到 os.tmpdir()，用子进程跑本脚本（与本文件同版本），
// 断言「该报的仍报、不该报的不报」。临时目录与既有 scripts/validate-handoff.selftest.mjs 同惯例。
const hasGit = (() => {
  try {
    execFileSync("git", ["--version"], { stdio: "ignore" });
    return true;
  } catch {
    return false;
  }
})();
// 夹具：一个真 git 仓库，docs/good.md 已跟踪、docs/ignored-bad.md 被 .gitignore 忽略。
const gitIgnoredFixture = (d) => {
  fs.mkdirSync(path.join(d, "docs"));
  fs.writeFileSync(path.join(d, "docs", "good.md"), "| a | b |\n|---|---|\n| 1 | 2 |\n", "utf8");
  fs.writeFileSync(path.join(d, "docs", "ignored-bad.md"), "| a | b |\n|---|---|\n| 1 | 2 | 3 |\n", "utf8");
  fs.writeFileSync(path.join(d, ".gitignore"), "docs/ignored-bad.md\n", "utf8");
  execFileSync("git", ["init", "-q"], { cwd: d, stdio: "ignore" });
  execFileSync("git", ["add", "docs/good.md", ".gitignore"], { cwd: d, stdio: "ignore" });
  return { cwd: d, argv: [] };
};

// 夹具（task-291）：一个真 git 仓库（只 stage 不 commit，免得依赖本机 user.name/email），
// `internal/A03-xihe/docs/evidence/tmp-rescue-20261111/` 下放 N 个坏表（= 默认面排除对象），
// `internal/keep/` 下放 M 个坏表（= 不该被排除的对照组）。
const BAD_TABLE = "| a | b |\n|---|---|\n| 1 | 2 | 3 |\n";
const exclusionFixture = (d, { rescueBad = 6, outsideBad = 0 } = {}) => {
  const rescueDir = path.join(d, "internal", "A03-xihe", "docs", "evidence", "tmp-rescue-20261111");
  fs.mkdirSync(rescueDir, { recursive: true });
  for (let i = 1; i <= rescueBad; i++) fs.writeFileSync(path.join(rescueDir, `bad-${i}.md`), BAD_TABLE, "utf8");
  if (outsideBad) {
    const keepDir = path.join(d, "internal", "keep");
    fs.mkdirSync(keepDir, { recursive: true });
    for (let i = 1; i <= outsideBad; i++) fs.writeFileSync(path.join(keepDir, `bad-${i}.md`), BAD_TABLE, "utf8");
  }
  execFileSync("git", ["init", "-q"], { cwd: d, stdio: "ignore" });
  execFileSync("git", ["add", "internal"], { cwd: d, stdio: "ignore" });
  return { cwd: d, argv: [] };
};

const SELFTEST_CASES = [
  {
    name: "neg-escaped-pipe-in-code",
    why: "code span 内写 `\\|` 是 GFM 规定写法，不得报错",
    md: "| 符号 | 含义 |\n|---|---|\n| `\\|` | 竖线 |\n",
    expectExit: 0,
  },
  {
    name: "pos-bare-pipe-in-code",
    why: "code span 内裸 `|` 会把单元格切开（DOC-002:56 原样），必须同时报「代码内竖线」与「列数不符」",
    md: "| 符号 | 含义 |\n|---|---|\n| `|` | 竖线 |\n",
    expectExit: 1,
    mustInclude: ["单元格内联代码含未转义 '|' ×1", "列数 3 ≠ 表头 2"],
  },
  {
    name: "neg-trailing-backslash-in-code",
    why: "`H:\\` 这类以反斜杠结尾的 code span，闭合反引号不是转义（旧实现误报 1 处）",
    md: "| 项 | 值 |\n|---|---|\n| 根 | `H:\\` 字面量 |\n",
    expectExit: 0,
  },
  {
    name: "neg-escaped-pipe-outside-code",
    why: "普通单元格里 `\\|` 是转义竖线，不计列",
    md: "| a | b |\n|---|---|\n| x \\| y | z |\n",
    expectExit: 0,
  },
  {
    name: "pos-column-mismatch",
    why: "列数不齐必须仍报（负例的对照组）",
    md: "| a | b | c |\n|---|---|---|\n| 1 | 2 |\n",
    expectExit: 1,
    mustInclude: ["列数 2 ≠ 表头 3"],
  },
  {
    name: "pos-missing-trailing-pipe",
    why: "行尾缺 `|` 必须仍报",
    md: "| a | b |\n|---|---|\n| 1 | 2\n",
    expectExit: 1,
    mustInclude: ["表格行缺少结尾 '|'"],
  },
  {
    name: "pos-ignored-default-excluded",
    why: "默认域只扫 git 跟踪文件：被忽略的坏表不进计数（否则恒红），但必须打印跳过计数，不能静默少扫",
    needsGit: true,
    prepare: gitIgnoredFixture,
    expectExit: 0,
    mustInclude: ["问题 0 处", "跳过未跟踪/被忽略的 1 个 .md"],
    mustNotInclude: ["列数 3 ≠ 表头 2"],
  },
  {
    name: "pos-explicit-path-scans-ignored",
    why: "显式传路径必须照扫 gitignored 文件——默认过滤 ≠ 把检查关掉",
    needsGit: true,
    prepare: (d) => {
      gitIgnoredFixture(d);
      return { cwd: d, argv: ["docs/ignored-bad.md"] };
    },
    expectExit: 1,
    mustInclude: ["列数 3 ≠ 表头 2"],
  },
  {
    name: "pos-git-unavailable-fallback-full",
    why: "git 不可用必须退回全量 walk；否则「扫 0 文件 ⇒ 问题 0 处 ⇒ exit 0」就是恒绿假信号",
    prepare: (d) => {
      fs.mkdirSync(path.join(d, "docs"));
      fs.writeFileSync(path.join(d, "docs", "bad.md"), "| a | b |\n|---|---|\n| 1 | 2 | 3 |\n", "utf8");
      return { cwd: d, argv: [], env: { ...process.env, PATH: "", Path: "" } };
    },
    expectExit: 1,
    mustInclude: ["fail-safe", "列数 3 ≠ 表头 2"],
  },
  // ── 2026-11-10（task-110 合并）：逐行列数判据的用例，从 md-table-signals.test.mjs 迁入 ──
  {
    name: "neg-normal-table",
    why: "标准表格不得报错（新判据的回归基线）",
    md: "| 名称 | 说明 |\n|---|---|\n| a | 正常 |\n| b | 也正常 |\n",
    expectExit: 0,
  },
  {
    name: "pos-bare-pipe-extra-column",
    why: "单元格正文里裸 | ⇒ 该行多切一列（BL-375 类），必须报列数不符",
    md: "| id | 说明 | 备注 |\n|---|---|---|\n| BL-1 | 正文含 | 裸竖线 | 多出来的一格 |\n",
    expectExit: 1,
    mustInclude: ["列数 4 ≠ 表头 3"],
  },
  {
    name: "neg-escaped-pipe-in-plain-cell",
    why: "正文（非代码）里的 \\| 是转义竖线，不得误报",
    md: "| 项 | 值 |\n|---|---|\n| 范围 | SCOPES = instance\\|workspace 与 a \\| b |\n",
    expectExit: 0,
  },
  {
    name: "neg-fenced-broken-table",
    why: "代码围栏内的表格是示例，不判（这类误报会让人直接关掉工具）",
    md: "```markdown\n| a | b |\n|---|---|\n| 1 | 2 | 3 |\n```\n\n| a | b |\n|---|---|\n| 1 | 2 |\n",
    expectExit: 0,
  },
  {
    name: "neg-tilde-fenced-broken-table",
    why: "波浪号围栏同样要遮罩（旧实现只认三反引号）",
    md: "~~~markdown\n| a | b |\n|---|---|\n| 1 | 2 | 3 |\n~~~\n",
    expectExit: 0,
  },
  {
    name: "pos-multiple-tables",
    why: "同一文件多张表：每张各自比对表头，第二张的错必须报出",
    md: "| a | b |\n|---|---|\n| 1 | 2 |\n\n| x | y |\n|---|---|\n| 1 | 2 | 3 |\n",
    expectExit: 1,
    mustInclude: ["列数 3 ≠ 表头 2"],
  },
  {
    name: "neg-no-tables",
    why: "没有表格 ⇒ 零问题（不得把正文里的竖线当表格）",
    md: "# 标题\n\n只有正文，没有表格。\n",
    expectExit: 0,
  },
  {
    name: "pos-glued-paragraph-row",
    why: "段落被粘进表格行（行首无 |、行尾多余 |）⇒ GFM 当成 1 单元格行，必须报",
    md: "| 编号 | 待办 | 状态 |\n|---|---|---|\n| BL-1 | 正文 | 未闭环 |\n 追加段落。 |\n",
    expectExit: 1,
    mustInclude: ["列数 1 ≠ 表头 3", "段落或整段被粘进表格"],
  },
  {
    name: "pos-flattened-rows-array",
    why: "整段被压成一行（JS 数组字面量 dump）⇒ 列数暴增，必须报（旧实现整段跳过）",
    md: "| a | b | c |\n|---|---|---|\n['| 1 | 2 | 3 |', '| 4 | 5 | 6 |']\n",
    expectExit: 1,
    mustInclude: ["列数 9 ≠ 表头 3", "未以 '|' 开头"],
  },
  {
    name: "neg-block-structure-ends-table",
    why: "表格后紧跟块级结构（引用/列表/标题）不算表行——放宽行判定后的反误报闸门",
    md: "| a | b |\n|---|---|\n| 1 | 2 |\n> 引用行里出现 | 竖线\n",
    expectExit: 0,
  },
  {
    name: "pos-json-output",
    why: "--json 结构化输出：字段齐全、红绿仍由退出码表达",
    prepare: (d) => {
      const bad = path.join(d, "bad.md");
      fs.writeFileSync(bad, "| a | b |\n|---|---|\n| 1 | 2 | 3 |\n", "utf8");
      return { cwd: d, argv: [bad, "--json"] };
    },
    expectExit: 1,
    mustInclude: ['"problems"', '"issues"', '"line"', "列数 3 ≠ 表头 2"],
  },
  // ── 2026-11-12（task-291）：排除面 —— 存档面不计数，但**必须可见**；显式路径不受影响 ──
  {
    name: "neg-exclude-archive-face-silent-count",
    why: "默认面排除存档副本：坏表全在排除面里 ⇒ 问题 0 处 / exit 0，但必须打印「排除面: … ×N 文件（M 处问题未计入）」，不许静默少扫",
    needsGit: true,
    prepare: (d) => exclusionFixture(d, { rescueBad: 6 }),
    expectExit: 0,
    mustInclude: [
      "排除面: internal/A03-xihe/docs/evidence/tmp-rescue-20261111/**",
      "×6 文件（6 处问题未计入，6 条建议未计入）",
      "扫描 0 个 Markdown 文件，问题 0 处",
    ],
    mustNotInclude: ["列数 3 ≠ 表头 2"],
  },
  {
    name: "pos-exclude-counts-stay-visible",
    why: "排除面的问题数必须以 excluded 形式仍在输出里：面外 1 处计入 problems、面内 6 处计入 excluded.problems（减少量恰等存档面条数 = 这次的自证算式）",
    needsGit: true,
    prepare: (d) => ({ ...exclusionFixture(d, { rescueBad: 6, outsideBad: 1 }), argv: ["--json"] }),
    expectExit: 1,
    mustInclude: ['"problems": 1', '"problems": 6', '"excluded"', "列数 3 ≠ 表头 2"],
  },
  {
    name: "pos-explicit-path-ignores-exclude",
    why: "显式传路径 = 「我要审它」⇒ 排除面不生效：显式传存档面里的坏表必须照报，且不打印排除面行（排除 ≠ 删除/改）",
    prepare: (d) => {
      const rescueDir = path.join(d, "internal", "A03-xihe", "docs", "evidence", "tmp-rescue-20261111");
      fs.mkdirSync(rescueDir, { recursive: true });
      fs.writeFileSync(path.join(rescueDir, "bad.md"), BAD_TABLE, "utf8");
      return { cwd: d, argv: [path.join(rescueDir, "bad.md")] };
    },
    expectExit: 1,
    mustInclude: ["列数 3 ≠ 表头 2", "扫描 1 个 Markdown 文件，问题 1 处"],
    mustNotInclude: ["排除面:"],
  },
  // ── 2026-11-13（task-222）：--fix 机械转义 / --enforce 语义标记 / tools 进默认面 / plans 仍在面外 ──
  {
    name: "pos-fix-escapes-code-pipe",
    why: "--fix 只把表格行 code span 内的裸 | 转成 \\|（GFM 规定写法）；修完该文件必须当场变绿，且不得靠「我修了」自证",
    prepare: (d) => {
      const f = path.join(d, "bad.md");
      fs.writeFileSync(f, "| 符号 | 含义 |\n|---|---|\n| `a|b` | 选择器 |\n", "utf8");
      return { cwd: d, argv: [f, "--fix"] };
    },
    expectExit: 0,
    mustInclude: ["修复 bad.md", "转义 1 处", "问题 0 处"],
  },
  {
    name: "neg-fix-refuses-exclude-archive",
    why: "--fix 不许改写排除面（存档副本改写=伪造证据）：显式传存档面坏表 + --fix ⇒ 跳过并仍如实报红",
    prepare: (d) => {
      const rescueDir = path.join(d, "internal", "A03-xihe", "docs", "evidence", "tmp-rescue-20261111");
      fs.mkdirSync(rescueDir, { recursive: true });
      fs.writeFileSync(path.join(rescueDir, "bad.md"), "| 符号 | 含义 |\n|---|---|\n| `a|b` | 选择器 |\n", "utf8");
      return { cwd: d, argv: [path.join(rescueDir, "bad.md"), "--fix"] };
    },
    expectExit: 1,
    mustInclude: ["跳过排除面 1 个文件", "单元格内联代码含未转义"],
  },
  {
    name: "pos-enforce-marker",
    why: "--enforce 不改判据，只把「存量红可延期」这层许可删掉：干净树仍 exit 0，且必须打印 enforce 行",
    prepare: (d) => {
      const f = path.join(d, "clean.md");
      fs.writeFileSync(f, "| a | b |\n|---|---|\n| 1 | 2 |\n", "utf8");
      return { cwd: d, argv: [f, "--enforce"] };
    },
    expectExit: 0,
    mustInclude: ["enforce：门为阻断态"],
  },
  {
    name: "pos-tools-in-default-surface",
    why: "tools/ 已纳入默认面：无位置参数也必须扫到 tools/ 下的坏表（这是「那处红只能手工传路径才看见」的修法）",
    needsGit: true,
    prepare: (d) => {
      fs.mkdirSync(path.join(d, "tools"), { recursive: true });
      fs.writeFileSync(path.join(d, "tools", "bad.md"), BAD_TABLE, "utf8");
      execFileSync("git", ["init", "-q"], { cwd: d, stdio: "ignore" });
      execFileSync("git", ["add", "tools"], { cwd: d, stdio: "ignore" });
      return { cwd: d, argv: [] };
    },
    expectExit: 1,
    mustInclude: ["列数 3 ≠ 表头 2", "扫描 1 个 Markdown 文件，问题 1 处"],
  },
  {
    name: "pos-plans-in-default-surface",
    why: "task-235：plans/ **非归档**面已纳入默认面（清 0 后纳面）⇒ 只放 plans/ 坏表也必须被默认跑抓到",
    needsGit: true,
    prepare: (d) => {
      fs.mkdirSync(path.join(d, "plans", "PLAN-0001-demo"), { recursive: true });
      fs.writeFileSync(path.join(d, "plans", "PLAN-0001-demo", "verify.md"), BAD_TABLE, "utf8");
      execFileSync("git", ["init", "-q"], { cwd: d, stdio: "ignore" });
      execFileSync("git", ["add", "plans"], { cwd: d, stdio: "ignore" });
      return { cwd: d, argv: [] };
    },
    expectExit: 1,
    mustInclude: ["列数 3 ≠ 表头 2", "扫描 1 个 Markdown 文件，问题 1 处"],
  },
  {
    name: "neg-plans-archive-out-of-default-surface",
    why: "task-235：plans/archive/** 走排除面 ⇒ 同一张坏表放在归档下默认跑必须 exit 0 / problems 0，且汇总行仍报排除面文件数与未计入问题数（排除 ≠ 看不见）",
    needsGit: true,
    prepare: (d) => {
      fs.mkdirSync(path.join(d, "plans", "archive", "PLAN-0002-old"), { recursive: true });
      fs.writeFileSync(path.join(d, "plans", "archive", "PLAN-0002-old", "verify.md"), BAD_TABLE, "utf8");
      execFileSync("git", ["init", "-q"], { cwd: d, stdio: "ignore" });
      execFileSync("git", ["add", "plans"], { cwd: d, stdio: "ignore" });
      return { cwd: d, argv: [] };
    },
    expectExit: 0,
    // 断言用前缀：该夹具同时触发 1 条 suggest ⇒ 完整行是「…（1 处问题未计入，1 条建议未计入）」，
    // 写死整行会把「建议数变化」算成用例失败（判据只关心 problems 那一栏）
    mustInclude: ["排除面: plans/archive/** ×1 文件（1 处问题未计入", "扫描 0 个 Markdown 文件，问题 0 处"],
  },
];

const runSelftest = () => {
  const dir = fs.mkdtempSync(path.join(tmpdir(), "md-tables-selftest-"));
  const fails = [];
  let pass = 0, skipped = 0;
  try {
    for (const c of SELFTEST_CASES) {
      if (c.needsGit && !hasGit) { skipped++; continue; }
      const caseDir = path.join(dir, c.name);
      fs.mkdirSync(caseDir, { recursive: true });
      let ctx;
      if (c.prepare) {
        ctx = c.prepare(caseDir);
      } else {
        const f = path.join(caseDir, `${c.name}.md`);
        fs.writeFileSync(f, c.md, "utf8");
        ctx = { cwd: caseDir, argv: [f, "--quiet"] };
      }
      let out = "", code = 0;
      try {
        out = execFileSync(process.execPath, [fileURLToPath(import.meta.url), ...ctx.argv], {
          encoding: "utf8",
          cwd: ctx.cwd,
          env: ctx.env ?? process.env,
        });
      } catch (e) {
        code = typeof e.status === "number" ? e.status : 1;
        out = `${e.stdout ?? ""}${e.stderr ?? ""}`;
      }
      const missing = (c.mustInclude ?? []).filter((s) => !out.includes(s));
      const leaked = (c.mustNotInclude ?? []).filter((s) => out.includes(s));
      if (code === c.expectExit && missing.length === 0 && leaked.length === 0) pass++;
      else fails.push({ name: c.name, why: c.why, code, expectExit: c.expectExit, missing, leaked, out: out.trim() });
    }
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
  for (const f of fails) {
    console.log(`FAIL ${f.name}：exit=${f.code}（期望 ${f.expectExit}）${f.missing.length ? ` 缺少输出=${JSON.stringify(f.missing)}` : ""}${f.leaked.length ? ` 不该出现=${JSON.stringify(f.leaked)}` : ""}`);
    if (f.out) console.log(`  实际输出：\n${f.out.split("\n").map((l) => `    ${l}`).join("\n")}`);
  }
  console.log(`\nselftest：${pass}/${SELFTEST_CASES.length - skipped} 通过${skipped ? `（${skipped} 条因本机无 git 跳过）` : ""}`);
  process.exit(fails.length === 0 ? 0 : 1);
};

if (CLI.values.selftest === true) runSelftest();

// ── --fix：把表格行 code span 内的裸 | 机械转义成 \|（幂等） ───────────────────────
// 只做这一种改写，理由：存量 20 处 code-pipe 全是这个形态，且 GFM 规定表格单元格内（含 code span）
// 要写 \| ⇒ 改写是**规范写法**，不是把内容改软；检测端判据一字未动。
// 不做的事：不补列、不改段落、不动排除面（存档副本改写 = 伪造证据，显式传路径也不破例）。
if (fixMode) {
  let fixFiles = 0, fixPipes = 0, fixSkip = 0;
  for (const f of targets) {
    if (excludeGlobOf(relOf(f))) { fixSkip++; continue; }
    const src = fs.readFileSync(f, "utf8");
    // 混合 EOL 必须按行拆、按行还原：2026-11-13 抓到自己的 bug —— 用 includes("\r\n") 判整文件 EOL
    // 会让「大部分 LF + 少量 CRLF」的文件被 split 成 2 段 ⇒ 修不到任何行（真实案例：
    // internal/A03-xihe/evidence/2026-11-12-config-audit-allow-side-survey/README.md）。
    const eols = src.match(/\r?\n/g) || [];
    const lines = src.split(/\r?\n/);
    const mask = fenceMask(lines);
    let changed = 0;
    for (let i = 0; i < lines.length; i++) {
      if (mask[i] || !LEAD_PIPE.test(lines[i])) continue;
      const r = escapeCodePipes(lines[i]);
      if (r.n) { lines[i] = r.line; changed += r.n; }
    }
    if (!changed) continue;
    fs.writeFileSync(f, lines.map((l, i) => l + (eols[i] ?? "")).join(""), "utf8");
    fixFiles++; fixPipes += changed;
    if (!jsonOut) console.log(`修复 ${relOf(f)}：code span 内裸 | ×${changed} ⇒ 转义`);
  }
  if (!jsonOut) {
    console.log(`\n--fix：改 ${fixFiles} 个文件 / 转义 ${fixPipes} 处${fixSkip ? `；跳过排除面 ${fixSkip} 个文件（存档副本不改写）` : ""}`);
  }
  // 修完**用同样的目标重跑一遍本脚本**（不靠「我修了」自证）：最终红绿仍由 problems 判定。
  const forward = process.argv.slice(2).filter((a) => a !== "--fix");
  try {
    execFileSync(process.execPath, [fileURLToPath(import.meta.url), ...forward], { stdio: "inherit" });
    process.exit(0);
  } catch (err) {
    process.exit(typeof err.status === "number" ? err.status : 1);
  }
}

let issues = 0, files = 0;
for (const f of targets) {
  const lines = fs.readFileSync(f, "utf8").split(/\r?\n/);
  // 排除面：落在存档面里的文件**照扫但不计数、不打印**（判据一字未改，只改计到哪一栏）；
  // 它的问题数进 `excludedStats` 并出现在汇总行 —— 排除必须可见，不是消失在分母里。
  const exStat = excludedStats.get(excludedByRel.get(relOf(f)));
  if (!exStat) files++;
  const flagProblem = (line, message, kind) => {
    if (exStat) { exStat.problems++; return; }
    emit(f, line, message, kind);
    issues++;
  };
  const flagSuggest = (line, message) => {
    if (exStat) { exStat.suggest++; return; }
    emit(f, line, message, "suggest");
  };
  // 代码块遮罩：先整体标一遍，两个 pass 共用（不能边扫边翻，否则 pass 前缀状态会丢）。
  const inFence = fenceMask(lines);
  // 2026-11-10：旧实现只认 ```` 且用布尔翻转 ⇒ 波浪号围栏（~~~）完全不遮罩、
  // 4 反引号围栏里的 3 反引号行会被误当闭合。改按 CommonMark：同字符、闭合长度 ≥ 开启长度。
  let openFence = null;
  for (let i = 0; i < lines.length; i++) {
    const m = lines[i].match(/^\s{0,3}(`{3,}|~{3,})/);
    if (openFence === null) {
      if (m) { openFence = { ch: m[1][0], len: m[1].length }; inFence[i] = true; } else inFence[i] = false;
    } else {
      inFence[i] = true;
      if (m && m[1][0] === openFence.ch && m[1].length >= openFence.len) openFence = null;
    }
  }
  // pass 1：逐行检查（每一行都要查，含表格数据行）。
  // 2026-11-08 修正：旧实现把逐行检查与表结构扫描塞在同一个循环里，表结构用 `i = j - 1`
  // 跳走 ⇒ **数据行从没被逐行检查过**（`docs/DOC-002-symbols.md:56` 的裸 `|` 只报了列数
  // 不符、没报「代码内竖线」就是证据）。分两个 pass 后，数据行同样受检。
  for (let i = 0; i < lines.length; i++) {
    const l = lines[i];
    if (inFence[i] || !l.startsWith("|")) continue;  // 跳过代码块内的"表格"
    const codePipes = inCodePipe(l);
    if (codePipes) {
      flagProblem(i + 1, `单元格内联代码含未转义 '|' ×${codePipes}（应写 \\|）`, "code-pipe");
    }
    if (!/\|\s*$/.test(l)) {
      flagProblem(i + 1, "表格行缺少结尾 '|'", "missing-tail-pipe");
    }
  }
  // pass 2：表结构（列数对齐 + 判定建议）。
  for (let i = 0; i < lines.length; i++) {
    const l = lines[i];
    if (inFence[i] || !l.startsWith("|")) continue;
    if (i + 1 < lines.length && /^\|[\s:-]+\|/.test(lines[i + 1])) {
      const n = pipes(l);
      let j = i + 2, rows = 0, mismatched = 0, extraRows = 0;
      // 2026-11-10（合并 task-110 的「逐行列数」判据）：行判定从「必须以 | 开头」放宽到 isRowLine。
      // 旧写法把两类结构损坏整段跳过（实证 2026-11-10）：① 段落被粘进表格（行首无 |、行尾多余 |）
      // ② 整段被压成一行（JS 数组字面量 dump，行首是 ['）。二者在 GFM 里都会变成表格行。
      while (j < lines.length && !inFence[j] && isRowLine(lines[j])) {
        rows++;
        const startsPipe = LEAD_PIPE.test(lines[j]);
        const got = startsPipe ? pipes(lines[j]) : cellsOf(lines[j]);
        if (got !== n) {
          mismatched++;
          if (got > n) extraRows++;
          flagProblem(
            j + 1,
            `列数 ${got} ≠ 表头 ${n}` + (startsPipe ? "" : "（该行未以 '|' 开头：段落或整段被粘进表格）"),
            "column-mismatch",
          );
        }
        j++;
      }
      // 可判定建议：多数行多出 → 补表头；仅 1–2 行多出 → 并列；其余只报错。
      if (mismatched && extraRows >= Math.max(2, Math.ceil(rows / 2))) {
        flagSuggest(i + 1, `SUGGEST: add-header（${extraRows}/${rows} 行多出同一列 ⇒ 补表头）`);
      } else if (mismatched && extraRows >= 1 && extraRows <= 2) {
        flagSuggest(i + 1, `SUGGEST: merge-column（仅 ${extraRows} 行多出内容 ⇒ 并入相邻列）`);
      }
      i = j - 1;
    }
  }
}
// ── 只减不增基线（键 = `<仓内相对路径>|<kind>`，值 = 允许的处数） ──
// 为什么按「文件|kind」而不是按行号：行号会随正文编辑漂移，按行存等于每次改动都要重写基线；
// 按文件计数仍能拦住「又加了一张坏表」，且只减不增（允许值下调后不能回升）。
// 分隔符用 `~` 而不是 `|`：`|` 在 cmd/PowerShell 里是管道，写在 mise run 字符串里会被 shell 吃掉。
const sigOf = (r) => `${relOf(r.file)}~${r.kind}`;
const groupCounts = new Map();
for (const r of records) {
  if (r.kind === "suggest") continue;
  const k = sigOf(r);
  groupCounts.set(k, (groupCounts.get(k) ?? 0) + 1);
}
let absorbed = 0, baselineInfo = null;
if (writeBaselineArg) {
  const p = path.resolve(writeBaselineArg);
  let prev = {};
  let seeding = false;
  if (fs.existsSync(p)) {
    prev = JSON.parse(fs.readFileSync(p, "utf8"));
  } else {
    seeding = true;
  }
  const next = {};
  let raised = 0;
  for (const [k, c] of [...groupCounts].sort((a, b) => a[0].localeCompare(b[0]))) {
    const before = prev[k] ?? 0;
    if (!seeding && c > before) {
      console.error(`[check-md-tables] 拒绝抬高基线：${k} ${before} → ${c}`);
      raised++;
      continue;
    }
    next[k] = c;
  }
  if (raised) process.exit(1);
  fs.mkdirSync(path.dirname(p), { recursive: true });
  fs.writeFileSync(p, JSON.stringify(next, null, 2) + "\n", "utf8");
  if (!jsonOut && !quiet) console.log(`基线已写入 ${relOf(p)}：${Object.keys(next).length} 组`);
  process.exit(0);
} else if (baselineArg || baselineInlineArg) {
  let base, label;
  if (baselineInlineArg) {
    if (baselineInlineArg.trim().startsWith("{")) {
      try {
        base = JSON.parse(baselineInlineArg);
      } catch {
        console.error("[check-md-tables] --baseline-inline 的 JSON 不合法（fail-closed）");
        process.exit(1);
      }
    } else {
      base = {};
      for (const pair of baselineInlineArg.split(",")) {
        if (!pair.trim()) continue;
        const at = pair.lastIndexOf("=");
        if (at <= 0) {
          console.error(`[check-md-tables] --baseline-inline 条目不是 <key>=<count>：${pair}（fail-closed）`);
          process.exit(1);
        }
        const n = Number(pair.slice(at + 1));
        if (!Number.isInteger(n) || n < 0) {
          console.error(`[check-md-tables] --baseline-inline 计数非法：${pair}（fail-closed）`);
          process.exit(1);
        }
        base[pair.slice(0, at)] = n;
      }
    }
    label = "--baseline-inline";
  } else {
    const p = path.resolve(baselineArg);
    if (!fs.existsSync(p)) {
      console.error(`[check-md-tables] 基线文件不存在：${relOf(p)}（fail-closed：不接受"缺基线就当零"）`);
      process.exit(1);
    }
    base = JSON.parse(fs.readFileSync(p, "utf8"));
    label = relOf(p);
  }
  const details = [];
  for (const [k, c] of [...groupCounts].sort((a, b) => a[0].localeCompare(b[0]))) {
    const allowed = base[k] ?? 0;
    const take = Math.min(c, allowed);
    absorbed += take;
    if (c > allowed) details.push({ key: k, current: c, allowed, overflow: c - allowed });
    else if (c < allowed) details.push({ key: k, current: c, allowed, tightened: allowed - c });
  }
  issues -= absorbed;
  baselineInfo = { path: label, absorbed, overflow: details.filter((d) => d.overflow), tighten: details.filter((d) => d.tightened) };
}

const excludedSummary = EXCLUDE_SCOPES.map((s) => {
  const st = excludedStats.get(s.glob);
  return { glob: s.glob, reason: s.reason, files: st.files, problems: st.problems, suggest: st.suggest };
});
if (jsonOut) {
  const excluded = {
    applied: scope !== "explicit", // 显式路径面不排除，此时上面各计数恒 0
    scopes: excludedSummary,
    files: excludedSummary.reduce((n, s) => n + s.files, 0),
    problems: excludedSummary.reduce((n, s) => n + s.problems, 0),
    suggest: excludedSummary.reduce((n, s) => n + s.suggest, 0),
  };
  console.log(JSON.stringify({ scope, enforce, scanned: files, skippedUntracked, problems: issues, baseline: baselineInfo, excluded, issues: records }, null, 2));
} else if (!quiet) {
  if (scope === "fallback-full") console.log(`注意：git 不可用或本目录不是仓库 ⇒ 退回全量 walk（fail-safe，宁红勿假绿）`);
  if (skippedUntracked) console.log(`已按 git 跟踪过滤：跳过未跟踪/被忽略的 ${skippedUntracked} 个 .md（显式传路径可检查它们）`);
  if (scope !== "explicit") {
    for (const s of excludedSummary) {
      console.log(`排除面: ${s.glob} ×${s.files} 文件（${s.problems} 处问题未计入${s.suggest ? `，${s.suggest} 条建议未计入` : ""}）`);
    }
  }
  if (baselineInfo) {
    console.log(`基线: ${baselineInfo.path} 吸收 ${baselineInfo.absorbed} 处`);
    for (const d of baselineInfo.overflow) console.log(`  超基线 ${d.key}  ${d.current} > ${d.allowed}（多 ${d.overflow}）`);
    for (const d of baselineInfo.tighten) console.log(`  可收紧 ${d.key}: 基线 ${d.allowed} → 现 ${d.current}`);
  }
  console.log(`\n扫描 ${files} 个 Markdown 文件，问题 ${issues} 处`);
  if (enforce) {
    console.log(`enforce：门为阻断态（problems>0 ⇒ exit 1；SUGGEST 不阻断）${scope === "explicit" ? "；本次为显式路径面" : ""}`);
  }
}
process.exit(issues === 0 ? 0 : 1);
