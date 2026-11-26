/**
 * Hand-written declarations for the ratchet entry point.
 *
 * The implementation stays `.mjs`; this file is what a typed consumer sees.
 * TypeScript resolves an adjacent `index.d.mts` for an `index.mjs` export
 * target, so no `exports` rewrite is needed (and the boundary gate, which
 * rejects non-string export targets, stays untouched).
 *
 * `test/typed-surface.test.mjs` asserts these names match the runtime exports,
 * so a new export cannot silently miss a declaration.
 */

export declare const BASELINE_SCHEMA: "xh-baseline/v1";
export { EXIT_CODES } from "../kernel/index.mjs";
export type { ExitCodeMap } from "../kernel/index.mjs";

export interface LoadBaselineOptions {
    file: string;
    project?: (doc: unknown) => unknown;
    allowMissing?: boolean;
    requireNonEmpty?: boolean;
    structuralExit?: number;
}

export interface BaselineEnvelope {
    ok: boolean;
    error: string | null;
    exitCode: number;
    missing: boolean;
    legacy: boolean;
    schema: string | null;
    generatedAt: string | null;
    entries: unknown;
    doc: unknown;
    count: number;
    detail?: string;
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
        blocking: unknown[];
        diff: CountDiff;
    };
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
    rejectOver?: boolean;
    keyPath?: (key: string) => string;
}

export interface WriteBaselineOptions {
    file: string;
    entries: unknown;
    previous?: unknown;
    plan?: WritePlan;
    extras?: Record<string, unknown>;
    indent?: number;
    stamp?: string | (() => string);
    previousGeneratedAt?: string | null;
}

export interface WriteBaselineResult {
    wrote: boolean;
    reason: string | null;
    exitCode: number;
    entries: Record<string, unknown>;
    changed: unknown[];
    unchanged: unknown[];
    dropped: unknown[];
    refusedForeign: unknown[];
    text: string | null;
}

// `loadEnvelope` / `diffCounts` are the internal names; the entry point only
// re-exports `loadBaseline` / `diff`. Declaring the internals here would be an
// export the runtime does not have, and `test/typed-surface.test.mjs` rejects it.
export declare function loadBaseline(options: LoadBaselineOptions): BaselineEnvelope;
export declare function diff(baseline: unknown, actual: unknown): CountDiff;
export declare function judge(diffResult: CountDiff, policy?: JudgePolicy): JudgeResult;
export declare function decide(diffResult: CountDiff, policy?: JudgePolicy): JudgeResult;
export declare function writeBaseline(options: WriteBaselineOptions): WriteBaselineResult;
export declare function asCountMap(entries: unknown): Record<string, number> | null;
export declare function countEntries(entries: unknown): number;
export declare function entryPath(key: string, plan?: WritePlan): string;
export declare function extractExtras(
    doc: unknown,
    options?: { entriesKey?: string },
): Record<string, unknown>;
export declare function matchesScope(target: string, prefixes: readonly string[]): boolean;
export declare function projectEntries(doc: unknown): unknown;
export declare function buildEnvelope(
    entries: unknown,
    options?: { generatedAt?: string; extras?: Record<string, unknown>; schema?: string },
): Record<string, unknown>;
export declare function writeEnvelope(
    file: string,
    value: unknown,
    options?: { indent?: number },
): string;
export declare function structuralCheck(
    values: Record<string, unknown>,
    policy?: { structuralExit?: number },
): { ok: boolean; exitCode: number; failures: string[] };
