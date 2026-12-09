#!/usr/bin/env node
/**
 * shrinkTo 载体门（task-1254）：每条长度门豁免都必须指向一个真实的承接卡/决策。
 *
 * 存在理由：`length-gates.config.json` 的 113 条 `shrinkTo` 全部写成「后续拆分卡（待立项）」，
 * 没有一条能解析到真实 `task-N` / `D-N`。这类豁免只保证「现在别长」，却没有人会去拆，
 * 基线与 shrinkTo 会一起沉淀成永久技术债。
 *
 * 判据（每条 shrinkTo 产生一个 carrier）：
 *   1) 文本含 `task-<n>` / `D-<n>` ⇒ 该号必须能在卡账或台账里解析到，否则「卡号不存在」；
 *   2) 文本不含号 ⇒ 必须在 baseline 里登记，且登记的 `owner` 也必须能解析到；
 *   3) 两者都没有 ⇒ 无载体。
 * 输出 `可解析 N / 无载体 M`，M > 0 ⇒ exit 1（红度 = 无主债条数）。
 *
 * baseline 只减不增：`entries` 数量超过 `frozen` ⇒ E_BASELINE_GROWTH（exit 2）。
 *
 * 用法：
 *   node packages/xhkit/src/gates/check-shrink-carriers.mts
 *   node packages/xhkit/src/gates/check-shrink-carriers.mts --config <cfg> --baseline <json> --root <repo>
 *   node packages/xhkit/src/gates/check-shrink-carriers.mts --report-only
 *   node packages/xhkit/src/gates/check-shrink-carriers.mts --selftest
 *
 * 退出码：0 通过｜1 存在无载体｜2 判不了（配置/基线坏、扫描集为空）
 */
