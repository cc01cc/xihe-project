#!/usr/bin/env node
/**
 * task-2109: test duration budget gate.
 *
 * Reads existing test result artifacts (never re-runs tests) and enforces:
 *   - single test > 30 s  -> WARN
 *   - single test > 60 s  -> FAIL unless `@slow` plus a valid registry entry
 *   - single spec > 300 s -> WARN
 *   - suite / stage > 600 s -> WARN and slow-suite registration suggestion
 *   - suite / stage > 1200 s -> FAIL
 *
 * Supported inputs:
 *   - Playwright JSON
 *   - Vitest JSON (Jest-compatible shape)
 *   - JUnit XML
 *   - pytest JSON (pytest-json-report)
 *   - Rust libtest JSON (one object per line)
 *
 * Usage:
 *   node check-test-budget.mts [--artifacts <file-or-dir>]... [--layer <name>]
 *     [--format auto|playwright|vitest|junit|pytest|rust] [--json]
 *     [--require-artifacts] [--strict] [--stage-seconds <n>]
 *     [--baseline <file>] [--slow-registry <file>] [--update-baseline]
 *
 * Exit codes: 0 pass/warn/not-evaluated, 1 budget violation, 2 usage/parse error.
 */
import fs from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";

export const WARN_TEST_MS = 30_000;
export const FAIL_TEST_MS = 60_000;
export const WARN_SPEC_MS = 300_000;
export const WARN_SUITE_MS = 600_000;
export const FAIL_SUITE_MS = 1_200_000;

const SUPPORTED_FORMATS = ["auto", "playwright", "vitest", "junit", "pytest", "rust"] as const;
type Format = (typeof SUPPORTED_FORMATS)[number];

export interface TestRecord {
    layer: string;
    suite: string;
    spec: string;
    testId: string;
    durationMs: number;
    status: "passed" | "failed" | "skipped";
    artifact: string;
}

export interface LayerSummary {
    layer: string;
    tests: number;
    passed: number;
    failed: number;
    skipped: number;
    aggregateMs: number;
    suiteMs: number;
    suiteSource: "elapsed" | "aggregate";
    specs: number;
}

export interface BudgetIssue {
    kind: "warn" | "fail";
    code: string;
    layer: string;
    target: string;
    actualMs: number;
    limitMs: number;
    detail: string;
}

export interface SlowSuiteEntry {
    layer: string;
    aggregateMs: number;
    thresholdMs: number;
    registered: boolean;
}

interface SlowRegistryEntry {
    test: string;
    owner?: string;
    reason?: string;
    expires?: string;
}

interface SlowRegistryFile {
    entries: SlowRegistryEntry[];
}

interface BaselineFile {
    schema: number;
    updatedAt?: string;
    suites: Record<string, number>;
}

interface Options {
    artifacts: string[];
    layer: string | null;
    format: Format;
    json: boolean;
    requireArtifacts: boolean;
    strict: boolean;
    stageSeconds: number | null;
    baselinePath: string;
    slowRegistryPath: string;
    updateBaseline: boolean;
}

