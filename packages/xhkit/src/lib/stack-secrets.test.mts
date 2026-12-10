import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, readFileSync, statSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import {
  describeStackSecrets,
  loadOrCreateStackSecrets,
  stackSecretEnvAll,
  stackSecretEnvForTarget,
  stackSecretsPath,
} from './stack-secrets.mts';
import { STACK_SECRET_KEYS } from './service-env.mts';

function tempRoot(t) {
  const root = mkdtempSync(join(tmpdir(), 'stack-secrets-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  return root;
}

function readProps(file) {
  const props = {};
  for (const line of readFileSync(file, 'utf8').split(/\r?\n/)) {
    const raw = line.trim();
    if (!raw || raw.startsWith('#')) continue;
    const equals = raw.indexOf('=');
    props[raw.slice(0, equals)] = raw.slice(equals + 1);
  }
  return props;
}

test('stack secrets path mirrors the instance-id stack directory', (t) => {
  const root = tempRoot(t);
  assert.equal(
    stackSecretsPath(root, 'stack-3'),
    join(root, '.xihe-stacks', '3', 'secrets.env'),
  );
  assert.equal(
    stackSecretsPath(root, '3'),
    join(root, '.xihe-stacks', '3', 'secrets.env'),
  );
  assert.throws(() => stackSecretsPath(root, 'stack-x'), /invalid stack id/);
});

test('first load generates four distinct values and a private file', (t) => {
  const root = tempRoot(t);
  const bundle = loadOrCreateStackSecrets({ projectRoot: root, stackId: 'stack-3', env: {} });
  const file = stackSecretsPath(root, 'stack-3');
  const props = readProps(file);
  assert.deepEqual(Object.keys(props).sort(), [...STACK_SECRET_KEYS].sort());
  const values = STACK_SECRET_KEYS.map((key) => props[key]);
  assert.equal(new Set(values).size, 4);
  for (const key of STACK_SECRET_KEYS) {
    assert.equal(bundle.values[key], props[key]);
    assert.equal(bundle.sources[key], 'generated');
    assert.equal(props[key].length, 64);
  }
  if (process.platform !== 'win32') {
    assert.equal(statSync(file).mode & 0o777, 0o600);
  }
});

test('second load reuses the same values without rewriting them', (t) => {
  const root = tempRoot(t);
  const first = loadOrCreateStackSecrets({ projectRoot: root, stackId: '3', env: {} });
  const file = stackSecretsPath(root, '3');
  const before = readFileSync(file, 'utf8');
  const second = loadOrCreateStackSecrets({ projectRoot: root, stackId: '3', env: {} });
  assert.deepEqual(second.values, first.values);
  for (const key of STACK_SECRET_KEYS) {
    assert.equal(second.sources[key], 'file');
  }
  assert.equal(readFileSync(file, 'utf8'), before);
});

test('duplicate values in an existing file are a refusal, not a repair', (t) => {
  const root = tempRoot(t);
  const file = stackSecretsPath(root, '2');
  mkdirSync(dirname(file), { recursive: true });
  const same = 's'.repeat(64);
  writeFileSync(file, [
    `XIHE_RUNTIME_INBOUND_TOKEN=${same}`,
    `XIHE_RUNTIME_SERVICE_TOKEN=${same}`,
    `XIHE_AGENT_API_TOKEN=${'a'.repeat(64)}`,
    '',
  ].join('\n'), 'utf8');
  assert.throws(
    () => loadOrCreateStackSecrets({ projectRoot: root, stackId: '2', env: {} }),
    /must not share one secret/,
  );
});

test('a missing key is supplemented while existing values stay byte-identical', (t) => {
  const root = tempRoot(t);
  const file = stackSecretsPath(root, '2');
  mkdirSync(dirname(file), { recursive: true });
  const inbound = 'a'.repeat(64);
  const service = 'b'.repeat(64);
  writeFileSync(file, [
    `XIHE_RUNTIME_INBOUND_TOKEN=${inbound}`,
    `XIHE_RUNTIME_SERVICE_TOKEN=${service}`,
  ].join('\n') + '\n', 'utf8');
  const bundle = loadOrCreateStackSecrets({ projectRoot: root, stackId: '2', env: {} });
  const props = readProps(file);
  assert.equal(props.XIHE_RUNTIME_INBOUND_TOKEN, inbound);
  assert.equal(props.XIHE_RUNTIME_SERVICE_TOKEN, service);
  assert.equal(bundle.sources.XIHE_AGENT_API_TOKEN, 'generated');
  assert.equal(props.XIHE_AGENT_API_TOKEN, bundle.values.XIHE_AGENT_API_TOKEN);
  assert.equal(new Set(Object.values(bundle.values)).size, 4);
});

test('a partial env override is ignored and the file wins', (t) => {
  const root = tempRoot(t);
  const first = loadOrCreateStackSecrets({ projectRoot: root, stackId: '1', env: {} });
  const second = loadOrCreateStackSecrets({
    projectRoot: root,
    stackId: '1',
    env: { XIHE_RUNTIME_INBOUND_TOKEN: 'only-one-provided' },
  });
  assert.deepEqual(second.values, first.values);
  for (const key of STACK_SECRET_KEYS) assert.equal(second.sources[key], 'file');
});

test('a full env override is validated and persisted for the next restart', (t) => {
  const root = tempRoot(t);
  const override = {
    XIHE_RUNTIME_INBOUND_TOKEN: 'inbound-from-env-'.padEnd(64, 'a'),
    XIHE_RUNTIME_SERVICE_TOKEN: 'service-from-env-'.padEnd(64, 'b'),
    XIHE_AGENT_API_TOKEN: 'agent-from-env-'.padEnd(64, 'c'),
    XIHE_OPERATOR_TOKEN: 'operator-from-env-'.padEnd(64, 'd'),
  };
  const bundle = loadOrCreateStackSecrets({ projectRoot: root, stackId: '5', env: override });
  for (const key of STACK_SECRET_KEYS) {
    assert.equal(bundle.values[key], override[key]);
    assert.equal(bundle.sources[key], 'env');
  }
  const props = readProps(stackSecretsPath(root, '5'));
  for (const key of STACK_SECRET_KEYS) assert.equal(props[key], override[key]);
  const again = loadOrCreateStackSecrets({ projectRoot: root, stackId: '5', env: {} });
  assert.deepEqual(again.values, bundle.values);
});

test('a full override with duplicates or the public dev token is refused', (t) => {
  const root = tempRoot(t);
  assert.throws(() => loadOrCreateStackSecrets({
    projectRoot: root,
    stackId: '6',
    env: {
      XIHE_RUNTIME_INBOUND_TOKEN: 's'.repeat(64),
      XIHE_RUNTIME_SERVICE_TOKEN: 's'.repeat(64),
      XIHE_AGENT_API_TOKEN: 'a'.repeat(64),
      XIHE_OPERATOR_TOKEN: 'o'.repeat(64),
    },
  }), /must not share one secret/);
  assert.throws(() => loadOrCreateStackSecrets({
    projectRoot: root,
    stackId: '6',
    env: {
      XIHE_RUNTIME_INBOUND_TOKEN: 'dev-token-not-secure',
      XIHE_RUNTIME_SERVICE_TOKEN: 'r'.repeat(64),
      XIHE_AGENT_API_TOKEN: 'a'.repeat(64),
      XIHE_OPERATOR_TOKEN: 'o'.repeat(64),
    },
  }), /must not use the public dev token/);
  assert.throws(() => loadOrCreateStackSecrets({
    projectRoot: root,
    stackId: '6',
    env: {
      XIHE_RUNTIME_INBOUND_TOKEN: 'too-short',
      XIHE_RUNTIME_SERVICE_TOKEN: 'service-secret'.padEnd(32, 'b'),
      XIHE_AGENT_API_TOKEN: 'agent-secret'.padEnd(32, 'c'),
      XIHE_OPERATOR_TOKEN: 'operator-secret'.padEnd(32, 'd'),
    },
  }), /at least 32 characters/);
});

test('metadata output has key names, lengths and sources but never values', (t) => {
  const root = tempRoot(t);
  const bundle = loadOrCreateStackSecrets({ projectRoot: root, stackId: '4', env: {} });
  const described = describeStackSecrets(bundle);
  const text = JSON.stringify(described);
  for (const key of STACK_SECRET_KEYS) {
    assert.equal(described[key].length, 64);
    assert.equal(described[key].source, 'generated');
    assert.equal(text.includes(bundle.values[key]), false);
  }
});

test('per-target env contains only that target directional keys', (t) => {
  const root = tempRoot(t);
  const bundle = loadOrCreateStackSecrets({ projectRoot: root, stackId: '7', env: {} });
  assert.deepEqual(Object.keys(stackSecretEnvForTarget('cp', bundle)).sort(), [...STACK_SECRET_KEYS].sort());
  assert.deepEqual(Object.keys(stackSecretEnvForTarget('agent', bundle)), ['XIHE_AGENT_API_TOKEN']);
  assert.deepEqual(Object.keys(stackSecretEnvForTarget('runtime', bundle)).sort(), [
    'XIHE_RUNTIME_INBOUND_TOKEN',
    'XIHE_RUNTIME_SERVICE_TOKEN',
  ]);
  assert.deepEqual(stackSecretEnvForTarget('ui', bundle), {});
  assert.deepEqual(stackSecretEnvForTarget('watch', bundle), {});
  assert.deepEqual(stackSecretEnvForTarget('pg', bundle), {});
  assert.deepEqual(Object.keys(stackSecretEnvAll(bundle)).sort(), [...STACK_SECRET_KEYS].sort());
});

test('two stacks get different operator tokens', (t) => {
  const root = tempRoot(t);
  const first = loadOrCreateStackSecrets({ projectRoot: root, stackId: '1', env: {} });
  const second = loadOrCreateStackSecrets({ projectRoot: root, stackId: '2', env: {} });
  assert.notEqual(first.values.XIHE_OPERATOR_TOKEN, second.values.XIHE_OPERATOR_TOKEN);
});
