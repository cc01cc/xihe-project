#!/usr/bin/env node
/**
 * task-1660 / check:event-keys —— 事件 key 结构门禁（默认 report-only）。
 *
 * 根因是事件 key 在业务代码里裸写，旧门只能靠手写 domain 白名单猜语义。本门不猜：
 * 每个模块有一个事件常量入口（SSOT），门只做结构校验，并把 wire 面裸写当债务棘轮。
 *
 * RED 判据：
 *   ① `ssot-missing`：某模块的事件常量入口不存在；
 *   ② `duplicate-key`：同模块重复声明同一 key 且 owner/kind 不一致；
 *   ③ `cross-module-conflict`：同一 key 由多个模块以不同 owner 声明；
 *   ④ `missing-owner-kind` / `unknown-kind`：声明不完整或 kind 未登记；
 *   ⑤ `alias-retired`：alias 已过 `retireAfter` 仍留在 SSOT；
 *   ⑥ `undeclared-wire-literal` / `bare-write-of-declared-key`：wire 面裸写。
 *
 * 生产面 `event=<snake>` 是日志名，不再按 domain 白名单判定（语义归 DEV-004 与卡面读数）。
 * wire 面只按**形态**识别（发送/订阅调用点），不按名字猜语义，避免把工具名、状态枚举误判成事件。
 *
 * 默认 `--report-only` 恒 exit 0；`--enforce` 才在 RED>0 时 exit 1。
 * `--write-baseline` 生成 wire 裸写债务清单（只登记存量裸写，只减不增）。
 *
 * 零依赖（Node 24）；单次全树扫描目标 ≤2s。
 */
import { existsSync, readFileSync, readdirSync, writeFileSync } from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";
import { A03_ROOT } from "../paths.mts";

/**
 * 四模块事件常量入口（SSOT）。新增 wire 事件先在这里登记 owner/kind，再由业务代码引用常量。
 */
export const SSOT_FILES = {
    control_plane: "packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/event/EventKeys.java",
    agent: "packages/agent/src/xihe_agent/event_keys.py",
    runtime: "packages/runtime/src/event_keys.rs",
    ui: "packages/ui/src/features/workspace/chat/eventKeys.ts",
};

/** 已登记的 surface kind；新增 surface 必须同时给出语义，不能被声明随手发明。 */
export const KINDS = new Set([
    "sse",
    "user_sse",
    "workspace_event",
    "agent_event",
    "channel_event",
    "log",
]);

const KEY_RE = /^[a-z][a-z0-9_.]*$/;

/**
 * wire 裸写的形态判据，分两档。每条都依赖调用点**形状**，不依赖事件名语义：
 *
 * - `strict`：该形状的字符串字面量一定是事件名（CP `sse.send(sessionId, "x")`、
 *   `SseEmitter.event().name("x")`、`AgentEvent(type="x")`、`render_sse("x", ...)`），
 *   所以任何裸写都判红——包括 SSOT 未登记的新 key。
 * - `declaredOnly`：该形状同时承载别的语义（UI `x.event === "s"` / `x.kind === "s"`、
 *   Runtime `{"kind": "s"}` 也可能是 DTO 字段），因此只在字面量**命中已登记 key** 时判红。
 *   未登记的字面量交给 strict 档与 review，不在此猜语义。
 *
 * 刻意不扫 `case "x"`：UI 的 switch 同时用于事件名、工具名与状态枚举（`case "error"` 既可能是
 * SSE 事件也可能是 terminal outcome），按形状无法区分，扫了就是猜。
 */