function parseArgs(argv: string[]): Options {
    const oneRoot = findOneRoot(process.cwd());
    const governance = path.join(oneRoot, "internal", "A03-xihe", "test-governance");
    const options: Options = {
        artifacts: [],
        layer: null,
        format: "auto",
        json: false,
        requireArtifacts: false,
        strict: false,
        stageSeconds: null,
        baselinePath: path.join(governance, "test-budget-baseline.json"),
        slowRegistryPath: path.join(governance, "slow-suite.json"),
        updateBaseline: false,
    };
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (arg === "--artifacts") {
            const value = argv[++i];
            if (!value) throw new Error("--artifacts requires a file or directory");
            options.artifacts.push(path.resolve(value));
        } else if (arg === "--layer") {
            const value = argv[++i];
            if (!value) throw new Error("--layer requires a name");
            options.layer = value;
        } else if (arg === "--format") {
            const value = argv[++i] as Format | undefined;
            if (!value || !SUPPORTED_FORMATS.includes(value)) {
                throw new Error(`--format must be one of ${SUPPORTED_FORMATS.join(", ")}`);
            }
            options.format = value;
        } else if (arg === "--json") {
            options.json = true;
        } else if (arg === "--require-artifacts") {
            options.requireArtifacts = true;
        } else if (arg === "--strict") {
            options.strict = true;
        } else if (arg === "--stage-seconds") {
            const value = Number(argv[++i]);
            if (!Number.isFinite(value) || value <= 0) throw new Error("--stage-seconds requires a positive number");
            options.stageSeconds = value;
        } else if (arg === "--baseline") {
            const value = argv[++i];
            if (!value) throw new Error("--baseline requires a path");
            options.baselinePath = path.resolve(value);
        } else if (arg === "--slow-registry") {
            const value = argv[++i];
            if (!value) throw new Error("--slow-registry requires a path");
            options.slowRegistryPath = path.resolve(value);
        } else if (arg === "--update-baseline") {
            options.updateBaseline = true;
        } else {
            throw new Error(`unknown argument: ${arg}`);
        }
    }
    return options;
}

export function findOneRoot(start: string): string {
    let dir = path.resolve(start);
    for (let depth = 0; depth < 8; depth += 1) {
        if (fs.existsSync(path.join(dir, "A03-xihe", "mise.toml"))) return dir;
        if (path.basename(dir) === "A03-xihe" && fs.existsSync(path.join(dir, "mise.toml"))) {
            return path.dirname(dir);
        }
        const parent = path.dirname(dir);
        if (parent === dir) break;
        dir = parent;
    }
    return path.resolve(start);
}

export function inferLayer(filePath: string): string {
    const normalized = filePath.replace(/\\/g, "/").toLowerCase();
    if (normalized.includes("/e2e/mock/")) return "ui-mock";
    if (normalized.includes("/e2e/real/")) return "ui-real";
    if (normalized.includes("/e2e/headed/")) return "ui-real-headed";
    if (normalized.includes("/packages/ui/src/")) return "ui-unit";
    if (normalized.includes("/packages/control-plane/")) return "cp";
    if (normalized.includes("/packages/agent/")) return "agent";
    if (normalized.includes("/packages/runtime/")) return "runtime";
    if (normalized.includes("/packages/xhkit/") || normalized.includes("/packages/xihe-cli/")) return "xhkit";
    if (normalized.includes("packaged")) return "packaged";
    if (normalized.includes("integration")) return "integration";
    return "unknown";
}

function collectFiles(inputs: string[]): string[] {
    const files: string[] = [];
    for (const input of inputs) {
        if (!fs.existsSync(input)) continue;
        const stat = fs.statSync(input);
        if (stat.isFile()) {
            files.push(input);
            continue;
        }
        for (const name of fs.readdirSync(input)) {
            files.push(...collectFiles([path.join(input, name)]));
        }
    }
    return files.filter((file) => /\.(json|xml|ndjson)$/i.test(file));
}

export function detectFormat(filePath: string, text: string): Format | null {
    if (/\.xml$/i.test(filePath)) return "junit";
    if (/\.ndjson$/i.test(filePath)) return "rust";
    const trimmed = text.trim();
    if (trimmed.length === 0) return null;
    if (trimmed.startsWith("{")) {
        try {
            const parsed = JSON.parse(trimmed) as Record<string, unknown>;
            if (Array.isArray(parsed.suites)) return "playwright";
            if (Array.isArray(parsed.testResults)) return "vitest";
            if (Array.isArray(parsed.tests) && parsed.tests.some(isPytestNode)) return "pytest";
        } catch {
            return null;
        }
    }
    if (trimmed.split(/\r?\n/).some((line) => line.includes('"type":"test"') || line.includes('"type": "test"'))) {
        return "rust";
    }
    return null;
}

function isPytestNode(value: unknown): boolean {
    return Boolean(value) && typeof value === "object" && "nodeid" in (value as Record<string, unknown>);
}

