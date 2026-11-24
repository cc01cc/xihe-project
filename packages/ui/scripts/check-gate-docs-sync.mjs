#!/usr/bin/env node
/**
 * 门清单 ↔ 文档一致性门（task-1067）。
 *
 * <p>要防的具体形态（不是「文档难看」，是**执行体冷启动必读会被假绿**）：
 * `packages/ui/AGENTS.md` 曾写「串 **5 道 gate** … **判据：5 道全绿**」，而 `package.json`
 * 的 `lint` 实测 **17 道**（含 task-1059 的 `i18n-key-invariant`、task-1055 的 `typecheck-spec`）
 * ⇒ 落后 12 道。`AGENTS.md` 是每张卡的冷启动必读，照它跑就只跑 5 道门，其余 12 道**静默不跑**，
 * 与 `lint-gates.mjs` 文件头点名的「门被永久遮住」同族（D-1074）。</p>
 *
 * <p>为什么是机器门而不是改文档（用户常设口径「不要靠纯文本文档维护」）：写死数字必然漂 ——
 * 立项依据就是 Lead 自己按记忆写「十五个 gate」而实测 17。会漂的事实只能**引用来源**，
 * 来源是 `pnpm lint` 末尾的 `共 N 门` 汇总行（由注入的门清单长度推导，见判据 (c2)）。</p>
 *
 * 四条判据：
 *   **(a) 引用真实性** `E_GATE_REF_UNRESOLVED`：文档里出现的门名（`check-*.mjs` / `lint-*.mjs` /
 *       `typecheck-*.mjs` / `gate-*.mjs`，或 `--gate "id=` 形态的 id）必须**存在于** `package.json`
 *       的 lint 链或已登记的 `scripts/` 目录 ⇒ 门改名/删除而文档不提，红。
 *   **(b) 禁止写死门数** `E_HARDCODED_GATE_COUNT`：文档正文不得把 `N 道 gate` / `N 个门` /
 *       `共 N 门` / `N/M 门` / `N gates` 这类**裸数字**当口径。
 *       **豁免类（可审计，不是绕过通道）**：同一行带 `[实测]`/`[源码]`/`[文档]`/`[引用]` 登记标记
 *       **且**含反引号命令 ⇒ 那是**具名时刻的历史读数**（仓库口径「一律写带命令与时刻的实测值」），
 *       它自证时间性、不会被读成现行验收口径；裸写的 prescriptive 数字才会。
 *   **(c) 链与实现互校** `E_CHAIN_COMMAND_MISSING` / `E_RUNNER_SUMMARY_LITERAL`：
 *       lint 链里 `node <path>` 形式的命令必须指向真实文件（防止门已删而清单还在空跑），
 *       且 runner 的汇总行必须**从清单长度推导** N（写死数字 = 第二个漂移源）。
 *   **(d) 不许「什么都没扫到」算绿** `E_NOTHING_CHECKED`：扫描文档数为 0、门清单为空 ⇒ exit 1
 *       （task-1035 / 1055 / 1059 同一条教训）。</p>
 *
 * 用法：
 *   node scripts/check-gate-docs-sync.mjs                     # 判定（lint gate 用）
 *   node scripts/check-gate-docs-sync.mjs --json              # 机读
 *   node scripts/check-gate-docs-sync.mjs --check-count 18    # 额外核对「申报门数 == 链条目数」
 *   node scripts/check-gate-docs-sync.mjs --scan <path> --ui-root <dir>   # 单测夹具
 *
 * 退出码：0 通过 ／ 1 判定失败 ／ 2 环境与用法错误（读不到 package.json、runner 缺失）。
 */
import fs from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";

const HERE = import.meta.dirname;
const UI_ROOT_DEFAULT = path.resolve(HERE, "..");

/** 门名扫描的文件名前缀（只认这些，避免把 `make-proof.mjs` 一类工具当门）。 */
const GATE_FILE_PREFIXES = ["check-", "lint-", "typecheck-", "gate-"];

