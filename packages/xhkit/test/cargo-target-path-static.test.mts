import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const A03_ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '../../..');
const WORKSPACE_ROOT = resolve(A03_ROOT, '..');
const CARGO_RUN = resolve(A03_ROOT, 'packages/xhkit/src/gates/cargo-run.mts');
const WORKTREE_ENV = resolve(WORKSPACE_ROOT, 'scripts/worktree-env.ps1');
const SCAN_ROOTS = [
  resolve(WORKSPACE_ROOT, 'scripts'),
  resolve(A03_ROOT, 'scripts'),
  resolve(A03_ROOT, 'packages/xhkit/src'),
];
const SKIP_DIRS = new Set(['.git', 'dist', 'fixtures', 'node_modules', 'target']);
const SOURCE_EXTS = new Set(['.mjs', '.mts', '.ps1']);

function sourceFiles(dir: string): string[] {
  const files: string[] = [];
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    if (entry.isDirectory()) {
      if (!SKIP_DIRS.has(entry.name)) files.push(...sourceFiles(resolve(dir, entry.name)));
      continue;
    }
    if (!entry.isFile()) continue;
    const file = resolve(dir, entry.name);
    if (!SOURCE_EXTS.has(file.slice(file.lastIndexOf('.')))) continue;
    if (file.endsWith('.test.mts')) continue;
    files.push(file);
  }
  return files;
}

function codeLines(file: string): string[] {
  return readFileSync(file, 'utf8')
    .split(/\r?\n/)
    .filter((line) => {
      const trimmed = line.trim();
      return !trimmed.startsWith('#') && !trimmed.startsWith('//') && !trimmed.startsWith('*');
    });
}

test('Cargo target injection points do not hard-code a Windows drive path', () => {
  const literalInjection = /\b(?:CARGO_TARGET_DIR|target-dir)\b\s*(?:=|:)\s*["']?[A-Za-z]:[\\/]/;
  const files = SCAN_ROOTS.flatMap(sourceFiles);
  assert.ok(files.includes(WORKTREE_ENV));
  assert.ok(files.includes(CARGO_RUN));
  for (const file of files) {
    for (const [index, line] of codeLines(file).entries()) {
      assert.doesNotMatch(
        line,
        literalInjection,
        `${file}:${index + 1} hard-codes a Windows Cargo target path; convert it at the runtime boundary`,
      );
    }
  }
});

test('worktree-env routes Windows Cargo roots through WSL path translation', () => {
  const text = readFileSync(WORKTREE_ENV, 'utf8');
  assert.match(text, /function Add-WslPathTranslation/);
  assert.match(text, /Add-WslPathTranslation 'CARGO_TARGET_DIR'/);
  assert.match(text, /Add-WslPathTranslation 'XH_CARGO_TARGET_ROOT'/);
  assert.match(text, /function ConvertTo-WslCargoPath/);
});

test('cargo-run normalizes the Cargo env before deriving/injecting the target', () => {
  const text = readFileSync(CARGO_RUN, 'utf8');
  assert.match(text, /normalizeCargoTargetEnv/);
  assert.match(text, /env = normalizeCargoTargetEnv/);
});
