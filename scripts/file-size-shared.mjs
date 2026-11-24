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
 *   node scripts/file-size-shared.mjs --config <file-size.config.json> [--profile <name>]
 *   node scripts/file-size-shared.mjs --config <cfg> --profile <name> --write-baseline [--prune]
 *   node scripts/file-size-shared.mjs --config <cfg> --profile <name> --root <dir> [--baseline <path>]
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

export function renderReport(result, limitsByPath) {
    const lines = [];
    lines.push(
        "file-size: 存量 " +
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
                    "（可用 --write-baseline --prune 收缩）",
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
        throw new Error("配置没有 profile " + profile + "（可用：" + Object.keys(profiles).join(", ") + "）");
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
                : defaults.baselinePath ?? resolve(repoRoot, "file-size-baseline.json")),
    );
    const write = flags.has("--write-baseline");
    const prune = flags.has("--prune");

    const files = mergeScans(roots.map((root) => scanRoot(root, config)));

    if (write) {
        const previous = inlineBaseline ?? readJson(baselinePath);
        const built = buildBaseline({ files, previous, prune, config });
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
        if (inlineBaseline) {
            console.log(
                "INLINE baseline：files=" +
                    payload.total +
                    " / $exempt=" +
                    Object.keys(built.exemptions).length +
                    "（内联基线不写盘；把该对象粘回配置）",
            );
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
        }
        if (built.kept.length > 0) {
            console.log("KEPT  低于 warn 但仍在基线（默认只增不删）：" + built.kept.length + " 个");
        }
        if (built.dropped.length > 0) {
            console.log("DROPPED 已消失/已收缩：" + built.dropped.length + " 个");
            for (const relPath of built.dropped) console.log("  - " + relPath);
        }
        return 0;
    }

    const baseline = inlineBaseline ?? readJson(baselinePath);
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
    for (const line of renderReport(result, limitsByPath)) console.log(line);

    const label = effectiveProfile ? "file-size[" + effectiveProfile + "]" : "file-size";
    if (result.errors.length > 0) {
        console.error(
            "FAIL " +
                label +
                "：" +
                result.errors.length +
                " 处超限 / 变大（基线只许变小；确属合理增长须在卡面说明并重生成基线）",
        );
        return 1;
    }
    console.log("PASS " + label + "（基线内存量 " + result.stock.length + " 个允许超标）");
    return 0;
}

export function runCli(argv, defaults = {}) {
    if (argv.includes("--help") || argv.includes("-h")) {
        console.log("用法: node file-size-shared.mjs --config <cfg> [--profile <name>]");
        console.log("      [--root <dir>] [--baseline <path>] [--write-baseline] [--prune]");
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
