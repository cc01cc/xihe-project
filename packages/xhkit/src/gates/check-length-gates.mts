#!/usr/bin/env node
/**
 * 长度门元门（task-1043）：断言 A03 四个模块都存在已配置的长度门。
 *
 * 存在理由：本轮「只做了 UI」之所以发生，是因为没有任何东西在问
 * 「其他模块有没有」。本门逐模块读它的原生 lint 配置：
 *   UI      packages/ui/scripts/check-file-size.mjs + package.json lint 链
 *   CP      packages/control-plane/checkstyle.xml / checkstyle-test.xml
 *   Agent   packages/agent/pyproject.toml [tool.ruff] + 共享 file-size profile
 *   Runtime packages/runtime/Cargo.toml [lints.clippy] + clippy.toml 阈值
 * 任一模块缺门 ⇒ exit 1 并按「模块 / 配置项」点名；配置读不到 ⇒ exit 2（判不了）。
 *
 * 用法：
 *   node packages/xhkit/src/gates/check-length-gates.mts
 *   node packages/xhkit/src/gates/check-length-gates.mts --config <path> --root <repo-root>
 *   node packages/xhkit/src/gates/check-length-gates.mts --selftest
 *
 * 反证（验收时执行，不在本脚本内改真实文件）：
 *   在临时 fixture 里删掉任一模块的门配置 ⇒ 本门必须 exit 1 并点名。
 */
