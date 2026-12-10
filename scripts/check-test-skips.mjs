#!/usr/bin/env node
/**
 * task-2219: count skip/fixme/only/todo markers per test layer.
 *
 * The baseline is a ratchet, not an allowance: a new skip or fixme fails
 * until the owner either removes it or explicitly widens the baseline with a
 * reason. `only` is always a hard failure because it silently narrows a suite
 * while CI still reports green.
 *
 * Usage:
 *   node scripts/check-test-skips.mjs [--json]
 *   node scripts/check-test-skips.mjs --update-baseline [--allow-widen <reason>]
 *   node scripts/check-test-skips.mjs --repo-root <dir> [--baseline <file>]
 *
 * Exit 0 = no growth, 1 = growth or only, 2 = usage/scan error.
 */
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
export const DEFAULT_REPO_ROOT = path.resolve(HERE, "..");

export const LAYERS = Object.freeze({
    "ui-unit": { roots: ["packages/ui/src"], extensions: [".ts", ".mts", ".js", ".mjs"], style: "js" },
    "ui-e2e": { roots: ["packages/ui/e2e"], extensions: [".ts", ".mts"], style: "js" },
    cp: { roots: ["packages/control-plane/src/test/java"], extensions: [".java"], style: "java" },
    agent: { roots: ["packages/agent/tests"], extensions: [".py"], style: "python" },
    runtime: { roots: ["packages/runtime"], extensions: [".rs"], style: "rust" },
    xhkit: { roots: ["packages/xhkit/src", "packages/xhkit/test"], extensions: [".mts", ".mjs"], style: "js" },
});

const PATTERNS = Object.freeze({
    js: {
        skip: ["test.skip(", "it.skip(", "describe.skip("],
        fixme: ["test.fixme(", "it.fixme("],
        only: ["test.only(", "it.only(", "describe.only("],
        todo: ["test.todo(", "it.todo("],
    },
    python: {
        skip: ["pytest.mark.skip", "pytest.skip(", "pytest.mark.skipif"],
        fixme: [],
        only: [],
        todo: ["pytest.mark.xfail"],
    },
    java: {
        skip: ["@Disabled", "assumeTrue(", "Assumptions."],
        fixme: [],
        only: [],
        todo: [],
    },
    rust: {
        skip: ["#[ignore]"],
        fixme: [],
        only: [],
        todo: ["todo!("],
    },
});

function walk(dir, extensions, out = []) {
    if (!fs.existsSync(dir)) return out;
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
        const full = path.join(dir, entry.name);
        if (entry.isDirectory()) {
            if (["node_modules", "target", "dist", "build", ".git"].includes(entry.name)) continue;
            walk(full, extensions, out);
        } else if (entry.isFile() && extensions.some((ext) => entry.name.endsWith(ext))) {
            out.push(full);
        }
    }
    return out;
}

function isCommentLine(line) {
    const trimmed = line.trim();
    return trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")
        || trimmed.startsWith("#") || trimmed.startsWith("--");
}

export function countText(text, style) {
    const patterns = PATTERNS[style];
    const counts = { skip: 0, fixme: 0, only: 0, todo: 0 };
    for (const line of String(text).split(/\r?\n/)) {
        if (isCommentLine(line)) continue;
        for (const kind of ["skip", "fixme", "only", "todo"]) {
            for (const pattern of patterns[kind]) {
                let offset = 0;
                while ((offset = line.indexOf(pattern, offset)) >= 0) {
                    counts[kind] += 1;
                    offset += pattern.length;
                }
            }
        }
    }
    return counts;
}

export function scan(repoRoot) {
    const result = {};
    const files = {};
    for (const [layer, spec] of Object.entries(LAYERS)) {
        const totals = { skip: 0, fixme: 0, only: 0, todo: 0 };
        const matched = [];
        for (const root of spec.roots) {
            for (const file of walk(path.join(repoRoot, root), spec.extensions)) {
                const counts = countText(fs.readFileSync(file, "utf8"), spec.style);
                if (counts.skip + counts.fixme + counts.only + counts.todo === 0) continue;
                totals.skip += counts.skip;
                totals.fixme += counts.fixme;
                totals.only += counts.only;
                totals.todo += counts.todo;
                matched.push({ file: path.relative(repoRoot, file).replace(/\\/g, "/"), ...counts });
            }
        }
        result[layer] = totals;
        files[layer] = matched;
    }
    return { counts: result, files };
}

