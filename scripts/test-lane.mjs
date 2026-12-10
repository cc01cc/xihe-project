#!/usr/bin/env node
/**
 * task-2219: one config-driven entry for UI Vitest, CP Maven and host E2E.
 *
 * This is not a second scheduler. It only expands the checked-in
 * `config/test-lanes.json` into the commands the existing runners already
 * accept, then attaches the existing `check-test-budget.mts` gate.
 *
 * Usage:
 *   node scripts/test-lane.mjs ui-unit --profile p0
 *   node scripts/test-lane.mjs ui-unit --profile nightly --shard 2/4
 *   node scripts/test-lane.mjs cp --profile p0 --resume
 *   node scripts/test-lane.mjs host --profile p0 --shard 1/4
 *   node scripts/test-lane.mjs host --profile nightly --dry-run --json
 *
 * Exit codes: 0 pass, 1 test/budget failure, 2 usage/config error.
 */
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
export const DEFAULT_REPO_ROOT = path.resolve(HERE, "..");
const BUDGET_GATE = "packages/xhkit/src/gates/check-test-budget.mts";
const CP_TEST_RUNNER = "packages/xhkit/src/cp-test-run.mts";
const HOST_RUNNER = "packages/xhkit/src/e2e-host.mts";
const CP_TEST_ROOT = "packages/control-plane/src/test/java";
const CP_REPORTS = "packages/control-plane/target/surefire-reports";
const CP_FRESH_SUFFIX = "testlane";

export function parseShard(value) {
    if (value === undefined || value === null || value === "") return null;
    const match = /^(\d+)\/(\d+)$/.exec(String(value));
    if (!match) throw new Error(`--shard must be <index>/<count>, got ${value}`);
    const index = Number(match[1]);
    const count = Number(match[2]);
    if (!Number.isInteger(index) || !Number.isInteger(count) || index < 1 || count < 1 || index > count) {
        throw new Error(`--shard out of range: ${value}`);
    }
    return { index, count };
}

export function distribute(items, count) {
    if (!Number.isInteger(count) || count < 1) throw new Error(`invalid shard count: ${count}`);
    const shards = Array.from({ length: count }, () => []);
    [...items].sort().forEach((item, offset) => shards[offset % count].push(item));
    return shards;
}

function walkFiles(root, suffix) {
    const out = [];
    if (!fs.existsSync(root)) return out;
    for (const entry of fs.readdirSync(root, { withFileTypes: true })) {
        const full = path.join(root, entry.name);
        if (entry.isDirectory()) out.push(...walkFiles(full, suffix));
        else if (entry.isFile() && entry.name.endsWith(suffix)) out.push(full);
    }
    return out;
}

export function listCpClasses(repoRoot) {
    const root = path.join(repoRoot, CP_TEST_ROOT);
    return walkFiles(root, "Test.java")
        .map((file) => path.relative(root, file).replace(/\\/g, ".").replace(/\.java$/, ""))
        .sort();
}

export function loadConfig(repoRoot) {
    const file = path.join(repoRoot, "config", "test-lanes.json");
    const config = JSON.parse(fs.readFileSync(file, "utf8"));
    if (config.schema !== "xh-test-lanes/1") throw new Error(`unsupported config schema: ${config.schema}`);
    return config;
}