/**
 * (b) 的判据按**语义形态**分级，不按「行里有没有 `[实测]`」——后者会被 `AGENTS.md` 那句绕过：
 * 它既有害（把抄来的门数当验收口径）又自带一个带时刻的 warnings 读数，行级豁免等于又造一个假绿门。
 *
 *  - `CHAIN_CLAIM_PATTERNS`：**链组成/验收口径**的裸数字（`5 道 gate`、`5 道全绿`、`17 gates`）。
 *    这种句子在任何上下文里都在描述「清单有几道」，一定是抄数 ⇒ **无条件红，不设豁免**。
 *  - `RUNOUT_ACCEPTANCE_RE`：借运行读数外形（`共 N 门` / `N/M 门`）再断言全绿 ⇒ 同样红。
 *  - 必须放行的一面：`共 3 门红`、`31/31 门全部执行` 这类**具名时刻的历史实测**是仓库要求写的
 *    （「一律写带命令与时刻的实测值」），判红等于逼作者删证据。这类行计入 `evidenceCountLines`
 *    并在 PASS 行里报数，让「放行是因为形态不是验收口径」可被审阅，而不是静默跳过。
 *  - 只认 ASCII 数字：`两道门` / `四道门` 指的是业务与协议门（DEV-014/017/037 的写法），与本链无关。
 */
const CHAIN_CLAIM_PATTERNS = [
    /[0-9]+\s*(?:道|个)\s*gates?\b/gi,
    /[0-9]+\s*(?:道|个)\s*门(?!禁)/g,
    /\b[0-9]+\s+gates\b/gi,
    /[0-9]+\s*道\s*(?:全绿|全通过|全部通过|均绿|都绿)/g,
];
// `共 18 门全绿` / `31/31 门全绿` / `17 门全绿` —— 借运行读数外形下验收结论，同样是不许写死的形态。
const RUNOUT_ACCEPTANCE_RE = /[0-9]+(?:\s*\/\s*[0-9]+)?\s*门\s*(?:全绿|全部通过|均通过|都绿|均绿)/g;
/** 运行读数外形（不带全绿断言）——只登记为「历史实测」，不判红。 */
const RUNOUT_EVIDENCE_RE = /(?:共\s*[0-9]+|[0-9]+\s*\/\s*[0-9]+)\s*门/g;

