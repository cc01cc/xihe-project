/**
 * Write policy and verdict for ratchet baselines.
 *
 * Four refusal/update rules exist across the shipped gates, and they are the
 * only ones this engine claims to cover:
 *
 *   only              update named entries, freeze everything else verbatim
 *   prune             drop entries whose object vanished from the scan
 *   scope             refuse to absorb growth outside the declared prefixes
 *   structuralFailure refuse to judge an empty or unreadable scan/baseline set
 *
 * Anything beyond these stays in the owning gate. A baseline whose unit is not a
 * counted object (an in-code frozen list, a review-by date) is a different
 * semantic, not a missing flag; forcing it here would change what the gate
 * decides, which the migration explicitly forbids.
 */

import { EXIT_CODES } from "../kernel/index.mts";

import { isPlainObject, projectEntries } from "./schema.mts";

/** `entries` as a plain key -> number map; non-count shapes come back null. */
export function asCountMap(entries: unknown): Record<string, number> | null {
    const value = projectEntries(entries);
    if (!isPlainObject(value)) return null;
    const out: Record<string, number> = {};
    for (const [key, count] of Object.entries(value)) {
        if (typeof count !== "number") return null;
        out[key] = count;
    }
    return out;
}

export interface CountDiffRow {
    key: string;
    count: number;
    baseline: number;
}

export interface CountDiff {
    added: CountDiffRow[];
    removed: CountDiffRow[];
    tightened: CountDiffRow[];
    loosened: CountDiffRow[];
    growth: CountDiffRow[];
    unchanged: number;
    baselineTotal: number;
}

export interface JudgePolicy {
    mode?: "enforce" | "reportOnly";
    failOnRemoved?: boolean;
    allStaleIsFailure?: boolean;
}

export interface JudgeResult {
    exitCode: number;
    report: {
        verdict: string;
        blocking: CountDiffRow[];
        diff: CountDiff;
    };
}

/**
 * Compare two count maps.
 *
 * `added` = present now, absent before; `loosened` = larger than before;
 * `tightened` = smaller than before but still present; `removed` = was tracked,
 * no longer found. `unchanged` counts exact matches and `baselineTotal` is how
 * many entries the baseline held, so a caller can tell "every baseline entry
 * missed" (a blind gate) apart from "the tree shrank" — the two readings that
 * task-1109 found indistinguishable.
 *
 * @returns {{added: object[], removed: object[], tightened: object[],
 *   loosened: object[], growth: object[], unchanged: number, baselineTotal: number}}
 */
export function diffCounts(before: unknown, after: unknown): CountDiff {
    const previous = asCountMap(before) ?? {};
    const current = asCountMap(after) ?? {};
    const added: CountDiffRow[] = [];
    const loosened: CountDiffRow[] = [];
    const tightened: CountDiffRow[] = [];
    const unchanged = { count: 0 };
    for (const [key, count] of Object.entries(current)) {
        if (!Object.hasOwn(previous, key)) {
            if (count > 0) added.push({ key, count, baseline: 0 });
            continue;
        }
        const allowed = previous[key];
        if (count > allowed) loosened.push({ key, count, baseline: allowed });
        else if (count < allowed) tightened.push({ key, count, baseline: allowed });
        else unchanged.count += 1;
    }
    const removed = Object.entries(previous)
        .filter(([key]) => !Object.hasOwn(current, key))
        .map(([key, count]) => ({ key, count: 0, baseline: count }));
    // `added` and `loosened` are each in scan order, but a caller that prints
    // violations needs them interleaved the way the scan produced them, so the
    // printed list stays byte-stable across an engine swap.
    const growth: CountDiffRow[] = [];
    for (const [key, count] of Object.entries(current)) {
        const allowed = Object.hasOwn(previous, key) ? previous[key] : 0;
        if (count > allowed) growth.push({ key, count, baseline: allowed });
    }
    return {
        added,
        removed,
        tightened,
        loosened,
        growth,
        unchanged: unchanged.count,
        baselineTotal: Object.keys(previous).length,
    };
}

/**
 * Turn a diff into an exit code.
 *
 * Defaults are the strictest shipped behaviour (any new or grown entry is red);
 * a gate opts down by naming the relaxation, never by leaving the field unset.
 */