import { readFileSync, readdirSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { evaluateShrinkCarriers } from "./check-shrink-carriers.mts";

const SCRIPT_DIR = dirname(fileURLToPath(import.meta.url));
const DEFAULT_CONFIG = join(SCRIPT_DIR, "length-gates.config.json");

function readJson(path) {
    return JSON.parse(readFileSync(path, "utf8"));
}

function readText(path) {
    return readFileSync(path, "utf8");
}

/** 取 TOML 小节正文（从 `[section]` 到下一个行首 `[`）。找不到返回 null。 */
export function tomlSection(text, section) {
    const marker = section.startsWith("[") ? section : "[" + section + "]";
    const start = text.indexOf(marker);
    if (start < 0) return null;
    const rest = text.slice(start + marker.length);
    const next = rest.search(/\r?\n\s*\[/);
    return next < 0 ? rest : rest.slice(0, next);
}

function result(moduleId, displayName, check, ok, detail) {
    return { moduleId, displayName, check, ok, detail };
}

function checkText({ module, check, root }) {
    const file = join(root, check.path);
    let text;
    try {
        text = readText(file);
    } catch {
        return result(module.id, module.displayName, check.path, false, "文件不存在或不可读");
    }
    const scoped = check.section ? tomlSection(text, check.section) : text;
    if (scoped === null) {
        return result(module.id, module.displayName, check.path, false, "缺少小节 " + check.section);
    }
    const missing = (check.all ?? []).filter((needle) => !scoped.includes(needle));
    if (missing.length > 0) {
        return result(
            module.id,
            module.displayName,
            check.path,
            false,
            "缺少 " + missing.join(" / "),
        );
    }
    return result(module.id, module.displayName, check.path, true, "OK");
}

function checkTomlClippy({ module, check, root }) {
    const file = join(root, check.path);
    let text;
    try {
        text = readText(file);
    } catch {
        return result(module.id, module.displayName, check.path, false, "文件不存在或不可读");
    }
    const section = tomlSection(text, "[lints.clippy]");
    if (section === null) {
        return result(module.id, module.displayName, check.path, false, "缺少 [lints.clippy]");
    }
    const re = new RegExp("^\\s*" + check.lint.replace(/[.*+?^${}()|[\]\\]/g, "\\$&") + "\\s*=", "m");
    if (!re.test(section)) {
        return result(module.id, module.displayName, check.path, false, "缺少 lint " + check.lint);
    }
    return result(module.id, module.displayName, check.path, true, "OK");
}

async function checkJsModule({ module, check, root }) {
    const file = join(root, check.path);
    let mod;
    try {
        mod = await import(pathToFileURL(file).href);
    } catch (error) {
        return result(
            module.id,
            module.displayName,
            check.path,
            false,
            "import 失败：" + error.message,
        );
    }
    const missing = (check.requiredExports ?? []).filter((name) => !(name in mod));
    if (missing.length > 0) {
        return result(
            module.id,
            module.displayName,
            check.path,
            false,
            "缺少导出 " + missing.join(" / "),
        );
    }
    return result(module.id, module.displayName, check.path, true, "OK");
}

function checkPackageScript({ module, check, root }) {
    const file = join(root, check.path);
    let pkg;
    try {
        pkg = readJson(file);
    } catch {
        return result(module.id, module.displayName, check.path, false, "文件不存在或不是合法 JSON");
    }
    const command = pkg?.scripts?.[check.script];
    if (typeof command !== "string") {
        return result(
            module.id,
            module.displayName,
            check.path,
            false,
            "缺少 scripts." + check.script,
        );
    }
    if (check.contains && !command.includes(check.contains)) {
        return result(
            module.id,
            module.displayName,
            check.path,
            false,
            "scripts." + check.script + " 未包含 " + check.contains,
        );
    }
    return result(module.id, module.displayName, check.path, true, "OK");
}

function checkFileSizeProfile({ module, check, config }) {
    const profile = config?.fileSizeProfiles?.[check.profile];
    if (!profile) {
        return result(
            module.id,
            module.displayName,
            "fileSizeProfiles." + check.profile,
            false,
            "缺少 profile",
        );
    }
    const problems = [];
    if (!Array.isArray(profile.scanRoots) || profile.scanRoots.length === 0) {
        problems.push("scanRoots");
    }
    if (!Array.isArray(profile.includeExtensions) || profile.includeExtensions.length === 0) {
        problems.push("includeExtensions");
    }
    for (const key of ["errorLines", "errorBytes"]) {
        if (typeof profile?.defaultThresholds?.[key] !== "number") {
            problems.push("defaultThresholds." + key);
        }
    }
    const baseline = profile.baseline;
    const hasBaseline =
        (typeof baseline === "string" && baseline.length > 0) ||
        (baseline !== null && typeof baseline === "object");
    if (!hasBaseline) problems.push("baseline");
    if (problems.length > 0) {
        return result(
            module.id,
            module.displayName,
            "fileSizeProfiles." + check.profile,
            false,
            "缺少 " + problems.join(" / "),
        );
    }
    return result(
        module.id,
        module.displayName,
        "fileSizeProfiles." + check.profile,
        true,
        "OK",
    );
}

function toPosix(value) {
    return value.split(String.fromCharCode(92)).join("/");
}

function countLines(text) {
    if (text.length === 0) return 0;
    let lines = 0;
    for (let i = 0; i < text.length; i += 1) {
        if (text.charCodeAt(i) === 10) lines += 1;
    }
    if (!text.endsWith("\n")) lines += 1;
    return lines;
}

function maxLineLength(text) {
    let max = 0;
    for (const line of text.split("\n")) {
        if (line.length > max) max = line.length;
    }
    return max;
}

function walkJava(root) {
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
            if (entry.isDirectory()) walk(full);
            else if (entry.isFile() && entry.name.endsWith(".java")) files.push(full);
        }
    };
    walk(root);
    return files;
}

function propertyValue(block, name) {
    const match = block.match(
        new RegExp('<property\\s+name="' + name + '"\\s+value="([^"]*)"\\s*/>'),
    );
    return match ? match[1] : null;
}

function parseChecks(expr) {
    return expr
        .replace(/[()]/g, "")
        .split("|")
        .map((entry) => entry.trim())
        .filter(Boolean)
        .sort();
}

function parseBaselineComment(text) {
    const fields = {};
    for (const token of text.replace(/^<!--|-->$/g, "").trim().split(/\s+/)) {
        const index = token.indexOf("=");
        if (index < 0) continue;
        fields[token.slice(0, index)] = token.slice(index + 1);
    }
    return fields;
}

function inlineCommentsAbove(lines, startLine) {
    const comments = [];
    let index = startLine - 1;
    while (index >= 0) {
        const text = lines[index].trim();
        if (text === "") {
            index -= 1;
            continue;
        }
        if (text.startsWith("<!--") && text.endsWith("-->")) {
            if (text.includes("baseline:")) comments.unshift(parseBaselineComment(text));
            index -= 1;
            continue;
        }
        break;
    }
    return comments;
}