export function validateLaneConfig(repoRoot, config = loadConfig(repoRoot)) {
    const errors = [];
    const layers = config.layers ?? {};
    for (const name of ["ui-unit", "cp", "host"]) {
        const lane = layers[name];
        if (!lane) {
            errors.push(`missing layer: ${name}`);
            continue;
        }
        if (!lane.budget || !Number.isFinite(lane.budget.warnSeconds) || !Number.isFinite(lane.budget.failSeconds)) {
            errors.push(`${name}: budget.warnSeconds/failSeconds required`);
        } else if (lane.budget.warnSeconds >= lane.budget.failSeconds) {
            errors.push(`${name}: warnSeconds must be below failSeconds`);
        }
        const shards = Number(lane.nightly?.shards ?? 0);
        if (!Number.isInteger(shards) || shards < 2 || shards > 8) {
            errors.push(`${name}: nightly.shards must be 2..8`);
        }
        if (!Array.isArray(lane.p0) && !Array.isArray(lane.p0Args)) {
            errors.push(`${name}: p0 or p0Args required`);
        }
    }
    const ui = layers["ui-unit"];
    if (ui && Array.isArray(ui.p0)) {
        if (ui.p0.length < 8 || ui.p0.length > 20) errors.push("ui-unit: p0 must contain 8..20 specs");
        for (const spec of ui.p0) {
            if (!fs.existsSync(path.join(repoRoot, ui.cwd ?? ".", spec))) errors.push(`ui-unit: missing spec ${spec}`);
        }
    }
    const cp = layers.cp;
    if (cp && Array.isArray(cp.p0)) {
        if (cp.p0.length < 8 || cp.p0.length > 20) errors.push("cp: p0 must contain 8..20 classes");
        const known = new Set(listCpClasses(repoRoot).map((name) => name.split(".").at(-1)));
        for (const name of cp.p0) {
            if (!known.has(name)) errors.push(`cp: missing test class ${name}`);
        }
    }
    const host = layers.host;
    if (host && Array.isArray(host.p0Args) && !host.p0Args.some((arg) => arg.startsWith("--keypath="))) {
        errors.push("host: p0Args must include --keypath=<file>");
    }
    return errors;
}

function readJson(file) {
    return JSON.parse(fs.readFileSync(file, "utf8"));
}

export function failedUiFiles(reportFile) {
    if (!fs.existsSync(reportFile)) return [];
    const report = readJson(reportFile);
    const failed = [];
    for (const result of report.testResults ?? []) {
        const name = typeof result.name === "string" ? result.name : "";
        const assertions = Array.isArray(result.assertionResults) ? result.assertionResults : [];
        if (result.status === "failed" || assertions.some((item) => item.status === "failed")) failed.push(name);
    }
    return [...new Set(failed.filter(Boolean))];
}

export function failedCpClasses(reportsDir) {
    if (!fs.existsSync(reportsDir)) return [];
    const failed = new Set();
    for (const file of fs.readdirSync(reportsDir)) {
        if (!file.startsWith("TEST-") || !file.endsWith(".xml")) continue;
        const text = fs.readFileSync(path.join(reportsDir, file), "utf8");
        if (!/<failure\b|<error\b/.test(text)) continue;
        for (const match of text.matchAll(/<testcase\b([^>]*)>/g)) {
            const attrs = match[1] ?? "";
            const classname = /classname="([^"]+)"/.exec(attrs)?.[1];
            if (match[0].endsWith("/>")) continue;
            const end = text.indexOf("</testcase>", match.index ?? 0);
            const body = end >= 0 ? text.slice((match.index ?? 0) + match[0].length, end) : "";
            if (classname && /<failure\b|<error\b/.test(body)) failed.add(classname);
        }
    }
    return [...failed].sort();
}

function copyFreshReports(sourceDir, destinationDir, startedAt) {
    fs.rmSync(destinationDir, { recursive: true, force: true });
    fs.mkdirSync(destinationDir, { recursive: true });
    if (!fs.existsSync(sourceDir)) return 0;
    let copied = 0;
    for (const file of fs.readdirSync(sourceDir)) {
        if (!file.endsWith(".xml")) continue;
        const full = path.join(sourceDir, file);
        if (fs.statSync(full).mtimeMs < startedAt - 2_000) continue;
        fs.copyFileSync(full, path.join(destinationDir, file));
        copied += 1;
    }
    return copied;
}

function basePlan(repoRoot, config, layerName, options) {
    const layer = config.layers[layerName];
    if (!layer) throw new Error(`unknown layer: ${layerName}`);
    const artifactRoot = path.resolve(repoRoot, config.artifactRoot ?? ".local/test-lanes");
    const stamp = `${layerName}-${options.profile}${options.shard ? `-s${options.shard.index}` : ""}`;
    return {
        layer: layerName,
        profile: options.profile,
        shard: options.shard,
        cwd: path.resolve(repoRoot, layer.cwd ?? "."),
        artifactRoot,
        artifact: path.join(artifactRoot, `${stamp}.json`),
        reportDir: path.join(artifactRoot, `${stamp}-reports`),
        cpReports: path.join(repoRoot, CP_REPORTS),
        budget: layer.budget,
    };
}

