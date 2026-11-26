/**
 * Child-process primitive.
 *
 * Every call suppresses a new console window on Windows and decodes output as
 * UTF-8. Exit codes are never masked: callers always receive the real code.
 */

import { spawnSync } from 'node:child_process';

export const DEFAULT_TIMEOUT_MS = 0;
export const TIMEOUT_EXIT = 124;

/**
 * Build the option bag handed to spawnSync. Exported so tests can assert the
 * console-suppression default without launching a child process.
 *
 * @param {object} [options]
 * @returns {object}
 */
export function resolveSpawnOptions(options = {}) {
    const { cwd, env, input, timeoutMs = DEFAULT_TIMEOUT_MS } = options;
    const resolved = {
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
    constructor(message, result) {
        super(message);
        this.name = 'ProcessRunError';
        this.code = 'E_PROCESS';
        this.result = result;
    }
}

/**
 * Run a child process synchronously.
 *
 * @param {string} command
 * @param {string[]} [args]
 * @param {{cwd?: string, env?: object, input?: string, timeoutMs?: number, allowFail?: boolean}} [options]
 * @returns {{code: number|null, stdout: string, stderr: string, signal: string|null, timedOut: boolean, error: {code: string, message: string}|null}}
 */
export function run(command, args = [], options = {}) {
    if (typeof command !== 'string' || command.length === 0) {
        throw new TypeError('run(command): command must be a non-empty string');
    }
    const allowFail = options.allowFail ?? true;
    // windowsHide is restated at the call site so the static spawn-hide gate can
    // see the suppression without following into resolveSpawnOptions().
    const raw = spawnSync(command, args, { ...resolveSpawnOptions(options), windowsHide: true });
    const timedOut = Boolean(raw.error && raw.error.code === 'ETIMEDOUT');
    const code = raw.status === null || raw.status === undefined ? (timedOut ? TIMEOUT_EXIT : null) : raw.status;
    const result = {
        code,
        stdout: raw.stdout ?? '',
        stderr: raw.stderr ?? '',
        signal: raw.signal ?? null,
        timedOut,
        error: raw.error
            ? { code: raw.error.code ?? 'E_PROCESS', message: String(raw.error.message ?? raw.error) }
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
