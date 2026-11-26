#!/usr/bin/env node
/**
 * 术语表标识对账门（XH）—— check terminology identifiers against real code.
 *
 * 背景：DEV-032 是 XH 的概念闸门（一概念一正名 + 反例）。术语表里写的"正名/表名/类名"
 * 一旦与代码实际不符（例：`service principal` 只写 legacy 名、`agent_tool_attempts` 从未存在），
 * 读者会照着不存在的名字去 grep、写代码或写 spec。本脚本把这件事做成可重复执行的门。
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * ⚠️ 下面这条教训必须保留（漏一次语料就产生一批假结论）：
 *
 *   跨语言仓库里，语料不覆盖四种语言包 + SQL/YAML/JSON 时，"零命中"结论不可信。
 *
 *   实证（PLAN-0622 M0.3 对账）：
 *   - 首轮漏 `packages/runtime` → `WorkspaceOperationLock` 报"0 命中"，实际 16 处；
 *   - 漏 `.sql` → 表名类 token 假 0（`runtime_jobs`/`ledger_operations` 实际在迁移里）；
 *   - 漏 `.py` → `DiagnosticsLedger` 报"0 命中"，实际在
 *     `packages/agent/src/xihe_agent/context/diagnostics.py:247`。
 *   三轮补齐后 code-hit-0 从 43 → 34 → 32。
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * 三态判定（与 PLAN-0622 evidence/m0-3-term-reconcile.md 同口径）：
 *   一致       代码里能找到该标识（大小写敏感、子串命中）
 *   预期 0 命中 该 token 本就不该出现在代码里（路径/行号/backlog ID/`表.列` 串/禁止写法/历史名）
 *              → 必须显式登记原因（这就是本脚本把"预期"变成契约的地方）
 *   未实现     术语已登记但代码尚无可对应对照（标注承接 PLAN，不算缺陷）
 *   真不一致  以上都不是，且代码 0 命中 → 退出码 1
 *
 * 用法：
 *   node scripts/check-terminology-identifiers.mjs                    # 默认 A03-xihe + DEV-032
 *   node scripts/check-terminology-identifiers.mjs --repo A03-xihe --doc docs/i18n/zh-Hans/DEV-032-terminology.md
 *   node scripts/check-terminology-identifiers.mjs --repo A03-xihe/.worktrees/<wt>   # 在 PLAN worktree 上跑
 *   node scripts/check-terminology-identifiers.mjs --json             # 机器可读（CI/收尾脚本）
 *
 * 退出码：0 = 无真不一致；1 = 有真不一致（或用法错误）；2 = 文档/仓库路径不可读。
 */
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
/** A03 自主副本（task-1210）：本文件住在 A03 仓根 `scripts/` 下，仓根就是上一级。 */
const REPO_ROOT = path.resolve(HERE, "..");

const args = process.argv.slice(2);
function arg(name, dflt) {
    const i = args.indexOf(`--${name}`);
    return i >= 0 && args[i + 1] ? args[i + 1] : dflt;
}
const REPO = path.resolve(arg("repo", REPO_ROOT));
const DOC_REL = arg("doc", "docs/i18n/zh-Hans/DEV-032-terminology.md");
const AS_JSON = args.includes("--json");

/**
 * 语料：四种语言包 + CLI/scripts + spec + 契约单文件。
 * 缺任何一类都会产生假"0 命中"——见文件头教训。
 */
const CORPORA = [
    ["cp", "packages/control-plane/src"],
    ["runtime", "packages/runtime/src"],
    ["agent", "packages/agent/src"],
    ["ui", "packages/ui/src"],
    ["cli", "scripts/xihe-cli"],
    ["scripts", "scripts"],
    ["spec", "spec"],
];
const SINGLE_FILES = [
    ["openapi", "docs/api/openapi.yaml"],
    ["inventory", "docs/api/inventory.md"],
];
/** 必须包含 .py（Agent）与 .sql（迁移）；漏掉这两个是最常见的假 0 来源。 */
const EXT = /\.(java|kt|ts|tsx|vue|mjs|js|rs|py|yaml|yml|md|properties|sql|json|jsonc)$/;
const SKIP_DIRS = new Set(["node_modules", "target", ".git", "dist", "build", "__pycache__", ".venv", ".tmp"]);

/**
 * 预期 0 命中白名单：token → 原因。
 * 加条目必须写原因；原因要能被人复核（指向 DEV-032 的哪一列/哪条历史/哪个禁止写法）。
 */
