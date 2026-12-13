/**
 * check-rust-length —— Rust 文件级长度门（rust-code-analysis 驱动）。
 *
 * <p>为什么不是 clippy：clippy 只有函数级 `too_many_lines`（pedantic，opt-in），
 * 没有文件级规则；rustfmt 是格式化器，没有行数概念。Rust 生态把「文件多长算长」
 * 当项目策略而非 lint，成熟做法是度量工具 + 阈值 + 基线 —— 本门就是这条路径：
 * 用 Mozilla `rust-code-analysis`（MPL-2.0）解析每个 `.rs` 的单元节点，
 * 取根节点的 `end_line` 当文件行数，按档位判定，并把存量登记进基线。</p>
 *
 * <p>口径：行数 = 源码总行数（含空行与注释，与 UI/CP 的 FileLength 一致）。
 * 档位：产品模块 ≤ 500，测试模块 ≤ 800（测试 = 路径含 `tests/` 或文件名含 `_tests`/`_test`）。
 * 「只许变小」：基线里每条是当前存量，涨一点即判红；短了只提示可收紧，不强迫。</p>
 *
 * <p>依赖工具：`rust-code-analysis-cli`（`cargo install rust-code-analysis-cli --locked`）。
 * 缺失时 exit 2 并说明安装命令 —— 门失明与门通过不能同形。</p>
 *
 * 用法：
 *   node check-rust-length.mts                     # 判定
 *   node check-rust-length.mts --write-baseline    # 收账（只允许收紧，新增超限拒绝）
 *   node check-rust-length.mts --root <dir> --baseline <path>
 *
 * 退出码：0 通过；1 有新增超限或基线内变大；2 环境错误；3 收账被拒。
 */

import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const REPO_ROOT = path.resolve(import.meta.dirname, "../../../..");
const DEFAULT_ROOT = "packages/runtime/src";
const DEFAULT_BASELINE = "packages/runtime/file-length-baseline.json";
const PRODUCT_MAX = 500;
const TEST_MAX = 800;

const EXIT = { OK: 0, FAIL: 1, ENV: 2, REFUSED: 3 };

function parseArgs(argv) {
    const result = {
        root: DEFAULT_ROOT,
        baseline: DEFAULT_BASELINE,
        write: false,
        quiet: false,
        allowOverError: false,
    };
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (arg === "--root") result.root = argv[(i += 1)];
        else if (arg === "--baseline") result.baseline = argv[(i += 1)];
        else if (arg === "--write-baseline") result.write = true;
        else if (arg === "--allow-over-error") result.allowOverError = true;
        else if (arg === "--quiet") result.quiet = true;
        else if (arg === "--help" || arg === "-h") {
            console.log(
                "用法：node check-rust-length.mts [--root <dir>] [--baseline <path>] [--write-baseline]",
            );
            process.exit(EXIT.OK);
        } else {
            console.error(`[rust-length] 未知参数：${arg}`);
            process.exit(EXIT.ENV);
        }
    }
    return result;
}

const isTestModule = (rel) => {
    const leaf = path.basename(rel);
    const base = leaf.replace(/\.rs$/, "");
    const dir = path.dirname(rel).replace(/\\/g, "/");
    // 测试模块三种形态：`tests/` 目录下的文件、文件名以 `tests` / `test` 开头、
    // 文件名内含 `_tests` / `_test`（含 `tests_ops.rs`、`routes_tests_b.rs`、`tests_guard_b.rs` 这类分片）。
    return (
        /\/tests?\/?$/.test(dir) ||
        /\/tests?\//.test(rel) ||
        /(^|_)tests?(_|$)/.test(base)
    );
};

const toPosix = (value) => value.replace(/\\/g, "/");

