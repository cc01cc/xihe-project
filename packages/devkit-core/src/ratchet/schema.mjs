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

import { EXIT_CODES, readJson, writeJson } from '../kernel/index.mjs';

export const BASELINE_SCHEMA = 'xh-baseline/v1';

export function isPlainObject(value) {
    return value !== null && typeof value === 'object' && !Array.isArray(value);
}

/** Default projection: `entries` when present, otherwise the whole document. */
export function projectEntries(doc) {
    if (isPlainObject(doc) && doc.entries !== undefined) return doc.entries;
    return doc;
}

/** Number of tracked objects in an entry map, entry list or nested map. */
export function countEntries(entries) {
    if (Array.isArray(entries)) return entries.length;
    if (isPlainObject(entries)) return Object.keys(entries).length;
    return 0;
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
export function loadEnvelope(options) {
    const project = options.project ?? projectEntries;
    const structuralExit = options.structuralExit ?? EXIT_CODES.STRUCTURAL;
    const base = {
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

    let doc;
    try {
        doc = readJson(options.file);
    } catch (cause) {
        if (cause && cause.code === 'ENOENT') {
            if (!options.allowMissing) {
                return { ...base, error: 'E_BASELINE_MISSING', entries: project({}) };
            }
            return { ...base, ok: true, missing: true, error: null, exitCode: EXIT_CODES.OK };
        }
        return { ...base, error: 'E_BASELINE_PARSE', detail: String(cause && cause.message ? cause.message : cause) };
    }

    if (!isPlainObject(doc)) {
        return { ...base, error: 'E_BASELINE_SHAPE', detail: 'top level is not a JSON object' };
    }

    const entries = project(doc);
    const count = countEntries(entries);
    if (options.requireNonEmpty && count === 0) {
        return { ...base, error: 'E_BASELINE_EMPTY', entries, count: 0, doc };
    }

    return {
        ok: true,
        error: null,
        exitCode: EXIT_CODES.OK,
        missing: false,
        legacy: doc.schema !== BASELINE_SCHEMA,
        schema: typeof doc.schema === 'string' ? doc.schema : null,
        generatedAt: typeof doc.generatedAt === 'string' ? doc.generatedAt : null,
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
export function buildEnvelope(entries, { generatedAt, extras = {}, schema = BASELINE_SCHEMA } = {}) {
    return { ...extras, schema, generatedAt, entries };
}

/**
 * Top-level fields a gate owns, with the envelope and entry payload removed.
 * A rewrite that must not lose curated prose (a `note` with the reason an entry
 * was narrowed) passes this through instead of re-typing the text, so drift in
 * that prose cannot happen silently.
 */
export function extractExtras(doc, { entriesKey = 'entries' } = {}) {
    if (!isPlainObject(doc)) return {};
    const extras = {};
    for (const [key, value] of Object.entries(doc)) {
        if (key === 'schema' || key === 'generatedAt' || key === entriesKey) continue;
        extras[key] = value;
    }
    return extras;
}

/**
 * Write an envelope deterministically: UTF-8 without BOM, LF, one trailing
 * newline, caller-chosen indent (existing gates differ between 2 and 4).
 */
export function writeEnvelope(file, value, { indent = 4 } = {}) {
    return writeJson(file, value, { indent });
}

export { EXIT_CODES };