function normalizeStatus(value: unknown): "passed" | "failed" | "skipped" {
    const status = String(value ?? "").toLowerCase();
    if (["passed", "ok", "expected", "success"].includes(status)) return "passed";
    if (["failed", "failure", "error", "unexpected", "timedout"].includes(status)) return "failed";
    return "skipped";
}

function parsePlaywright(text: string, artifact: string): TestRecord[] {
    const root = JSON.parse(text) as { suites?: unknown[] };
    const records: TestRecord[] = [];
    const walk = (suites: unknown[] | undefined, parents: string[], inheritedFile: string): void => {
        for (const suiteValue of suites ?? []) {
            if (!suiteValue || typeof suiteValue !== "object") continue;
            const suite = suiteValue as Record<string, unknown>;
            const title = typeof suite.title === "string" ? suite.title : "";
            const file = typeof suite.file === "string" ? suite.file : inheritedFile;
            const titles = title ? [...parents, title] : parents;
            for (const specValue of Array.isArray(suite.specs) ? suite.specs : []) {
                if (!specValue || typeof specValue !== "object") continue;
                const spec = specValue as Record<string, unknown>;
                const specTitle = typeof spec.title === "string" ? spec.title : "";
                const specFile = typeof spec.file === "string" ? spec.file : file;
                const tests = Array.isArray(spec.tests) ? spec.tests : [];
                let durationMs = 0;
                let status: "passed" | "failed" | "skipped" = "passed";
                for (const testValue of tests) {
                    if (!testValue || typeof testValue !== "object") continue;
                    const test = testValue as Record<string, unknown>;
                    const results = Array.isArray(test.results) ? test.results : [];
                    for (const resultValue of results) {
                        if (!resultValue || typeof resultValue !== "object") continue;
                        const result = resultValue as Record<string, unknown>;
                        durationMs += Number(result.duration ?? 0);
                        status = normalizeStatus(result.status ?? test.status);
                    }
                }
                records.push({
                    layer: "unknown",
                    suite: titles.join(" > ") || "root",
                    spec: specFile || titles.join(" > "),
                    testId: [...titles, specTitle].filter(Boolean).join(" > "),
                    durationMs,
                    status,
                    artifact,
                });
            }
            walk(Array.isArray(suite.suites) ? suite.suites : [], titles, file);
        }
    };
    walk(root.suites, [], "");
    return records;
}

function parseVitest(text: string, artifact: string): TestRecord[] {
    const root = JSON.parse(text) as { testResults?: unknown[] };
    const records: TestRecord[] = [];
    for (const fileValue of root.testResults ?? []) {
        if (!fileValue || typeof fileValue !== "object") continue;
        const file = fileValue as Record<string, unknown>;
        const spec = typeof file.name === "string" ? file.name : artifact;
        for (const assertionValue of Array.isArray(file.assertionResults) ? file.assertionResults : []) {
            if (!assertionValue || typeof assertionValue !== "object") continue;
            const assertion = assertionValue as Record<string, unknown>;
            const ancestors = Array.isArray(assertion.ancestorTitles) ? assertion.ancestorTitles.map(String) : [];
            const title = typeof assertion.title === "string" ? assertion.title : "";
            records.push({
                layer: "unknown",
                suite: ancestors.join(" > ") || "root",
                spec,
                testId: [...ancestors, title].filter(Boolean).join(" > ") || spec,
                durationMs: Number(assertion.duration ?? 0),
                status: normalizeStatus(assertion.status),
                artifact,
            });
        }
    }
    return records;
}

