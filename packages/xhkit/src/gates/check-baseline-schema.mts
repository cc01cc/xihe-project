#!/usr/bin/env node
/**
 * check-baseline-schema.mjs —— baseline 统一 schema 门（task-1144 门 2）
 *
 * 为什么存在（[实测] 2026-11-25 task-1144 卡面 F2）：
 *   A03 树内 16 个受跟踪的 `*baseline*.json`，`"schema"` 字段命中 0 个；
 *   四种写入语义并存（`--only/--prune`、`--write-baseline`、`--force-*`、结构失败 exit 2）。
 *   ⇒ 任何跨门工具（棘轮引擎、残留清理、健康检查）都得为每个 baseline 写一次适配。
 *
 * 判据：每个 `*baseline*.json` 必须是 JSON 对象，且含
 *   - `"schema": "xh-baseline/v1"`
 *   - `generatedAt`（ISO8601，可被 Date.parse 解析）
 *   - `entries`（数组或对象）
 * 三条缺一即不合规。
 *
 * 扫描面：`--root`（默认 A03 仓根）下所有 `*baseline*.json`，
 *   剪枝 node_modules/.git/target/.local/.venv/dist/coverage/__pycache__ 等派生目录
 *   （`target/` 是构建产物，冻结它的 sha 没有意义；`.local/` 是忽略区草稿）。
 *
 * 存量处置：一次性冻结在 scripts/baseline-schema-legacy.txt，
 *   每行 `<sha256>  <repo-relative-path>`（相对 --root）。清单**只减不增**：
 *   文件头 `# frozen=<N>` 是上限，条目数 > N ⇒ E_LEGACY_GROWTH。
 *   门只判两类：新增不合规文件 ⇒ exit 1；legacy 条目已合规 ⇒ WARN「可删除该行」，exit 0。
 *
 * 空集不能当绿：total === 0 ⇒ exit 2。
 *
 * 用法：
 *   node packages/xhkit/src/gates/check-baseline-schema.mts
 *   node packages/xhkit/src/gates/check-baseline-schema.mts --json
 *   node packages/xhkit/src/gates/check-baseline-schema.mts --freeze --reason "初次冻结存量"
 *   node packages/xhkit/src/gates/check-baseline-schema.mts --root <repo-root> --legacy <file>
 *
 * 退出码：0 通过｜1 新增不合规或清单增长｜2 判不了（扫描集为空、legacy 不可读/格式坏、用法错误）
 */
import fs from "node:fs";
import path from "node:path";
import { createHash } from "node:crypto";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { EXIT_CODES, parse, toPosix } from "../../../devkit-core/src/kernel/index.mts";

const DEFAULT_ROOT = path.resolve(process.cwd());
const BASELINE_SCHEMA = "xh-baseline/v1";
const REPORT_SCHEMA = "xh-baseline-schema-gate/v1";
const LEGACY_HEADER = "# baseline-schema legacy freeze — <sha256>  <repo-relative-path>; list only shrinks";

const SKIP_DIRS = new Set([
    "node_modules",
    ".git",
    "target",
    ".local",
    ".venv",
    "venv",
    "dist",
    "coverage",
    "__pycache__",
    ".pytest_cache",
    ".cache",
    ".turbo",
    ".staging",
    ".tmp",
]);

const ISO8601 = /^\d{4}-\d{2}-\d{2}(T\d{2}:\d{2}:\d{2}(\.\d+)?(Z|[+-]\d{2}:\d{2}))?$/;

export function isPlainObject(value) {
    return value !== null && typeof value === "object" && !Array.isArray(value);
}

/** 返回问题列表；空数组 = 合规。 */
export function schemaProblems(json) {
    if (!isPlainObject(json)) return ["顶层不是 JSON 对象"];
    const problems = [];
    if (json.schema !== BASELINE_SCHEMA) {
        problems.push(`schema 不是 "${BASELINE_SCHEMA}"（实际 ${JSON.stringify(json.schema)}）`);
    }
    if (typeof json.generatedAt !== "string" || !ISO8601.test(json.generatedAt) || Number.isNaN(Date.parse(json.generatedAt))) {
        problems.push(`generatedAt 缺失或不是 ISO8601（实际 ${JSON.stringify(json.generatedAt)}）`);
    }
    if (!Array.isArray(json.entries) && !isPlainObject(json.entries)) {
        problems.push("entries 缺失或不是数组/对象");
    }
    return problems;
}