const WIRE_PATTERNS = [
    {
        surface: "cp_sse_send",
        tier: "strict",
        re: /\.send\(\s*[^,;]+,\s*"([a-z][a-z0-9_.]*)"/g,
    },
    { surface: "cp_sse_name", tier: "strict", re: /\.name\(\s*"([a-z][a-z0-9_.]*)"/g },
    {
        surface: "agent_event_type",
        tier: "strict",
        re: /AgentEvent\(\s*type="([a-z][a-z0-9_.]*)"/g,
    },
    {
        surface: "durable_event_type",
        tier: "strict",
        re: /(?<![\w.])type="([a-z][a-z0-9_.]*)"/g,
    },
    { surface: "py_render_sse", tier: "strict", re: /render_sse\(\s*"([a-z][a-z0-9_.]*)"/g },
    {
        surface: "ui_frame_event",
        tier: "declaredOnly",
        // 用双重 lookbehind 而不是 `^`：`} else if (frame.event === "x")` 不在行首，
        // 锚在行首会漏检；`(?<![\w.$])` 保证不从标识符中间起匹配，
        // `(?<!typeof\s)` 排除 `typeof parsed.event === "string"` 这类类型守卫。
        re: /(?<![\w.$])(?<!typeof\s)[\w.$[\]]+\.event\s*===\s*"([a-z][a-z0-9_.]*)"/g,
    },
    {
        surface: "ui_event_kind",
        tier: "declaredOnly",
        // 只认 `event.kind === "x"`：`.kind` 在 UI 里同时是凭证/条目/动作判别字段
        // （`credential.kind === "token"`），放宽到任意接收者就会把 DTO 当事件。
        re: /(?:^|[^\w.])event\.kind\s*===\s*"([a-z][a-z0-9_.]*)"/g,
    },
    {
        surface: "rust_json_kind",
        tier: "declaredOnly",
        re: /"kind":\s*"([a-z][a-z0-9_.]*)"/g,
    },
    {
        // 跨 lane 的 wire 常量绑定（`export const PLUGIN_BINDING_EVENT_KIND = "plugin_binding"`）：
        // 名字已经声明了它是事件名，因此是确定的形态。
        surface: "event_kind_constant",
        tier: "declaredOnly",
        re: /\b[A-Z0-9_]*EVENT_KIND\b\s*=\s*"([a-z][a-z0-9_.]*)"/g,
    },
];

/** 每个模块只跑自己的形态；跨模块套用会把同名不同义的东西误判。 */
const SURFACE_KINDS = {
    control_plane: new Set(["cp_sse_send", "cp_sse_name"]),
    agent: new Set(["agent_event_type", "durable_event_type", "py_render_sse"]),
    runtime: new Set(["rust_json_kind"]),
    ui: new Set(["ui_frame_event", "ui_event_kind", "event_kind_constant"]),
};

const MODULE_ROOTS = {
    control_plane: "packages/control-plane/src/main/java",
    agent: "packages/agent/src",
    runtime: "packages/runtime/src",
    ui: "packages/ui/src",
};

function asDateOnly(value) {
    return new Date(`${value}T23:59:59.999Z`);
}

function addDeclaration(state, module, key, owner, kind) {
    if (!KEY_RE.test(String(key ?? ""))) {
        state.structural.push({
            module,
            key: String(key ?? ""),
            rule: "invalid-key",
            detail: "key 必须是小写 snake/dotted 标识符",
        });
        return;
    }
    if (!owner || !kind) {
        state.structural.push({
            module,
            key,
            rule: "missing-owner-kind",
            detail: `owner/kind 缺失（owner=${owner || "-"} kind=${kind || "-"}）`,
        });
        return;
    }
    if (!KINDS.has(kind)) {
        state.structural.push({
            module,
            key,
            rule: "unknown-kind",
            detail: `kind 未登记（${kind}）；允许 ${[...KINDS].join("/")}`,
        });
        return;
    }
    const previous = state.declarations.get(key) ?? [];
    for (const item of previous) {
        if (item.module === module && (item.owner !== owner || item.kind !== kind)) {
            state.structural.push({
                module,
                key,
                rule: "duplicate-key",
                detail: `同模块重复声明且归属不一致（${item.owner}/${item.kind} vs ${owner}/${kind}）`,
            });
        }
    }
    state.declarations.set(key, [...previous, { module, owner, kind }]);
}

const DECLARATION_RES = [
    /EventKey\.of\(\s*"([^"]+)"\s*,\s*"([^"]*)"\s*,\s*"([^"]*)"\s*\)/g,
    /EventKey\(\s*"([^"]+)"\s*,\s*"([^"]*)"\s*,\s*"([^"]*)"\s*\)/g,
    /event_key\(\s*"([^"]+)"\s*,\s*"([^"]*)"\s*,\s*"([^"]*)"\s*\)/g,
    /eventKey\(\s*"([^"]+)"\s*,\s*"([^"]*)"\s*,\s*"([^"]*)",?\s*\)/g,
];

