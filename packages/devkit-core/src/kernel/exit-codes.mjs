/**
 * Named exit codes shared by tooling scripts.
 *
 * These are names for values that already exist in the scripts; this module
 * does not change any script's real exit codes.
 */

export const OK = 0;
export const FAIL = 1;
export const STRUCTURAL = 2;
export const REFUSED = 3;
export const USAGE = 4;

const NAMES = new Map([
    [OK, 'OK'],
    [FAIL, 'FAIL'],
    [STRUCTURAL, 'STRUCTURAL'],
    [REFUSED, 'REFUSED'],
    [USAGE, 'USAGE'],
]);

/**
 * Human-readable name for an exit code. Unknown codes are reported as
 * `UNKNOWN` instead of being guessed.
 *
 * @param {number} code
 * @returns {string}
 */
export function describe(code) {
    return NAMES.get(code) ?? 'UNKNOWN';
}

export const EXIT_CODES = Object.freeze({ OK, FAIL, STRUCTURAL, REFUSED, USAGE });
