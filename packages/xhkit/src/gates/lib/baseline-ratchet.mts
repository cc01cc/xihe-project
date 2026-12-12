/**
 * Shrink-only ratchet summaries shared by provenance and comment gates.
 *
 * A baseline stores per-rule totals plus a digest of the full (rule, path,
 * count) table. Totals make growth cheap to review and keep the public tree
 * free of a large offender list; the digest makes any redistribution visible
 * and forces an explicit `--write-baseline` when the table changes.
 *
 * Writing rules:
 *   - a new rule or a growing total is rejected unless the caller passes
 *     `--allow-new` / `--allow-grow` with a reason;
 *   - shrink-only rewrites are allowed and update the digest;
 *   - once every total reaches zero the baseline file is deleted.
 */
import { createHash } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname } from "node:path";

export interface RatchetEntry {
    rule: string;
    path: string;
    count: number;
}

export interface RatchetBaseline {
    schema: string;
    generatedAt: string;
    totals: Record<string, number>;
    digest: string;
}

export interface RatchetRuleChange {
    rule: string;
    current: number;
    baseline: number;
}

export interface RatchetComparison {
    addedRules: string[];
    grown: RatchetRuleChange[];
    shrunk: RatchetRuleChange[];
    droppedRules: string[];
    digestChanged: boolean;
}

export function sortEntries(entries: RatchetEntry[]): RatchetEntry[] {
    return [...entries].sort((left, right) => {
        if (left.path !== right.path) return left.path < right.path ? -1 : 1;
        if (left.rule !== right.rule) return left.rule < right.rule ? -1 : 1;
        return 0;
    });
}

export function normalizeEntries(entries: RatchetEntry[]): RatchetEntry[] {
    const merged = new Map<string, RatchetEntry>();
    for (const entry of entries) {
        if (!entry.rule || !entry.path || !Number.isInteger(entry.count) || entry.count <= 0) {
            throw new Error(`E_BASELINE_ENTRY_INVALID ${JSON.stringify(entry)}`);
        }
        const key = `${entry.rule}\u0000${entry.path}`;
        const previous = merged.get(key);
        if (previous === undefined) merged.set(key, { ...entry });
        else previous.count += entry.count;
    }
    return sortEntries([...merged.values()]);
}

export function summarize(entries: RatchetEntry[]): Record<string, number> {
    const totals: Record<string, number> = {};
    for (const entry of normalizeEntries(entries)) {
        totals[entry.rule] = (totals[entry.rule] ?? 0) + entry.count;
    }
    return totals;
}

export function digestEntries(entries: RatchetEntry[]): string {
    const lines = normalizeEntries(entries).map((entry) => `${entry.rule}\t${entry.path}\t${entry.count}`);
    return `sha256:${createHash("sha256").update(lines.join("\n")).digest("hex")}`;
}

export function compareEntries(entries: RatchetEntry[], baseline: RatchetBaseline): RatchetComparison {
    const totals = summarize(entries);
    const addedRules: string[] = [];
    const grown: RatchetRuleChange[] = [];
    const shrunk: RatchetRuleChange[] = [];
    for (const [rule, current] of Object.entries(totals)) {
        const previous = baseline.totals[rule];
        if (previous === undefined) addedRules.push(rule);
        else if (current > previous) grown.push({ rule, current, baseline: previous });
        else if (current < previous) shrunk.push({ rule, current, baseline: previous });
    }
    const droppedRules = Object.keys(baseline.totals).filter((rule) => !(rule in totals));
    return {
        addedRules: addedRules.sort(),
        grown: grown.sort((left, right) => left.rule.localeCompare(right.rule)),
        shrunk: shrunk.sort((left, right) => left.rule.localeCompare(right.rule)),
        droppedRules: droppedRules.sort(),
        digestChanged: digestEntries(entries) !== baseline.digest,
    };
}

function isCountMap(value: unknown): value is Record<string, number> {
    if (value === null || typeof value !== "object" || Array.isArray(value)) return false;
    return Object.values(value as Record<string, unknown>).every(
        (count) => Number.isInteger(count) && (count as number) >= 0,
    );
}

export function loadBaseline(file: string, schema: string): RatchetBaseline | null {
    if (!existsSync(file)) return null;
    let parsed: unknown;
    try {
        parsed = JSON.parse(readFileSync(file, "utf8"));
    } catch (error) {
        throw new Error(`E_BASELINE_INVALID ${file}: ${error instanceof Error ? error.message : String(error)}`);
    }
    if (parsed === null || typeof parsed !== "object") throw new Error(`E_BASELINE_INVALID ${file}: not an object`);
    const record = parsed as Record<string, unknown>;
    if (record.schema !== schema) {
        throw new Error(`E_BASELINE_SCHEMA ${file}: expected ${schema}, got ${String(record.schema)}`);
    }
    if (!isCountMap(record.totals)) throw new Error(`E_BASELINE_INVALID ${file}: totals is not a count map`);
    if (typeof record.digest !== "string" || !record.digest.startsWith("sha256:")) {
        throw new Error(`E_BASELINE_INVALID ${file}: digest missing`);
    }
    return {
        schema,
        generatedAt: typeof record.generatedAt === "string" ? record.generatedAt : "",
        totals: record.totals,
        digest: record.digest,
    };
}

export function saveBaseline(file: string, schema: string, entries: RatchetEntry[]): void {
    mkdirSync(dirname(file), { recursive: true });
    const baseline: RatchetBaseline = {
        schema,
        generatedAt: new Date().toISOString().slice(0, 10),
        totals: summarize(entries),
        digest: digestEntries(entries),
    };
    writeFileSync(file, `${JSON.stringify(baseline, null, 2)}\n`, "utf8");
}

export function growthBlocked(comparison: RatchetComparison): boolean {
    return comparison.addedRules.length > 0 || comparison.grown.length > 0;
}

export function describeRuleChange(change: RatchetRuleChange): string {
    return `${change.rule} ${change.baseline} -> ${change.current}`;
}