function parseDeclarations(text, module, state) {
    for (const re of DECLARATION_RES) {
        re.lastIndex = 0;
        for (const match of text.matchAll(re)) {
            addDeclaration(state, module, match[1], match[2], match[3]);
        }
    }
}

/**
 * 读取四模块 SSOT ⇒ key 声明集 + 结构问题 + 过期 alias。
 *
 * @param {string} root
 * @param {{groups?: Array<{canonical:string, aliases?: Array<{key:string, retireAfter?: string}>}>}} semantics
 * @param {string} today
 */
export function readSsot(root, semantics = { groups: [] }, today = new Date().toISOString().slice(0, 10)) {
    const state = { declarations: new Map(), structural: [], missing: [] };
    for (const [module, rel] of Object.entries(SSOT_FILES)) {
        const file = path.join(root, rel);
        if (!existsSync(file)) {
            state.missing.push(rel);
            continue;
        }
        parseDeclarations(readFileSync(file, "utf8"), module, state);
    }

    const groups = Array.isArray(semantics?.groups) ? semantics.groups : [];
    const aliasKeys = new Set(
        groups.flatMap((group) => (Array.isArray(group.aliases) ? group.aliases : []).map((a) => a.key)),
    );
    const present = scanAliasLiterals(root, aliasKeys);
    const todayMs = asDateOnly(today).getTime();
    for (const group of groups) {
        for (const alias of Array.isArray(group.aliases) ? group.aliases : []) {
            const inSsot = state.declarations.has(alias.key);
            const locations = present.get(alias.key) ?? [];
            if (!inSsot && locations.length === 0) continue;
            const where = inSsot
                ? "SSOT 仍声明"
                : `仍在代码里出现（${locations.slice(0, 3).join(", ")}）`;
            if (alias.retireAfter && asDateOnly(alias.retireAfter).getTime() < todayMs) {
                state.structural.push({
                    module: state.declarations.get(alias.key)?.[0]?.module ?? "code",
                    key: alias.key,
                    rule: "alias-retired",
                    detail: `alias 已过 retireAfter=${alias.retireAfter} 但${where}；canonical ${group.canonical}`,
                });
            } else {
                state.structural.push({
                    module: state.declarations.get(alias.key)?.[0]?.module ?? "code",
                    key: alias.key,
                    rule: "alias-in-migration-window",
                    detail: `alias 仍在迁移窗口（canonical ${group.canonical}，至 ${alias.retireAfter ?? "未定"}）；${where}`,
                });
            }
        }
    }

    for (const [key, entries] of state.declarations) {
        const owners = new Set(entries.map((entry) => entry.owner));
        const modules = new Set(entries.map((entry) => entry.module));
        if (modules.size > 1 && owners.size > 1) {
            state.structural.push({
                module: [...modules].join(","),
                key,
                rule: "cross-module-conflict",
                detail: `同一 key 由多模块以不同 owner 声明（${[...owners].join("/")}）`,
            });
        }
    }

    return state;
}

/**
 * 只查语义登记表中**显式登记的 alias** 是否还在代码里出现。
 *
 * 这不是 domain 猜测：alias 名单由 `config/event-keys-semantics.json` 人工登记，
 * 门只负责在它过期后确认「还活着」，因此能报告真实的改名欠账。
 */
