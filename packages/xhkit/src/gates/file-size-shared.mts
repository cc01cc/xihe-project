#!/usr/bin/env node
/**
 * 跨模块文件长度 ratchet 引擎（task-1043）。
 *
 * 为什么自研：oxlint 1.83.0 不实现长度规则，ruff 也没有文件长度规则；UI 侧
 * task-1030 已用 `check-file-size.mjs` 证明「行数 + 字节双阈值 + 基线只许变小」
 * 这套 ratchet 能用。本文件把它参数化，供 UI / Agent 共用，避免复制第四份脚本。
 * CP 与 Runtime 仍用各自生态的原生机制（Checkstyle FileLength / clippy
 * too_many_lines），见 `length-gates.config.json` 与 `check-length-gates.mjs`。
 *
 * 配置（`--config`）字段：
 *   scanRoots            相对 repoRoot 的扫描根数组（每个根内递归）
 *   includeExtensions    参与判定的扩展名（含点，如 ".ts" / ".py"）
 *   excludeDirs          目录段级排除（只认完整段）
 *   defaultThresholds    { warnLines, errorLines, warnBytes, errorBytes }
 *   prefixThresholds     [{ prefix, warnLines, errorLines, warnBytes, errorBytes }]
 *   exemptExtensions     文件级豁免扩展名（如 ".d.ts"）
 *   baseline             基线路径（相对 repoRoot）或内联基线对象
 *   repoRoot             相对配置文件目录的仓库根（默认 ".."）
 *
 * 判定方向恒为「只许变小」：
 *   1. 不在基线且超 error 阈值 ⇒ exit 1；
 *   2. 在基线但行数或字节变大 ⇒ exit 1；
 *   3. 在基线且变小 / 消失 / 已低于 warn ⇒ 只提示可收缩，不阻断。
 *
 * 用法：
 *   node packages/xhkit/src/gates/file-size-shared.mts --config <file-size.config.json> [--profile <name>]
 *   node packages/xhkit/src/gates/file-size-shared.mts --config <cfg> --profile <name> --write-baseline --only <path>[,<path>…]
 *   node packages/xhkit/src/gates/file-size-shared.mts --config <cfg> --profile <name> --write-baseline --all --reason <文本> [--prune]
 *   node packages/xhkit/src/gates/file-size-shared.mts --config <cfg> --profile <name> --root <dir> [--baseline <path>]
 *
 * `--write-baseline` 的写盘口径（task-1068：把「只吸收裁决过的条目」从自觉变成机器判据）：
 *   * `--only <path>`（可重复，也接受逗号分隔）：只有被点名的条目能写成新值，其余条目与
 *     `$exempt` 逐字节不变。点名不存在（既不在基线也没扫到）的条目 ⇒ `E_ONLY_UNKNOWN` exit 1。
 *   * 既不给 `--only` 也不给 `--all` ⇒ **拒绝**并 exit 1（旧行为是把该树所有增长一次吸收，属假绿通道）。
 *   * `--all` 必须配 `--reason <文本>`（缺 ⇒ exit 2 用法错）；允许整批重写，但清单照打。
 *   * 任何模式下，**抬高 / 新增**后的值越过该路径命中的 error 阈值 ⇒ `E_ABSORB_OVER_ERROR` exit 1
 *     且基线不动（判据 3 的机器化）。**变小与删除永不因此被拒**，那正是棘轮想要的。
 *   * 实际改写条目数为 0 ⇒ `E_ABSORB_EMPTY` exit 1（「什么都没吸收」不算成功）。
 */
import { readFileSync, readdirSync, writeFileSync } from "node:fs";
import { join, relative, resolve } from "node:path";
import { pathToFileURL } from "node:url";

export const DEFAULT_THRESHOLDS = Object.freeze({
    warnLines: 500,
    errorLines: 900,
    warnBytes: 24_000,
    errorBytes: 48_000,
});

export const DEFAULT_EXCLUDE_DIRS = Object.freeze(["__tests__", "preview", "e2e"]);

/** 归一化为仓库风格的相对路径（正斜杠）。 */
export function toPosix(value) {
    return value.split(String.fromCharCode(92)).join("/");
}

/** 目录段级排除：只认完整段，避免 `preview-dockview.html` 这类名字被误伤。 */
export function isExcluded(relPath, excludeDirs = DEFAULT_EXCLUDE_DIRS) {
    const set = excludeDirs instanceof Set ? excludeDirs : new Set(excludeDirs);
    return relPath.split("/").some((segment) => set.has(segment));
}

export function isTypeDeclaration(relPath, exemptExtensions = [".d.ts"]) {
    return exemptExtensions.some((suffix) => relPath.endsWith(suffix));
}