function parseAttributes(tagText: string): Record<string, string> {
    const attributes: Record<string, string> = {};
    let index = 0;
    while (index < tagText.length) {
        while (index < tagText.length && /[\s/]/.test(tagText[index])) index += 1;
        const nameStart = index;
        while (index < tagText.length && /[A-Za-z0-9_:.-]/.test(tagText[index])) index += 1;
        const name = tagText.slice(nameStart, index);
        if (!name) break;
        while (index < tagText.length && /\s/.test(tagText[index])) index += 1;
        if (tagText[index] !== "=") {
            attributes[name] = "";
            continue;
        }
        index += 1;
        while (index < tagText.length && /\s/.test(tagText[index])) index += 1;
        const quote = tagText[index];
        if (quote !== '"' && quote !== "'") {
            const valueStart = index;
            while (index < tagText.length && !/\s/.test(tagText[index])) index += 1;
            attributes[name] = tagText.slice(valueStart, index);
            continue;
        }
        index += 1;
        const valueStart = index;
        while (index < tagText.length && tagText[index] !== quote) index += 1;
        attributes[name] = decodeXml(tagText.slice(valueStart, index));
        index += 1;
    }
    return attributes;
}

function decodeXml(value: string): string {
    return value
        .replace(/&lt;/g, "<")
        .replace(/&gt;/g, ">")
        .replace(/&quot;/g, '"')
        .replace(/&apos;/g, "'")
        .replace(/&amp;/g, "&");
}

function parseJunit(text: string, artifact: string): TestRecord[] {
    const records: TestRecord[] = [];
    const pattern = /<testcase\b([^>]*?)(\/?)>/g;
    let match: RegExpExecArray | null;
    while ((match = pattern.exec(text)) !== null) {
        const attributes = parseAttributes(match[1] ?? "");
        const name = attributes.name ?? "(unnamed)";
        const classname = attributes.classname ?? path.basename(artifact);
        const timeSeconds = Number(attributes.time ?? 0);
        let status: "passed" | "failed" | "skipped" = "passed";
        if (match[2] !== "/") {
            const endIndex = text.indexOf("</testcase>", pattern.lastIndex);
            const body = endIndex >= 0 ? text.slice(pattern.lastIndex, endIndex) : "";
            if (/<failure\b|<error\b/.test(body)) status = "failed";
            else if (/<skipped\b/.test(body)) status = "skipped";
        }
        records.push({
            layer: "unknown",
            suite: classname,
            spec: classname,
            testId: `${classname} > ${name}`,
            durationMs: Math.round(timeSeconds * 1000),
            status,
            artifact,
        });
    }
    return records;
}

function parsePytest(text: string, artifact: string): TestRecord[] {
    const root = JSON.parse(text) as { tests?: unknown[] };
    const records: TestRecord[] = [];
    for (const value of root.tests ?? []) {
        if (!value || typeof value !== "object") continue;
        const test = value as Record<string, unknown>;
        const nodeid = typeof test.nodeid === "string" ? test.nodeid : "(unnamed)";
        const separator = nodeid.indexOf("::");
        records.push({
            layer: "unknown",
            suite: separator > 0 ? nodeid.slice(0, separator) : artifact,
            spec: separator > 0 ? nodeid.slice(0, separator) : artifact,
            testId: nodeid,
            durationMs: Math.round(Number(test.duration ?? 0) * 1000),
            status: normalizeStatus(test.outcome),
            artifact,
        });
    }
    return records;
}

function parseRust(text: string, artifact: string): TestRecord[] {
    const records: TestRecord[] = [];
    for (const line of text.split(/\r?\n/)) {
        const trimmed = line.trim();
        if (!trimmed.startsWith("{")) continue;
        let value: Record<string, unknown>;
        try {
            value = JSON.parse(trimmed) as Record<string, unknown>;
        } catch {
            continue;
        }
        if (value.type !== "test" || typeof value.name !== "string") continue;
        records.push({
            layer: "unknown",
            suite: "cargo test",
            spec: artifact,
            testId: value.name,
            durationMs: Math.round(Number(value.exec_time ?? 0) * 1000),
            status: normalizeStatus(value.event),
            artifact,
        });
    }
    return records;
}