export function compare(current, baseline) {
    const violations = [];
    for (const [layer, counts] of Object.entries(current)) {
        const limit = baseline.layers?.[layer] ?? { skip: 0, fixme: 0, only: 0, todo: 0 };
        for (const kind of ["skip", "fixme", "only", "todo"]) {
            const actual = counts[kind] ?? 0;
            const allowed = limit[kind] ?? 0;
            if (kind === "only" && actual > 0) {
                violations.push({ layer, kind, actual, allowed, hard: "only" });
            } else if (actual > allowed) {
                violations.push({ layer, kind, actual, allowed });
            }
        }
    }
    return violations;
}

function loadBaseline(file) {
    if (!fs.existsSync(file)) return { schema: "xh-test-skip-baseline/1", layers: {} };
    const parsed = JSON.parse(fs.readFileSync(file, "utf8"));
    if (parsed.schema !== "xh-test-skip-baseline/1") throw new Error(`unsupported baseline schema: ${parsed.schema}`);
    return parsed;
}

function writeBaseline(file, current, previous, widenReason) {
    const layers = {};
    for (const [layer, counts] of Object.entries(current)) {
        const old = previous.layers?.[layer];
        if (old && ["skip", "fixme", "only", "todo"].some((kind) => counts[kind] > (old[kind] ?? 0))) {
            if (!widenReason) throw new Error(`${layer} grows; --allow-widen <reason> is required`);
        }
        layers[layer] = counts;
    }
    const payload = {
        schema: "xh-test-skip-baseline/1",
        generatedAt: new Date().toISOString(),
        note: "Ratchet for skip/fixme/only/todo markers. only must be zero; widening needs a reviewed reason.",
        ...(widenReason ? { widenReason, widenAt: new Date().toISOString() } : {}),
        layers,
    };
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, `${JSON.stringify(payload, null, 2)}\n`, "utf8");
}

export function main(argv, repoRoot = DEFAULT_REPO_ROOT) {
    const flag = (name, fallback = "") => {
        const index = argv.indexOf(`--${name}`);
        return index >= 0 ? argv[index + 1] ?? fallback : fallback;
    };
    const rootFlag = flag("repo-root", "");
    if (rootFlag) repoRoot = path.resolve(rootFlag);
    const baselineFile = path.resolve(flag("baseline", path.join(repoRoot, "config", "test-skip-baseline.json")));
    const widenReason = flag("allow-widen", "");
    const update = argv.includes("--update-baseline");
    const json = argv.includes("--json");
    let baseline;
    try {
        baseline = loadBaseline(baselineFile);
    } catch (error) {
        console.error(`[test-skips] ${error.message}`);
        return 2;
    }
    const scanned = scan(repoRoot);
    if (update) {
        try {
            writeBaseline(baselineFile, scanned.counts, baseline, widenReason);
        } catch (error) {
            console.error(`[test-skips] ${error.message}`);
            return 1;
        }
        console.log(`[test-skips] baseline written: ${baselineFile}`);
    }
    const effective = update ? loadBaseline(baselineFile) : baseline;
    const violations = compare(scanned.counts, effective);
    const payload = { counts: scanned.counts, violations, baseline: baselineFile };
    if (json) console.log(JSON.stringify(payload, null, 2));
    for (const [layer, counts] of Object.entries(scanned.counts)) {
        console.log(`[test-skips] ${layer} skip=${counts.skip} fixme=${counts.fixme} ` +
            `only=${counts.only} todo=${counts.todo}`);
    }
    for (const violation of violations) {
        const label = violation.hard === "only" ? "ONLY" : "GROWTH";
        console.error(`[test-skips] ${label} ${violation.layer}.${violation.kind} ` +
            `actual=${violation.actual} baseline=${violation.allowed}`);
    }
    for (const [layer, counts] of Object.entries(scanned.counts)) {
        const limit = effective.layers?.[layer] ?? {};
        for (const kind of ["skip", "fixme", "only", "todo"]) {
            if ((counts[kind] ?? 0) < (limit[kind] ?? 0)) {
                console.log(`[test-skips] SHRINK ${layer}.${kind} actual=${counts[kind]} baseline=${limit[kind]}`);
            }
        }
    }
    return violations.length > 0 ? 1 : 0;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    process.exit(main(process.argv.slice(2)));
}