function walkFiles(dir, out) {
    if (!fs.existsSync(dir)) return out;
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
        const full = path.join(dir, entry.name);
        if (entry.isDirectory()) {
            if (!SKIP_DIRS.has(entry.name)) walkFiles(full, out);
            continue;
        }
        if (/baseline.*\.json$/i.test(entry.name)) out.push(full);
    }
    return out;
}

function sha256(buf) {
    return createHash("sha256").update(buf).digest("hex");
}

/** root 是否恰为 git 仓库根（--show-toplevel == root）；用于决定能否用 git 原生 ignore 判定。 */
function isRepoRoot(root) {
    try {
        const top = execFileSync("git", ["-C", root, "rev-parse", "--show-toplevel"], {
            encoding: "utf8",
            windowsHide: true,
        }).trim();
        if (!top) return false;
        const norm = (p) => toPosix(path.resolve(p)).toLowerCase();
        return norm(top) === norm(root);
    } catch {
        return false;
    }
}

/**
 * 用 git 原生 ignore 判定被忽略的候选（不自造 ignore 规则副本）。
 * 仅当 root 恰为仓库根时启用；否则返回 gitAvailable=false，由调用方退回全量扫描并显式说明（不静默）。
 * 注：`git check-ignore` 默认不把已跟踪文件判为 ignored（index 优先），所以在库内的 baseline 不会被误跳过。
 */
export function ignoredPaths(root, relPaths) {
    if (relPaths.length === 0) return { ignored: new Set(), gitAvailable: true };
    if (!isRepoRoot(root)) return { ignored: new Set(), gitAvailable: false };
    let stdout;
    try {
        stdout = execFileSync("git", ["-C", root, "check-ignore", "--stdin", "-z"], {
            input: `${relPaths.join("\0")}\0`,
            encoding: "utf8",
            windowsHide: true,
        });
    } catch (error) {
        // exit 1 = 没有任何路径被忽略（正常）；其它非零（含 git 缺失）= 判不了 ⇒ 不静默过滤
        if (error && error.status === 1) return { ignored: new Set(), gitAvailable: true };
        return { ignored: new Set(), gitAvailable: false };
    }
    const ignored = new Set(stdout.split("\0").filter(Boolean));
    return { ignored, gitAvailable: true };
}

export function collect(root) {
    const candidates = walkFiles(root, []);
    const rels = candidates.map((file) => toPosix(path.relative(root, file)));
    const { ignored, gitAvailable } = ignoredPaths(root, rels);
    const skippedSamples = rels.filter((rel) => ignored.has(rel)).slice(0, 3);

    const bad = new Map();
    let total = 0;
    let compliant = 0;
    for (let i = 0; i < candidates.length; i += 1) {
        const rel = rels[i];
        if (ignored.has(rel)) continue;
        const buf = fs.readFileSync(candidates[i]);
        total += 1;
        let problems;
        try {
            problems = schemaProblems(JSON.parse(buf.toString("utf8")));
        } catch (error) {
            problems = [`JSON 解析失败：${error.message}`];
        }
        if (problems.length === 0) {
            compliant += 1;
            continue;
        }
        bad.set(rel, { sha: sha256(buf), problems });
    }
    return { bad, total, compliant, skipped: ignored.size, skippedSamples, gitAvailable };
}

function readLegacy(file) {
    if (!fs.existsSync(file)) {
        return { ok: false, reason: `legacy 清单不存在：${file}（先 --freeze 生成存量）`, entries: new Map(), frozen: 0 };
    }
    const entries = new Map();
    let frozen = null;
    for (const raw of fs.readFileSync(file, "utf8").split(/\r?\n/)) {
        const line = raw.trim();
        if (line === "") continue;
        const frozenMatch = /^#\s*frozen=(\d+)\s*$/.exec(line);
        if (frozenMatch) {
            frozen = Number(frozenMatch[1]);
            continue;
        }
        if (line.startsWith("#")) continue;
        const match = /^([0-9a-f]{64})\s{1,}(\S.*)$/.exec(line);
        if (!match) return { ok: false, reason: `legacy 行格式坏：${line}`, entries, frozen: 0 };
        entries.set(toPosix(match[2]), match[1]);
    }
    if (frozen === null) return { ok: false, reason: "legacy 清单缺 `# frozen=<N>` 上限行", entries, frozen: 0 };
    return { ok: true, entries, frozen };
}

