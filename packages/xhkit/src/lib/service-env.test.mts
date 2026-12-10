import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { test } from 'node:test';
import { withoutRestrictedServiceEnv, withoutStackTokenEnv } from './service-env.mts';

test('agent and runtime inherit no provider keys, database connection or service tokens', () => {
  const env = withoutRestrictedServiceEnv({
    XIHE_DEEPSEEK_API_KEY: 'example',
    OPENAI_API_KEY: 'example',
    XIHE_E2E_REAL_XIAOMI_KEY: 'example',
    XIHE_PG_DSN: 'example',
    SPRING_DATASOURCE_PASSWORD: 'example',
    XIHE_CP_API_TOKEN: 'service-token',
    XIHE_RUNTIME_INBOUND_TOKEN: 'inbound-token',
    XIHE_RUNTIME_SERVICE_TOKEN: 'runtime-service-token',
    XIHE_AGENT_API_TOKEN: 'agent-token',
    XIHE_OPERATOR_TOKEN: 'operator-token',
  });
  assert.deepEqual(env, {});
});

test('filtered environment reaches a real child without provider secrets or service tokens', () => {
  const env = withoutRestrictedServiceEnv({
    ...process.env,
    XIHE_DEEPSEEK_API_KEY: 'example',
    XIHE_PG_DSN: 'example',
    XIHE_CP_API_TOKEN: 'service-token',
    XIHE_RUNTIME_INBOUND_TOKEN: 'inbound-token',
    XIHE_RUNTIME_SERVICE_TOKEN: 'runtime-service-token',
    XIHE_AGENT_API_TOKEN: 'agent-token',
    XIHE_OPERATOR_TOKEN: 'operator-token',
  });
  const child = spawnSync(process.execPath, ['-e',
    'process.stdout.write(JSON.stringify([Boolean(process.env.XIHE_DEEPSEEK_API_KEY),'
      + 'Boolean(process.env.XIHE_PG_DSN),Boolean(process.env.XIHE_CP_API_TOKEN),'
      + 'Boolean(process.env.XIHE_RUNTIME_INBOUND_TOKEN),'
      + 'Boolean(process.env.XIHE_RUNTIME_SERVICE_TOKEN),'
      + 'Boolean(process.env.XIHE_AGENT_API_TOKEN),'
      + 'Boolean(process.env.XIHE_OPERATOR_TOKEN)]))'],
  { env, encoding: 'utf8', windowsHide: true });
  assert.equal(child.status, 0);
  assert.deepEqual(JSON.parse(child.stdout), [false, false, false, false, false, false, false]);
});

test('the token-family stripper removes all five keys but keeps unrelated values', () => {
  assert.deepEqual(withoutStackTokenEnv({
    PATH: 'x',
    XIHE_CP_API_TOKEN: 'legacy',
    XIHE_RUNTIME_INBOUND_TOKEN: 'inbound',
    XIHE_RUNTIME_SERVICE_TOKEN: 'runtime-service',
    XIHE_AGENT_API_TOKEN: 'agent',
    XIHE_OPERATOR_TOKEN: 'operator',
    XIHE_FAKE_MCP_ACCESS_TOKEN: 'fixture',
  }), {
    PATH: 'x',
    XIHE_FAKE_MCP_ACCESS_TOKEN: 'fixture',
  });
});