const EXPECTED_ZERO = {
    // 术语表自己声明"不存在"的名字（反例）
    humanPrincipal: "DEV-032 §1.1a 反例：代码侧无该类，人类=JWT 认证的 users 行",
    agent_tool_attempts: "DEV-032 §1.2 反例：该名字从未存在，实际表是 mcp_attempts（2026-11-02 对账）",
    participant: "Mermaid 序列图关键字（§1.1a 反例：禁止裸写）；领域概念用 session participant",
    // 禁止写法列 / 历史名（代码里本就不该有）
    revert_snapshot: "DEV-032 §2.3 禁止写法：写前恢复点正名是 checkpoint",
    ExecutionLease: "PLAN-0474 已改名的历史名（正名 workspace operation lock）",
    // `表.列` 组合串：表名与列名在代码里分开出现，组合串天然 0 命中
    "sessions.user_id": "组合串；且属 §1.1 历史形态（user-only schema）",
    "workspace_users.user_id": "组合串；workspace_users 已被 V89 删除（历史形态）",
    "provider_connections.owner_id": "组合串；§1.1 历史形态 user-only 字段",
    "ledger_operations.actor_type": "组合串；表名历史形态 session_operations（V33 改名）",
    "role_bindings.subject_type": "组合串；表名 role_bindings 与列名 subject_type 分开出现",
    "agent_principals.scope": "组合串；scope 列由 PLAN-0622 T0.2 落地（未实现）",
};

/** 未实现白名单：token → 承接计划。代码 0 命中是预期内的，不算缺陷。 */
const NOT_IMPLEMENTED = {
    wakePolicy: "PLAN-0623（session participant 策略）",
    respondPolicy: "PLAN-0623",
    guard_agent: "PLAN-0622 M2 / PLAN-0623（预制 agent 主体）",
    PERSONAL: "PLAN-0622（agent scope 三档）",
    CREATE_OWN_AGENT: "PLAN-0622 M1 T1.1（授权原子）",
};

