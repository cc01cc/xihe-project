import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { test } from 'node:test';
import { withoutRestrictedServiceEnv } from './service-env.mts';

test('agent and runtime inherit no provider keys or database connection', () => {
  const env = withoutRestrictedServiceEnv({
    XIHE_DEEPSEEK_API_KEY: 'example',
    OPENAI_API_KEY: 'example',
    XIHE_E2E_REAL_XIAOMI_KEY: 'example',
    XIHE_PG_DSN: 'example',
    SPRING_DATASOURCE_PASSWORD: 'example',
    XIHE_CP_API_TOKEN: 'service-token',
  });
  assert.deepEqual(env, { XIHE_CP_API_TOKEN: 'service-token' });
});

test('filtered environment reaches a real child without provider secrets', () => {
  const env = withoutRestrictedServiceEnv({
    ...process.env,
    XIHE_DEEPSEEK_API_KEY: 'example',
    XIHE_PG_DSN: 'example',
    XIHE_CP_API_TOKEN: 'service-token',
  });
  const child = spawnSync(process.execPath, ['-e',
    'process.stdout.write(JSON.stringify([Boolean(process.env.XIHE_DEEPSEEK_API_KEY),'
      + 'Boolean(process.env.XIHE_PG_DSN),Boolean(process.env.XIHE_CP_API_TOKEN)]))'],
  { env, encoding: 'utf8', windowsHide: true });
  assert.equal(child.status, 0);
  assert.deepEqual(JSON.parse(child.stdout), [false, false, true]);
});
