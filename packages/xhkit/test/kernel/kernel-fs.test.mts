import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import {
    PathEscapeError,
    assertWithin,
    isWithin,
    readJson,
    toLf,
    toPosix,
    writeJson,
} from '../../src/lib/kernel/fs.mts';

function tempDir(t) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'devkit-core-1143-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    return dir;
}

test('toPosix normalizes separators without touching other characters', () => {
    assert.equal(toPosix('a\\b\\c'), 'a/b/c');
    assert.equal(toPosix('a/b/c'), 'a/b/c');
});

test('toLf collapses CRLF and bare CR to LF', () => {
    assert.equal(toLf('a\r\nb\rc\nd'), 'a\nb\nc\nd');
});

test('readJson strips a UTF-8 BOM', (t) => {
    const dir = tempDir(t);
    const file = path.join(dir, 'bom.json');
    fs.writeFileSync(file, '\uFEFF{"a":1}', 'utf8');
    assert.deepEqual(readJson(file), { a: 1 });
});

test('writeJson emits UTF-8 without BOM, with LF endings and one trailing newline', (t) => {
    const dir = tempDir(t);
    const file = path.join(dir, 'nested', 'out.json');
    const text = writeJson(file, { b: 2, a: 1 });
    assert.equal(text.includes('\r'), false);
    assert.equal(text.endsWith('\n'), true);
    assert.equal(text.endsWith('\n\n'), false);

    const bytes = fs.readFileSync(file);
    assert.notEqual(bytes[0], 0xef);
    assert.deepEqual(readJson(file), { a: 1, b: 2 });
});

test('assertWithin accepts the root itself and nested targets', () => {
    assert.equal(isWithin('root', 'root/a/b'), true);
    assert.equal(assertWithin('root', 'a/b'), path.resolve('root', 'a/b'));
});

test('assertWithin rejects .. escapes', () => {
    assert.equal(isWithin('root', '../outside'), false);
    assert.throws(
        () => assertWithin('root', '../outside'),
        (error) => {
            assert.ok(error instanceof PathEscapeError);
            assert.equal(error.code, 'E_PATH_ESCAPE');
            return true;
        },
    );
    assert.throws(
        () => assertWithin(path.resolve('root-1143'), path.resolve('root-1143', '..', 'outside')),
        (error) => error.code === 'E_PATH_ESCAPE',
    );
});