/** 非标识规则：路径/行号、backlog ID、复合枚举、`表.列` 形式。命中即不计。 */
const NON_IDENTIFIER_RULES = [
    [
        /\.(java|kt|ts|tsx|vue|mjs|js|rs|py|sql|md|yaml|yml|json|jsonc|properties)(:\d+(-\d+)?)?$/,
        "文件名 / 行号引用（不是代码标识）",
    ],
    [/\//, "路径或行号引用"],
    // 2026-11-18（D-1850）：原规则只覆盖 M/CTX/P0/BL/K，**漏了 D 号**。
    // 后果：术语表里合法的裁定号（如 DEV-032:114 的 `D-1783` ← HUMAN/AGENT 等价面那节的裁定出处）
    // 被当成「代码标识符」→ 代码 0 命中 → 判 red「术语表可能写了一个不存在的名字」。
    // D 号是台账裁定编号（append-only，唯一登记在 lead-decisions-ledger.md），与代码标识无关。
    [/^(M|CTX|P0|BL|K|D)-?\d+$/, "backlog / 里程碑 / **D 号裁定** ID（DEV-032 §0 规则 3：ID 不改）"],
    [/^[a-z_]+\.[a-z_]+$/, "`表.列` 组合串"],
    [/[|=]/, "复合枚举 / 赋值写法（值列表，不是单标识）"],
];

function readIfExists(p) {
    try {
        return fs.readFileSync(p, "utf8");
    } catch {
        return "";
    }
}

function walk(dir, acc) {
    let entries;
    try {
        entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
        return acc;
    }
    for (const e of entries) {
        const p = path.join(dir, e.name);
        if (e.isDirectory()) {
            if (SKIP_DIRS.has(e.name)) continue;
            walk(p, acc);
        } else if (EXT.test(e.name)) {
            acc.push(p);
        }
    }
    return acc;
}

function countOccurrences(haystack, needle) {
    let n = 0;
    let i = haystack.indexOf(needle);
    while (i !== -1) {
        n++;
        i = haystack.indexOf(needle, i + needle.length);
    }
    return n;
}

function main() {
    const docPath = path.isAbsolute(DOC_REL) ? DOC_REL : path.join(REPO, DOC_REL);
    if (!fs.existsSync(docPath)) {
        process.stderr.write(`[terminology] 文档不存在：${docPath}\n`);
        process.exit(2);
    }

    const corpora = new Map();
    for (const [name, rel] of CORPORA) corpora.set(name, walk(path.join(REPO, rel), []));
    for (const [name, rel] of SINGLE_FILES) {
        const p = path.join(REPO, rel);
        corpora.set(name, fs.existsSync(p) ? [p] : []);
    }

    const texts = new Map();
    for (const [name, files] of corpora) texts.set(name, files.map(readIfExists));
    const filesScanned = [...texts.values()].reduce((a, arr) => a + arr.length, 0);

    const doc = fs.readFileSync(docPath, "utf8");
    const tokens = new Map();
    const reTok = /`([^`\n]+)`/g;
    let m;
    while ((m = reTok.exec(doc)) !== null) {
        const raw = m[1].trim();
        if (!/^[A-Za-z][A-Za-z0-9_.:/<>|=-]*$/.test(raw)) continue;
        if (raw.length < 3) continue;
        tokens.set(raw, (tokens.get(raw) ?? 0) + 1);
    }

    const rows = [];
    for (const [tok, inDoc] of tokens) {
        const counts = {};
        let code = 0;
        for (const [name, arr] of texts) {
            let c = 0;
            for (const s of arr) c += countOccurrences(s, tok);
            counts[name] = c;
            if (["cp", "runtime", "agent", "ui", "cli", "scripts"].includes(name)) code += c;
        }
        const other = Object.entries(counts)
            .filter(([k, v]) => v > 0 && !["cp", "runtime", "agent", "ui", "cli", "scripts"].includes(k))
            .map(([k, v]) => `${k}:${v}`)
            .join(",");

        let state;
        let reason = "";
        if (code > 0) {
            state = "consistent";
        } else if (EXPECTED_ZERO[tok]) {
            state = "expected-zero";
            reason = EXPECTED_ZERO[tok];
        } else if (NOT_IMPLEMENTED[tok]) {
            state = "not-implemented";
            reason = NOT_IMPLEMENTED[tok];
        } else {
            const rule = NON_IDENTIFIER_RULES.find(([re]) => re.test(tok));
            if (rule) {
                state = "non-identifier";
                reason = rule[1];
            } else {
                state = "MISMATCH";
                reason = "代码 0 命中且未登记白名单——术语表可能写了一个不存在的名字";
            }
        }
        rows.push({ token: tok, inDoc, code, other, state, reason });
    }

    const byState = (s) => rows.filter((r) => r.state === s);
    const mismatches = byState("MISMATCH");
    const summary = {
        repo: REPO,
        doc: DOC_REL,
        filesScanned,
        tokens: rows.length,
        consistent: byState("consistent").length,
        expectedZero: byState("expected-zero").length,
        notImplemented: byState("not-implemented").length,
        nonIdentifier: byState("non-identifier").length,
        mismatch: mismatches.length,
    };

    if (AS_JSON) {
        process.stdout.write(`${JSON.stringify({ summary, rows }, null, 2)}\n`);
        process.exit(mismatches.length > 0 ? 1 : 0);
    }

    const out = [];
    out.push(`[terminology] repo=${REPO}`);
    out.push(`[terminology] doc=${DOC_REL}`);
    out.push(`[terminology] corpus: ${corpora.size} buckets / ${filesScanned} files（含 runtime + .py + .sql）`);
    out.push(
        `[terminology] tokens=${summary.tokens} | 一致 ${summary.consistent} | 预期0命中 ${summary.expectedZero} | 未实现 ${summary.notImplemented} | 非标识 ${summary.nonIdentifier} | 真不一致 ${summary.mismatch}`,
    );
    if (summary.notImplemented > 0) {
        out.push("");
        out.push("未实现（代码尚无，按承接计划核对，不算缺陷）：");
        for (const r of byState("not-implemented")) out.push(`  - ${r.token}（${r.reason}）`);
    }
    if (mismatches.length > 0) {
        out.push("");
        out.push("真不一致（术语表写了代码里找不到的名字）：");
        for (const r of mismatches) {
            out.push(`  ✗ ${r.token}  (doc x${r.inDoc})  ${r.reason}`);
            if (r.other) out.push(`      spec/contract 命中：${r.other}`);
        }
        out.push("");
        out.push("处置：改成代码实际标识；若该名字本就不该在代码里（禁止写法/历史名），加进 EXPECTED_ZERO 并写原因。");
    } else {
        out.push("");
        out.push("✔ 无真不一致。");
    }
    process.stdout.write(`${out.join("\n")}\n`);
    process.exit(mismatches.length > 0 ? 1 : 0);
}

main();
