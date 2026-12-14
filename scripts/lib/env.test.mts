import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  ALL_STACK_SERVICE_TOKEN_KEYS,
  STACK_OPERATOR_TOKEN_KEY,
  STACK_SERVICE_TOKEN_KEYS,
  isRestrictedServiceEnvKey,
  withoutRestrictedServiceEnv,
  withoutStackTokenEnv,
} from './env.mts';

test('stack secret keys are the three directional service tokens plus the operator token', () => {
  assert.deepEqual([...ALL_STACK_SERVICE_TOKEN_KEYS].sort(), [
    ...STACK_SERVICE_TOKEN_KEYS,
    STACK_OPERATOR_TOKEN_KEY,
  ].sort());
});

test('the retired shared XIHE_CP_API_TOKEN is no longer a restricted stack key', () => {
  // Retired with the directional credential split (DEV-024 §1): no module
  // reads it, so it must not linger in the restricted-key registry.
  assert.equal(ALL_STACK_SERVICE_TOKEN_KEYS.includes('XIHE_CP_API_TOKEN'), false);
  assert.equal(isRestrictedServiceEnvKey('XIHE_CP_API_TOKEN'), false);
  assert.deepEqual(withoutStackTokenEnv({ XIHE_CP_API_TOKEN: 'x' }), { XIHE_CP_API_TOKEN: 'x' });
});

test('every directional credential and the operator token is restricted', () => {
  for (const key of ALL_STACK_SERVICE_TOKEN_KEYS) {
    assert.equal(isRestrictedServiceEnvKey(key), true, key);
    assert.equal(isRestrictedServiceEnvKey(key.toLowerCase()), true, key);
  }
});

test('withoutStackTokenEnv strips stack secrets but keeps ordinary variables', () => {
  const source = {
    XIHE_ENV: 'dev',
    XIHE_CP_PORT: '12631',
    ...Object.fromEntries(ALL_STACK_SERVICE_TOKEN_KEYS.map((key) => [key, 'secret'])),
  };
  assert.deepEqual(withoutStackTokenEnv(source), { XIHE_ENV: 'dev', XIHE_CP_PORT: '12631' });
});

test('restricted-key patterns still cover API keys, datasource and DSN variables', () => {
  for (const key of [
    'XIHE_XIAOMI_API_KEY',
    'XIHE_E2E_REAL_XIAOMI_KEY',
    'XIHE_PG_DSN',
    'DATABASE_URL',
    'XIHE_CP_DATASOURCE_PASSWORD',
    'SPRING_DATASOURCE_PASSWORD',
    'SPRING_FLYWAY_URL',
  ]) {
    assert.equal(isRestrictedServiceEnvKey(key), true, key);
  }
  assert.equal(isRestrictedServiceEnvKey('XIHE_LOG_LEVEL'), false);
  assert.equal(isRestrictedServiceEnvKey('XIHE_CP_PORT'), false);
});

test('withoutRestrictedServiceEnv drops restricted keys with mixed casing', () => {
  assert.deepEqual(
    withoutRestrictedServiceEnv({ xihe_agent_api_token: 'secret', XIHE_ENV: 'dev' }),
    { XIHE_ENV: 'dev' },
  );
});