export function decide(diff: CountDiff, policy: JudgePolicy = {}): JudgeResult {
    const mode = policy.mode ?? "enforce";
    if (mode === "reportOnly") {
        return {
            exitCode: EXIT_CODES.OK,
            report: { verdict: "REPORT_ONLY", blocking: [], diff },
        };
    }
    const blocking = [...diff.added, ...diff.loosened];
    const failOnRemoval = policy.failOnRemoved === true;
    const allStale =
        policy.allStaleIsFailure === true &&
        diff.baselineTotal > 0 &&
        diff.removed.length === diff.baselineTotal;
    if (blocking.length > 0) {
        return {
            exitCode: EXIT_CODES.FAIL,
            report: { verdict: "GROWTH", blocking, diff },
        };
    }
    if (allStale) {
        return {
            exitCode: EXIT_CODES.FAIL,
            report: { verdict: "ALL_STALE", blocking: diff.removed, diff },
        };
    }
    if (failOnRemoval && diff.removed.length > 0) {
        return {
            exitCode: EXIT_CODES.FAIL,
            report: { verdict: "REMOVED", blocking: diff.removed, diff },
        };
    }
    return {
        exitCode: EXIT_CODES.OK,
        report: { verdict: "WITHIN_BASELINE", blocking: [], diff },
    };
}

/** True when `path` falls under one of `prefixes` (posix, prefix-segment aware). */
export function matchesScope(target: string, prefixes: readonly string[]): boolean {
    const path = String(target).replaceAll("\\", "/");
    return prefixes.some((raw) => {
        const prefix = String(raw).replaceAll("\\", "/").replace(/\/+$/, "");
        if (prefix === "") return true;
        return path === prefix || path.startsWith(`${prefix}/`);
    });
}

export interface WritePlan {
    only?: readonly string[];
    all?: boolean;
    reason?: string;
    prune?: boolean;
    scope?: readonly string[];
    allowForeign?: boolean;
    allowNoop?: boolean;
    requireEntries?: boolean;
    rejectOver?: (key: string, count: number) => boolean;
    allowOver?: boolean;
    keyPath?: (key: string) => string;
}

export interface ChangeRow {
    key: string;
    count?: number;
    from?: number;
    to?: number;
}

export interface PlanWriteResult {
    allowed: boolean;
    exitCode: number;
    reason: string | null;
    entries: Record<string, number>;
    changed: ChangeRow[];
    unchanged: ChangeRow[];
    dropped: string[];
    refusedForeign: ChangeRow[];
    unknown?: string[];
    over?: ChangeRow[];
}

/**
 * Decide what a write would put on disk, and whether it is allowed.
 *
 * `plan.only` names the entries allowed to change; every other entry is copied
 * from the previous baseline byte-for-byte in shape (same keys, same values) so
 * an absorb never silently rewrites a neighbour. `plan.all` rewrites everything
 * but requires a reason. With neither, the write is refused — the old "absorb the
 * whole tree" default was a blindness channel.
 *
 * `plan.scope` refuses entries that grew outside the declared prefixes, and
 * `plan.prune` is the only way a vanished entry leaves the file.
 *
 * @returns {{allowed: boolean, exitCode: number, reason: string|null,
 *   entries: object, changed: object[], unchanged: object[], dropped: object[],
 *   refusedForeign: object[]}}
 */
