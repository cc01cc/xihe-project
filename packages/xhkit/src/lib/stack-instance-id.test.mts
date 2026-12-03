import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { resolveStackInstanceId, stackInstanceIdPath } from './stack-instance-id.mts';

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;

function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'stack-instance-id-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  return root;
}

test('dev-stack instance id is generated once and reused across starts', (t) => {
  const root = fixture(t);
  const first = resolveStackInstanceId({ projectRoot: root, stackId: 'stack-3', env: {} });
  assert.match(first, UUID_RE);
  const file = stackInstanceIdPath(root, 'stack-3');
  assert.equal(readFileSync(file, 'utf8'), `${first}\n`);
  const second = resolveStackInstanceId({ projectRoot: root, stackId: 'stack-3', env: {} });
  assert.equal(second, first);
  assert.notEqual(
    resolveStackInstanceId({ projectRoot: root, stackId: 'stack-4', env: {} }),
    first,
    'each stack must have an independent identity',
  );
});

test('a valid explicit identity is persisted when the stack has none', (t) => {
  const root = fixture(t);
  const configured = '00000000-0000-4000-8000-000000000123';
  assert.equal(
    resolveStackInstanceId({ projectRoot: root, stackId: 'stack-3', env: { XIHE_INSTANCE_ID: configured } }),
    configured,
  );
  assert.equal(readFileSync(stackInstanceIdPath(root, 'stack-3'), 'utf8'), `${configured}\n`);
});

test('invalid or conflicting identities fail closed instead of being replaced', (t) => {
  const root = fixture(t);
  assert.throws(
    () => resolveStackInstanceId({ projectRoot: root, stackId: 'stack-3', env: { XIHE_INSTANCE_ID: 'not-a-uuid' } }),
    /canonical lowercase UUID/,
  );
  const file = stackInstanceIdPath(root, 'stack-3');
  mkdirSync(join(root, '.xihe-stacks', '3'), { recursive: true });
  writeFileSync(file, 'legacy-lease-id\n', 'utf8');
  assert.throws(
    () => resolveStackInstanceId({ projectRoot: root, stackId: 'stack-3', env: {} }),
    /canonical lowercase UUID/,
  );
  writeFileSync(file, '00000000-0000-4000-8000-000000000456\n', 'utf8');
  assert.throws(
    () => resolveStackInstanceId({
      projectRoot: root,
      stackId: 'stack-3',
      env: { XIHE_INSTANCE_ID: '00000000-0000-4000-8000-000000000789' },
    }),
    /conflicts/,
  );
});
