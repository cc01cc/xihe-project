import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath, pathToFileURL } from 'node:url';
import {
    classifySpecifier,
    extractSpecifiers,
    hashSurface,
    scanOwnKernel,
    scanPrivateSemantics,
    surfaceEntries,
} from '../scripts/check-devkit-boundary.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const gate = path.resolve(here, '..', 'scripts', 'check-devkit-boundary.mjs');
const KERNEL_ENTRY = "import path from 'node:path';\nexport const alpha = 1;\nexport { path };\n";

function runGate(root, args = []) {
    const result = spawnSync(process.execPath, [gate, '--root', root, ...args], {
        encoding: 'utf8',
        windowsHide: true,
    });
    return { code: result.status, stdout: result.stdout ?? '', stderr: result.stderr ?? '' };
}

function write(file, text) {
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, text, 'utf8');
}

function buildTree() {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'devkit-boundary-'));
    const pkg = path.join(root, 'A03-xihe', 'packages', 'devkit-core');
    write(path.join(pkg, 'package.json'), JSON.stringify({
        name: '@xihe/devkit-core',
        private: true,
        type: 'module',
        exports: { './kernel': './src/kernel/index.mjs' },
    }, null, 2) + '\n');
    write(path.join(pkg, 'src', 'kernel', 'index.mjs'), KERNEL_ENTRY);
    write(path.join(root, 'internal', 'A03-xihe', 'devkit', 'src', 'index.mjs'),
        "export * from '@xihe/devkit-core/kernel';\n");
    return { root, pkg };
}

test('scanPrivateSemantics flags nouns and drive paths with line numbers', () => {
    assert.deepEqual(scanPrivateSemantics('const a = 1;\n'), []);
    const hits = scanPrivateSemantics('// receipt lives here\nconst p = "H:/x";\n');
    assert.deepEqual(hits, [
        { line: 1, rule: 'delivery-artifact-noun' },
        { line: 2, rule: 'absolute-drive-path' },
    ]);
});

test('extractSpecifiers sees static, side-effect, dynamic and require forms', () => {
    const text = [
        "import { run } from './proc.mjs';",
        "export * from './argv.mjs';",
        "import './side.mjs';",
        "const x = await import('./dyn.mjs');",
        "const y = require('./cjs.cjs');",
    ].join('\n');
    assert.deepEqual(extractSpecifiers(text), [
        './argv.mjs',
        './cjs.cjs',
        './dyn.mjs',
        './proc.mjs',
        './side.mjs',
    ]);
});

test('classifySpecifier rejects private-tree and escaping specifiers', () => {
    const pkg = path.resolve('/repo/A03-xihe/packages/devkit-core');
    const dir = path.join(pkg, 'src', 'kernel');
    assert.equal(classifySpecifier('./proc.mjs', dir, pkg), null);
    assert.equal(classifySpecifier('node:fs', dir, pkg), null);
    assert.equal(classifySpecifier('one/internal/x.mjs', dir, pkg), 'crosses-into-private-tree');
    assert.equal(classifySpecifier('internal/A03-xihe/x.mjs', dir, pkg), 'crosses-into-private-tree');
    assert.equal(classifySpecifier('../../../../internal/x.mjs', dir, pkg), 'escapes-package-root');
    assert.equal(classifySpecifier('C:/x/y.mjs', dir, pkg), 'absolute-drive-path');
});

test('scanOwnKernel flags argv slicing and sync process wrappers', () => {
    assert.deepEqual(scanOwnKernel('export const a = 1;\n'), []);
    assert.deepEqual(scanOwnKernel('const a = process.argv.slice(2);\n'), [
        { line: 1, rule: 'argv-parsing' },
    ]);
    assert.deepEqual(scanOwnKernel("spawnSync('node', ['-v']);\n"), [
        { line: 1, rule: 'spawn-wrapper' },
    ]);
    assert.deepEqual(scanOwnKernel("execSync('dir');\n"), [{ line: 1, rule: 'exec-wrapper' }]);
});

test('surface entries and hash are stable and order-independent', () => {
    const a = surfaceEntries('./kernel', { b: 1, a: 2 });
    assert.deepEqual(a, ['./kernel:a', './kernel:b']);
    assert.equal(hashSurface(a), hashSurface(['./kernel:a', './kernel:b']));
    assert.notEqual(hashSurface(a), hashSurface(['./kernel:a']));
});

test('gate: clean tree passes all four checks with non-empty scan sets', () => {
    const { root } = buildTree();
    try {
        const updated = runGate(root, ['--update-surface']);
        assert.equal(updated.code, 0, updated.stdout + updated.stderr);
        const clean = runGate(root);
        assert.equal(clean.code, 0, clean.stdout + clean.stderr);
        assert.match(clean.stdout, /no-private-semantics=ok/);
        assert.match(clean.stdout, /no-reverse-dep=ok/);
        assert.match(clean.stdout, /no-own-kernel=ok/);
        assert.match(clean.stdout, /export-surface-frozen=ok/);
    } finally {
        fs.rmSync(root, { recursive: true, force: true });
    }
});

