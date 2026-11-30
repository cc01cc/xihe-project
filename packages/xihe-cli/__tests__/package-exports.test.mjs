// task-1396 counter-proof: the package boundary is real, not decorative.
//
// `exports` in scripts/xihe-cli/package.json exposes `.` and `./commands/*` only. A bare
// specifier can only be probed from outside the package, so this test builds a throwaway
// package root with a junction to the CLI package and asserts:
//   * `@xihe/cli` and `@xihe/cli/commands/<cmd>` load;
//   * internal modules (`token-store`, `provider`, `src/internal`) fail with
//     ERR_PACKAGE_PATH_NOT_EXPORTED — i.e. they are unreachable by name, not merely unused.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { pathToFileURL } from 'node:url';

const CLI_PACKAGE = path.resolve(import.meta.dirname ?? '.', '..');

test('only `.` and `./commands/*` resolve through the package name', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'xihe-cli-exports-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));

  const link = path.join(root, 'node_modules', '@xihe', 'cli');
  fs.mkdirSync(path.dirname(link), { recursive: true });
  fs.symlinkSync(CLI_PACKAGE, link, 'junction');

  // Bare specifiers resolve from the importing module's URL, so the probe itself has to live
  // inside the throwaway root; a cwd change would not affect ESM resolution.
  const probeFile = path.join(root, 'probe.mjs');
  fs.writeFileSync(probeFile, [
    'export async function probe(specifier) {',
    '  try { return { ok: true, module: await import(specifier) }; }',
    '  catch (error) { return { ok: false, code: error?.code }; }',
    '}',
    '',
  ].join('\n'), 'utf8');
  const { probe } = await import(pathToFileURL(probeFile).href);

  const entry = await probe('@xihe/cli');
  assert.equal(entry.ok, true, entry.code);
  assert.equal(typeof entry.module.runCommand, 'function');
  assert.equal(typeof entry.module.main, 'function');

  const command = await probe('@xihe/cli/commands/agent');
  assert.equal(command.ok, true, command.code);
  assert.equal(typeof command.module.createAgent, 'function');

  for (const specifier of ['@xihe/cli/token-store', '@xihe/cli/provider', '@xihe/cli/src/internal']) {
    const result = await probe(specifier);
    assert.equal(result.ok, false, `${specifier} 不应可加载`);
    assert.equal(result.code, 'ERR_PACKAGE_PATH_NOT_EXPORTED', `${specifier} 应被 exports 拦住`);
  }
});