/** 返回命中的阈值组；未命中前缀则用 defaultThresholds。 */
export function thresholdsFor(relPath, config) {
    for (const entry of config.prefixThresholds ?? []) {
        if (relPath.startsWith(entry.prefix)) return entry;
    }
    return config.defaultThresholds ?? DEFAULT_THRESHOLDS;
}

/**
 * 行数口径：`wc -l` 语义（换行符个数；末尾无换行则补 1）。
 * 不用 `split("\n")`，因为大文件会多分配一份整文件数组。
 */
export function countLines(text) {
    if (text.length === 0) return 0;
    let lines = 0;
    for (let i = 0; i < text.length; i += 1) {
        if (text.charCodeAt(i) === 10) lines += 1;
    }
    if (!text.endsWith("\n")) lines += 1;
    return lines;
}

function isSourceFile(name, includeExtensions) {
    return includeExtensions.some((suffix) => name.endsWith(suffix));
}

/** 扫单个根的 scanRoots，返回 [{ path, lines, bytes }]（path 相对该根）。 */
export function scanRoot(root, config) {
    const excludeDirs = new Set(config.excludeDirs ?? DEFAULT_EXCLUDE_DIRS);
    const includeExtensions = config.includeExtensions ?? [".ts", ".vue"];
    const files = [];
    const walk = (dir) => {
        let entries;
        try {
            entries = readdirSync(dir, { withFileTypes: true });
        } catch {
            return;
        }
        for (const entry of entries) {
            const full = join(dir, entry.name);
            if (entry.isDirectory()) {
                if (!excludeDirs.has(entry.name)) walk(full);
                continue;
            }
            if (!entry.isFile() || !isSourceFile(entry.name, includeExtensions)) continue;
            const buffer = readFileSync(full);
            files.push({
                path: toPosix(relative(root, full)),
                lines: countLines(buffer.toString("utf8")),
                bytes: buffer.length,
            });
        }
    };
    for (const scanRootPath of config.scanRoots ?? ["src"]) walk(join(root, scanRootPath));
    return files;
}

/** 多根合并：同一相对路径取 (lines, bytes) 各自最大值，保证基线对每棵树都成立。 */
export function mergeScans(scans) {
    const byPath = new Map();
    for (const files of scans) {
        for (const file of files) {
            const prev = byPath.get(file.path);
            if (!prev) {
                byPath.set(file.path, { ...file });
                continue;
            }
            prev.lines = Math.max(prev.lines, file.lines);
            prev.bytes = Math.max(prev.bytes, file.bytes);
        }
    }
    return [...byPath.values()].sort((a, b) => a.path.localeCompare(b.path));
}

/**
 * 判定本体（纯函数，测试直接构造输入）。
 * @returns {{ errors: object[], warnings: object[], shrinks: object[], exempt: object[], stock: object[] }}
 */
export function evaluate({ files, baseline, exemptions = {}, config }) {
    const baseFiles = baseline?.files ?? {};
    const excludeDirs = config.excludeDirs ?? DEFAULT_EXCLUDE_DIRS;
    const exemptExtensions = config.exemptExtensions ?? [".d.ts"];
    const errors = [];
    const warnings = [];
    const shrinks = [];
    const exempt = [];
    const stock = [];
    const seen = new Set();

    for (const file of files) {
        const relPath = file.path;
        if (isExcluded(relPath, excludeDirs)) continue;
        seen.add(relPath);
        if (isTypeDeclaration(relPath, exemptExtensions) || Object.hasOwn(exemptions, relPath)) {
            exempt.push({ path: relPath, lines: file.lines, bytes: file.bytes });
            continue;
        }
        const limits = thresholdsFor(relPath, config);
        const base = baseFiles[relPath];
        if (base) {
            const grewLines = file.lines > base.lines;
            const grewBytes = file.bytes > base.bytes;
            if (grewLines || grewBytes) {
                errors.push({
                    kind: "grown",
                    path: relPath,
                    lines: file.lines,
                    bytes: file.bytes,
                    baseLines: base.lines,
                    baseBytes: base.bytes,
                    grewLines,
                    grewBytes,
                });
                continue;
            }
            if (file.lines < base.lines || file.bytes < base.bytes) {
                shrinks.push({
                    kind: "shrunk",
                    path: relPath,
                    lines: file.lines,
                    bytes: file.bytes,
                    baseLines: base.lines,
                    baseBytes: base.bytes,
                });
            } else if (file.lines > limits.errorLines || file.bytes > limits.errorBytes) {
                stock.push({ path: relPath, lines: file.lines, bytes: file.bytes });
            }
            continue;
        }
        if (file.lines > limits.errorLines || file.bytes > limits.errorBytes) {
            errors.push({
                kind: "new-over-error",
                path: relPath,
                lines: file.lines,
                bytes: file.bytes,
                limits,
            });
            continue;
        }
        if (file.lines > limits.warnLines || file.bytes > limits.warnBytes) {
            warnings.push({ path: relPath, lines: file.lines, bytes: file.bytes, limits });
        }
    }

    for (const [relPath, base] of Object.entries(baseFiles)) {
        if (seen.has(relPath) || isExcluded(relPath, excludeDirs)) continue;
        shrinks.push({
            kind: "missing",
            path: relPath,
            lines: 0,
            bytes: 0,
            baseLines: base.lines,
            baseBytes: base.bytes,
        });
    }

    return { errors, warnings, shrinks, exempt, stock };
}