import { readFileSync, readdirSync, existsSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { parse, EXIT_CODES } from "../../../devkit-core/src/kernel/index.mts";

const SCRIPT_DIR = dirname(fileURLToPath(import.meta.url));
const DEFAULT_CONFIG = join(SCRIPT_DIR, "length-gates.config.json");
const DEFAULT_BASELINE = join(SCRIPT_DIR, "shrink-carriers.baseline.json");
const TASK_REF = /task-\d+/g;
const DECISION_REF = /D-\d+/g;

const toPosix = (value) => value.split(String.fromCharCode(92)).join("/");

/** Every configured shrinkTo, with a stable key so baseline entries survive edits. */
export function collectEntries(config) {
    const entries = [];
    const add = (container, path, entry) => {
        if (typeof entry?.shrinkTo !== "string") return;
        // 规范化成 POSIX 分隔符：基线的 key 一律用 `/`，若配置里出现 Windows 反斜杠而不归一，
        // 整张 baseline 会静默失配（全被当成"未登记"）。toPosix 即为此而设，之前漏调用。
        const posixPath = toPosix(path);
        entries.push({ key: container + "|" + posixPath, container, path: posixPath, shrinkTo: entry.shrinkTo });
    };
    for (const [name, profile] of Object.entries(config?.fileSizeProfiles ?? {})) {
        for (const [path, entry] of Object.entries(profile?.baseline?.files ?? {})) {
            add("fileSizeProfiles." + name, path, entry);
        }
    }
    for (const [name, baseline] of Object.entries(config?.checkstyleBaselines ?? {})) {
        for (const [path, entry] of Object.entries(baseline?.files ?? {})) {
            add("checkstyleBaselines." + name, path, entry);
        }
    }
    return entries;
}

function walkTaskCards(dir, sink) {
    if (!existsSync(dir)) return;
    for (const item of readdirSync(dir, { withFileTypes: true })) {
        const full = join(dir, item.name);
        if (item.isDirectory()) walkTaskCards(full, sink);
        else if (/^task-\d+\.md$/.test(item.name)) sink.add(item.name.replace(/\.md$/, ""));
    }
}

/** Known card ids (file names + card index) and decision ids (ledger text). */
export function loadKnownRefs({ root, cardsRoot, ledgers }) {
    const tasks = new Set();
    walkTaskCards(resolve(root, cardsRoot), tasks);
    const indexFile = resolve(root, cardsRoot, "index.json");
    if (existsSync(indexFile)) {
        try {
            const index = JSON.parse(readFileSync(indexFile, "utf8"));
            for (const card of index?.cards ?? []) {
                if (typeof card?.id === "string") tasks.add(card.id);
            }
        } catch {
            // A broken card index is not this gate's failure; file names still resolve.
        }
    }
    const decisions = new Set();
    for (const ledger of ledgers ?? []) {
        const file = resolve(root, ledger);
        if (!existsSync(file)) continue;
        for (const match of readFileSync(file, "utf8").matchAll(/\bD-\d+\b/g)) {
            decisions.add(match[0]);
        }
    }
    return { tasks, decisions };
}

function refsIn(text) {
    return {
        tasks: [...text.matchAll(TASK_REF)].map((m) => m[0]),
        decisions: [...text.matchAll(DECISION_REF)].map((m) => m[0]),
    };
}

function unresolved(refs, known) {
    const missing = [];
    for (const task of refs.tasks) if (!known.tasks.has(task)) missing.push("卡号不存在 " + task);
    for (const decision of refs.decisions) {
        if (!known.decisions.has(decision)) missing.push("决策号不存在 " + decision);
    }
    return missing;
}

/**
 * Pure evaluation: no printing, no process.exit. Callers decide what red means.
 */
export function evaluateShrinkCarriers({ config, root, baselinePath, cardsRoot, ledgers }) {
    const entries = collectEntries(config);
    if (entries.length === 0) {
        return { exitCode: EXIT_CODES.STRUCTURAL, resolvable: 0, unowned: 0, problems: ["扫描集为空：配置里没有任何 shrinkTo"], hints: [] };
    }
    let baseline;
    try {
        baseline = JSON.parse(readFileSync(resolve(root, baselinePath), "utf8"));
    } catch (error) {
        return { exitCode: EXIT_CODES.STRUCTURAL, resolvable: 0, unowned: 0, problems: ["基线不可读：" + error.message], hints: [] };
    }
    const registered = baseline?.entries ?? {};
    const frozen = Number(baseline?.frozen ?? Object.keys(registered).length);
    if (Object.keys(registered).length > frozen) {
        return {
            exitCode: EXIT_CODES.STRUCTURAL,
            resolvable: 0,
            unowned: 0,
            problems: ["E_BASELINE_GROWTH baseline 只减不增：entries=" + Object.keys(registered).length + " > frozen=" + frozen],
            hints: [],
        };
    }
    const known = loadKnownRefs({ root, cardsRoot, ledgers });
    const problems = [];
    const hints = [];
    let resolvable = 0;
    let unowned = 0;
    const seen = new Set();

    for (const entry of entries) {
        seen.add(entry.key);
        const refs = refsIn(entry.shrinkTo);
        if (refs.tasks.length > 0 || refs.decisions.length > 0) {
            const missing = unresolved(refs, known);
            if (missing.length === 0) resolvable += 1;
            else {
                unowned += 1;
                problems.push(entry.path + " :: " + missing.join(" / "));
            }
            continue;
        }
        const row = registered[entry.key];
        if (!row) {
            unowned += 1;
            problems.push(entry.path + " :: 未登记（新增的豁免必须先在 " + baselinePath + " 里给出 owner）");
            continue;
        }
        if (typeof row.owner !== "string" || row.owner.trim() === "") {
            unowned += 1;
            problems.push(entry.path + " :: 无载体（baseline owner 为空）");
            continue;
        }
        const ownerRefs = refsIn(row.owner);
        const missing = unresolved(ownerRefs, known);
        if (ownerRefs.tasks.length === 0 && ownerRefs.decisions.length === 0) {
            unowned += 1;
            problems.push(entry.path + " :: owner 不是可解析的 task-/D- 号：" + row.owner);
        } else if (missing.length > 0) {
            unowned += 1;
            problems.push(entry.path + " :: owner " + missing.join(" / "));
        } else {
            resolvable += 1;
        }
    }

    for (const key of Object.keys(registered)) {
        if (!seen.has(key)) hints.push("baseline 条目已无对应 shrinkTo，可删除：" + key);
    }

    return {
        exitCode: unowned > 0 ? EXIT_CODES.FAIL : EXIT_CODES.OK,
        resolvable,
        unowned,
        problems,
        hints,
    };
}

function loadConfig(path) {
    try {
        return JSON.parse(readFileSync(path, "utf8"));
    } catch (error) {
        console.error("FAIL shrink-carriers: 读不到配置 " + path + "（" + error.message + "）");
        process.exit(EXIT_CODES.STRUCTURAL);
    }
}

function main(argv) {
    const { values } = parse(argv, {
        strings: ["config", "baseline", "root"],
        booleans: ["report-only", "json", "help"],
    });
    if (values.help) {
        console.log("用法: node packages/xhkit/src/gates/check-shrink-carriers.mts [--config <cfg>] [--baseline <json>] [--root <repo>] [--report-only] [--json]");
        return EXIT_CODES.OK;
    }
    const configPath = resolve(values.config ?? DEFAULT_CONFIG);
    const config = loadConfig(configPath);
    const root = resolve(values.root ?? dirname(configPath), config.repoRoot ?? "..");
    const settings = config.shrinkCarriers ?? {};
    const report = evaluateShrinkCarriers({
        config,
        root,
        baselinePath: values.baseline ?? settings.baseline ?? DEFAULT_BASELINE,
        cardsRoot: settings.cardsRoot ?? "../internal/A03-xihe/cards",
        ledgers: settings.ledgers ?? ["../internal/A03-xihe/docs/lead-decisions-ledger-2.md"],
    });
    if (values.json) {
        console.log(JSON.stringify(report, null, 2));
    } else {
        console.log((report.exitCode === EXIT_CODES.OK ? "PASS" : "FAIL") + " shrink-carriers: 可解析 " + report.resolvable + " / 无载体 " + report.unowned);
        for (const hint of report.hints) console.log("HINT  " + hint);
        for (const problem of report.problems) console.log("FAIL  " + problem);
    }
    if (values["report-only"]) return EXIT_CODES.OK;
    return report.exitCode;
}

const invokedDirectly =
    process.argv[1] !== undefined &&
    import.meta.url === pathToFileURL(resolve(process.argv[1])).href;
if (invokedDirectly) process.exit(main(process.argv.slice(2)));
