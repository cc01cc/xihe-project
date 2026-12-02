export function isRestrictedServiceEnvKey(key) {
  const name = key.toUpperCase();
  return /^(?:XIHE_)?(?:[A-Z0-9]+_)*API_KEY$/.test(name)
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
