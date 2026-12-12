import test from 'node:test';
import assert from 'node:assert/strict';

import { ArgvError, parse } from '../../src/lib/kernel/argv.mts';

test('parse reads boolean and string flags', () => {
    const { values, positionals } = parse(['--json', '--root', 'src'], {
        booleans: ['json'],
        strings: ['root'],
    });
    assert.equal(values.json, true);
    assert.equal(values.root, 'src');
    assert.deepEqual(positionals, []);
});

test('parse supports --key=value form', () => {
    const { values } = parse(['--root=src/a'], { strings: ['root'] });
    assert.equal(values.root, 'src/a');
});

test('parse aggregates repeated flags into an array', () => {
    const { values } = parse(['--gate', 'a', '--gate', 'b', '--gate', 'c'], { strings: ['gate'], repeat: ['gate'] });
    assert.deepEqual(values.gate, ['a', 'b', 'c']);
});

test('parse rejects unknown flags', () => {
    assert.throws(
        () => parse(['--nope'], { booleans: ['json'] }),
        (error) => {
            assert.ok(error instanceof ArgvError);
            assert.equal(error.code, 'E_UNKNOWN_FLAG');
            assert.equal(error.flag, '--nope');
            return true;
        },
    );
});

test('parse rejects a string flag without a value', () => {
    assert.throws(
        () => parse(['--root'], { strings: ['root'] }),
        (error) => error.code === 'E_MISSING_VALUE',
    );
    assert.throws(
        () => parse(['--root', '--json'], { strings: ['root'], booleans: ['json'] }),
        (error) => error.code === 'E_MISSING_VALUE',
    );
});

test('parse supports aliases, --no-flag and the -- terminator', () => {
    const short = parse(['-j'], { booleans: ['json'], aliases: { j: 'json' } });
    assert.equal(short.values.json, true);

    const negated = parse(['--json', '--no-json'], { booleans: ['json'] });
    assert.equal(negated.values.json, false);

    const terminated = parse(['--json', '--', '--not-a-flag', 'x'], { booleans: ['json'] });
    assert.equal(terminated.values.json, true);
    assert.deepEqual(terminated.rest, ['--not-a-flag', 'x']);
});

test('parse treats a declared no-* flag literally before negation syntax', () => {
    const parsed = parse(['--no-default', '--path', 'docs'], {
        booleans: ['no-default'],
        strings: ['path'],
        repeat: ['path'],
    });
    assert.equal(parsed.values['no-default'], true);
    assert.deepEqual(parsed.values.path, ['docs']);
});

test('parse collects positionals and applies defaults', () => {
    const { values, positionals } = parse(['a', '--root', 'b', 'c'], {
        strings: ['root'],
        defaults: { mode: 'full' },
    });
    assert.equal(values.mode, 'full');
    assert.deepEqual(positionals, ['a', 'c']);
});

test('parse refuses a flag declared as both string and boolean', () => {
    assert.throws(
        () => parse([], { strings: ['x'], booleans: ['x'] }),
        (error) => error instanceof TypeError,
    );
});
