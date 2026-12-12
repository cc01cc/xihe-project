
import { spawnSync } from 'node:child_process';

export const DEFAULT_TIMEOUT_MS = 0;
export const TIMEOUT_EXIT = 124;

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
    encoding: 'utf8';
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

export function resolveSpawnOptions(options: ProcessRunOptions = {}): SpawnOptionBag {
    const { cwd, env, input, timeoutMs = DEFAULT_TIMEOUT_MS } = options;
    const resolved: SpawnOptionBag = {
        encoding: 'utf8',
        windowsHide: true,
        shell: false,
    };
    if (cwd !== undefined) resolved.cwd = cwd;
    if (env !== undefined) resolved.env = env;
    if (input !== undefined) resolved.input = input;
    if (Number.isFinite(timeoutMs) && timeoutMs > 0) resolved.timeout = timeoutMs;
    return resolved;
}

export class ProcessRunError extends Error {
    code: string;
    result: ProcessRunResult;

    constructor(message: string, result: ProcessRunResult) {
        super(message);
        this.name = 'ProcessRunError';
        this.code = 'E_PROCESS';
        this.result = result;
    }
}

export function run(command: string, args: readonly string[] = [], options: ProcessRunOptions = {}): ProcessRunResult {
    if (typeof command !== 'string' || command.length === 0) {
        throw new TypeError('run(command): command must be a non-empty string');
    }
    const allowFail = options.allowFail ?? true;
    const raw = spawnSync(command, args, { ...resolveSpawnOptions(options), windowsHide: true });
    const spawnError = raw.error as (Error & { code?: string }) | undefined;
    const timedOut = Boolean(spawnError && spawnError.code === 'ETIMEDOUT');
    const code = raw.status === null || raw.status === undefined ? (timedOut ? TIMEOUT_EXIT : null) : raw.status;
    const result: ProcessRunResult = {
        code,
        stdout: raw.stdout ?? '',
        stderr: raw.stderr ?? '',
        signal: raw.signal ?? null,
        timedOut,
        error: spawnError
            ? { code: spawnError.code ?? 'E_PROCESS', message: String(spawnError.message ?? spawnError) }
            : null,
    };
    if (!allowFail && (result.error !== null || result.code !== 0)) {
        throw new ProcessRunError(
            `run(${command}) failed: ${result.error ? result.error.message : `exit ${result.code}`}`,
            result,
        );
    }
    return result;
}
