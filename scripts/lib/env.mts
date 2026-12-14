import { execFileSync } from 'node:child_process';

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

// Every stack secret the launcher must scrub from the env it hands to child
// processes. The retired shared `XIHE_CP_API_TOKEN` is deliberately not part of
// this set: no module reads it any more (see DEV-024 §1).
export const ALL_STACK_SERVICE_TOKEN_KEYS = Object.freeze([
  ...STACK_SECRET_KEYS,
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

export function assertEnvValues(env, label = "env") {
    if (env === null || typeof env !== "object" || Array.isArray(env)) {
        throw new TypeError(`${label}: env 必须是对象，收到 ${env === null ? "null" : Array.isArray(env) ? "array" : typeof env}`);
    }
    for (const [key, value] of Object.entries(env)) {
        if (typeof value === "string") continue;
        const shown = value === undefined ? "undefined" : value === null ? "null" : describeValue(value);
        throw new TypeError(
            `${label}: env[${JSON.stringify(key)}] 必须是 string，收到 ${value === null ? "null" : typeof value}` +
                `（${shown}）—— Node 会把它 String() 强转后传给子进程，正是 [object Object] 通道`,
        );
    }
    return env;
}

function describeValue(value) {
    if (Array.isArray(value)) return `array(length=${value.length})`;
    const ctor = value?.constructor?.name && value.constructor.name !== "Object" ? `${value.constructor.name} ` : "";
    const keys = Object.keys(value);
    const shown = keys.slice(0, 6).join(", ") + (keys.length > 6 ? `, …+${keys.length - 6}` : "");
    return `${ctor}object{${shown}}（不打印值）`;
}

export function makeChildEnv({ stackId, env = process.env, defaultEnv = "dev", extra = {} }) {
    const merged = Object.fromEntries(Object.entries(env).filter(([, value]) => value !== undefined));
    const built = {
        ...merged,
        XIHE_STACK_ID: stackId,
        XIHE_ENV: merged.XIHE_ENV ?? defaultEnv,
        ...extra,
    };
    return Object.freeze(assertEnvValues(built, `makeChildEnv(stackId=${stackId})`));
}

export function readUserEnv(name, { exec = execFileSync } = {}) {
  if (typeof name !== 'string' || name.trim() === '') return null;
  try {
    const out = exec('reg', ['query', 'HKCU\\Environment', '/v', name], {
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore'],
    });
    const m = String(out).match(new RegExp(`^\\s*${name}\\s+REG_[A-Z_]+\\s+(.+)$`, 'm'));
    const value = m?.[1]?.trim();
    return value === undefined || value === '' ? null : value;
  } catch {
    return null;
  }
}

export function ensureEnvFromUser(name, { exec = execFileSync, logger = console } = {}) {
  const existing = typeof process.env[name] === 'string' ? process.env[name].trim() : '';
  if (existing !== '') return { name, value: existing, source: 'process-env' };
  const value = readUserEnv(name, { exec });
  if (value === null) return { name, value: null, source: 'unset' };
  process.env[name] = value;
  const warn = typeof logger?.warn === 'function' ? logger.warn.bind(logger) : console.warn.bind(console);
  warn(`[env] ${name} 取自 User 级 env（source=user-env）：${value}`);
  return { name, value, source: 'user-env' };
}