/**
 * 基线生成（纯函数）：收录所有越过 warn 阈值的文件；默认**只增不删**，
 * 低于 warn 的旧条目不自动丢（避免把「暂时缩小」写成永久放宽），`--prune` 才收缩。
 * 基线条目上的 `reason` / `shrinkTo` 等元数据原样保留，供存量登记表使用。
 */
export function buildBaseline({ files, previous, prune = false, config }) {
    const prevFiles = previous?.files ?? {};
    const prevExempt = previous?.$exempt ?? {};
    const excludeDirs = config.excludeDirs ?? DEFAULT_EXCLUDE_DIRS;
    const exemptExtensions = config.exemptExtensions ?? [".d.ts"];
    const outFiles = {};
    const outExempt = {};
    const seen = new Set();
    const dropped = [];
    const kept = [];

    for (const file of files) {
        const relPath = file.path;
        if (isExcluded(relPath, excludeDirs)) continue;
        seen.add(relPath);
        if (isTypeDeclaration(relPath, exemptExtensions)) {
            outExempt[relPath] = prevExempt[relPath] ?? "纯类型声明，无运行时代码";
            continue;
        }
        const limits = thresholdsFor(relPath, config);
        const overWarn = file.lines > limits.warnLines || file.bytes > limits.warnBytes;
        if (overWarn) {
            outFiles[relPath] = {
                ...prevFiles[relPath],
                lines: file.lines,
                bytes: file.bytes,
            };
        } else if (!prune && Object.hasOwn(prevFiles, relPath)) {
            outFiles[relPath] = {
                ...prevFiles[relPath],
                lines: prevFiles[relPath].lines,
                bytes: prevFiles[relPath].bytes,
            };
            kept.push(relPath);
        } else if (Object.hasOwn(prevFiles, relPath)) {
            dropped.push(relPath);
        }
    }

    for (const [relPath, previousEntry] of Object.entries(prevFiles)) {
        if (seen.has(relPath) || isExcluded(relPath, excludeDirs)) continue;
        if (prune) {
            dropped.push(relPath);
        } else {
            outFiles[relPath] = { ...previousEntry };
            kept.push(relPath);
        }
    }

    for (const [relPath, reason] of Object.entries(prevExempt)) {
        if (isExcluded(relPath, excludeDirs)) continue;
        if (!seen.has(relPath)) {
            if (prune) {
                if (!isTypeDeclaration(relPath, exemptExtensions)) dropped.push(relPath);
            } else if (!isTypeDeclaration(relPath, exemptExtensions)) {
                outExempt[relPath] = reason;
                kept.push(relPath);
            }
            continue;
        }
        if (!isTypeDeclaration(relPath, exemptExtensions) && !Object.hasOwn(outExempt, relPath)) {
            outExempt[relPath] = reason;
        }
    }

    return {
        files: Object.fromEntries(
            Object.entries(outFiles).sort((a, b) => a[0].localeCompare(b[0])),
        ),
        exemptions: Object.fromEntries(
            Object.entries(outExempt).sort((a, b) => a[0].localeCompare(b[0])),
        ),
        kept: kept.sort(),
        dropped: dropped.sort(),
    };
}