function freeze(file, bad) {
    const lines = [LEGACY_HEADER, `# frozen=${bad.size}`];
    for (const rel of [...bad.keys()].sort()) lines.push(`${bad.get(rel).sha}  ${rel}`);
    fs.writeFileSync(file, `${lines.join("\n")}\n`, "utf8");
    return bad.size;
}

function main(argv) {
    const { values } = parse(argv, {
        strings: ["root", "legacy", "reason"],
        booleans: ["json", "freeze", "help"],
    });
    if (values.help) {
        console.log("node packages/xhkit/src/gates/check-baseline-schema.mts [--root <dir>] [--legacy <file>] [--json] [--freeze --reason <text>]");
        return EXIT_CODES.OK;
    }
    const root = path.resolve(values.root ?? DEFAULT_ROOT);
    const legacyFile = path.resolve(
        values.legacy ?? path.join(root, "packages/xhkit/src/gates/baseline-schema-legacy.txt"),
    );

    const { bad, total, compliant, skipped, skippedSamples, gitAvailable } = collect(root);
    if (!gitAvailable) {
        console.error("NOTE 未能用 git 判定 gitignore（--root 非 git 仓库根或 git 不可用）⇒ 本次不做 ignore 过滤、全量扫描");
    } else if (skipped > 0) {
        console.log(`跳过 ${skipped} 个被 gitignore 的候选（样例：${skippedSamples.join("、")}）`);
    }
    if (total === 0) {
        console.error("E_EMPTY_SCAN 一个 baseline 都没扫到 ⇒ 按判不了处理（exit 2），不当绿");
        return EXIT_CODES.STRUCTURAL;
    }

    if (values.freeze) {
        if (!values.reason) {
            console.error("E_USAGE --freeze 必须配 --reason <文本>");
            return EXIT_CODES.USAGE;
        }
        const written = freeze(legacyFile, bad);
        console.log(`frozen=${written} 写入 ${toPosix(path.relative(root, legacyFile))}（reason: ${values.reason}）`);
        return EXIT_CODES.OK;
    }

    const legacy = readLegacy(legacyFile);
    if (!legacy.ok) {
        console.error(`E_LEGACY ${legacy.reason}`);
        return EXIT_CODES.STRUCTURAL;
    }
    const fresh = [...bad.entries()].filter(([rel]) => !legacy.entries.has(rel));
    const stale = [...legacy.entries.keys()].filter((rel) => !bad.has(rel));
    const drifted = [...bad.entries()].filter(
        ([rel, info]) => legacy.entries.has(rel) && legacy.entries.get(rel) !== info.sha,
    );

    const report = {
        schema: REPORT_SCHEMA,
        baseline: {
            total,
            compliant,
            legacy: legacy.entries.size,
            new: fresh.length,
            stale: stale.length,
            drifted: drifted.length,
            skipped,
            gitAvailable,
        },
        frozen: legacy.frozen,
        newItems: fresh.map(([rel, info]) => ({ path: rel, problems: info.problems })),
        staleItems: stale,
    };

    if (values.json) console.log(JSON.stringify(report, null, 2));
    else {
        console.log(`baseline: total=${total} compliant=${compliant} legacy=${legacy.entries.size} new=${fresh.length} stale=${stale.length} drifted=${drifted.length} skipped=${skipped}`);
        for (const [rel, info] of fresh) console.log(`  NEW ${rel}  ${info.problems.join("; ")}`);
        for (const rel of stale) console.log(`  STALE ${rel} 已合规 ⇒ 删除 legacy 该行`);
        for (const [rel] of drifted) console.log(`  DRIFT ${rel} 内容已变（sha 不再匹配冻结值）⇒ 复核后重新冻结或修复`);
    }

    if (legacy.entries.size > legacy.frozen) {
        console.error(`E_LEGACY_GROWTH legacy 条目 ${legacy.entries.size} > frozen=${legacy.frozen}：清单只许收缩`);
        return EXIT_CODES.FAIL;
    }
    if (fresh.length > 0) {
        console.error(`FAIL 新增 ${fresh.length} 个不合规 baseline（需 schema=${BASELINE_SCHEMA} + generatedAt + entries）`);
        return EXIT_CODES.FAIL;
    }
    if (values.json) console.error(`PASS baseline-schema（存量 ${legacy.entries.size} 条冻结，新增 0）`);
    else console.log(`PASS baseline-schema（存量 ${legacy.entries.size} 条冻结，新增 0）`);
    return EXIT_CODES.OK;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    process.exit(main(process.argv.slice(2)));
}
