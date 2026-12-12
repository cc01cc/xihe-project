import { execFileSync } from 'node:child_process';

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