/**
 * CP Checkstyle 抑制条目 ⇄ 带数值 inline 基线的双向对账。
 *
 * 这是 task-1213 的治本点：SuppressionSingleFilter 本身只是「跳过检查」，
 * 不携带文件当前多少行 ⇒ 文件可无限增长。本检查把每条抑制与一个数值基线绑定：
 *   - 实测行数 > 基线 ⇒ exit 1 点名（增长拦截）；
 *   - 实测行数 < 基线 ⇒ 打「可收紧」提示（不阻断）；
 *   - 源文件超阈值却没有抑制/基线条目 ⇒ exit 1（未登记增长）。
 */
function checkCheckstyleBaseline({ module, check, config, root }) {
    const baseline = config?.checkstyleBaselines?.[check.baseline];
    if (!baseline) {
        return result(module.id, module.displayName, check.baseline, false, "缺少 checkstyleBaselines." + check.baseline);
    }
    const rulesetPath = join(root, baseline.ruleset);
    let text;
    try {
        text = readText(rulesetPath);
    } catch {
        return result(module.id, module.displayName, check.baseline, false, "规则集不可读");
    }
    const lines = text.split("\n");
    const entries = [];
    for (let i = 0; i < lines.length; i += 1) {
        if (!lines[i].includes('<module name="SuppressionSingleFilter">')) continue;
        let end = i;
        while (end < lines.length && !lines[end].includes("</module>")) end += 1;
        const block = lines.slice(i, end + 1).join("\n");
        const filesRegex = propertyValue(block, "files");
        const checksExpr = propertyValue(block, "checks");
        if (!filesRegex || !checksExpr) continue;
        entries.push({
            startLine: i,
            filesRegex,
            checks: parseChecks(checksExpr),
            comments: inlineCommentsAbove(lines, i),
        });
    }

    const sourceRoot = join(root, baseline.sourceRoot);
    const allFiles = walkJava(sourceRoot);
    const suppressed = new Map();
    const failures = [];
    const hints = [];
    const covered = new Set();

    for (const entry of entries) {
        const re = new RegExp(entry.filesRegex);
        const matched = allFiles.filter((full) => re.test(toPosix(full)));
        if (matched.length === 0) {
            failures.push("抑制条目 " + entry.filesRegex + " 找不到源文件");
            continue;
        }
        for (const full of matched) {
            const relPath = toPosix(relative(root, full));
            const sourceRelative = toPosix(relative(sourceRoot, full));
            covered.add(relPath);
            suppressed.set(relPath, new Set(entry.checks));
            const entryBaseline = baseline.files?.[relPath];
            if (!entryBaseline) {
                failures.push(relPath + " 有抑制条目但无基线条目");
                continue;
            }

            const comment = entry.comments.find((item) => item.path === sourceRelative);
            if (!comment) {
                failures.push(relPath + " 缺 inline 基线注释（path=" + sourceRelative + "）");
                continue;
            }
            const drift = [];
            if (Number(comment.lines) !== entryBaseline.lines) drift.push("lines");
            if (Number(comment.maxLine) !== entryBaseline.maxLine) drift.push("maxLine");
            if (Number(comment.threshold) !== entryBaseline.threshold) drift.push("threshold");
            if (Number(comment.lineThreshold) !== entryBaseline.lineThreshold) drift.push("lineThreshold");
            if (comment.date !== entryBaseline.registered) drift.push("date");
            if (!String(entryBaseline.shrinkTo).startsWith(comment.shrinkTo)) drift.push("shrinkTo");
            if ((comment.checks ?? "").split("|").sort().join(",") !== entry.checks.join(",")) {
                drift.push("checks");
            }
            if (drift.length > 0) {
                failures.push(relPath + " inline 注释与配置漂移（" + drift.join("/") + "）");
            }

            const actual = readFileSync(full, "utf8");
            const actualLines = countLines(actual);
            const actualMaxLine = maxLineLength(actual);
            if (actualLines > entryBaseline.lines) {
                failures.push(
                    relPath + " 行数增长 " + entryBaseline.lines + " → " + actualLines,
                );
            } else if (actualLines < entryBaseline.lines) {
                hints.push(relPath + " 可收紧：基线 " + entryBaseline.lines + " → 实测 " + actualLines);
            }
            if (entry.checks.includes("LineLength") && actualMaxLine > entryBaseline.maxLine) {
                failures.push(
                    relPath + " 最长行增长 " + entryBaseline.maxLine + " → " + actualMaxLine,
                );
            } else if (entry.checks.includes("LineLength") && actualMaxLine < entryBaseline.maxLine) {
                hints.push(relPath + " 可收紧：最长行 " + entryBaseline.maxLine + " → " + actualMaxLine);
            }
        }
    }

    for (const [relPath, entryBaseline] of Object.entries(baseline.files ?? {})) {
        if (covered.has(relPath)) continue;
        const full = join(root, relPath);
        let actualLines = null;
        try {
            actualLines = countLines(readFileSync(full, "utf8"));
        } catch {
            hints.push(relPath + " 基线条目指向的文件已不存在（可删除抑制与基线）");
            continue;
        }
        if (actualLines > entryBaseline.threshold) {
            failures.push(relPath + " 基线存在但抑制缺失（" + actualLines + " 行 > " + entryBaseline.threshold + "）");
        } else {
            hints.push(relPath + " 已低于阈值（" + actualLines + " ≤ " + entryBaseline.threshold + "），可删除抑制与基线");
        }
    }

    for (const full of allFiles) {
        const relPath = toPosix(relative(root, full));
        const checks = suppressed.get(relPath) ?? new Set();
        const actual = readFileSync(full, "utf8");
        const actualLines = countLines(actual);
        if (!checks.has("FileLength") && actualLines > baseline.fileLengthMax) {
            failures.push(relPath + " 未登记超长 " + actualLines + " > " + baseline.fileLengthMax);
        }
        if (!checks.has("LineLength")) {
            const longest = maxLineLength(actual);
            if (longest > baseline.lineLengthMax) {
                failures.push(relPath + " 未登记行宽 " + longest + " > " + baseline.lineLengthMax);
            }
        }
    }

    for (const hint of hints) console.log("HINT  " + hint);
    for (const failure of failures) console.log("FAIL  " + failure);
    return result(
        module.id,
        module.displayName,
        check.baseline,
        failures.length === 0,
        failures.length === 0
            ? "OK：" + entries.length + " 条抑制 / " + covered.size + " 个文件，可收紧 " + hints.length + " 条"
            : failures.length + " 处（首条：" + failures[0] + "）",
    );
}

