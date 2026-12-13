/**
 * lint-warnings 的 CLI 选项、基线格式化/写入与 oxlint JSON 解析。
 *
 * <p>由 `check-lint-warnings.mjs` 拆分而来。
 */
import { join, resolve } from "node:path";
import { parseArgs } from "node:util";
import { spawnSync } from "node:child_process";
import { writeFileSync } from "node:fs";

const ROOT = resolve(import.meta.dirname, "..", "..", "..");
export const BASELINE = join(ROOT, "oxlint-warning-baseline.json");
export const CLI = {
    values: parseArgs({
        args: process.argv.slice(2),
        options: {
            "from-json": { type: "string" },
            list: { type: "string" },
            area: { type: "string" },
            selftest: { type: "boolean" },
            "write-baseline": { type: "boolean" },
            "allow-foreign": { type: "boolean" },
            enforce: { type: "boolean" },
            "enforce-total": { type: "boolean" },
            scope: { type: "string", multiple: true },
        },
        strict: true,
        allowPositionals: true,
    }).values,
};
export const has = (flag) => CLI.values[flag.slice(2)] === true;

/** `--from-json <path>`：用已存盘的 oxlint JSON（自检与「修前真实输出」红样本用）。 */
export function optionValue(flag) {
    const value = CLI.values[flag.slice(2)];
    return value === undefined ? undefined : String(value);
}

/** 可重复选项（`--scope` 要能传多个写面前缀）。 */
export function optionValues(flag) {
    const value = CLI.values[flag.slice(2)];
    if (value === undefined) return [];
    return (Array.isArray(value) ? value : [value]).map(String).filter((item) => item.length > 0);
}

// ── 读数 ─────────────────────────────────────────────────────────────────────

/** 结构深比较（只用于「内容没变就别刷 generatedAt」，不参与任何判据）。 */
export function deepEqual(a, b) {
    if (a === b) return true;
    if (typeof a !== "object" || typeof b !== "object" || a === null || b === null) return false;
    const ak = Object.keys(a);
    const bk = Object.keys(b);
    if (ak.length !== bk.length) return false;
    return ak.every((k) => deepEqual(a[k], b[k]));
}

/**
 * **基线文件的格式由生成器负责**，不靠人记得再跑一次 oxfmt。
 *
 * <p>为什么必须机器做：曾经「脚本生成的账本没进 oxfmt」⇒ 整包
 * `pnpm run lint` 断在 `oxfmt --check` 步、`oxlint` 压根没跑到（只查脚本本身查不出来）。
 * 格式化放在生成期，并在写盘后**立刻自查** `oxfmt --check`：自查不过说明生成器坏了，直接 exit 2，
 * 而不是留下一份坏账本让下一个人替它跑格式。</p>
 */
export function formatBaseline(target = BASELINE) {
    const fmt = spawnSync("pnpm", ["exec", "oxfmt", target], {
        cwd: ROOT,
        encoding: "utf8",
        shell: true,
    });
    if (fmt.error || fmt.status !== 0) {
        console.error(
            "FAIL 基线写盘后 oxfmt 格式化失败：" + (fmt.error ? fmt.error.message : fmt.stderr),
        );
        process.exit(2);
    }
    const check = spawnSync("pnpm", ["exec", "oxfmt", "--check", target], {
        cwd: ROOT,
        encoding: "utf8",
        shell: true,
    });
    if (check.status !== 0) {
        console.error(
            "FAIL 基线仍未通过 oxfmt --check（生成器与 oxfmt 口径不一致）：" + check.stdout,
        );
        process.exit(2);
    }
}

/**
 * `errors > 0` 时**拒绝写盘**（exit 2），保持文件原样。
 *
 * <p>为什么必须拒绝、而不是「照写再 exit 1」：首轮重生时，别人一个**未跟踪的语法坏文件**
 * 就让生成物写进了 `errors: 1` —— 污染发生在 exit 1 之前，账本已被改坏。ratchet 台账里出现
 * `errors > 0` 等于把一次红**永久固化成基线**。判据用 **sha256 前后比对**证明「文件没被动过」，
 * 不用 mtime（同一秒内写回也能骗过 mtime）。</p>
 */
export function writeBaseline({ baselinePath, payload, errors, format = formatBaseline }) {
    if (errors > 0) {
        console.error(
            "FAIL 拒绝写基线：errors=" +
                errors +
                "（先修 errors 再写基线；" +
                baselinePath +
                " 保持原样）",
        );
        return 2;
    }
    writeFileSync(baselinePath, JSON.stringify(payload, null, 4) + "\n", "utf8");
    format(baselinePath);
    return 0;
}

export function runOxlint() {
    const run = spawnSync("pnpm", ["exec", "oxlint", ".", "-f", "json"], {
        cwd: ROOT,
        encoding: "utf8",
        shell: true,
        maxBuffer: 1024 * 1024 * 256,
    });
    if (run.error) {
        console.error("FAIL 跑不动 oxlint：" + run.error.message);
        process.exit(2);
    }
    return { stdout: run.stdout ?? "", status: run.status };
}

/** oxlint JSON → { diagnostics, number_of_files }；解析失败即 exit 2（调用侧问题，不算红）。 */
export function parseOxlintJson(text, label) {
    let parsed;
    try {
        parsed = JSON.parse(text);
    } catch {
        console.error("FAIL " + label + " 不是 JSON（前 400 字符）：" + String(text).slice(0, 400));
        process.exit(2);
    }
    return {
        diagnostics: parsed.diagnostics ?? [],
        number_of_files: parsed.number_of_files ?? null,
    };
}

/**
 * 从诊断算 { total, errors, files, byRule, locations }。
 * `locations` 让「族超了」能点名到 file:line（基线里也存一份，用于算差集）。
 */