function artifactElapsedMs(
    filePath: string,
    format: Format | null,
    text: string,
): number | null {
    if (format === "playwright") {
        const root = JSON.parse(text) as { stats?: { duration?: unknown } };
        const duration = Number(root.stats?.duration ?? NaN);
        return Number.isFinite(duration) && duration > 0 ? duration : null;
    }
    if (format === "vitest") {
        const root = JSON.parse(text) as {
            startTime?: unknown;
            testResults?: Array<{ endTime?: unknown }>;
        };
        const start = Number(root.startTime ?? NaN);
        const ends = (root.testResults ?? []).map((item) => Number(item.endTime ?? NaN)).filter(Number.isFinite);
        if (Number.isFinite(start) && ends.length > 0) {
            const elapsed = Math.max(...ends) - start;
            return elapsed > 0 ? elapsed : null;
        }
        return null;
    }
    if (format === "pytest") {
        const root = JSON.parse(text) as { duration?: unknown };
        const seconds = Number(root.duration ?? NaN);
        return Number.isFinite(seconds) && seconds > 0 ? seconds * 1000 : null;
    }
    if (format === "junit") {
        let total = 0;
        const intervals: Array<{ start: number; end: number }> = [];
        const pattern = /<testsuite\b([^>]*)>/g;
        let match: RegExpExecArray | null;
        while ((match = pattern.exec(text)) !== null) {
            const attributes = parseAttributes(match[1] ?? "");
            const seconds = Number(attributes.time ?? 0);
            if (Number.isFinite(seconds)) total += seconds;
            const start = Date.parse(attributes.timestamp ?? "");
            if (Number.isFinite(start) && Number.isFinite(seconds)) {
                intervals.push({ start, end: start + seconds * 1000 });
            }
        }
        if (intervals.length > 0) {
            const start = Math.min(...intervals.map((item) => item.start));
            const end = Math.max(...intervals.map((item) => item.end));
            if (end > start) return Math.round(end - start);
        }
        return total > 0 ? Math.round(total * 1000) : null;
    }
    return null;
}

export function parseArtifact(
    filePath: string,
    format: Format,
    layerOverride: string | null,
): { records: TestRecord[]; elapsedMs: number | null } {
    const text = fs.readFileSync(filePath, "utf8");
    const resolved = format === "auto" ? detectFormat(filePath, text) : format;
    if (resolved === null) return { records: [], elapsedMs: null };
    let records: TestRecord[];
    switch (resolved) {
        case "playwright":
            records = parsePlaywright(text, filePath);
            break;
        case "vitest":
            records = parseVitest(text, filePath);
            break;
        case "junit":
            records = parseJunit(text, filePath);
            break;
        case "pytest":
            records = parsePytest(text, filePath);
            break;
        case "rust":
            records = parseRust(text, filePath);
            break;
        default:
            records = [];
    }
    const derivedLayer = layerOverride ?? inferLayer(filePath);
    return {
        records: records.map((record) => ({
            ...record,
            layer: layerOverride ?? (derivedLayer === "unknown" ? "unknown" : derivedLayer),
        })),
        elapsedMs: artifactElapsedMs(filePath, resolved, text),
    };
}

export function summarize(
    records: readonly TestRecord[],
    elapsedByLayer: ReadonlyMap<string, number> = new Map(),
): LayerSummary[] {
    const byLayer = new Map<string, TestRecord[]>();
    for (const record of records) {
        const list = byLayer.get(record.layer) ?? [];
        list.push(record);
        byLayer.set(record.layer, list);
    }
    return [...byLayer.entries()]
        .map(([layer, list]) => {
            const aggregateMs = list.reduce((sum, item) => sum + item.durationMs, 0);
            const elapsed = elapsedByLayer.get(layer);
            return {
                layer,
                tests: list.length,
                passed: list.filter((item) => item.status === "passed").length,
                failed: list.filter((item) => item.status === "failed").length,
                skipped: list.filter((item) => item.status === "skipped").length,
                aggregateMs,
                suiteMs: elapsed ?? aggregateMs,
                suiteSource: elapsed === undefined ? "aggregate" as const : "elapsed" as const,
                specs: new Set(list.map((item) => item.spec)).size,
            };
        })
        .sort((a, b) => a.layer.localeCompare(b.layer));
}