/** 跑 rust-code-analysis-cli 到临时目录，返回 [{ rel, lines }]。 */
function scan(rootAbs) {
    const outDir = fs.mkdtempSync(path.join(os.tmpdir(), "xh-rust-length-"));
    // CLI 对绝对 `-p` 会静默产出 0 个文件（实测 v0.0.25），所以固定 cwd 到仓库根、只给相对路径。
    const relativeRoot = toPosix(path.relative(REPO_ROOT, rootAbs)) || ".";
    const cli = spawnSync(
        "rust-code-analysis-cli",
        ["-m", "-p", relativeRoot, "-O", "json", "-o", outDir],
        { cwd: REPO_ROOT, encoding: "utf8", timeout: 240_000 },
    );
    if (cli.error?.code === "ENOENT") {
        console.error(
            "[rust-length] 找不到 rust-code-analysis-cli；安装：cargo install rust-code-analysis-cli --locked",
        );
        process.exit(EXIT.ENV);
    }
    if ((cli.status ?? 1) !== 0) {
        console.error(`[rust-length] rust-code-analysis-cli 失败（exit=${cli.status}）`);
        if (cli.stderr) console.error(cli.stderr.trim().split("\n").slice(-5).join("\n"));
        process.exit(EXIT.ENV);
    }

    const rows = [];
    for (const entry of fs.readdirSync(outDir, { recursive: true, withFileTypes: true })) {
        if (!entry.isFile() || !entry.name.endsWith(".json")) continue;
        const jsonPath = path.join(entry.parentPath ?? entry.path, entry.name);
        let parsed;
        try {
            parsed = JSON.parse(fs.readFileSync(jsonPath, "utf8"));
        } catch {
            continue;
        }
        const sourceFile = parsed?.name;
        const endLine = parsed?.end_line;
        if (typeof sourceFile !== "string" || typeof endLine !== "number") continue;
        const normalized = toPosix(
            path.isAbsolute(sourceFile) ? path.relative(REPO_ROOT, sourceFile) : sourceFile,
        );
        rows.push({ rel: normalized, lines: endLine });
    }
    fs.rmSync(outDir, { recursive: true, force: true });
    return rows.sort((a, b) => a.rel.localeCompare(b.rel));
}

function loadBaseline(file) {
    if (!fs.existsSync(file)) return { entries: {} };
    const parsed = JSON.parse(fs.readFileSync(file, "utf8"));
    return { entries: parsed.entries ?? {} };
}

function saveBaseline(file, entries) {
    const payload = {
        $comment:
            "Rust 文件级长度基线（rust-code-analysis 的 end_line）：只许变小。" +
            "由 node packages/xhkit/src/gates/check-rust-length.mts --write-baseline 生成/收紧，勿手改。",
        schema: "xh-rust-length/v1",
        entries: Object.fromEntries(Object.entries(entries).sort(([a], [b]) => a.localeCompare(b))),
    };
    const text = `${JSON.stringify(payload, null, 4)}\n`;
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, text, "utf8");
}

/**
 * 污染守卫：`rust-code-analysis-cli` 不带 `-o` 时会把 `<file>.json` 写在源文件旁边。
 * 这类残留既污染工作树、又会让「扫描了 171 个文件」与「仓库里有 171 个垃圾」混在一起，
 * 所以先探测再判定 —— 有残留就退 2，要求清理，不静默继续。
 */
function findLeftovers(rootAbs) {
    const found = [];
    for (const entry of fs.readdirSync(rootAbs, { recursive: true, withFileTypes: true })) {
        if (!entry.isFile()) continue;
        if (/\.(rs|py|java|ts|vue|mjs|mts)\.json$/.test(entry.name)) {
            found.push(path.join(entry.parentPath ?? entry.path, entry.name));
        }
    }
    return found;
}

