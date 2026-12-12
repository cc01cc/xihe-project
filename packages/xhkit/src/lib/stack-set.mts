
const PORT_PATTERN = /^(https?:\/\/[^/:]+):\d+(.*)$/u;

export const STACK_SET_ALLOWLIST = Object.freeze({
  XIHE_CP_PORT: Object.freeze({
    targets: Object.freeze(['cp', 'agent']),
    connectionUrlKeys: Object.freeze(['XIHE_CP_URL', 'XIHE_CP_BASE_URL']),
  }),
  XIHE_AGENT_PORT: Object.freeze({
    targets: Object.freeze(['agent', 'cp']),
    connectionUrlKeys: Object.freeze(['XIHE_AGENT_URL', 'XIHE_AGENT_BASE_URL']),
  }),
  XIHE_RUNTIME_PORT: Object.freeze({
    targets: Object.freeze(['runtime', 'cp']),
    connectionUrlKeys: Object.freeze(['XIHE_RUNTIME_URL']),
  }),
});

function reject(message) {
  throw new Error(message);
}

function validatePortValue(key, value) {
  if (typeof value !== 'string' || value === '') {
    reject(`--set ${key} requires a decimal port value (1..65535); the provided value was rejected.`);
  }
  if (!/^\d{1,5}$/u.test(value)) {
    reject(`--set ${key} must be a decimal ASCII integer without sign, whitespace or separators (1..65535).`);
  }
  const port = Number(value);
  if (!Number.isSafeInteger(port) || port < 1 || port > 65535) {
    reject(`--set ${key} is out of range (1..65535).`);
  }
  return String(port);
}

export function applySetToEnv(env, values) {
  for (const [key, value] of Object.entries(values)) {
    env[key] = value;
  }
  return env;
}

export function applyUrlSyncToEnv(env, urlSyncs) {
  for (const { key, value } of urlSyncs) {
    env[key] = value;
  }
  return env;
}

function rewirePort(url, port) {
  const match = PORT_PATTERN.exec(url);
  if (!match) return null;
  return `${match[1]}:${port}${match[2] ?? ''}`;
}

export function parseStackSetArgs({ args, target, env, userEnv = process.env }) {
  const values = {};
  const warnings = [];
  const urlSyncs = [];
  if (!Array.isArray(args)) return { values, warnings, urlSyncs };

  for (let index = 0; index < args.length; index += 1) {
    const arg = args[index];
    let pair;
    if (arg.startsWith('--set=')) {
      pair = arg.slice('--set='.length);
    } else if (arg === '--set') {
      pair = args[index + 1];
      if (pair === undefined) {
        reject('--set requires KEY=VALUE (for example --set XIHE_CP_PORT=12699).');
      }
      index += 1;
    } else {
      continue;
    }

    const eq = typeof pair === 'string' ? pair.indexOf('=') : -1;
    if (eq <= 0) {
      reject('--set requires KEY=VALUE (for example --set XIHE_CP_PORT=12699).');
    }
    const key = pair.slice(0, eq).trim();
    const rawValue = pair.slice(eq + 1);

    const rule = STACK_SET_ALLOWLIST[key];
    if (!rule) {
      reject(`--set key ${JSON.stringify(key)} is not on the bootstrap allowlist `
        + `(allowed: ${Object.keys(STACK_SET_ALLOWLIST).join(', ')}); secrets and unknown keys are refused.`);
    }
    if (key in values) {
      reject(`--set ${key} was provided more than once; duplicate overrides are refused.`);
    }
    if (!rule.targets.includes(target)) {
      reject(`--set ${key} is not consumed by target ${JSON.stringify(target)} `
        + `(consumed by: ${rule.targets.join(', ')}); nothing was started.`);
    }
    values[key] = validatePortValue(key, rawValue);

    for (const urlKey of rule.connectionUrlKeys) {
      const current = env?.[urlKey];
      if (typeof current !== 'string' || current === '') continue;
      if (typeof userEnv?.[urlKey] === 'string' && userEnv[urlKey] !== '') {
        warnings.push(`${urlKey} is set explicitly; --set ${key} only changes the listening side `
          + `and the connection target stays on ${urlKey} (the stack may not wire up end to end).`);
        continue;
      }
      const rewired = rewirePort(current, values[key]);
      if (rewired === null || rewired === current) continue;
      urlSyncs.push({ key: urlKey, value: rewired });
    }
  }

  return { values, warnings, urlSyncs };
}