function loadSlowRegistry(filePath: string): SlowRegistryFile {
    if (!fs.existsSync(filePath)) return { entries: [] };
    const parsed = JSON.parse(fs.readFileSync(filePath, "utf8")) as SlowRegistryFile;
    return { entries: Array.isArray(parsed.entries) ? parsed.entries : [] };
}

function wildcardMatch(pattern: string, value: string): boolean {
    const escaped = pattern.replace(/[.+^${}()|[\]\\]/g, "\\$&").replace(/\*/g, ".*");
    return new RegExp(`^${escaped}$`).test(value);
}

function slowEntryFor(registry: SlowRegistryFile, testId: string): SlowRegistryEntry | null {
    return registry.entries.find((entry) => wildcardMatch(entry.test, testId) || testId.includes(entry.test)) ?? null;
}

function expired(entry: SlowRegistryEntry, now: Date): boolean {
    if (!entry.expires) return false;
    const expires = new Date(`${entry.expires}T23:59:59`);
    return Number.isNaN(expires.getTime()) ? true : expires.getTime() < now.getTime();
}

function exemptionProblem(entry: SlowRegistryEntry | null, now: Date): string | null {
    if (!entry) return "missing slow registry entry";
    if (!entry.owner) return "missing owner";
    if (!entry.reason) return "missing reason";
    if (!entry.expires) return "missing expires";
    if (expired(entry, now)) return "expired";
    return null;
}

export function evaluate(
    records: readonly TestRecord[],
    summaries: readonly LayerSummary[],
    registry: SlowRegistryFile,
    options: { strict: boolean; stageSeconds: number | null; now?: Date },
): { issues: BudgetIssue[]; slowSuites: SlowSuiteEntry[] } {
    const issues: BudgetIssue[] = [];
    const now = options.now ?? new Date();
    for (const record of records) {
        if (record.durationMs > FAIL_TEST_MS) {
            const entry = record.testId.includes("@slow") ? slowEntryFor(registry, record.testId) : null;
            const missing = exemptionProblem(entry, now);
            if (missing) {
                issues.push({
                    kind: "fail",
                    code: "TEST_OVER_60S",
                    layer: record.layer,
                    target: record.testId,
                    actualMs: record.durationMs,
                    limitMs: FAIL_TEST_MS,
                    detail: missing,
                });
            }
        } else if (record.durationMs > WARN_TEST_MS) {
            issues.push({
                kind: "warn",
                code: "TEST_OVER_30S",
                layer: record.layer,
                target: record.testId,
                actualMs: record.durationMs,
                limitMs: WARN_TEST_MS,
                detail: "consider splitting or marking @slow",
            });
        }
    }
    const bySpec = new Map<string, { layer: string; durationMs: number }>();
    for (const record of records) {
        const key = `${record.layer}\u0000${record.spec}`;
        const current = bySpec.get(key) ?? { layer: record.layer, durationMs: 0 };
        current.durationMs += record.durationMs;
        bySpec.set(key, current);
    }
    for (const [key, value] of bySpec) {
        if (value.durationMs > WARN_SPEC_MS) {
            issues.push({
                kind: "warn",
                code: "SPEC_OVER_5MIN",
                layer: value.layer,
                target: key.split("\u0000")[1] ?? key,
                actualMs: value.durationMs,
                limitMs: WARN_SPEC_MS,
                detail: "split the spec or move cases down a layer",
            });
        }
    }
    const slowSuites: SlowSuiteEntry[] = [];
    const stageOnly = options.stageSeconds !== null && summaries.some((item) => item.layer === "stage");
    for (const summary of summaries) {
        if (stageOnly && summary.layer !== "stage") continue;
        const actualMs = options.stageSeconds !== null && summary.layer === "stage"
            ? options.stageSeconds * 1000
            : summary.suiteMs;
        if (actualMs > FAIL_SUITE_MS) {
            issues.push({
                kind: "fail",
                code: "SUITE_OVER_20MIN",
                layer: summary.layer,
                target: summary.layer,
                actualMs,
                limitMs: FAIL_SUITE_MS,
                detail: "suite exceeds the 20 minute hard budget",
            });
        } else if (actualMs > WARN_SUITE_MS) {
            const registered = exemptionProblem(slowEntryFor(registry, summary.layer), now) === null;
            slowSuites.push({ layer: summary.layer, aggregateMs: actualMs, thresholdMs: WARN_SUITE_MS, registered });
            issues.push({
                kind: options.strict && !registered ? "fail" : "warn",
                code: options.strict && !registered ? "SLOW_SUITE_UNREGISTERED" : "SUITE_OVER_10MIN",
                layer: summary.layer,
                target: summary.layer,
                actualMs,
                limitMs: WARN_SUITE_MS,
                detail: registered ? "registered slow suite" : "register in slow-suite.json with owner and expiry",
            });
        }
    }
    return { issues, slowSuites };
}

