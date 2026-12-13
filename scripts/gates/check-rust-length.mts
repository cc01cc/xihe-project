/**
 * check-rust-length —— Rust 文件级长度门（rust-code-analysis 驱动）。
 *
 * <p>为什么不是 clippy：clippy 只有函数级 `too_many_lines`（pedantic，opt-in），
 * 没有文件级规则；rustfmt 是格式化器，没有行数概念。Rust 生态把「文件多长算长」
 * 当项目策略而非 lint，成熟做法是度量工具 + 阈值 —— 本门就是这条路径：
 * 用 Mozilla `rust-code-analysis`（MPL-2.0）解析每个 `.rs` 的单元节点，
 * 取根节点的 `end_line` 当文件行数，按档位判定。</p>
 *
 * <p>口径：行数 = 源码总行数（含空行与注释，与 UI/CP 的 FileLength 一致）。
 * 档位：产品模块 ≤ 500，测试模块 ≤ 800（测试 = 路径含 `tests/` 或文件名含 `_tests`/`_test`）。
 * 零容忍：超档即判红，没有基线文件、没有豁免开关。</p>
 *
 * <p>依赖工具：`rust-code-analysis-cli`（`cargo install rust-code-analysis-cli --locked`）。
 * 缺失时 exit 2 并说明安装命令 —— 门失明与门通过不能同形。</p>
 *
 * 用法：
 *   node check-rust-length.mts                     # 判定
 *   node check-rust-length.mts --root <dir> [--quiet]
 *
 * 退出码：0 通过；1 有文件超出档位；2 环境错误（工具缺失、扫描集为空、指标转储残留）。
 */

import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const REPO_ROOT = path.resolve(import.meta.dirname, "../..");
const DEFAULT_ROOT = "packages/runtime/src";
const PRODUCT_MAX = 500;
const TEST_MAX = 800;

const EXIT = { OK: 0, FAIL: 1, ENV: 2 };

function parseArgs(argv: string[]): { root: string; quiet: boolean } {
    const result = { root: DEFAULT_ROOT, quiet: false };
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (arg === "--root") result.root = argv[(i += 1)];
        else if (arg === "--quiet") result.quiet = true;
        else if (arg === "--help" || arg === "-h") {
            console.log("用法：node check-rust-length.mts [--root <dir>] [--quiet]");
            process.exit(EXIT.OK);
        } else {
            console.error(`[rust-length] 未知参数：${arg}`);
            process.exit(EXIT.ENV);
        }
    }
    return result;
}

const isTestModule = (rel: string): boolean => {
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

const toPosix = (value: string): string => value.replace(/\\/g, "/");

/** 跑 rust-code-analysis-cli 到临时目录，返回 [{ rel, lines }]。 */
function scan(rootAbs: string): Array<{ rel: string; lines: number }> {
    const outDir = fs.mkdtempSync(path.join(os.tmpdir(), "xh-rust-length-"));
    // CLI 对绝对 `-p` 会静默产出 0 个文件（实测 v0.0.25），所以固定 cwd 到仓库根、只给相对路径。
    const relativeRoot = toPosix(path.relative(REPO_ROOT, rootAbs)) || ".";
    const cli = spawnSync(
        "rust-code-analysis-cli",
        ["-m", "-p", relativeRoot, "-O", "json", "-o", outDir],
        { cwd: REPO_ROOT, encoding: "utf8", timeout: 240_000 },
    );
    if (cli.error && "code" in cli.error && cli.error.code === "ENOENT") {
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
        const jsonPath = path.join(entry.parentPath, entry.name);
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

/**
 * 污染守卫：`rust-code-analysis-cli` 不带 `-o` 时会把 `<file>.json` 写在源文件旁边。
 * 这类残留既污染工作树、又会让「扫描了 N 个文件」与「仓库里有 N 个垃圾」混在一起，
 * 所以先探测再判定 —— 有残留就退 2，要求清理，不静默继续。
 */
function findLeftovers(rootAbs: string): string[] {
    const found = [];
    for (const entry of fs.readdirSync(rootAbs, { recursive: true, withFileTypes: true })) {
        if (!entry.isFile()) continue;
        if (/\.(rs|py|java|ts|vue|mjs|mts)\.json$/.test(entry.name)) {
            found.push(path.join(entry.parentPath, entry.name));
        }
    }
    return found;
}

function main() {
    const args = parseArgs(process.argv.slice(2));
    const rootAbs = path.resolve(REPO_ROOT, args.root);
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

    const violations = [];
    for (const row of scanned) {
        const limit = isTestModule(row.rel) ? TEST_MAX : PRODUCT_MAX;
        if (row.lines > limit) violations.push({ ...row, limit });
    }

    const maxRow = scanned.reduce((acc, row) => (row.lines > acc.lines ? row : acc), scanned[0]);
    console.log(
        `[rust-length] files=${scanned.length} max=${maxRow.lines}(${maxRow.rel}) over=${violations.length}`,
    );
    if (!args.quiet) {
        for (const row of violations) {
            console.error(`  x ${row.rel} ${row.lines} > ${row.limit}`);
        }
    }
    if (violations.length > 0) {
        console.error(`[rust-length] FAIL：${violations.length} 个文件超出允许长度`);
        process.exit(EXIT.FAIL);
    }
    console.log("[rust-length] PASS");
}

main();