function scanAliasLiterals(root, aliasKeys) {
    if (aliasKeys.size === 0) return new Map();
    const hits = new Map();
    for (const relRoot of Object.values(MODULE_ROOTS)) {
        const abs = path.join(root, relRoot);
        if (!existsSync(abs)) continue;
        walkFiles(abs, (full, rel) => {
            let text;
            try {
                text = readFileSync(full, "utf8");
            } catch {
                return;
            }
            const lines = text.split("\n");
            for (let index = 0; index < lines.length; index += 1) {
                const line = lines[index];
                if (isComment(line.trimStart())) continue;
                for (const match of line.matchAll(LOG_EVENT_RE)) {
                    const key = match[1];
                    if (!aliasKeys.has(key)) continue;
                    hits.set(key, [...(hits.get(key) ?? []), `${rel}:${index + 1}`]);
                }
            }
        });
    }
    return hits;
}

const LOG_EVENT_RE = /\bevent=([a-z][a-z0-9_]*)/g;

function isComment(trimmed) {
    return (
        trimmed.startsWith("//") ||
        trimmed.startsWith("*") ||
        trimmed.startsWith("/*") ||
        trimmed.startsWith("#") ||
        trimmed.startsWith("--")
    );
}

function walkFiles(root, onFile) {
    const stack = [root];
    let scanned = 0;
    while (stack.length > 0) {
        const current = stack.pop();
        let entries;
        try {
            entries = readdirSync(current, { withFileTypes: true });
        } catch {
            continue;
        }
        for (const entry of entries) {
            const full = path.join(current, entry.name);
            if (entry.isDirectory()) {
                if (["node_modules", "target", ".venv", "dist", ".git", "__pycache__"].includes(entry.name)) continue;
                if (["test", "tests", "__tests__", "docs", "plans", "e2e", "__poc__"].includes(entry.name)) continue;
                stack.push(full);
                continue;
            }
            if (!/\.(java|py|rs|ts|vue)$/.test(entry.name)) continue;
            if (/\.(spec|test)\.(ts|mjs|js)$/.test(entry.name)) continue;
            scanned += 1;
            onFile(full, toPosix(path.relative(root, full)));
        }
    }
    return scanned;
}

function toPosix(value) {
    return value.split(path.sep).join("/");
}

/**
 * 扫描 wire 面裸写。返回按 `module|key|location` 排序、去重的清单。
 *
 * @param {string} root
 * @returns {Array<{module:string, key:string, location:string, surface:string}>}
 */
export function scanBareWrites(root, declaredKeys = new Set()) {
    const bare = [];
    const ssotPaths = new Set(Object.values(SSOT_FILES));
    for (const [module, relRoot] of Object.entries(MODULE_ROOTS)) {
        const abs = path.join(root, relRoot);
        if (!existsSync(abs)) continue;
        const allowed = SURFACE_KINDS[module];
        walkFiles(abs, (full, rel) => {
            if (ssotPaths.has(rel)) return;
            let text;
            try {
                text = readFileSync(full, "utf8");
            } catch {
                return;
            }
            const lines = text.split("\n");
            for (let index = 0; index < lines.length; index += 1) {
                const line = lines[index];
                if (isComment(line.trimStart())) continue;
                for (const { surface, tier, re } of WIRE_PATTERNS) {
                    if (!allowed.has(surface)) continue;
                    re.lastIndex = 0;
                    for (const match of line.matchAll(re)) {
                        const key = match[1];
                        // declaredOnly 档：非 SSOT 登记的 key 属别的语义，不猜。
                        if (tier === "declaredOnly" && !declaredKeys.has(key)) continue;
                        bare.push({
                            module,
                            key,
                            surface,
                            location: `${rel}:${index + 1}`,
                        });
                    }
                }
            }
        });
    }
    const deduped = new Map();
    for (const item of bare) {
        deduped.set(bareId(item), item);
    }
    return [...deduped.values()].sort((a, b) => bareId(a).localeCompare(bareId(b)));
}

export function bareId(item) {
    return `${item.module}|${item.key}|${item.location}`;
}

/**
 * 纯求值：SSOT 声明 + 裸写清单 + 基线 ⇒ RED/YELLOW。
 *
 * alias 时效由 `readSsot` 判（它需要 `today`），这里只做结构问题与 wire 债务的汇总。
 *
 * @param {{ssot: {declarations: Map, structural: Array, missing: Array}, bare: Array, baseline: object}} input
 */
