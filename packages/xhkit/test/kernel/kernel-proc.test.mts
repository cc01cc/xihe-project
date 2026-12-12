import test from 'node:test';
import assert from 'node:assert/strict';

import {
    DEFAULT_TIMEOUT_MS,
    TIMEOUT_EXIT,
    ProcessRunError,
    resolveSpawnOptions,
    run,
} from '../../src/lib/kernel/proc.mts';

test('resolveSpawnOptions suppresses a new console window by default', () => {
    const options = resolveSpawnOptions();
    assert.equal(options.windowsHide, true);
    assert.equal(options.encoding, 'utf8');
    assert.equal(options.shell, false);
    assert.equal(options.timeout, undefined);
    assert.equal(DEFAULT_TIMEOUT_MS, 0);
});

test('resolveSpawnOptions forwards cwd, env and a positive timeout only', () => {
    const options = resolveSpawnOptions({ cwd: 'relative-dir', env: { A: '1' }, timeoutMs: 1500 });
    assert.equal(options.cwd, 'relative-dir');
    assert.deepEqual(options.env, { A: '1' });
    assert.equal(options.timeout, 1500);
    assert.equal(resolveSpawnOptions({ timeoutMs: 0 }).timeout, undefined);
});

test('run passes a non-zero exit code through instead of masking it', () => {
    const result = run(process.execPath, ['-e', 'process.exit(3)']);
    assert.equal(result.code, 3);
    assert.equal(result.error, null);
    assert.equal(result.timedOut, false);
});

test('run returns the cmd.exe exit code on Windows', { skip: process.platform !== 'win32' }, () => {
    const result = run('cmd', ['/c', 'exit 3']);
    assert.equal(result.code, 3);
});

test('run captures stdout and stderr separately', () => {
    const result = run(process.execPath, [
        '-e',
        'process.stdout.write("out"); process.stderr.write("err");',
    ]);
    assert.equal(result.code, 0);
    assert.equal(result.stdout, 'out');
    assert.equal(result.stderr, 'err');
});

test('run reports a missing executable without inventing exit code 0', () => {
    const result = run('definitely-not-a-real-binary-1143', []);
    assert.equal(result.code, null);
    assert.equal(result.error?.code, 'ENOENT');
});

test('run throws when allowFail is false and the child exits non-zero', () => {
    assert.throws(
        () => run(process.execPath, ['-e', 'process.exit(7)'], { allowFail: false }),
        (error) => {
            assert.ok(error instanceof ProcessRunError);
            assert.equal(error.result.code, 7);
            return true;
        },
    );
});

test('run maps a timeout to the structural TIMEOUT_EXIT code', () => {
    const result = run(process.execPath, ['-e', 'setTimeout(() => {}, 5000)'], { timeoutMs: 250 });
    assert.equal(result.timedOut, true);
    assert.equal(result.code, TIMEOUT_EXIT);
    assert.equal(TIMEOUT_EXIT, 124);
});
