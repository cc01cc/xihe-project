import { randomBytes } from 'node:crypto';
import {
  chmodSync,
  closeSync,
  existsSync,
  fsyncSync,
  mkdirSync,
  openSync,
  readFileSync,
  renameSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { dirname, resolve } from 'node:path';
import { STACK_SERVICE_TOKEN_KEYS } from './service-env.mts';

const SECRETS_FILE_NAME = 'secrets.env';
const PUBLIC_DEV_TOKEN = 'dev-token-not-secure';
const MIN_SECRET_LENGTH = 32;

function stackDirectoryIndex(stackId) {
  const index = String(stackId ?? '').replace(/^stack-/, '');
  if (!/^\d+$/.test(index)) {
    throw new Error(`invalid stack id for stack secrets: ${JSON.stringify(stackId)}`);
  }
  return index;
}

/** `<projectRoot>/.xihe-stacks/<index>/secrets.env`, the same index as instance-id. */
export function stackSecretsPath(projectRoot, stackId) {
  return resolve(projectRoot, '.xihe-stacks', stackDirectoryIndex(stackId), SECRETS_FILE_NAME);
}

function randomSecret() {
  // 32 bytes of entropy. Hex keeps the file format boring (no quotes/escapes).
  return randomBytes(32).toString('hex');
}

function readSecretFile(file) {
  const props = new Map();
  const lines = readFileSync(file, 'utf8').split(/\r?\n/);
  for (let index = 0; index < lines.length; index += 1) {
    const raw = lines[index].trim();
    if (!raw || raw.startsWith('#')) continue;
    const equals = raw.indexOf('=');
    if (equals <= 0) {
      throw new Error(`${file}:${index + 1}: expected KEY=VALUE`);
    }
    const key = raw.slice(0, equals).trim();
    const value = raw.slice(equals + 1).trim();
    if (!/^[A-Z][A-Z0-9_]*$/.test(key)) {
      throw new Error(`${file}:${index + 1}: invalid key ${JSON.stringify(key)}`);
    }
    if (!value) {
      throw new Error(`${file}:${index + 1}: empty value for ${key}`);
    }
    if (props.has(key)) {
      throw new Error(`${file}:${index + 1}: duplicate key ${key}`);
    }
    props.set(key, value);
  }
  return props;
}

function serializeSecretFile(props) {
  return `${[...props.entries()].map(([key, value]) => `${key}=${value}`).join('\n')}\n`;
}

function validateServiceSecrets(values, source) {
  const seen = new Map();
  for (const key of STACK_SERVICE_TOKEN_KEYS) {
    const value = String(values[key] ?? '').trim();
    if (!value) {
      throw new Error(`${source}: ${key} must be a non-empty secret`);
    }
    if (value === PUBLIC_DEV_TOKEN) {
      throw new Error(`${source}: ${key} must not use the public dev token`);
    }
    if (value.length < MIN_SECRET_LENGTH) {
      throw new Error(`${source}: ${key} must be at least ${MIN_SECRET_LENGTH} characters`);
    }
    const duplicate = seen.get(value);
    if (duplicate) {
      throw new Error(`${source}: ${key} and ${duplicate} must not share one secret`);
    }
    seen.set(value, key);
  }
}

function envOverrideValues(env) {
  const values = {};
  let provided = 0;
  for (const key of STACK_SERVICE_TOKEN_KEYS) {
    const raw = env?.[key];
    if (typeof raw === 'string' && raw.trim() !== '') {
      values[key] = raw.trim();
      provided += 1;
    }
  }
  if (provided === 0) return null;
  // Partial overrides are ambiguous: the caller asked for a different secret but
  // did not supply the whole bundle, so fall back to the file instead of mixing.
  return provided === STACK_SERVICE_TOKEN_KEYS.length ? values : null;
}

function writeSecretFileAtomic(file, props) {
  mkdirSync(dirname(file), { recursive: true });
  const tmp = `${file}.tmp-${process.pid}-${Date.now()}`;
  const fd = openSync(tmp, 'w', 0o600);
  try {
    writeFileSync(fd, serializeSecretFile(props), 'utf8');
    fsyncSync(fd);
  } finally {
    closeSync(fd);
  }
  try {
    try {
      chmodSync(tmp, 0o600);
    } catch (error) {
      // Windows has no POSIX mode. The file still lives inside the checkout's
      // ignored stack directory; record the limitation without widening scope.
      if (process.platform !== 'win32') throw error;
    }
    renameSync(tmp, file);
  } catch (error) {
    rmSync(tmp, { force: true });
    throw error;
  }
  try {
    chmodSync(file, 0o600);
  } catch (error) {
    if (process.platform !== 'win32') throw error;
  }
}

/**
 * Load one stack's three directional service tokens.
 *
 * Precedence:
 * 1. all three keys in `env` (an explicit operator override, persisted so the
 *    next restart sees the same bundle);
 * 2. the existing `secrets.env`, supplementing only missing keys;
 * 3. generate all three.
 *
 * Existing values are never overwritten by the supplement path. A file with
 * duplicate or public dev values is a refusal, not a repair.
 */
export function loadOrCreateStackSecrets({ projectRoot, stackId, env = process.env } = {}) {
  const file = stackSecretsPath(projectRoot, stackId);
  const override = envOverrideValues(env);
  let props = existsSync(file) ? readSecretFile(file) : new Map();
  const sources = {};
  const values = {};
  let changed = false;

  if (override) {
    validateServiceSecrets(override, 'environment');
    for (const key of STACK_SERVICE_TOKEN_KEYS) {
      values[key] = override[key];
      sources[key] = 'env';
      if (props.get(key) !== override[key]) {
        props.set(key, override[key]);
        changed = true;
      }
    }
  } else {
    for (const key of STACK_SERVICE_TOKEN_KEYS) {
      const existing = props.get(key);
      if (existing) {
        values[key] = existing;
        sources[key] = 'file';
      } else {
        values[key] = randomSecret();
        sources[key] = 'generated';
        props.set(key, values[key]);
        changed = true;
      }
    }
    validateServiceSecrets(values, file);
  }

  if (changed) writeSecretFileAtomic(file, props);

  return Object.freeze({
    file,
    values: Object.freeze({ ...values }),
    sources: Object.freeze({ ...sources }),
  });
}

/** Metadata only: key name, length and source. Never the value. */
export function describeStackSecrets(bundle) {
  const described = {};
  for (const key of STACK_SERVICE_TOKEN_KEYS) {
    described[key] = Object.freeze({
      length: bundle.values[key].length,
      source: bundle.sources[key],
    });
  }
  return Object.freeze(described);
}

/** The exact token env one spawned target may receive. */
export function stackSecretEnvForTarget(target, bundle) {
  const env = {};
  if (target === 'cp') {
    for (const key of STACK_SERVICE_TOKEN_KEYS) env[key] = bundle.values[key];
  } else if (target === 'agent') {
    env.XIHE_AGENT_API_TOKEN = bundle.values.XIHE_AGENT_API_TOKEN;
  } else if (target === 'runtime') {
    env.XIHE_RUNTIME_INBOUND_TOKEN = bundle.values.XIHE_RUNTIME_INBOUND_TOKEN;
    env.XIHE_RUNTIME_SERVICE_TOKEN = bundle.values.XIHE_RUNTIME_SERVICE_TOKEN;
  } else if (target !== 'ui' && target !== 'watch' && target !== 'pg') {
    throw new Error(`unknown stack target for service tokens: ${JSON.stringify(target)}`);
  }
  return Object.freeze(env);
}

/**
 * All three tokens, used only for `docker compose` interpolation while the
 * compose file still requires the keys to be present. The services themselves
 * receive only the per-target subset above.
 */
export function stackSecretEnvAll(bundle) {
  return Object.freeze(Object.fromEntries(
    STACK_SERVICE_TOKEN_KEYS.map((key) => [key, bundle.values[key]]),
  ));
}
