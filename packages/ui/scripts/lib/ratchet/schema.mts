/**
 * Baseline envelope: the part every ratchet gate repeats.

 * A baseline document is `{ schema, generatedAt, entries }` plus whatever the
 * owning gate needs to keep its judgement intact. The engine owns the envelope,
 * the read, the write and the "may I write this?" decision; it deliberately does
 * not own the comparison, because three of the shipped gates compare on shapes
 * that a single count map cannot express without changing their verdicts.
 *
 * Exit codes come from the kernel so no gate re-decides what 2 and 3 mean.
 */

import { EXIT_CODES, readJson, writeJson } from "../kernel/index.mts";

export const BASELINE_SCHEMA = "xh-baseline/v1";

export function isPlainObject(value: unknown): value is Record<string, unknown> {
    return value !== null && typeof value === "object" && !Array.isArray(value);
}

/** Default projection: `entries` when present, otherwise the whole document. */
export function projectEntries(doc: unknown): unknown {
    if (isPlainObject(doc) && doc.entries !== undefined) return doc.entries;
    return doc;
}

/** Number of tracked objects in an entry map, entry list or nested map. */
export function countEntries(entries: unknown): number {
    if (Array.isArray(entries)) return entries.length;
    if (isPlainObject(entries)) return Object.keys(entries).length;
    return 0;
}

export interface LoadEnvelopeOptions {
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

/**
 * Read a baseline file into an envelope.
 *
 * `allowMissing` keeps a first run usable (an absent file is an empty baseline,
 * never a silent pass); `requireNonEmpty` is what turns "the file exists but is
 * blank" into a structural failure instead of a green run.
 *
 * @param {{file: string, project?: (doc: unknown) => unknown, allowMissing?: boolean,
 *   requireNonEmpty?: boolean, structuralExit?: number}} options
 * @returns {{ok: boolean, error: string|null, exitCode: number, missing: boolean,
 *   legacy: boolean, schema: string|null, generatedAt: string|null,
 *   entries: unknown, doc: unknown, count: number}}
 */
export function loadEnvelope(options: LoadEnvelopeOptions): BaselineEnvelope {
    const project = options.project ?? projectEntries;
    const structuralExit = options.structuralExit ?? EXIT_CODES.STRUCTURAL;
    const base: BaselineEnvelope = {
        ok: false,
        error: null,
        exitCode: structuralExit,
        missing: false,
        legacy: false,
        schema: null,
        generatedAt: null,
        entries: project({}),
        doc: null,
        count: 0,
    };

    let doc: unknown;
    try {
        doc = readJson(options.file);
    } catch (cause) {
        if (isPlainObject(cause) && cause.code === "ENOENT") {
            if (!options.allowMissing) {
                return { ...base, error: "E_BASELINE_MISSING", entries: project({}) };
            }
            return { ...base, ok: true, missing: true, error: null, exitCode: EXIT_CODES.OK };
        }
        return {
            ...base,
            error: "E_BASELINE_PARSE",
            detail: String(isPlainObject(cause) && cause.message ? cause.message : cause),
        };
    }

    if (!isPlainObject(doc)) {
        return { ...base, error: "E_BASELINE_SHAPE", detail: "top level is not a JSON object" };
    }

    const entries = project(doc);
    const count = countEntries(entries);
    if (options.requireNonEmpty && count === 0) {
        return { ...base, error: "E_BASELINE_EMPTY", entries, count: 0, doc };
    }

    return {
        ok: true,
        error: null,
        exitCode: EXIT_CODES.OK,
        missing: false,
        legacy: doc.schema !== BASELINE_SCHEMA,
        schema: typeof doc.schema === "string" ? doc.schema : null,
        generatedAt: typeof doc.generatedAt === "string" ? doc.generatedAt : null,
        entries,
        doc,
        count,
    };
}

/**
 * Wrap a payload in the shared envelope without touching the payload itself.
 * `extras` keeps gate-owned top-level fields ($comment, note, totals) so a
 * migration adds fields instead of rewriting judgement data.
 */
export interface BuildEnvelopeOptions {
    generatedAt?: string;
    extras?: Record<string, unknown>;
    schema?: string;
}

export function buildEnvelope(
    entries: unknown,
    options: BuildEnvelopeOptions = {},
): Record<string, unknown> {
    const { generatedAt, extras = {}, schema = BASELINE_SCHEMA } = options;
    return { ...extras, schema, generatedAt, entries };
}

/**
 * Top-level fields a gate owns, with the envelope and entry payload removed.
 * A rewrite that must not lose curated prose (a `note` with the reason an entry
 * was narrowed) passes this through instead of re-typing the text, so drift in
 * that prose cannot happen silently.
 */
export function extractExtras(
    doc: unknown,
    options: { entriesKey?: string } = {},
): Record<string, unknown> {
    const { entriesKey = "entries" } = options;
    if (!isPlainObject(doc)) return {};
    const extras: Record<string, unknown> = {};
    for (const [key, value] of Object.entries(doc)) {
        if (key === "schema" || key === "generatedAt" || key === entriesKey) continue;
        extras[key] = value;
    }
    return extras;
}

/**
 * Write an envelope deterministically: UTF-8 without BOM, LF, one trailing
 * newline, caller-chosen indent (existing gates differ between 2 and 4).
 */
export function writeEnvelope(
    file: string,
    value: unknown,
    options: { indent?: number } = {},
): string {
    const { indent = 4 } = options;
    return writeJson(file, value, { indent });
}

export { EXIT_CODES } from "../kernel/index.mts";