/**
 * 纯判定入口：返回逐项结果。CLI 与测试共用，避免「测试走另一套判据」。
 */
export async function evaluateLengthGates({ config, configPath, repoRoot }) {
    const root = repoRoot ?? resolve(dirname(configPath ?? DEFAULT_CONFIG), config.repoRoot ?? "..");
    const results = [];
    if (!Array.isArray(config?.modules) || config.modules.length === 0) {
        return { ok: false, results, fatal: "配置没有 modules（无法判定）" };
    }
    for (const module of config.modules) {
        const checks = Array.isArray(module.checks) ? module.checks : [];
        if (checks.length === 0) {
            results.push(
                result(module.id, module.displayName, "checks", false, "模块没有任何长度门"),
            );
            continue;
        }
        for (const check of checks) {
            if (check.kind === "text") {
                results.push(checkText({ module, check, root }));
            } else if (check.kind === "toml-lints-clippy") {
                results.push(checkTomlClippy({ module, check, root }));
            } else if (check.kind === "js-module") {
                results.push(await checkJsModule({ module, check, root }));
            } else if (check.kind === "package-script") {
                results.push(checkPackageScript({ module, check, root }));
            } else if (check.kind === "file-size-profile") {
                results.push(checkFileSizeProfile({ module, check, config }));
            } else if (check.kind === "checkstyle-suppression-baseline") {
                results.push(checkCheckstyleBaseline({ module, check, config, root }));
            } else {
                results.push(
                    result(module.id, module.displayName, String(check.kind), false, "未知检查类型"),
                );
            }
        }
    }
    return {
        ok: results.length > 0 && results.every((entry) => entry.ok),
        results,
        fatal: null,
    };
}