export function buildPlan(repoRoot, config, layerName, options) {
    const plan = basePlan(repoRoot, config, layerName, options);
    const layer = config.layers[layerName];
    if (layerName === "ui-unit") {
        const vitest = path.join(repoRoot, "packages", "ui", "node_modules", "vitest", "vitest.mjs");
        const args = [vitest, "run"];
        if (options.profile === "p0") args.push(...layer.p0);
        else if (options.shard) args.push(`--shard=${options.shard.index}/${options.shard.count}`);
        if (options.resume) {
            const failed = failedUiFiles(plan.artifact);
            if (failed.length === 0) return { ...plan, command: null, args: [], nothingToResume: true };
            for (const file of failed) if (!args.includes(file)) args.push(file);
        }
        args.push("--reporter=json", `--outputFile=${plan.artifact}`);
        return { ...plan, command: process.execPath, args };
    }
    if (layerName === "cp") {
        let classes;
        if (options.resume) {
            classes = failedCpClasses(path.join(repoRoot, CP_REPORTS));
            if (classes.length === 0) return { ...plan, command: null, args: [], nothingToResume: true };
        } else if (options.profile === "p0") {
            classes = layer.p0;
        } else {
            if (!options.shard) throw new Error("cp nightly requires --shard <index>/<count>");
            const all = listCpClasses(repoRoot);
            const shards = distribute(all, options.shard.count);
            classes = shards[options.shard.index - 1];
        }
        const cpArgs = [path.join(repoRoot, CP_TEST_RUNNER), `-Dtest=${classes.join(",")}`];
        let includesFile = null;
        if (options.profile === "nightly" && !options.resume && options.shard) {
            includesFile = path.join(plan.artifactRoot, `${plan.layer}-nightly-s${options.shard.index}.includes`);
            fs.mkdirSync(path.dirname(includesFile), { recursive: true });
            fs.writeFileSync(includesFile, `${classes.join("\n")}\n`, "utf8");
            cpArgs.splice(1, 1, `-Dsurefire.includesFile=${includesFile}`);
        }
        if (options.freshBuild) {
            cpArgs.push(`-Dxihe.build.suffix=${CP_FRESH_SUFFIX}`);
            plan.cpReports = path.join(repoRoot, "packages", "control-plane", `target-${CP_FRESH_SUFFIX}`, "surefire-reports");
        }
        return {
            ...plan,
            command: process.execPath,
            args: cpArgs,
            classes,
            includesFile,
            expectedCpClasses: classes.length,
        };
    }
    if (layerName === "host") {
        const args = [path.join(repoRoot, HOST_RUNNER)];
        if (options.profile === "p0") args.push(...layer.p0Args);
        else args.push(...(layer.nightly.args ?? []));
        if (options.shard) args.push(`--shard=${options.shard.index}/${options.shard.count}`);
        if (options.resume) args.push("--last-failed");
        return { ...plan, command: process.execPath, args };
    }
    throw new Error(`unsupported layer: ${layerName}`);
}

function printPlan(plan, json) {
    const payload = {
        layer: plan.layer,
        profile: plan.profile,
        shard: plan.shard,
        freshBuild: (plan.args ?? []).some((arg) => arg.startsWith("-Dxihe.build.suffix=")),
        cwd: plan.cwd,
        command: plan.command,
        args: plan.args,
        artifact: plan.artifact,
        nothingToResume: plan.nothingToResume ?? false,
    };
    if (json) console.log(JSON.stringify(payload, null, 2));
    else console.log(`[test-lane] ${payload.command ?? "(nothing to resume)"} ${payload.args.join(" ")}`);
    return payload;
}

function runBudgetGate(repoRoot, layerName, artifacts, elapsedSeconds) {
    const result = spawnSync(process.execPath, [
        path.join(repoRoot, BUDGET_GATE),
        "--artifacts", artifacts,
        "--layer", layerName,
        "--stage-seconds", String(elapsedSeconds),
        "--require-artifacts",
    ], { cwd: repoRoot, stdio: "inherit" });
    return result.status ?? 2;
}