function main() {
    const args = parseArgs(process.argv.slice(2));
    const rootAbs = path.resolve(REPO_ROOT, args.root);
    const baselineFile = path.resolve(REPO_ROOT, args.baseline);
    if (!fs.existsSync(rootAbs)) {
        console.error(`[rust-length] 扫描根不存在：${args.root}`);
        process.exit(EXIT.ENV);
    }

    const leftovers = findLeftovers(rootAbs);
    if (leftovers.length > 0) {
        console.error(
            `[rust-length] 扫描根下发现 ${leftovers.length} 个指标转储残留（示例：${toPosix(path.relative(REPO_ROOT, leftovers[0]))}）`,
        );
        console.error("[rust-length] 用 rust-code-analysis-cli 时必须带 -o 指向临时目录；先清掉这些 .json 再跑。");
        process.exit(EXIT.ENV);
    }
    const scanned = scan(rootAbs);
    if (scanned.length === 0) {
        console.error("[rust-length] 扫描集为空（目录里没有 .rs？）——空集不等于通过");
        process.exit(EXIT.ENV);
    }

    const { entries } = loadBaseline(baselineFile);
    const violations = [];
    const stale = [];
    const canTighten = [];

    for (const row of scanned) {
        const limit = isTestModule(row.rel) ? TEST_MAX : PRODUCT_MAX;
        const registered = entries[row.rel];
        if (registered === undefined) {
            if (row.lines > limit) violations.push({ ...row, limit, reason: "新增文件超限" });
            continue;
        }
        if (row.lines > registered) {
            violations.push({ ...row, limit: registered, reason: "基线内变大" });
        } else if (row.lines < registered) {
            canTighten.push({ rel: row.rel, from: registered, to: row.lines });
        }
    }
    for (const rel of Object.keys(entries)) {
        if (!scanned.some((row) => row.rel === rel)) stale.push(rel);
    }

    if (args.write) {
        const next = {};
        const refused = [];
        for (const row of scanned) {
            const registered = entries[row.rel];
            const limit = isTestModule(row.rel) ? TEST_MAX : PRODUCT_MAX;
            if (registered === undefined && row.lines > limit && !args.allowOverError) {
                refused.push(`${row.rel}（${row.lines} > ${limit}）`);
                continue;
            }
            next[row.rel] = Math.min(row.lines, registered ?? row.lines);
            if (registered !== undefined && row.lines > registered) {
                next[row.rel] = row.lines;
                refused.push(`${row.rel}（基线 ${registered} → ${row.lines}，拒收增长）`);
            }
        }
        if (refused.length > 0) {
            console.error(`[rust-length] 拒写基线 ${refused.length} 条：`);
            for (const row of refused) console.error(`  - ${row}`);
            console.error("[rust-length] 先拆分超限文件，再收账；基线只许变小。");
            process.exit(EXIT.REFUSED);
        }
        saveBaseline(baselineFile, next);
        console.log(`[rust-length] 基线已收账：entries=${Object.keys(next).length}`);
        return;
    }

    const over500 = scanned.filter((row) => row.lines > (isTestModule(row.rel) ? TEST_MAX : PRODUCT_MAX));
    const maxRow = scanned.reduce((acc, row) => (row.lines > acc.lines ? row : acc), scanned[0]);
    console.log(
        `[rust-length] files=${scanned.length} registered=${Object.keys(entries).length} ` +
            `unregistered=${scanned.length - Object.keys(entries).length} ` +
            `max=${maxRow.lines}(${maxRow.rel}) over=${over500.length}`,
    );
    if (!args.quiet) {
        for (const row of violations) {
            console.error(`  x ${row.rel} ${row.lines} > ${row.limit}（${row.reason}）`);
        }
        for (const row of stale) console.error(`  ! 基线条目已无对应文件（删掉它）：${row}`);
        for (const row of canTighten.slice(0, 10)) {
            console.log(`  - 可收紧：${row.rel} ${row.from} → ${row.to}`);
        }
    }
    if (violations.length > 0) {
        console.error(`[rust-length] FAIL：${violations.length} 个文件超出允许长度`);
        process.exit(EXIT.FAIL);
    }
    console.log("[rust-length] PASS");
}

main();