function expectedModules(config) {
    return new Set([
        "ui",
        "control-plane",
        "agent",
        "runtime",
        ...(config?.modules ?? []).map((module) => module.id),
    ]);
}

export async function runCheck({ config, configPath, repoRoot }) {
    const root = repoRoot ?? resolve(dirname(configPath ?? DEFAULT_CONFIG), config.repoRoot ?? "..");
    const evaluation = await evaluateLengthGates({ config, configPath, repoRoot });
    if (evaluation.fatal) {
        console.error("FAIL length-gates: " + evaluation.fatal);
        return 2;
    }
    for (const entry of evaluation.results) {
        console.log(
            (entry.ok ? "PASS  " : "FAIL  ") +
                entry.displayName +
                " :: " +
                entry.check +
                (entry.ok ? "" : " :: " + entry.detail),
        );
    }
    const present = new Set(evaluation.results.map((entry) => entry.moduleId));
    const missing = [...expectedModules(config)].filter((id) => !present.has(id));
    if (missing.length > 0) {
        console.error("FAIL length-gates: 缺少模块 " + missing.join(" / "));
        return 1;
    }
    // task-1254: every length-gate exemption must carry a real shrink owner. This is a
    // cross-module check (not per-module), so it sits next to the module presence sweep.
    if (config?.shrinkCarriers) {
        const shrink = evaluateShrinkCarriers({
            config,
            root,
            baselinePath: config.shrinkCarriers.baseline,
            cardsRoot: config.shrinkCarriers.cardsRoot,
            ledgers: config.shrinkCarriers.ledgers,
        });
        console.log(
            (shrink.exitCode === 0 ? "PASS  " : "FAIL  ") +
                "shrink-carriers :: 可解析 " +
                shrink.resolvable +
                " / 无载体 " +
                shrink.unowned,
        );
        for (const problem of shrink.problems) {
            console.log("FAIL  shrink-carriers :: " + problem);
        }
        if (shrink.exitCode !== 0) {
            console.error(
                "FAIL length-gates: shrinkTo 载体门（无载体 " + shrink.unowned + " 条）",
            );
            return shrink.exitCode === 2 ? 2 : 1;
        }
    }
    if (!evaluation.ok) {
        const failed = evaluation.results.filter((entry) => !entry.ok);
        console.error(
            "FAIL length-gates: " +
                failed.length +
                " 项缺失/无效（" +
                failed.map((entry) => entry.moduleId + ":" + entry.check).join(", ") +
                "）",
        );
        return 1;
    }
    console.log(
        "PASS length-gates: " +
            evaluation.results.length +
            " 项 / " +
            new Set(evaluation.results.map((entry) => entry.moduleId)).size +
            " 模块",
    );
    return 0;
}

function parseArgs(argv) {
    const out = { configPath: DEFAULT_CONFIG, repoRoot: null };
    for (let i = 0; i < argv.length; i += 1) {
        if (argv[i] === "--config" && argv[i + 1]) out.configPath = resolve(argv[++i]);
        else if (argv[i] === "--root" && argv[i + 1]) out.repoRoot = resolve(argv[++i]);
        else if (argv[i] === "--help" || argv[i] === "-h") out.help = true;
    }
    return out;
}

async function main(argv) {
    const args = parseArgs(argv);
    if (args.help) {
        console.log("用法: node packages/xhkit/src/gates/check-length-gates.mts [--config <path>] [--root <repo-root>]");
        return 0;
    }
    let config;
    try {
        config = readJson(args.configPath);
    } catch (error) {
        console.error("FAIL length-gates: 读不到配置 " + args.configPath + "（" + error.message + "）");
        return 2;
    }
    return runCheck({ config, configPath: args.configPath, repoRoot: args.repoRoot });
}

const invokedDirectly =
    process.argv[1] !== undefined &&
    import.meta.url === pathToFileURL(resolve(process.argv[1])).href;
if (invokedDirectly) process.exit(await main(process.argv.slice(2)));
