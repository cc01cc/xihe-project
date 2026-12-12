/**
 * The three directional service credentials introduced by the per-service token split.
 *
 * They are deliberately not a generic `*_TOKEN` filter: each key has exactly
 * one owner and one transport direction. A generic filter would also strip
 * unrelated fixture/telemetry tokens that a service is allowed to see.
 */
export const STACK_SERVICE_TOKEN_KEYS = Object.freeze([
  'XIHE_RUNTIME_INBOUND_TOKEN',
  'XIHE_RUNTIME_SERVICE_TOKEN',
  'XIHE_AGENT_API_TOKEN',
]);

/**
 * The credential-rotation operator credential. It is generated per stack and
 * injected only into CP; Agent/Runtime/UI never need it.
 */
export const STACK_OPERATOR_TOKEN_KEY = 'XIHE_OPERATOR_TOKEN';

/** Every secret a stack materialises in `.xihe-stacks/<n>/secrets.env`. */
export const STACK_SECRET_KEYS = Object.freeze([
  ...STACK_SERVICE_TOKEN_KEYS,
  STACK_OPERATOR_TOKEN_KEY,
]);

/** The retired single token. It is recognised only so no entry can pass it through. */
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

/** Remove the whole service-token family, including the retired single token. */
export function withoutStackTokenEnv(source) {
  return Object.fromEntries(
    Object.entries(source).filter(([key]) => !ALL_STACK_SERVICE_TOKEN_KEYS.includes(key.toUpperCase())),
  );
}