function loadBaseline(filePath: string): BaselineFile {
    if (!fs.existsSync(filePath)) return { schema: 1, suites: {} };
    const parsed = JSON.parse(fs.readFileSync(filePath, "utf8")) as BaselineFile;
    return { schema: 1, updatedAt: parsed.updatedAt, suites: parsed.suites ?? {} };
}

function checkBaseline(summaries: readonly LayerSummary[], baseline: BaselineFile): BudgetIssue[] {
    const issues: BudgetIssue[] = [];
    const stageOnly = summaries.some((item) => item.layer === "stage");
    for (const summary of summaries) {
        if (stageOnly && summary.layer !== "stage") continue;
        const limit = baseline.suites[summary.layer];
        if (limit === undefined) continue;
        if (summary.suiteMs > limit * 1000) {
            issues.push({
                kind: "fail",
                code: "BASELINE_REGRESSION",
                layer: summary.layer,
                target: summary.layer,
                actualMs: summary.suiteMs,
                limitMs: limit * 1000,
                detail: "aggregate duration exceeds the recorded baseline",
            });
        }
    }
    return issues;
}

function updateBaseline(
    filePath: string,
    summaries: readonly LayerSummary[],
    baseline: BaselineFile,
): { ok: boolean; message: string } {
    const next: BaselineFile = { schema: 1, updatedAt: new Date().toISOString(), suites: { ...baseline.suites } };
    const stageOnly = summaries.some((item) => item.layer === "stage");
    for (const summary of summaries) {
        if (stageOnly && summary.layer !== "stage") continue;
        const seconds = Math.ceil(summary.suiteMs / 1000);
        const existing = baseline.suites[summary.layer];
        if (existing !== undefined && seconds > existing) {
            return {
                ok: false,
                message: `baseline can only go down: ${summary.layer} ${existing}s -> ${seconds}s`,
            };
        }
        next.suites[summary.layer] = seconds;
    }
    fs.mkdirSync(path.dirname(filePath), { recursive: true });
    fs.writeFileSync(filePath, `${JSON.stringify(next, null, 2)}\n`, "utf8");
    return { ok: true, message: `baseline updated: ${filePath}` };
}

function formatMs(value: number): string {
    return `${(value / 1000).toFixed(1)}s`;
}

