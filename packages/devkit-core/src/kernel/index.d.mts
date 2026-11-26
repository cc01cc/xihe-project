/**
 * Hand-written declarations for the kernel entry point.
 *
 * The implementation stays `.mjs`; this file is what a typed consumer sees.
 * `test/typed-surface.test.mjs` asserts these names match the runtime exports,
 * so a new export cannot silently miss a declaration.
 */

export declare const DEFAULT_TIMEOUT_MS: number;
export declare const TIMEOUT_EXIT: number;

/**
 * Env map without pulling `@types/node` into the public surface: the package
 * declares no dependencies, so a `NodeJS.*` reference here would make the
 * declarations unresolvable for a consumer without @types/node installed.
 */
export interface ProcessEnvMap {
    [key: string]: string | undefined;
}

export interface ProcessRunOptions {
    cwd?: string;
    env?: ProcessEnvMap;
    input?: string;
    timeoutMs?: number;
    allowFail?: boolean;
}

export interface SpawnOptionBag {
    encoding: "utf8";
    windowsHide: boolean;
    shell: boolean;
    cwd?: string;
    env?: ProcessEnvMap;
    input?: string;
    timeout?: number;
}

export interface ProcessRunErrorInfo {
    code: string;
    message: string;
}

export interface ProcessRunResult {
    code: number | null;
    stdout: string;
    stderr: string;
    signal: string | null;
    timedOut: boolean;
    error: ProcessRunErrorInfo | null;
}

export declare class ProcessRunError extends Error {
    name: string;
    code: string;
    result: ProcessRunResult;
    constructor(message: string, result: ProcessRunResult);
}

export declare function resolveSpawnOptions(options?: ProcessRunOptions): SpawnOptionBag;
export declare function run(
    command: string,
    args?: readonly string[],
    options?: ProcessRunOptions,
): ProcessRunResult;

export declare class ArgvError extends Error {
    name: string;
    code: string;
    flag?: string;
    constructor(message: string, details?: { code?: string; flag?: string });
}

export interface ArgvSpec {
    strings?: readonly string[];
    booleans?: readonly string[];
    repeat?: readonly string[];
    aliases?: Readonly<Record<string, string>>;
    defaults?: Record<string, unknown>;
}

export interface ArgvResult {
    values: Record<string, unknown>;
    positionals: string[];
    rest: string[];
}

export declare function parse(argv: readonly string[], spec?: ArgvSpec): ArgvResult;

export declare const OK: 0;
export declare const FAIL: 1;
export declare const STRUCTURAL: 2;
export declare const REFUSED: 3;
export declare const USAGE: 4;

export declare function describe(code: number): string;

export interface ExitCodeMap {
    readonly OK: 0;
    readonly FAIL: 1;
    readonly STRUCTURAL: 2;
    readonly REFUSED: 3;
    readonly USAGE: 4;
}

export declare const EXIT_CODES: ExitCodeMap;

export declare class PathEscapeError extends Error {
    name: string;
    code: "E_PATH_ESCAPE";
    root?: string;
    target?: string;
    constructor(message: string, details?: { root?: string; target?: string });
}

export declare function toPosix(value: string): string;
export declare function toLf(value: string): string;
export declare function readJson(file: string): unknown;
export declare function writeJson(
    file: string,
    value: unknown,
    options?: { indent?: number; trailingNewline?: boolean },
): string;
export declare function isWithin(root: string, target: string): boolean;
export declare function assertWithin(root: string, target: string): string;
