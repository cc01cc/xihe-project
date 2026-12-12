import test from 'node:test';
import assert from 'node:assert/strict';

import {
    EXIT_CODES,
    FAIL,
    OK,
    REFUSED,
    STRUCTURAL,
    USAGE,
    describe,
} from '../../src/lib/kernel/exit-codes.mts';

test('exit code constants match the existing repo contract', () => {
    assert.equal(OK, 0);
    assert.equal(FAIL, 1);
    assert.equal(STRUCTURAL, 2);
    assert.equal(REFUSED, 3);
    assert.equal(USAGE, 4);
});

test('describe names every known code and never guesses', () => {
    assert.equal(describe(0), 'OK');
    assert.equal(describe(1), 'FAIL');
    assert.equal(describe(2), 'STRUCTURAL');
    assert.equal(describe(3), 'REFUSED');
    assert.equal(describe(4), 'USAGE');
    assert.equal(describe(99), 'UNKNOWN');
});

test('EXIT_CODES is a frozen view of the same values', () => {
    assert.deepEqual(EXIT_CODES, { OK: 0, FAIL: 1, STRUCTURAL: 2, REFUSED: 3, USAGE: 4 });
    assert.equal(Object.isFrozen(EXIT_CODES), true);
});