const CHAIN_ARG_RE = /--gate\s+"([^"=]+)=([^"]*)"/g;
/**
 * 文档里讲解用法时会写泛型形态 `--gate "id=命令"` / `--gate "<id>=…"`。那不是在引用某道门，
 * 跳过它（否则门会要求存在一个叫 `id` 的门 —— 把教学示例判成漂移是本卡要防的假红）。
 */
const PLACEHOLDER_ID_RE = /^(?:id|ID|<.*>|\{.*\}|…|\.\.\.|N)$/;
const GATE_FILE_RE = /(?<![\w./-])((?:[A-Za-z0-9._@/~-]*\/)?[A-Za-z0-9._@-]+\.mjs)/g;
const RUNNER_SUMMARY_RE = /共\s*"\s*\+\s*(?:rows\.length|gates\.length)\s*\+\s*"\s*门/;
const RUNNER_LITERAL_SUMMARY_RE = /共\s*[0-9]+\s*门/;

function toPosix(p) {
    return String(p).split(path.sep).join("/");
}

function isFile(p) {
    try {
        return fs.statSync(p).isFile();
    } catch {
        return false;
    }
}

function isDir(p) {
    try {
        return fs.statSync(p).isDirectory();
    } catch {
        return false;
    }
}

/** 递归收集 Markdown（跳过依赖与产物目录）。 */
export function collectMarkdown(dir, out = []) {
    if (!isDir(dir)) return out;
    for (const entry of fs.readdirSync(dir)) {
        if (entry === "node_modules" || entry === "target" || entry === "dist") continue;
        const full = path.join(dir, entry);
        if (isDir(full)) collectMarkdown(full, out);
        else if (entry.endsWith(".md")) out.push(full);
    }
    return out;
}

/**
 * 从 `package.json` 的 lint 脚本抽出链上申报的门（id + 命令行）。
 * 这是「来源」本身，不适用 (b) 的写死禁令 —— 所以与文档分开扫。
 */
export function parseLintChain(lintScript) {
    const gates = [];
    for (const m of String(lintScript).matchAll(CHAIN_ARG_RE)) {
        gates.push({ id: m[1], command: m[2].trim() });
    }
    return gates;
}

/** 归一化选项：扫描面（文档集）、脚本目录集、被检文件路径。 */
export function resolveOptions(opts = {}) {
    const uiRoot = path.resolve(opts.uiRoot || UI_ROOT_DEFAULT);
    const a03Root = path.resolve(opts.a03Root || path.join(uiRoot, "..", ".."));
    const workspaceRoot = path.resolve(opts.workspaceRoot || path.join(a03Root, ".."));
    const scriptDirs = opts.scriptDirs
        ? opts.scriptDirs.map((d) => path.resolve(d))
        : [
              path.join(uiRoot, "scripts"),
              path.join(a03Root, "scripts"),
              path.join(workspaceRoot, "scripts"),
              path.join(workspaceRoot, "internal", "A03-xihe", "scripts"),
          ];
    const pkgPath = opts.pkgPath ? path.resolve(opts.pkgPath) : path.join(uiRoot, "package.json");
    const runnerPath = opts.runnerPath
        ? path.resolve(opts.runnerPath)
        : path.join(uiRoot, "scripts", "lint-gates.mjs");
    const docs = opts.scan
        ? opts.scan.map((p) => path.resolve(p))
        : [
              path.join(uiRoot, "AGENTS.md"),
              ...collectMarkdown(path.join(uiRoot, "docs")),
              ...collectMarkdown(path.join(a03Root, "docs")),
          ];
    return { uiRoot, pkgPath, runnerPath, scriptDirs, docs };
}

/** 已存在的脚本名集合（用于 (a) 引用真实性）。 */
export function knownGateScripts(scriptDirs) {
    const names = new Set();
    for (const dir of scriptDirs) {
        if (!isDir(dir)) continue;
        for (const entry of fs.readdirSync(dir)) {
            if (entry.endsWith(".mjs")) names.add(entry);
        }
    }
    return names;
}

/** (a) 文档引用的门名必须真实存在。 */
export function checkDocReferences({ docs, known, chainIds, chainFileNames, rootForRel }) {
    const findings = [];
    const checked = [];
    for (const file of docs) {
        if (!isFile(file)) continue;
        const rel = toPosix(path.relative(rootForRel, file)) || toPosix(file);
        const lines = fs.readFileSync(file, "utf8").split(/\r?\n/);
        lines.forEach((line, idx) => {
            for (const m of line.matchAll(CHAIN_ARG_RE)) {
                const id = m[1];
                if (PLACEHOLDER_ID_RE.test(id)) continue;
                checked.push({ file: rel, line: idx + 1, kind: "chain-id", name: id });
                if (!chainIds.has(id)) {
                    findings.push({
                        code: "E_GATE_REF_UNRESOLVED",
                        where: rel + ":" + (idx + 1),
                        detail:
                            '文档写 --gate "' + id + '=…" 但该 id 不在 package.json 的 lint 链里',
                    });
                }
            }
            for (const m of line.matchAll(GATE_FILE_RE)) {
                const token = m[1];
                const base = token.split("/").pop();
                if (!GATE_FILE_PREFIXES.some((p) => base.startsWith(p))) continue;
                if (/\.(?:test|spec)\.mjs$/.test(base)) continue;
                checked.push({ file: rel, line: idx + 1, kind: "file", name: base });
                if (known.has(base) || chainFileNames.has(base)) continue;
                findings.push({
                    code: "E_GATE_REF_UNRESOLVED",
                    where: rel + ":" + (idx + 1),
                    detail: "文档引用了不存在/已改名的门脚本 " + token,
                });
            }
        });
    }
    return { findings, checked };
}

/** (b) 禁止把门数写死成验收口径；历史运行读数登记但不判红（分级判据见 `CHAIN_CLAIM_PATTERNS`）。 */
export function checkHardcodedCounts({ docs, rootForRel }) {
    const findings = [];
    let evidenceCountLines = 0;
    for (const file of docs) {
        if (!isFile(file)) continue;
        const rel = toPosix(path.relative(rootForRel, file)) || toPosix(file);
        const lines = fs.readFileSync(file, "utf8").split(/\r?\n/);
        lines.forEach((line, idx) => {
            const hits = new Set();
            for (const re of CHAIN_CLAIM_PATTERNS) {
                for (const m of line.matchAll(re)) hits.add(m[0].trim());
            }
            for (const m of line.matchAll(RUNOUT_ACCEPTANCE_RE)) hits.add(m[0].trim());
            if (hits.size === 0) return;
            findings.push({
                code: "E_HARDCODED_GATE_COUNT",
                where: rel + ":" + (idx + 1),
                detail:
                    "文档写死门数 " +
                    [...hits].join(" / ") +
                    " ⇒ 改为引用来源（以 `pnpm lint` 末尾 `共 N 门` 汇总行为准）",
            });
        });
        lines.forEach((line) => {
            const claims = [...line.matchAll(RUNOUT_EVIDENCE_RE)].length;
            if (claims === 0) return;
            // 用 match() 而不是 test()：这几个正则是 /g，test() 会推进 lastIndex 让同一行二次判定失真。
            const flagged =
                CHAIN_CLAIM_PATTERNS.some((re) => line.match(re) !== null) ||
                line.match(RUNOUT_ACCEPTANCE_RE) !== null;
            if (!flagged) evidenceCountLines += 1;
        });
    }
    return { findings, evidenceCountLines };
}

/** (c1) lint 链里的命令必须指向真实文件。 */
export function checkChainCommands({ gates, uiRoot }) {
    const findings = [];
    let nodeCommands = 0;
    let binaryCommands = 0;
    let binarySkipped = 0;
    const binDir = path.join(uiRoot, "node_modules", ".bin");
    for (const gate of gates) {
        const parts = gate.command.split(/\s+/);
        if (parts[0] !== "node" || !parts[1]) {
            binaryCommands += 1;
            if (!isDir(binDir)) {
                binarySkipped += 1;
                continue;
            }
            const bin = parts[0];
            if (!isFile(path.join(binDir, bin)) && !isFile(path.join(binDir, bin + ".cmd"))) {
                findings.push({
                    code: "E_CHAIN_COMMAND_MISSING",
                    where: 'package.json lint --gate "' + gate.id + '="',
                    detail: "门 " + gate.id + " 调用的命令 `" + gate.command + "` 找不到可执行体",
                });
            }
            continue;
        }
        nodeCommands += 1;
        const target = path.resolve(uiRoot, parts[1]);
        if (!isFile(target)) {
            findings.push({
                code: "E_CHAIN_COMMAND_MISSING",
                where: 'package.json lint --gate "' + gate.id + '="',
                detail:
                    "门 " +
                    gate.id +
                    " 指向不存在的脚本 " +
                    toPosix(path.relative(uiRoot, target)) +
                    "（清单还在、实现已删 ⇒ 这道门永远不会真的跑）",
            });
        }
    }
    return { findings, nodeCommands, binaryCommands, binarySkipped };
}

/** (c2) runner 的 `共 N 门` 必须由清单长度推导。 */
export function checkRunnerDerivesCount(runnerPath) {
    const source = fs.readFileSync(runnerPath, "utf8");
    const findings = [];
    if (RUNNER_LITERAL_SUMMARY_RE.test(source) && !RUNNER_SUMMARY_RE.test(source)) {
        findings.push({
            code: "E_RUNNER_SUMMARY_LITERAL",
            where: toPosix(runnerPath),
            detail: "汇总行的 `共 N 门` 不是从清单长度推导 ⇒ 文档引用它会拿到假 N",
        });
    }
    return { findings, derives: RUNNER_SUMMARY_RE.test(source) };
}

/** 主判定。返回 { exit, report } 或 { exit: 2, error }。 */
export function evaluate(options = {}) {
    const { uiRoot, pkgPath, runnerPath, scriptDirs, docs } = resolveOptions(options);

    if (!isFile(pkgPath)) return { exit: 2, error: "读不到 package.json：" + pkgPath };
    if (!isFile(runnerPath)) return { exit: 2, error: "读不到 lint runner：" + runnerPath };

    let pkg;
    try {
        pkg = JSON.parse(fs.readFileSync(pkgPath, "utf8"));
    } catch (e) {
        return { exit: 2, error: "package.json 解析失败：" + e.message };
    }
    const lintScript = pkg?.scripts?.lint;
    if (typeof lintScript !== "string" || lintScript.length === 0) {
        return { exit: 2, error: "package.json 没有 scripts.lint" };
    }

    const gates = parseLintChain(lintScript);
    const chainIds = new Set(gates.map((g) => g.id));
    const chainFileNames = new Set(
        gates
            .flatMap((g) => [...String(g.command).matchAll(GATE_FILE_RE)])
            .map((m) => m[1].split("/").pop()),
    );

    if (docs.length === 0 || gates.length === 0) {
        return {
            exit: 1,
            report: {
                scannedDocs: docs.length,
                gates: gates.length,
                findings: [],
                codes: ["E_NOTHING_CHECKED"],
                message:
                    "扫描文档数 " +
                    docs.length +
                    " / lint 链条目数 " +
                    gates.length +
                    " ⇒ 有一个为 0，「什么都没扫到」不算绿",
            },
        };
    }

    const known = knownGateScripts(scriptDirs);
    const rootForRel = path.resolve(path.join(uiRoot, "..", ".."));

    const refs = checkDocReferences({ docs, known, chainIds, chainFileNames, rootForRel });
    // 「扫到 0 条门引用」也可能是抽取器坏了（正则不匹配 / 扫描根错）——同样不算绿。
    // 判据：文档集非空却一条门引用都没找到 ⇒ 抽取面已失效。
    if (refs.checked.length === 0) {
        return {
            exit: 1,
            report: {
                scannedDocs: docs.length,
                gates: gates.length,
                findings: [],
                codes: ["E_NOTHING_CHECKED"],
                message:
                    "扫了 " + docs.length + " 份文档但一条门引用都没抽到 ⇒ 抽取面失效，不作为通过",
            },
        };
    }
    const counts = checkHardcodedCounts({ docs, rootForRel });
    const chain = checkChainCommands({ gates, uiRoot });
    let runner;
    try {
        runner = checkRunnerDerivesCount(runnerPath);
    } catch (e) {
        return { exit: 2, error: "runner 读取失败：" + e.message };
    }

    const findings = [...refs.findings, ...counts.findings, ...chain.findings, ...runner.findings];
    const codes = [...new Set(findings.map((f) => f.code))];

    if (options.checkCount !== undefined) {
        const declared = Number(options.checkCount);
        if (!Number.isInteger(declared)) {
            return { exit: 2, error: "--check-count 需要整数，收到 " + options.checkCount };
        }
        if (declared !== gates.length) {
            findings.push({
                code: "E_COUNT_SOURCE_MISMATCH",
                where: "--check-count",
                detail:
                    "申报门数 " +
                    declared +
                    " != package.json lint 链条目数 " +
                    gates.length +
                    "（两源互校不成立）",
            });
            codes.push("E_COUNT_SOURCE_MISMATCH");
        }
    }

    return {
        exit: findings.length === 0 ? 0 : 1,
        report: {
            scannedDocs: docs.length,
            gateRefs: refs.checked.length,
            gates: gates.length,
            nodeCommands: chain.nodeCommands,
            binaryCommands: chain.binaryCommands,
            binarySkipped: chain.binarySkipped,
            evidenceCountLines: counts.evidenceCountLines,
            runnerDerivesCount: runner.derives,
            findings,
            codes,
        },
    };
}

function parseArgv(argv) {
    const options = {};
    let hasScan = false;
    for (let i = 0; i < argv.length; i += 1) {
        const a = argv[i];
        if (a === "--json") options.json = true;
        else if (a === "--scan") {
            hasScan = true;
            options.scan ??= [];
            options.scan.push(argv[++i]);
        } else if (a === "--ui-root") options.uiRoot = argv[++i];
        else if (a === "--a03-root") options.a03Root = argv[++i];
        else if (a === "--workspace-root") options.workspaceRoot = argv[++i];
        else if (a === "--pkg") options.pkgPath = argv[++i];
        else if (a === "--runner") options.runnerPath = argv[++i];
        else if (a === "--script-dir") {
            options.scriptDirs ??= [];
            options.scriptDirs.push(argv[++i]);
        } else if (a === "--check-count") options.checkCount = argv[++i];
        else return { usageError: "未知参数: " + a };
    }
    if (hasScan && (!options.scan || options.scan.includes(undefined))) {
        return { usageError: "--scan 缺少值" };
    }
    return { options };
}

export function runCli(argv) {
    const parsed = parseArgv(argv);
    if (parsed.usageError) {
        console.error("gate-docs-sync: " + parsed.usageError);
        console.error(
            "用法: node scripts/check-gate-docs-sync.mjs [--json] [--scan <path>] [--check-count <n>]",
        );
        return 2;
    }
    const result = evaluate(parsed.options);
    if (result.error) {
        console.error("gate-docs-sync: " + result.error);
        return 2;
    }
    if (parsed.options.json) {
        console.log(JSON.stringify(result.report, null, 2));
        return result.exit;
    }
    const r = result.report;
    if (r.message) {
        console.error("gate-docs-sync: E_NOTHING_CHECKED " + r.message);
        return result.exit;
    }
    if (result.exit === 0) {
        console.log(
            "gate-docs-sync: PASS docs=" +
                r.scannedDocs +
                " 门名引用=" +
                r.gateRefs +
                " 链=" +
                r.gates +
                " (node=" +
                r.nodeCommands +
                " bin=" +
                r.binaryCommands +
                (r.binarySkipped ? " bin-skipped=" + r.binarySkipped : "") +
                ") 历史读数行=" +
                r.evidenceCountLines +
                " runner推导N=" +
                r.runnerDerivesCount,
        );
        return 0;
    }
    console.error(
        "gate-docs-sync: FAIL findings=" + r.findings.length + " codes=" + r.codes.join(","),
    );
    for (const f of r.findings) {
        console.error("  " + f.code + "  " + f.where + "  " + f.detail);
    }
    console.error("  上下文：docs=" + r.scannedDocs + " 链=" + r.gates + " 门名引用=" + r.gateRefs);
    return 1;
}

const invokedDirectly =
    process.argv[1] !== undefined &&
    import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href;
if (invokedDirectly) process.exit(runCli(process.argv.slice(2)));
