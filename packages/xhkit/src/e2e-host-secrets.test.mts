import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';

const host = readFileSync(new URL('./e2e-host.mts', import.meta.url), 'utf8');
const composeRunner = readFileSync(new URL('./e2e/compose.mts', import.meta.url), 'utf8');
const composeFile = readFileSync(new URL('../../../docker-compose.yml', import.meta.url), 'utf8');
const cpProperties = readFileSync(
  new URL('../../../packages/control-plane/src/main/resources/application.properties', import.meta.url),
  'utf8',
);

test('host E2E generates three distinct directional tokens plus an operator token', () => {
  assert.match(host, /let runtimeInboundToken = randomPassword\(24\)/u);
  assert.match(host, /let runtimeServiceToken = randomPasswordDifferent\(24, runtimeInboundToken\)/u);
  assert.match(
    host,
    /let agentApiToken = randomPasswordDifferent\(24, runtimeInboundToken, runtimeServiceToken\)/u,
  );
  assert.match(host, /let operatorToken = randomPasswordDifferent\(/u);
  assert.doesNotMatch(host, /XIHE_CP_API_TOKEN/u);
  assert.doesNotMatch(host, /let serviceToken\b/u);
  assert.doesNotMatch(host, /\n\s*serviceToken,/u);
});

test('host E2E rejects pre-split persistent state instead of splitting one value', () => {
  assert.match(host, /E2E_STATE_TOO_OLD/u);
  assert.match(host, /restorePersistentStackTokens\(state\)/u);
  assert.match(host, /Object\.hasOwn\(state, 'serviceToken'\)/u);
  assert.match(host, /runtimeInboundToken,\s*\n\s*runtimeServiceToken,\s*\n\s*agentApiToken,/u);
});

test('host E2E injects each service only its directional keys', () => {
  assert.match(host, /serviceEnv\.XIHE_RUNTIME_INBOUND_TOKEN = runtimeInboundToken/u);
  assert.match(host, /serviceEnv\.XIHE_RUNTIME_SERVICE_TOKEN = runtimeServiceToken/u);
  assert.match(host, /serviceEnv\.XIHE_AGENT_API_TOKEN = agentApiToken/u);
  assert.match(host, /serviceEnv\.XIHE_OPERATOR_TOKEN = operatorToken/u);
  assert.equal((host.match(/serviceEnv\.XIHE_OPERATOR_TOKEN/g) ?? []).length, 1);
  assert.match(host, /agentRestartEnv\.XIHE_AGENT_API_TOKEN = agentApiToken/u);
  assert.match(host, /ALL_STACK_SERVICE_TOKEN_KEYS/u);
  assert.doesNotMatch(host, /XIHE_AGENT_API_TOKEN: serviceToken/u);
});

test('compose E2E no longer copies one token to three services', () => {
  assert.doesNotMatch(composeRunner, /XIHE_CP_API_TOKEN \?\?=/u);
  assert.doesNotMatch(composeRunner, /XIHE_AGENT_API_TOKEN = process\.env\.XIHE_CP_API_TOKEN/u);
  assert.match(composeRunner, /delete process\.env\.XIHE_CP_API_TOKEN/u);
  assert.match(composeRunner, /XIHE_RUNTIME_INBOUND_TOKEN \?\?=/u);
  assert.match(composeRunner, /XIHE_RUNTIME_SERVICE_TOKEN \?\?=/u);
  assert.match(composeRunner, /XIHE_AGENT_API_TOKEN \?\?=/u);
  assert.match(composeRunner, /XIHE_OPERATOR_TOKEN \?\?=/u);
  assert.match(composeRunner, /four distinct stack secrets/u);
});

test('compose file requires the three directional keys plus operator and drops the retired token', () => {
  for (const key of [
    'XIHE_RUNTIME_INBOUND_TOKEN',
    'XIHE_RUNTIME_SERVICE_TOKEN',
    'XIHE_AGENT_API_TOKEN',
    'XIHE_OPERATOR_TOKEN',
  ]) {
    assert.match(composeFile, new RegExp(`\\$\\{${key}:\\?must be set\\}`, 'u'), `${key} must fail closed`);
  }
  assert.doesNotMatch(composeFile, /XIHE_CP_API_TOKEN/u);
});

test('CP properties expose the three keys with empty defaults, not a shared fallback', () => {
  assert.match(cpProperties, /^cp\.runtime-inbound-token=\$\{XIHE_RUNTIME_INBOUND_TOKEN:\}$/mu);
  assert.match(cpProperties, /^cp\.runtime-service-token=\$\{XIHE_RUNTIME_SERVICE_TOKEN:\}$/mu);
  assert.match(cpProperties, /^cp\.agent-api-token=\$\{XIHE_AGENT_API_TOKEN:\}$/mu);
  assert.match(cpProperties, /^cp\.operator-token=\$\{XIHE_OPERATOR_TOKEN:\}$/mu);
  assert.doesNotMatch(cpProperties, /cp\.agent-api-token=.*XIHE_CP_API_TOKEN/u);
});
