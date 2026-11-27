export { DEFAULT_TIMEOUT_MS, TIMEOUT_EXIT, ProcessRunError, resolveSpawnOptions, run } from './proc.mts';
export { ArgvError, parse } from './argv.mts';
export { EXIT_CODES, OK, FAIL, STRUCTURAL, REFUSED, USAGE, describe } from './exit-codes.mts';
export { PathEscapeError, toPosix, toLf, readJson, writeJson, isWithin, assertWithin } from './fs.mts';

/**
 * Types reachable from the package entry.
 *
 * A `export { … } from` line forwards **values** only; without these the typed
 * surface would silently shrink relative to the previous hand-written
 * declarations (a consumer could no longer name `ProcessRunResult`), even though
 * the runtime exports are unchanged. Kept explicit so the shrink cannot happen
 * unnoticed.
 */
export type {
    ProcessEnvMap,
    ProcessRunOptions,
    SpawnOptionBag,
    ProcessRunErrorInfo,
    ProcessRunResult,
} from './proc.mts';
export type { ArgvErrorDetails, ArgvSpec, ArgvResult } from './argv.mts';
export type { ExitCodeMap } from './exit-codes.mts';
export type { PathEscapeDetails, WriteJsonOptions } from './fs.mts';