export function evaluate({ ssot, bare, baseline }) {
    const red = [];
    const yellow = [];
    // 基线形态：`entries` 是 `id -> {module,key,location,surface}`（check-baseline-schema 要求）；
    // 早期手写形态 `bareWrites: [id]` 仍可读，便于 review 时手工比对。
    const debt = new Set(
        baseline?.entries && typeof baseline.entries === "object"
            ? Object.keys(baseline.entries)
            : (baseline?.bareWrites ?? []),
    );
    for (const rel of ssot.missing) {
        red.push({ module: "-", key: rel, rule: "ssot-missing", detail: "模块事件常量入口不存在" });
    }
    for (const finding of ssot.structural) {
        if (finding.rule === "alias-in-migration-window") {
            yellow.push(finding);
            continue;
        }
        // 过期 alias 与结构问题（重复/冲突/缺 owner/缺入口）一律 RED，不进债务基线：
        // 它们必须当场改名收口，登记豁免只会把欠账藏进基线。
        red.push(finding);
    }

    const declared = new Set(ssot.declarations.keys());
    const seen = new Set();
    const liveDebt = new Set();
    for (const item of bare) {
        const id = bareId(item);
        if (seen.has(id)) continue;
        seen.add(id);
        if (debt.has(id)) {
            liveDebt.add(id);
            continue;
        }
        red.push({
            module: item.module,
            key: item.key,
            rule: declared.has(item.key) ? "bare-write-of-declared-key" : "undeclared-wire-literal",
            detail: declared.has(item.key)
                ? `key 已在 SSOT 声明但调用点仍裸写（${item.surface} @ ${item.location}）`
                : `wire 面裸写未登记 key（${item.surface} @ ${item.location}）`,
        });
    }

    const retiredDebt = [...debt].filter((id) => !liveDebt.has(id));
    return { red, yellow, retiredDebt, declared };
}

function readJson(file) {
    return JSON.parse(readFileSync(file, "utf8"));
}

/**
 * 生成 wire 裸写债务清单。日志名与过期 alias 都不进基线——后者必须当场改名收口。
 *
 * @param {Array<{module:string,key:string,location:string,surface:string}>} bare
 */
export function buildBaseline(bare) {
    const entries = {};
    for (const item of bare) {
        const id = bareId(item);
        entries[id] = { module: item.module, key: item.key, location: item.location, surface: item.surface };
    }
    return {
        schema: "xh-baseline/v1",
        _note:
            "task-1660 check:event-keys 基线：只登记 wire 面存量裸写（跨卡/跨写域暂时不能收口的调用点）。" +
            "日志名不再进基线，过期 alias 也不进基线（必须当场改名）。清单只减不增；收口一处就删一行。由 " +
            "`node packages/xhkit/src/gates/check-event-keys.mts --write-baseline` 生成。",
        generatedAt: new Date().toISOString(),
        counts: { bareWrites: Object.keys(entries).length },
        entries,
    };
}

function parseArgs(argv) {
    const options = {
        root: A03_ROOT,
        baseline: null,
        semantics: null,
        enforce: false,
        json: false,
        writeBaseline: false,
        today: null,
    };
    for (let index = 0; index < argv.length; index += 1) {
        const arg = argv[index];
        if (arg === "--enforce") options.enforce = true;
        else if (arg === "--report-only") options.enforce = false;
        else if (arg === "--json") options.json = true;
        else if (arg === "--write-baseline") options.writeBaseline = true;
        else if (arg === "--root") options.root = path.resolve(argv[++index]);
        else if (arg === "--baseline") options.baseline = path.resolve(argv[++index]);
        else if (arg === "--semantics") options.semantics = path.resolve(argv[++index]);
        else if (arg === "--today") options.today = argv[++index];
        else if (arg === "--help" || arg === "-h") options.help = true;
        else throw new Error(`unknown argument: ${arg}`);
    }
    options.baseline ??= path.join(options.root, "config/event-keys-baseline.json");
    options.semantics ??= path.join(options.root, "config/event-keys-semantics.json");
    return options;
}