test('gate: each violation turns its own check red and names the file', () => {
    const { root, pkg } = buildTree();
    try {
        assert.equal(runGate(root, ['--update-surface']).code, 0);
        const privateProbe = path.join(pkg, 'src', '__probe__.mjs');
        write(privateProbe, '// receipt\n');
        let result = runGate(root, ['--check=no-private-semantics']);
        assert.equal(result.code, 1);
        assert.match(result.stdout, /src\/__probe__\.mjs:1 delivery-artifact-noun/);
        fs.rmSync(privateProbe);
        assert.equal(runGate(root, ['--check=no-private-semantics']).code, 0);

        const reverseProbe = path.join(pkg, 'src', '__reverse__.mjs');
        write(reverseProbe, "import '../../../internal/A03-xihe/x.mjs';\n");
        result = runGate(root, ['--check=no-reverse-dep']);
        assert.equal(result.code, 1);
        assert.match(result.stdout, /escapes-package-root|crosses-into-private-tree/);
        fs.rmSync(reverseProbe);
        assert.equal(runGate(root, ['--check=no-reverse-dep']).code, 0);

        const kernelProbe = path.join(root, 'internal', 'A03-xihe', 'devkit', 'src', '__probe__.mjs');
        write(kernelProbe, "spawnSync('node', ['-v']);\n");
        result = runGate(root, ['--check=no-own-kernel']);
        assert.equal(result.code, 1);
        assert.match(result.stdout, /src\/__probe__\.mjs:1 spawn-wrapper/);
        fs.rmSync(kernelProbe);
        assert.equal(runGate(root, ['--check=no-own-kernel']).code, 0);

        const entry = path.join(pkg, 'src', 'kernel', 'index.mjs');
        write(entry, KERNEL_ENTRY + 'export const beta = 2;\n');
        result = runGate(root, ['--check=export-surface-frozen']);
        assert.equal(result.code, 1);
        assert.match(result.stdout, /\+ \.\/kernel:beta/);
        write(entry, KERNEL_ENTRY);
        assert.equal(runGate(root, ['--check=export-surface-frozen']).code, 0);
    } finally {
        fs.rmSync(root, { recursive: true, force: true });
    }
});

test('gate: missing private layer is structural exit 2, not green', () => {
    const { root } = buildTree();
    try {
        fs.rmSync(path.join(root, 'internal', 'A03-xihe', 'devkit'), { recursive: true, force: true });
        const result = runGate(root, ['--check=no-own-kernel']);
        assert.equal(result.code, 2, result.stdout + result.stderr);
        assert.match(result.stdout, /E_PRIVATE_LAYER_MISSING/);
    } finally {
        fs.rmSync(root, { recursive: true, force: true });
    }
});

test('gate: empty scan set is structural, not a silent pass', () => {
    const { root, pkg } = buildTree();
    try {
        fs.rmSync(path.join(pkg, 'src'), { recursive: true, force: true });
        fs.mkdirSync(path.join(pkg, 'src'));
        const result = runGate(root, ['--check=no-private-semantics']);
        assert.equal(result.code, 2, result.stdout + result.stderr);
        assert.match(result.stdout, /E_EMPTY_SCAN/);
    } finally {
        fs.rmSync(root, { recursive: true, force: true });
    }
});

test('private layer forwards the public kernel through the declared file: dependency', async () => {
    const oneRoot = path.resolve(here, '..', '..', '..', '..');
    const privateDir = path.join(oneRoot, 'internal', 'A03-xihe', 'devkit');
    const privatePkgPath = path.join(privateDir, 'package.json');
    assert.equal(fs.existsSync(privatePkgPath), true, `missing ${privatePkgPath}`);

    const privatePkg = JSON.parse(fs.readFileSync(privatePkgPath, 'utf8'));
    const declared = privatePkg.dependencies?.['@xihe/devkit-core'];
    assert.equal(typeof declared, 'string');
    assert.match(declared, /^file:/);

    const coreDir = path.resolve(privateDir, declared.slice('file:'.length));
    const corePkgPath = path.join(coreDir, 'package.json');
    assert.equal(fs.existsSync(corePkgPath), true, `file: dependency does not resolve: ${coreDir}`);
    const corePkg = JSON.parse(fs.readFileSync(corePkgPath, 'utf8'));
    assert.equal(corePkg.name, '@xihe/devkit-core');

    const indexText = fs.readFileSync(path.join(privateDir, 'src', 'index.mjs'), 'utf8').trim();
    assert.equal(indexText, "export * from '@xihe/devkit-core/kernel';");

    // task-1280: entries are `{ types, default }`; resolve the runtime target.
    const entry = corePkg.exports['./kernel'];
    const kernelTarget = typeof entry === 'string' ? entry : entry?.default;
    assert.equal(typeof kernelTarget, 'string');
    const kernelFile = path.resolve(coreDir, kernelTarget);
    assert.equal(fs.existsSync(kernelFile), true);
    const kernel = await import(pathToFileURL(kernelFile).href);
    assert.equal(Object.keys(kernel).length, 21);
});