export function main(argv, repoRoot = DEFAULT_REPO_ROOT) {
    const layerName = argv[0];
    const flag = (name, fallback = "") => {
        const index = argv.indexOf(`--${name}`);
        return index >= 0 ? argv[index + 1] ?? "" : fallback;
    };
    const options = {
        profile: flag("profile", "p0"),
        shard: parseShard(flag("shard", "")),
        resume: argv.includes("--resume"),
        freshBuild: argv.includes("--fresh-build"),
        dryRun: argv.includes("--dry-run"),
        json: argv.includes("--json"),
    };
    if (!["ui-unit", "cp", "host"].includes(layerName)) {
        console.error("usage: node scripts/test-lane.mjs <ui-unit|cp|host> --profile p0|nightly [--shard i/n] [--resume] [--dry-run] [--json]");
        return 2;
    }
    if (!["p0", "nightly"].includes(options.profile)) {
        console.error(`--profile must be p0 or nightly, got ${options.profile}`);
        return 2;
    }
    let config;
    try {
        config = loadConfig(repoRoot);
        const errors = validateLaneConfig(repoRoot, config);
        if (errors.length > 0) {
            console.error(`[test-lane] config invalid:\n- ${errors.join("\n- ")}`);
            return 2;
        }
    } catch (error) {
        console.error(`[test-lane] ${error.message}`);
        return 2;
    }
    let plan;
    try {
        plan = buildPlan(repoRoot, config, layerName, options);
    } catch (error) {
        console.error(`[test-lane] ${error.message}`);
        return 2;
    }
    printPlan(plan, options.json);
    if (options.dryRun) return 0;
    if (plan.nothingToResume) {
        console.log("[test-lane] nothing to resume: no failed entries in the last report");
        return 0;
    }
    fs.mkdirSync(plan.artifactRoot, { recursive: true });
    const startedAt = Date.now();
    const result = spawnSync(plan.command, plan.args, {
        cwd: plan.cwd,
        stdio: "inherit",
        env: { ...process.env },
        timeout: (plan.budget.failSeconds + 60) * 1000,
        killSignal: "SIGTERM",
    });
    const elapsedSeconds = (Date.now() - startedAt) / 1000;
    let exit = result.status ?? (result.error ? 2 : 1);
    if (elapsedSeconds > plan.budget.warnSeconds) {
        console.log(`[test-lane] WARN ${layerName} took ${elapsedSeconds.toFixed(1)}s ` +
            `(> ${plan.budget.warnSeconds}s). Resume: node scripts/test-lane.mjs ${layerName} ` +
            `--profile ${options.profile}${options.shard ? ` --shard ${options.shard.index}/${options.shard.count}` : ""} --resume`);
    }
    if (elapsedSeconds > plan.budget.failSeconds) {
        console.error(`[test-lane] FAIL ${layerName} took ${elapsedSeconds.toFixed(1)}s ` +
            `(> ${plan.budget.failSeconds}s hard budget)`);
        exit = 1;
    }
    if (layerName === "ui-unit") {
        const gate = runBudgetGate(repoRoot, "ui-unit", plan.artifact, elapsedSeconds);
        if (gate !== 0) exit = gate;
    } else if (layerName === "cp") {
        const copied = copyFreshReports(plan.cpReports ?? path.join(repoRoot, CP_REPORTS), plan.reportDir, startedAt);
        console.log(`[test-lane] cp fresh surefire reports copied=${copied}`);
        if (plan.expectedCpClasses && copied > plan.expectedCpClasses * 1.2 + 5) {
            console.error(`[test-lane] cp shard over-run: expected ~${plan.expectedCpClasses} reports, got ${copied}; ` +
                "Surefire may have ignored surefire.includesFile");
            exit = 1;
        }
        const gate = runBudgetGate(repoRoot, "cp", plan.reportDir, elapsedSeconds);
        if (gate !== 0) exit = gate;
    }
    console.log(`[test-lane] ${layerName}/${options.profile} exit=${exit} elapsed=${elapsedSeconds.toFixed(1)}s`);
    return exit;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    process.exit(main(process.argv.slice(2)));
}
