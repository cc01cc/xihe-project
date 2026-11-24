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
 *   node scripts/check-length-gates.mjs
 *   node scripts/check-length-gates.mjs --config <path> --root <repo-root>
 *   node scripts/check-length-gates.mjs --selftest
 *
 * 反证（验收时执行，不在本脚本内改真实文件）：
 *   在临时 fixture 里删掉任一模块的门配置 ⇒ 本门必须 exit 1 并点名。
 */
import { readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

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
        console.log("用法: node scripts/check-length-gates.mjs [--config <path>] [--root <repo-root>]");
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
