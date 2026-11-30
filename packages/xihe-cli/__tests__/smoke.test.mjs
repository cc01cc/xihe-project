// task-1396 smoke: the packaged CLI still starts and every help face still answers 0.
// Deliberately end-to-end through `packages/xihe-cli/bin.mjs` (the bin), not through `runCommand`,
// so a broken package entry / exports map shows up here first.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import path from 'node:path';
import { test } from 'node:test';

import { HELP_GROUPS } from '../help.mts';

const ROOT = path.resolve(import.meta.dirname ?? '.', '../../..');

function runHelp(args) {
  return spawnSync(process.execPath, ['packages/xihe-cli/bin.mjs', ...args], {
    cwd: ROOT,
    encoding: 'utf8',
    timeout: 30_000,
    windowsHide: true,
  });
}

test('bare --help lists every group and exits 0', () => {
  const result = runHelp(['--help']);
  assert.equal(result.status, 0, result.stderr);
  for (const group of HELP_GROUPS) {
    assert.ok(result.stdout.includes(`${group.name} — `), `group heading missing: ${group.name}`);
  }
});

test('every group answers <group> --help with exit 0', () => {
  const failures = [];
  for (const group of HELP_GROUPS) {
    const result = runHelp([group.name, '--help']);
    if (result.status !== 0) failures.push(`${group.name}: exit=${result.status} ${result.stderr.trim()}`);
    else if (!result.stdout.includes('node packages/xihe-cli/bin.mjs')) failures.push(`${group.name}: no usage line`);
  }
  assert.deepEqual(failures, []);
});
