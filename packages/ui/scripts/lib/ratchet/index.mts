/**
 * Ratchet baseline engine.
 *
 * One place for the loop every length/count gate repeats: read a baseline,
 * compare it with a fresh scan, decide whether that comparison is still sound,
 * and write back only what the caller is allowed to write.
 *
 * The engine owns the envelope and the write policy. It does not own the
 * comparison of a gate whose unit is not a counted object, and it never
 * re-decides a threshold: a gate passes its own projection and its own
 * `rejectOver`, and the engine answer is `wrote` plus the exit code to return.
 *
 * Document shape shared by every migrated baseline:
 *
 *     { "schema": "xh-baseline/v1", "generatedAt": "<ISO8601>", "entries": ... }
 *
 * Gate-owned top-level fields (`$comment`, `note`, totals) survive as extras.
 */

import { EXIT_CODES } from '../kernel/index.mts';

import {
    BASELINE_SCHEMA,
    buildEnvelope,
    countEntries,
    extractExtras,
    loadEnvelope,
    projectEntries,
    writeEnvelope,
} from './schema.mts';

import {
    asCountMap,
    decide,
    diffCounts,
    entryPath,
    matchesScope,
    planWrite,
    structuralCheck,
} from './policy.mts';

import type {
    BaselineEnvelope,
    BuildEnvelopeOptions,
    LoadEnvelopeOptions,
} from './schema.mts';
import type {
    ChangeRow,
    CountDiff,
    CountDiffRow,
    JudgePolicy,
    JudgeResult,
    PlanWriteResult,
    WritePlan,
} from './policy.mts';

export type {
    BaselineEnvelope,
    BuildEnvelopeOptions,
    LoadEnvelopeOptions,
    ChangeRow,
    CountDiff,
    CountDiffRow,
    JudgePolicy,
    JudgeResult,
    PlanWriteResult,
    WritePlan,
};

export interface LoadBaselineOptions {
    file: string;
    project?: (doc: unknown) => unknown;
    allowMissing?: boolean;
    requireNonEmpty?: boolean;
    structuralExit?: number;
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
    entries: Record<string, number>;
    changed: ChangeRow[];
    unchanged: ChangeRow[];
    dropped: string[];
    refusedForeign: ChangeRow[];
    text: string | null;
}

/**
 * @param {{file: string, project?: Function, allowMissing?: boolean,
 *   requireNonEmpty?: boolean, structuralExit?: number}} options
 * @returns {{ok: boolean, error: string|null, exitCode: number, missing: boolean,
 *   legacy: boolean, schema: string|null, generatedAt: string|null,
 *   entries: unknown, doc: unknown, count: number}}
 */
export function loadBaseline(options: LoadBaselineOptions): BaselineEnvelope {
    return loadEnvelope(options);
}

/**
 * @param {unknown} baseline entries from the stored document
 * @param {unknown} actual entries from a fresh scan
 * @returns {{growth: object[], added: object[], loosened: object[],
 *   tightened: object[], removed: object[], unchanged: number, baselineTotal: number}}
 */
export function diff(baseline: unknown, actual: unknown): CountDiff {
    return diffCounts(baseline, actual);
}

/**
 * @param {ReturnType<typeof diff>} diffResult
 * @param {{mode?: 'enforce'|'reportOnly', failOnRemoved?: boolean,
 *   allStaleIsFailure?: boolean}} [policy]
 * @returns {{exitCode: number, report: object}}
 */
export function judge(diffResult: CountDiff, policy?: JudgePolicy): JudgeResult {
    return decide(diffResult, policy);
}

/**
 * Write a baseline through the shared envelope.
 *
 * Returns `wrote: false` with the refusing reason whenever the policy blocks the
 * write, and never touches the file in that case. `stamp` defaults to the current
 * time; callers that must stay byte-stable across reruns on an unchanged tree pass
 * `stamp: 'keep'` together with the previous `generatedAt`.
 *
 * @param {{file: string, entries: unknown, previous?: unknown, plan?: object,
 *   extras?: object, indent?: number, stamp?: string|(() => string),
 *   previousGeneratedAt?: string|null}} options
 * @returns {{wrote: boolean, reason: string|null, exitCode: number,
 *   entries: object, changed: object[], unchanged: object[], dropped: object[],
 *   refusedForeign: object[], text: string|null}}
 */
export function writeBaseline(options: WriteBaselineOptions): WriteBaselineResult {
    const plan = options.plan ?? {};
    const planResult = planWrite(options.previous, options.entries, plan);
    if (!planResult.allowed) {
        return {
            wrote: false,
            reason: planResult.reason,
            exitCode: planResult.exitCode,
            entries: planResult.entries,
            changed: planResult.changed,
            unchanged: planResult.unchanged,
            dropped: planResult.dropped,
            refusedForeign: planResult.refusedForeign,
            text: null,
        };
    }

    const payload = buildEnvelope(planResult.entries, {
        generatedAt: resolveStamp(options),
        extras: options.extras ?? {},
    });
    const text = writeEnvelope(options.file, payload, { indent: options.indent ?? 4 });
    return {
        wrote: true,
        reason: null,
        exitCode: EXIT_CODES.OK,
        entries: planResult.entries,
        changed: planResult.changed,
        unchanged: planResult.unchanged,
        dropped: planResult.dropped,
        refusedForeign: planResult.refusedForeign,
        text,
    };
}

/**
 * `stamp` defaults to now. A gate that must stay byte-identical when it rewrites
 * an unchanged tree passes `stamp: "keep"` with the previous timestamp, so the
 * envelope does not defeat its own idempotency assertion.
 */
function resolveStamp(options: WriteBaselineOptions): string {
    const stamp = options.stamp ?? (() => new Date().toISOString());
    if (stamp === 'keep') {
        return typeof options.previousGeneratedAt === 'string'
            ? options.previousGeneratedAt
            : new Date().toISOString();
    }
    return typeof stamp === 'function' ? stamp() : stamp;
}

export {
    BASELINE_SCHEMA,
    EXIT_CODES,
    asCountMap,
    buildEnvelope,
    countEntries,
    decide,
    entryPath,
    extractExtras,
    matchesScope,
    projectEntries,
    structuralCheck,
    writeEnvelope,
};