export function planWrite(
    previous: unknown,
    current: unknown,
    plan: WritePlan = {},
): PlanWriteResult {
    const before = asCountMap(previous) ?? {};
    const after = asCountMap(current) ?? {};
    const emptyResult: PlanWriteResult = {
        allowed: false,
        exitCode: EXIT_CODES.USAGE,
        reason: "E_BASELINE_EMPTY_SCAN",
        entries: before,
        changed: [],
        unchanged: [],
        dropped: [],
        refusedForeign: [],
    };
    if (plan.requireEntries !== false && Object.keys(after).length === 0) {
        return emptyResult;
    }

    const only = plan.only ?? null;
    if (!only && !plan.all) {
        return {
            allowed: false,
            exitCode: EXIT_CODES.FAIL,
            reason: "E_ABSORB_SCOPE_MISSING",
            entries: before,
            changed: [],
            unchanged: Object.entries(before).map(([key, count]) => ({ key, count })),
            dropped: [],
            refusedForeign: [],
        };
    }
    if (plan.all && !plan.reason) {
        return {
            allowed: false,
            exitCode: EXIT_CODES.USAGE,
            reason: "E_WRITE_ALL_NEEDS_REASON",
            entries: before,
            changed: [],
            unchanged: [],
            dropped: [],
            refusedForeign: [],
        };
    }

    const unknown = only
        ? only.filter((key) => !Object.hasOwn(before, key) && !Object.hasOwn(after, key))
        : [];
    if (unknown.length > 0) {
        return {
            allowed: false,
            exitCode: EXIT_CODES.FAIL,
            reason: "E_ONLY_UNKNOWN",
            unknown,
            entries: before,
            changed: [],
            unchanged: [],
            dropped: [],
            refusedForeign: [],
        };
    }

    const wanted = only ? new Set(only) : new Set(Object.keys(after));
    const scopes = plan.scope ?? null;
    const refusedForeign: ChangeRow[] = [];
    const entries: Record<string, number> = {};
    const changed: ChangeRow[] = [];
    const unchanged: ChangeRow[] = [];
    for (const [key, count] of Object.entries(before)) {
        if (wanted.has(key) || !Object.hasOwn(after, key)) continue;
        entries[key] = count;
        unchanged.push({ key, count });
    }
    for (const key of wanted) {
        if (!Object.hasOwn(after, key)) continue;
        const count = after[key];
        const grew = Object.hasOwn(before, key) ? count > before[key] : count > 0;
        if (grew && scopes && !matchesScope(entryPath(key, plan), scopes)) {
            refusedForeign.push({ key, from: before[key] ?? 0, to: count });
            if (Object.hasOwn(before, key)) {
                entries[key] = before[key];
                unchanged.push({ key, count: before[key] });
            }
            continue;
        }
        entries[key] = count;
        // Only a different value counts as absorbed: naming an entry that already
        // sits at its baseline value must not fake a successful write, or
        // `E_ABSORB_EMPTY` ("absorbed nothing") can never fire.
        if (!Object.hasOwn(before, key) || before[key] !== count) {
            changed.push({ key, from: before[key] ?? 0, to: count });
        } else {
            unchanged.push({ key, count });
        }
    }
    // A named entry that vanished from the scan stays put unless `prune` was
    // given: naming it is not consent to delete it.
    for (const key of wanted) {
        if (Object.hasOwn(after, key) || !Object.hasOwn(before, key)) continue;
        if (!plan.prune) entries[key] = before[key];
    }
    if (refusedForeign.length > 0 && !plan.allowForeign) {
        return {
            allowed: false,
            exitCode: EXIT_CODES.REFUSED,
            reason: "E_FOREIGN_GROWTH",
            entries: before,
            changed: [],
            unchanged: [],
            dropped: [],
            refusedForeign,
        };
    }

    const vanished = Object.keys(before).filter((key) => !Object.hasOwn(after, key));
    const droppable = only ? vanished.filter((key) => wanted.has(key)) : vanished;
    const dropped = plan.prune ? droppable : [];
    for (const key of vanished) {
        if (dropped.includes(key) || Object.hasOwn(entries, key)) continue;
        entries[key] = before[key];
    }

    // A full regenerate (no `only`) is expected to be idempotent: rewriting the
    // same tree twice must be allowed to produce no diff, because gates assert
    // "byte-identical on rerun". `only` keeps the opposite rule — naming entries
    // and absorbing nothing is not a success.
    const noopAllowed = plan.allowNoop === true || (only === null && plan.all === true);
    if (changed.length === 0 && dropped.length === 0 && !noopAllowed) {
        return {
            allowed: false,
            exitCode: EXIT_CODES.FAIL,
            reason: "E_ABSORB_EMPTY",
            entries: before,
            changed: [],
            unchanged,
            dropped: [],
            refusedForeign,
        };
    }

    if (plan.rejectOver && Object.keys(after).length > 0) {
        const over = changed
            .filter((row) => (row.to ?? 0) > (row.from ?? 0))
            .filter((row) => plan.rejectOver?.(row.key, row.to ?? 0) === true);
        if (over.length > 0 && !plan.allowOver) {
            return {
                allowed: false,
                exitCode: EXIT_CODES.FAIL,
                reason: "E_ABSORB_OVER_THRESHOLD",
                over,
                entries: before,
                changed: [],
                unchanged: [],
                dropped: [],
                refusedForeign,
            };
        }
    }

    return {
        allowed: true,
        exitCode: EXIT_CODES.OK,
        reason: null,
        entries,
        changed,
        unchanged,
        dropped,
        refusedForeign,
    };
}

/** Baselines keyed by `file|…` or `file:line` scope the on the file part. */
export function entryPath(key: string, plan: WritePlan = {}): string {
    if (plan.keyPath) return plan.keyPath(key);
    const first = String(key).split(/[|]/)[0];
    return first.split(":")[0] as string;
}

/** Structural guard: an empty scan set or empty baseline is never green. */
export function structuralCheck(
    values: Record<string, unknown>,
    policy: { structuralExit?: number } = {},
): { ok: boolean; exitCode: number; failures: string[] } {
    const failures: string[] = [];
    for (const [name, value] of Object.entries(values)) {
        if (typeof value === "number" && value === 0) failures.push(name);
        if (Array.isArray(value) && value.length === 0) failures.push(name);
    }
    if (failures.length === 0) {
        return { ok: true, exitCode: EXIT_CODES.OK, failures: [] };
    }
    return {
        ok: false,
        exitCode: policy.structuralExit ?? EXIT_CODES.STRUCTURAL,
        failures,
    };
}

export { countEntries } from "./schema.mts";