export function run(options: Options): number {
    const files = collectFiles(options.artifacts.length > 0 ? options.artifacts : [path.resolve(".test-results")]);
    if (files.length === 0) {
        const payload = {
            status: options.requireArtifacts ? "fail" : "not-evaluated",
            artifacts: [],
            records: 0,
            layers: [],
            issues: [],
            slowSuites: [],
        };
        if (options.json) console.log(JSON.stringify(payload));
        if (options.requireArtifacts) {
            console.error("[check-test-budget] no test artifacts found; --require-artifacts refuses to report green");
            return 1;
        }
        console.log("[check-test-budget] NOT_EVALUATED: no test artifacts found (this is not a pass)");
        return 0;
    }
    const records: TestRecord[] = [];
    const elapsedByLayer = new Map<string, number>();
    for (const file of files) {
        const parsed = parseArtifact(file, options.format, options.layer);
        records.push(...parsed.records);
        if (parsed.elapsedMs !== null && parsed.records.length > 0) {
            const layers = new Set(parsed.records.map((record) => record.layer));
            if (layers.size === 1) {
                const layer = [...layers][0];
                elapsedByLayer.set(layer, (elapsedByLayer.get(layer) ?? 0) + parsed.elapsedMs);
            }
        }
    }
    if (records.length === 0) {
        if (options.requireArtifacts) {
            console.error("[check-test-budget] artifacts contained zero test records; refusing to report green");
            return 1;
        }
        console.log("[check-test-budget] NOT_EVALUATED: artifacts contained zero test records (this is not a pass)");
        return 0;
    }
    const summaries = summarize(records, elapsedByLayer);
    if (options.stageSeconds !== null && summaries.length === 1) {
        summaries[0].suiteMs = Math.round(options.stageSeconds * 1000);
        summaries[0].suiteSource = "elapsed";
    } else if (options.stageSeconds !== null) {
        summaries.push({
            layer: "stage",
            tests: records.length,
            passed: records.filter((item) => item.status === "passed").length,
            failed: records.filter((item) => item.status === "failed").length,
            skipped: records.filter((item) => item.status === "skipped").length,
            aggregateMs: Math.round(options.stageSeconds * 1000),
            suiteMs: Math.round(options.stageSeconds * 1000),
            suiteSource: "elapsed",
            specs: new Set(records.map((item) => item.spec)).size,
        });
    }
    const registry = loadSlowRegistry(options.slowRegistryPath);
    const evaluated = evaluate(records, summaries, registry, {
        strict: options.strict,
        stageSeconds: options.stageSeconds,
    });
    const baseline = loadBaseline(options.baselinePath);
    const baselineIssues = checkBaseline(summaries, baseline);
    const issues = [...evaluated.issues, ...baselineIssues];
    if (options.updateBaseline) {
        const updated = updateBaseline(options.baselinePath, summaries, baseline);
        if (!updated.ok) {
            console.error(`[check-test-budget] ${updated.message}`);
            return 1;
        }
        console.log(`[check-test-budget] ${updated.message}`);
    }
    const failures = issues.filter((issue) => issue.kind === "fail");
    const warnings = issues.filter((issue) => issue.kind === "warn");
    const payload = {
        status: failures.length > 0 ? "fail" : warnings.length > 0 ? "warn" : "pass",
        artifacts: files,
        records: records.length,
        layers: summaries,
        issues,
        slowSuites: evaluated.slowSuites,
        baseline: options.baselinePath,
    };
    if (options.json) console.log(JSON.stringify(payload));
    for (const issue of issues) {
        const line = `[check-test-budget] ${issue.kind.toUpperCase()} ${issue.code} ` +
            `layer=${issue.layer} target=${issue.target} actual=${formatMs(issue.actualMs)} ` +
            `limit=${formatMs(issue.limitMs)} ${issue.detail}`;
        if (issue.kind === "fail") console.error(line);
        else console.log(line);
    }
    const summaryLine = summaries
        .map((item) => `${item.layer}:${item.tests}/${formatMs(item.suiteMs)}(${item.suiteSource})`)
        .join(" ");
    console.log(`[check-test-budget] records=${records.length} ${summaryLine} ` +
        `warnings=${warnings.length} failures=${failures.length}`);
    return failures.length > 0 ? 1 : 0;
}

function main(): number {
    let options: Options;
    try {
        options = parseArgs(process.argv.slice(2));
    } catch (error) {
        console.error(`[check-test-budget] ${(error as Error).message}`);
        return 2;
    }
    try {
        return run(options);
    } catch (error) {
        console.error(`[check-test-budget] parse failure: ${(error as Error).message}`);
        return 2;
    }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
    process.exit(main());
}

