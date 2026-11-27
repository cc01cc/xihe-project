import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const srcRoot = path.resolve(here, '..', 'src');

const FORBIDDEN = [
    { name: 'internal ticket noun', pattern: /cards/i },
    { name: 'delivery artifact noun', pattern: /receipt/i },
    { name: 'archival noun', pattern: /evidence/i },
    { name: 'decision-store abbreviation', pattern: /\bdsd\b/i },
    { name: 'session-transfer noun', pattern: /handoff/i },
    { name: 'absolute drive path', pattern: /[A-Za-z]:[\\/]/ },
];

export function scanSurface(text) {
    const findings = [];
    for (const rule of FORBIDDEN) {
        if (rule.pattern.test(text)) findings.push(rule.name);
    }
    return findings;
}

/**
 * Sources are `.mts` since task-1280 (implementation carries its own types).
 * Both extensions stay in the scan set so a partial rename can never shrink it
 * to zero and report "no findings".
 */
const SOURCE_EXTENSIONS = ['.mts', '.mjs'];

function walk(dir) {
    const out = [];
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
        const full = path.join(dir, entry.name);
        if (entry.isDirectory()) out.push(...walk(full));
        else if (entry.isFile() && !entry.name.endsWith('.d.mts')
            && SOURCE_EXTENSIONS.some((ext) => entry.name.endsWith(ext))) out.push(full);
    }
    return out;
}

test('the public-surface scanner is not a no-op', () => {
    assert.deepEqual(scanSurface('plain kernel text'), []);
    assert.ok(scanSurface('see receipts/cards here').length >= 1);
    assert.ok(scanSurface('per DSD rules').length >= 1);
    assert.ok(scanSurface('path H:/work/x').length >= 1);
});

test('src/**/*.{mts,mjs} contains no host path or internal workflow noun', () => {
    const files = walk(srcRoot);
    assert.ok(files.length >= 5, `expected kernel sources to be scanned, got ${files.length}`);
    const violations = [];
    for (const file of files) {
        const findings = scanSurface(fs.readFileSync(file, 'utf8'));
        for (const finding of findings) violations.push(`${path.relative(srcRoot, file)}: ${finding}`);
    }
    assert.deepEqual(violations, []);
});

test('the package exports map points at real files', () => {
    const pkg = JSON.parse(fs.readFileSync(path.resolve(here, '..', 'package.json'), 'utf8'));
    assert.equal(pkg.private, true);
    assert.equal(pkg.type, 'module');
    for (const target of Object.values(pkg.exports)) {
        // task-1280: an entry may be `{ types, default }`; the runtime target is
        // what must resolve — a declared `types` path is build output, not source.
        const runtime = typeof target === 'string' ? target : target?.default;
        assert.equal(typeof runtime, 'string', `export entry has no runtime target: ${JSON.stringify(target)}`);
        assert.equal(fs.existsSync(path.resolve(here, '..', runtime)), true, `missing export target ${runtime}`);
        // ...and the `types` target must be generated build output under dist/,
        // not a second hand-written copy sitting next to the implementation.
        if (typeof target === 'object' && target?.types) {
            assert.match(target.types, /^\.\/dist\//, `types target must be generated (dist/): ${target.types}`);
        }
    }
});