function printReport(evaluation, bare, ssot, elapsedMs, options, debtLive, debtTotal) {
    const lines = [
        `[check:event-keys] mode=${options.enforce ? "enforce" : "report-only"}`,
        `root: ${options.root}`,
        `ssot: ${ssot.declarations.size} declared keys across ${
            Object.keys(SSOT_FILES).length - ssot.missing.length
        }/${Object.keys(SSOT_FILES).length} modules`,
        `wire bare writes: ${bare.length} (baselined debt ${debtLive}/${debtTotal})`,
        `RED   ${evaluation.red.length}`,
        `YELLOW ${evaluation.yellow.length}`,
    ];
    if (evaluation.retiredDebt.length > 0) {
        lines.push(`DEBT_RETIRED ${evaluation.retiredDebt.length}（基线可收缩）`);
    }
    lines.push(`elapsed ${elapsedMs.toFixed(0)}ms`);
    for (const item of evaluation.red.slice(0, 30)) {
        lines.push(`  RED [${item.module}] ${item.key} — ${item.rule}: ${item.detail}`);
    }
    for (const item of evaluation.yellow.slice(0, 20)) {
        lines.push(`  YELLOW [${item.module}] ${item.key} — ${item.rule}: ${item.detail}`);
    }
    return lines.join("\n");
}

function main(argv) {
    const options = parseArgs(argv);
    if (options.help) {
        console.log(
            "usage: node packages/xhkit/src/gates/check-event-keys.mts [--report-only|--enforce] [--json] [--write-baseline] [--root DIR] [--baseline FILE] [--semantics FILE] [--today YYYY-MM-DD]",
        );
        return 0;
    }
    const started = performance.now();
    const semantics = existsSync(options.semantics)
        ? readJson(options.semantics)
        : { groups: [] };
    const today = options.today ?? new Date().toISOString().slice(0, 10);
    const ssot = readSsot(options.root, semantics, today);
    const bare = scanBareWrites(options.root, new Set(ssot.declarations.keys()));
    const elapsedMs = performance.now() - started;

    if (options.writeBaseline) {
        const baseline = buildBaseline(bare);
        writeFileSync(options.baseline, `${JSON.stringify(baseline, null, 2)}\n`, "utf8");
        console.log(
            `[check:event-keys] wrote ${options.baseline} (${baseline.counts.bareWrites} bare-write debt entries) in ${elapsedMs.toFixed(0)}ms`,
        );
        return 0;
    }

    options.baselineExists = existsSync(options.baseline);
    if (!options.baselineExists) {
        console.error(`[check:event-keys] baseline missing: ${options.baseline}`);
        return 2;
    }
    const baseline = readJson(options.baseline);
    const evaluation = evaluate({ ssot, bare, baseline });
    const debtIds = new Set(
        baseline?.entries && typeof baseline.entries === "object"
            ? Object.keys(baseline.entries)
            : (baseline?.bareWrites ?? []),
    );
    const live = bare.filter((item) => debtIds.has(bareId(item))).length;
    if (options.json) {
        console.log(
            JSON.stringify(
                {
                    mode: options.enforce ? "enforce" : "report-only",
                    declared: ssot.declarations.size,
                    ssotMissing: ssot.missing,
                    bareWrites: bare.length,
                    red: evaluation.red,
                    yellow: evaluation.yellow,
                    retiredDebt: evaluation.retiredDebt,
                    elapsedMs: Number(elapsedMs.toFixed(1)),
                },
                null,
                2,
            ),
        );
    } else {
        console.log(printReport(evaluation, bare, ssot, elapsedMs, options, live, debtIds.size));
    }
    if (options.enforce && evaluation.red.length > 0) return 1;
    return 0;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
    try {
        process.exit(main(process.argv.slice(2)));
    } catch (error) {
        console.error(`[check:event-keys] scan error: ${error.message}`);
        process.exit(2);
    }
}
