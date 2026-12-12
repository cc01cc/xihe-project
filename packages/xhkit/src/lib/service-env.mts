export const STACK_SERVICE_TOKEN_KEYS = Object.freeze([
  'XIHE_RUNTIME_INBOUND_TOKEN',
  'XIHE_RUNTIME_SERVICE_TOKEN',
  'XIHE_AGENT_API_TOKEN',
]);

export const STACK_OPERATOR_TOKEN_KEY = 'XIHE_OPERATOR_TOKEN';

export const STACK_SECRET_KEYS = Object.freeze([
  ...STACK_SERVICE_TOKEN_KEYS,
  STACK_OPERATOR_TOKEN_KEY,
]);

export const LEGACY_STACK_SERVICE_TOKEN_KEY = 'XIHE_CP_API_TOKEN';

export const ALL_STACK_SERVICE_TOKEN_KEYS = Object.freeze([
  ...STACK_SECRET_KEYS,
  LEGACY_STACK_SERVICE_TOKEN_KEY,
]);

export function isRestrictedServiceEnvKey(key) {
  const name = key.toUpperCase();
  return ALL_STACK_SERVICE_TOKEN_KEYS.includes(name)
    || /^(?:XIHE_)?(?:[A-Z0-9]+_)*API_KEY$/.test(name)
    || /^XIHE_E2E_REAL_[A-Z0-9_]*KEY$/.test(name)
    || name === 'XIHE_PG_DSN'
    || name === 'DATABASE_URL'
    || name.startsWith('XIHE_CP_DATASOURCE_')
    || name.startsWith('SPRING_DATASOURCE_')
    || name.startsWith('SPRING_FLYWAY_');
}

export function withoutRestrictedServiceEnv(source) {
  return Object.fromEntries(Object.entries(source).filter(([key]) => !isRestrictedServiceEnvKey(key)));
}

export function withoutStackTokenEnv(source) {
  return Object.fromEntries(
    Object.entries(source).filter(([key]) => !ALL_STACK_SERVICE_TOKEN_KEYS.includes(key.toUpperCase())),
  );
}