/** 收集 `--only` 的值：既可重复给，也接受逗号分隔；顺手归一化路径分隔符。 */
export function collectOnlyPaths(argv) {
    const out = [];
    for (const raw of optionValues(argv, "--only")) {
        for (const piece of raw.split(",")) {
            const value = piece.trim().replace(/^\.\//, "");
            if (value.length > 0) out.push(toPosix(value));
        }
    }
    return out;
}

function absorbActionOf(before, after) {
    if (!before) return "add";
    if (!after) return "drop";
    if (after.lines === before.lines && after.bytes === before.bytes) return "same";
    if (after.lines > before.lines || after.bytes > before.bytes) return "raise";
    return "tighten";
}

/**
 * 选择性吸收的**判定**（纯函数，不写盘）：产出「下一步基线 + 逐条清单 + 拒绝原因」。
 *
 * 为什么需要它（task-1068）：`buildBaseline()` 只做「把扫描树里 warn 以上的当前值全部写成
 * 新允许值」，没有任何逐路径选择能力。于是「只吸收裁决过的条目」只能靠构造裁决树间接做到，
 * 而那条通道依赖执行体自觉（task-1054 在 blockers 里点名的缺口）。本函数把它变成机器判据：
 *   * `only` 非空 ⇒ 只有被点名的条目参与改写；其余条目与 `$exempt` **逐字节保持 previous 原样**
 *     （未点名的键直接从 previous 复制，因此「其余条目不变」是构造性事实，不是事后比对结论）；
 *   * `only` 为空（`--all`）⇒ 整批重写，产物**逐字节沿用** `buildBaseline()`（旧语义不变），
 *     但仍要跑同一套清单打印与 error 线判据；
 *   * **抬高 / 新增**后的值越过该路径命中的 error 阈值 ⇒ 进 `violations`（调用方必须拒写 + exit 1）。
 *     收窄与删除不受此约束（棘轮本来就要往下压）。唯一例外是 `bootstrapping`（previous 基线为空）：
 *     那是「一次性登记既有存量」，不许它登记，这条路建立基线时就自我否决。
 *   * `unknown` = 点名了但既不在基线也没扫到的路径（调用方必须 exit 1，禁止静默忽略）。
 *
 * @returns {{ files: object, exemptions: object, entries: object[], changed: object[],
 *             unknown: string[], violations: object[], mode: "only"|"all", selected: string[] }}
 */
export function planAbsorb({
    files,
    previous,
    only = [],
    config,
    prune = false,
    allowOverError = false,
}) {
    const prevFiles = previous?.files ?? {};
    const prevExempt = previous?.$exempt ?? {};
    const bootstrapping = Object.keys(prevFiles).length === 0;
    const excludeDirs = config.excludeDirs ?? DEFAULT_EXCLUDE_DIRS;
    const scanned = new Map();
    for (const file of files) {
        if (isExcluded(file.path, excludeDirs)) continue;
        scanned.set(file.path, file);
    }

    const selected = [...new Set(only)];
    const mode = selected.length > 0 ? "only" : "all";
    const unknown = selected.filter(
        (relPath) => !Object.hasOwn(prevFiles, relPath) && !scanned.has(relPath),
    );
    const unknownSet = new Set(unknown);

    const decide = (relPath, before, after, extra = {}) => {
        const action = absorbActionOf(before, after);
        const target = after ?? before;
        const limits = extra.limits ?? (target ? thresholdsFor(relPath, config) : null);
        const growth = action === "add" || action === "raise";
        return {
            path: relPath,
            action,
            from: before ? { lines: before.lines, bytes: before.bytes } : null,
            to: after ? { lines: after.lines, bytes: after.bytes } : null,
            limits,
            blocked:
                growth &&
                !(bootstrapping && action === "add") &&
                target !== null &&
                (target.lines > limits.errorLines || target.bytes > limits.errorBytes),
        };
    };

    const nextFiles = {};
    const entries = [];
    const changed = [];
    const kept = [];

    if (mode === "all") {
        // 旧语义：整批产物逐字节来自 buildBaseline（含 keep/drop 的既有口径）。
        const built = buildBaseline({ files, previous, prune, config });
        for (const [relPath, after] of Object.entries(built.files)) {
            nextFiles[relPath] = { ...after };
            const entry = decide(relPath, prevFiles[relPath] ?? null, after);
            entries.push(entry);
            if (entry.action !== "same") changed.push(entry);
        }
        for (const relPath of Object.keys(prevFiles)) {
            if (Object.hasOwn(built.files, relPath)) continue;
            const entry = decide(relPath, prevFiles[relPath], null);
            entries.push(entry);
            changed.push(entry);
        }
        return {
            files: Object.fromEntries(
                Object.entries(nextFiles).sort((a, b) => a[0].localeCompare(b[0])),
            ),
            exemptions: built.exemptions,
            entries: entries.sort((a, b) => a.path.localeCompare(b.path)),
            changed,
            unknown,
            violations: entries.filter((entry) => entry.blocked),
            overridden: [],
            mode,
            selected,
            kept: built.kept,
            dropped: built.dropped,
        };
    }

    // --only：未点名的键从 previous 逐字节复制（键序也保留），点名的键按扫描值直接落。
    for (const [relPath, before] of Object.entries(prevFiles)) nextFiles[relPath] = { ...before };
    for (const relPath of selected) {
        if (unknownSet.has(relPath)) continue;
        const before = prevFiles[relPath] ?? null;
        const found = scanned.get(relPath);
        if (!found) {
            // 已消失：prune 才收账，否则原样保留（沿用「只增不删」口径）。
            if (prune) {
                delete nextFiles[relPath];
                changed.push(decide(relPath, before, null));
                entries.push(changed[changed.length - 1]);
            } else {
                entries.push({
                    path: relPath,
                    action: "skip-missing",
                    from: before ? { lines: before.lines, bytes: before.bytes } : null,
                    to: null,
                    limits: thresholdsFor(relPath, config),
                    blocked: false,
                });
            }
            continue;
        }
        const after = { lines: found.lines, bytes: found.bytes };
        const limits = thresholdsFor(relPath, config);
        const overWarn = after.lines > limits.warnLines || after.bytes > limits.warnBytes;
        if (!overWarn && !before) {
            // 低于 warn 且不在基线：登记它不产生任何约束，不算吸收。
            entries.push({
                path: relPath,
                action: "skip-below-warn",
                from: null,
                to: after,
                limits,
                blocked: false,
            });
            continue;
        }
        nextFiles[relPath] = before ? { ...before, ...after } : after;
        const entry = decide(relPath, before, after, { limits });
        if (entry.blocked && allowOverError) {
            // 判据 3 的显式例外：只对**点名的单条**生效，理由由 CLI 的 --reason 落账。
            entry.overridden = true;
            entry.blocked = false;
        }
        entries.push(entry);
        if (entry.action !== "same") changed.push(entry);
    }

    return {
        files: Object.fromEntries(
            Object.entries(nextFiles).sort((a, b) => a[0].localeCompare(b[0])),
        ),
        // --only 下 $exempt 冻结；要改豁免请走 --all 并由评审看待。
        exemptions: { ...prevExempt },
        entries: entries.sort((a, b) => a.path.localeCompare(b.path)),
        changed,
        unknown,
        violations: entries.filter((entry) => entry.blocked),
        overridden: entries.filter((entry) => entry.overridden),
        mode,
        selected,
        kept,
        dropped: changed.filter((entry) => entry.action === "drop").map((entry) => entry.path),
    };
}

/** 吸收清单（写盘前打印；调用方负责落证据文件）。 */
export function renderAbsorbManifest(plan, { reason = null } = {}) {
    const lines = [];
    lines.push(
        "ABSORB-MANIFEST mode=" +
            plan.mode +
            " selected=" +
            plan.selected.length +
            " changed=" +
            plan.changed.length +
            " unknown=" +
            plan.unknown.length +
            " over-error=" +
            plan.violations.length,
    );
    if (reason !== null) lines.push("REASON " + reason);
    for (const entry of plan.entries) {
        const limits = entry.limits ?? DEFAULT_THRESHOLDS;
        const target = entry.to ?? entry.from;
        const zone = !target
            ? "n/a"
            : target.lines > limits.errorLines || target.bytes > limits.errorBytes
              ? "over-error"
              : target.lines > limits.warnLines || target.bytes > limits.warnBytes
                ? "over-warn"
                : "within-warn";
        const from = entry.from ? entry.from.lines + "/" + entry.from.bytes : "-";
        const to = entry.to ? entry.to.lines + "/" + entry.to.bytes : "-";
        lines.push(
            "ENTRY " +
                pad(entry.action, 15) +
                " " +
                pad(entry.path, 72) +
                " " +
                pad(from + " -> " + to, 26) +
                " " +
                pad("error " + limits.errorLines + "/" + limits.errorBytes, 22) +
                " " +
                zone +
                (entry.blocked ? "  BLOCKED" : "") +
                (entry.overridden ? "  OVERRIDE" : ""),
        );
    }
    return lines;
}

function deepEqual(a, b) {
    return JSON.stringify(a) === JSON.stringify(b);
}

function readJson(path) {
    try {
        return JSON.parse(readFileSync(path, "utf8"));
    } catch {
        return null;
    }
}

function pad(value, width) {
    return (String(value) + " ".repeat(width)).slice(0, width);
}

function metricsText(lines, bytes) {
    return lines + " 行 / " + bytes + " B";
}

export function renderReport(result, limitsByPath, scannedFiles = null) {
    const lines = [];
    lines.push(
        "file-size: " +
            (scannedFiles === null ? "" : "srcFiles=" + scannedFiles + " ") +
            "存量 " +
            result.stock.length +
            " 个允许超标 / warn " +
            result.warnings.length +
            " / exempt " +
            result.exempt.length +
            " / 可收缩 " +
            result.shrinks.length,
    );
    for (const item of result.warnings) {
        const limits = limitsByPath.get(item.path) ?? item.limits;
        lines.push(
            "WARN  " +
                pad(item.path, 72) +
                " " +
                metricsText(item.lines, item.bytes) +
                "（warn " +
                limits.warnLines +
                " 行 / " +
                limits.warnBytes +
                " B）",
        );
    }
    for (const item of result.shrinks) {
        if (item.kind === "missing") {
            lines.push(
                "SHRINK 已消失：" +
                    item.path +
                    "（基线 " +
                    metricsText(item.baseLines, item.baseBytes) +
                    "）",
            );
        } else {
            lines.push(
                "SHRINK " +
                    item.path +
                    "：" +
                    metricsText(item.baseLines, item.baseBytes) +
                    " → " +
                    metricsText(item.lines, item.bytes) +
                    "（收缩请跑 --write-baseline --only " +
                    item.path +
                    "；已消失的条目加 --prune 收账）",
            );
        }
    }
    for (const item of result.errors) {
        if (item.kind === "grown") {
            const grew = [
                item.grewLines ? "行数 +" + (item.lines - item.baseLines) : null,
                item.grewBytes ? "字节 +" + (item.bytes - item.baseBytes) : null,
            ]
                .filter(Boolean)
                .join(" / ");
            lines.push(
                "FAIL  " +
                    pad(item.path, 72) +
                    " 基线内变大（" +
                    grew +
                    "）：" +
                    metricsText(item.baseLines, item.baseBytes) +
                    " → " +
                    metricsText(item.lines, item.bytes),
            );
        } else {
            lines.push(
                "FAIL  " +
                    pad(item.path, 72) +
                    " 新文件超 error 阈值 " +
                    metricsText(item.lines, item.bytes) +
                    "（error " +
                    item.limits.errorLines +
                    " 行 / " +
                    item.limits.errorBytes +
                    " B）",
            );
        }
    }
    return lines;
}

function optionValues(argv, flag) {
    const values = [];
    for (let i = 0; i < argv.length; i += 1) {
        if (argv[i] === flag && typeof argv[i + 1] === "string" && argv[i + 1].length > 0) {
            values.push(argv[i + 1]);
        }
    }
    return values;
}

/**
 * 读配置文件；支持 `fileSizeProfiles[profile]`，也支持把单个 profile 直接平铺在顶层。
 */
export function loadProfile(configPath, profile) {
    const raw = readJson(configPath);
    if (raw === null) throw new Error("读不到配置 " + configPath);
    const profiles = raw.fileSizeProfiles ?? null;
    if (profiles === null) return { raw, profile: raw };
    if (!profile) {
        const names = Object.keys(profiles);
        if (names.length !== 1) {
            throw new Error("配置含多个 profile，必须用 --profile 指定：" + names.join(", "));
        }
        return { raw, profile: profiles[names[0]], profileName: names[0] };
    }
    if (!Object.hasOwn(profiles, profile)) {
        throw new Error(
            "配置没有 profile " + profile + "（可用：" + Object.keys(profiles).join(", ") + "）",
        );
    }
    return { raw, profile: profiles[profile], profileName: profile };
}

/**
 * 运行门。`defaults` 供 UI 兼容门绑定内置配置：
 *   { config, root, baselinePath, baselineComment }
 */
export function runFileSizeGate(argv, defaults = {}) {
    const flags = new Set(argv);
    const configPath = optionValues(argv, "--config")[0];
    const profileName = optionValues(argv, "--profile")[0];

    let config = defaults.config;
    let configDir = defaults.root ?? process.cwd();
    let repoRoot = configDir;
    let effectiveProfile = profileName ?? null;
    if (configPath) {
        const absConfig = resolve(configPath);
        configDir = resolve(absConfig, "..");
        const loaded = loadProfile(absConfig, profileName);
        config = loaded.profile;
        if (!effectiveProfile && loaded.profileName) effectiveProfile = loaded.profileName;
        repoRoot = resolve(configDir, config.repoRoot ?? "..");
    } else if (profileName) {
        throw new Error("--profile 必须与 --config 同用");
    }
    if (!config) {
        throw new Error("缺少配置：给 --config <file>，或由兼容门绑定内置配置");
    }

    const roots = optionValues(argv, "--root").map((value) => resolve(value));
    if (roots.length === 0) roots.push(defaults.root ?? repoRoot);
    const inlineBaseline =
        config.baseline && typeof config.baseline === "object" ? config.baseline : null;
    const baselinePath = resolve(
        optionValues(argv, "--baseline")[0] ??
            (typeof config.baseline === "string"
                ? resolve(repoRoot, config.baseline)
                : (defaults.baselinePath ?? resolve(repoRoot, "file-size-baseline.json"))),
    );
    const write = flags.has("--write-baseline");
    const prune = flags.has("--prune");
    const onlyPaths = collectOnlyPaths(argv);
    const allMode = flags.has("--all");
    const reason = optionValues(argv, "--reason")[0] ?? null;
    // 显式、可审计的判据 3 例外：只在 `--only` 点名时生效，且必须写理由。
    // 默认关闭 —— 没有这个开关时，跨 error 线的抬高/新增一律拒写。
    const allowOverError = flags.has("--allow-over-error");

    const perRootScans = roots.map((root) => scanRoot(root, config));
    const files = mergeScans(perRootScans);

    // 扫描集规模自报（task-1109）：`0` 个文件与「全绿」在读数上不可区分，
    // 是 task-1072/1080 修过的同一形态。`0` 一律红，`--write-baseline` 同样红
    // （否则能拿空树把基线整批吸收成空）。按根判定而不是只看合并后的总数，
    // 避免「多根合起来非空、但每根都空」被掩盖。
    const emptyRoots = roots.filter((_, i) => perRootScans[i].length === 0);
    if (emptyRoots.length > 0) {
        console.error(
            "FAIL E_SCAN_EMPTY：扫描集为空（" +
                emptyRoots.length +
                "/" +
                roots.length +
                " 个根没扫到任何源文件）⇒ 「什么都没检查到」不等于绿：" +
                emptyRoots.join(", "),
        );
        return 1;
    }

    if (write) {
        if (onlyPaths.length > 0 && allMode) {
            console.error("FAIL --only 与 --all 互斥：逐条吸收请只给 --only。");
            return 2;
        }
        if (onlyPaths.length === 0 && !allMode) {
            console.error(
                "FAIL E_WRITE_SCOPE_REQUIRED 拒绝全量重写基线（task-1068）：" +
                    "`--write-baseline` 必须显式选择范围。",
            );
            console.error("  * 逐条吸收裁决过的条目 ⇒ --only <相对路径>[,<相对路径>…]（可重复给）");
            console.error('  * 确需整批重写         ⇒ --all --reason "<为什么整批都该被接受>"');
            console.error(
                "  原因：不加范围时旧行为会把扫描树里所有增长一次吸收，门对这类增长从此失明" +
                    "（task-1054 的反证是一次 CHANGED_COUNT=6）。",
            );
            return 1;
        }
        if (allMode && reason === null) {
            console.error('FAIL --all 必须配 --reason "<文本>"（写明为什么整批重写）');
            return 2;
        }
        if (allowOverError && onlyPaths.length === 0) {
            console.error(
                "FAIL --allow-over-error 只能与 --only 同用（禁止用它给整批重写开口子）。",
            );
            return 2;
        }
        if (allowOverError && reason === null) {
            console.error(
                'FAIL --allow-over-error 必须配 --reason "<文本>"（判据 3 的例外要留痕）',
            );
            return 2;
        }
        const previous = inlineBaseline ?? readJson(baselinePath);
        const plan = planAbsorb({
            files,
            previous,
            only: onlyPaths,
            prune,
            config,
            allowOverError,
        });
        for (const line of renderAbsorbManifest(plan, { reason })) console.log(line);
        if (plan.overridden.length > 0) {
            console.error(
                "WARN E_ABSORB_OVER_ERROR_OVERRIDE：" +
                    plan.overridden.length +
                    " 个条目虽超 error 阈值，但被 --allow-over-error 显式放行（理由：" +
                    reason +
                    "）：",
            );
            for (const entry of plan.overridden) {
                console.error(
                    "  - " + entry.path + " " + entry.to.lines + " 行 / " + entry.to.bytes + " B",
                );
            }
        }
        if (plan.unknown.length > 0) {
            console.error(
                "FAIL E_ONLY_UNKNOWN：" +
                    plan.unknown.length +
                    " 个 --only 路径既不在基线也没扫到（禁止静默忽略）：",
            );
            for (const relPath of plan.unknown) console.error("  - " + relPath);
            return 1;
        }
        if (plan.violations.length > 0) {
            console.error(
                "FAIL E_ABSORB_OVER_ERROR：" +
                    plan.violations.length +
                    " 个条目被抬高/新增后仍超 error 阈值 ⇒ 拒绝吸收（判据 3：超 error 只能拆小）：",
            );
            for (const entry of plan.violations) {
                console.error(
                    "  - " +
                        entry.path +
                        " " +
                        (entry.to ? entry.to.lines + " 行 / " + entry.to.bytes + " B" : "-") +
                        "（error " +
                        entry.limits.errorLines +
                        " 行 / " +
                        entry.limits.errorBytes +
                        " B）",
                );
            }
            return 1;
        }
        if (plan.changed.length === 0) {
            console.error(
                "FAIL E_ABSORB_EMPTY：本次要改写的条目数为 0（什么都没吸收不算成功）；" +
                    "检查 --only 路径是否写错、或该条目在树上已经等于基线值。",
            );
            return 1;
        }
        const built = {
            files: plan.files,
            exemptions: plan.exemptions,
            kept: plan.kept,
            dropped: plan.dropped,
        };
        const core = {
            $comment:
                config.baselineComment ??
                defaults.baselineComment ??
                "文件长度 ratchet 基线（task-1043）：行数 + 字节双阈值，存量只许变小。只能由共享门 --write-baseline 生成/收缩，勿手改。",
            total: Object.keys(built.files).length,
            files: built.files,
            $exempt: built.exemptions,
        };
        const keepTimestamp =
            previous !== null &&
            typeof previous.generatedAt === "string" &&
            deepEqual(
                Object.fromEntries(
                    Object.entries(previous).filter(([key]) => key !== "generatedAt"),
                ),
                core,
            );
        const payload = {
            ...core,
            generatedAt: keepTimestamp ? previous.generatedAt : new Date().toISOString(),
        };
        const summary = [];
        if (built.kept.length > 0) {
            summary.push(
                "KEPT  低于 warn 但仍在基线（默认只增不删）：" + built.kept.length + " 个",
            );
        }
        if (built.dropped.length > 0) {
            summary.push("DROPPED 已消失：" + built.dropped.length + " 个");
            for (const relPath of built.dropped) summary.push("  - " + relPath);
        }
        summary.push("CHANGED_COUNT=" + plan.changed.length);
        summary.push("ABSORB-RESULT OK changed=" + plan.changed.length + " mode=" + plan.mode);
        // 内联模式下 JSON 必须是**最后**一段输出：既有测试按 `indexOf("{")` 切片回读。
        if (inlineBaseline) {
            console.log(
                "INLINE baseline：files=" +
                    payload.total +
                    " / $exempt=" +
                    Object.keys(built.exemptions).length +
                    "（内联基线不写盘；把该对象粘回配置）",
            );
            for (const line of summary) console.log(line);
            console.log(JSON.stringify(payload, null, 4));
        } else {
            writeFileSync(baselinePath, JSON.stringify(payload, null, 4) + "\n", "utf8");
            console.log(
                "WROTE " +
                    baselinePath +
                    "：files=" +
                    payload.total +
                    " / $exempt=" +
                    Object.keys(built.exemptions).length +
                    "（扫描 " +
                    files.length +
                    " 个文件" +
                    (config.scanNote ? "，" + config.scanNote : "") +
                    "）",
            );
            for (const line of summary) console.log(line);
        }
        return 0;
    }

    const baseline = inlineBaseline ?? readJson(baselinePath);
    // 只读判定却带了吸收相关的 flag ⇒ 这些 flag 不会生效，必须点名而不是静默忽略
    // （否则「我以为吸收了」会变成一张绿门背后的假账，与 task-1035/1055/1059 同一教训）。
    if (onlyPaths.length > 0 || allMode || reason !== null || prune || allowOverError) {
        console.error(
            "FAIL E_FLAGS_IGNORED：--only / --all / --reason / --prune 只在 --write-baseline 下生效，" +
                "本次是只读判定，未写任何基线。",
        );
        return 2;
    }
    if (baseline === null) {
        console.error("FAIL 读不到基线 " + baselinePath + "（先跑 --write-baseline）");
        return 2;
    }
    const result = evaluate({
        files,
        baseline,
        exemptions: baseline.$exempt ?? {},
        config,
    });
    const limitsByPath = new Map();
    for (const file of files) limitsByPath.set(file.path, thresholdsFor(file.path, config));
    for (const line of renderReport(result, limitsByPath, files.length)) console.log(line);

    const label = effectiveProfile ? "file-size[" + effectiveProfile + "]" : "file-size";
    if (result.errors.length > 0) {
        console.error(
            "FAIL " +
                label +
                "：" +
                result.errors.length +
                " 处超限 / 变大（基线只许变小；确属合理增长须在卡面说明后逐条吸收：" +
                " --write-baseline --only <path>）",
        );
        return 1;
    }
    console.log(
        "PASS " +
            label +
            "（基线内存量 " +
            result.stock.length +
            " 个允许超标；扫描 " +
            files.length +
            " 个源文件）",
    );
    return 0;
}

export function runCli(argv, defaults = {}) {
    if (argv.includes("--help") || argv.includes("-h")) {
        console.log("用法: node file-size-shared.mjs --config <cfg> [--profile <name>]");
        console.log("      [--root <dir>] [--baseline <path>]");
        console.log("      --write-baseline --only <path>[,<path>…]   # 只吸收点名的条目（推荐）");
        console.log('      --write-baseline --all --reason "<文本>" [--prune]   # 显式整批重写');
        console.log(
            "  抬高/新增后超 error 阈值的条目一律拒写（判据 3）；实际改写 0 条也不算成功。",
        );
        return 0;
    }
    try {
        return runFileSizeGate(argv, defaults);
    } catch (error) {
        console.error("FAIL " + error.message);
        return 2;
    }
}

const invokedDirectly =
    process.argv[1] !== undefined &&
    import.meta.url === pathToFileURL(resolve(process.argv[1])).href;
if (invokedDirectly) process.exit(runCli(process.argv.slice(2)));
