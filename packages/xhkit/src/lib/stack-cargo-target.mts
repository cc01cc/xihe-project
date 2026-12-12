import { existsSync } from 'node:fs';
import { dirname, isAbsolute, join, resolve } from 'node:path';

import { DEFAULT_STACK_ID } from './stack-ports.mts';

export const CARGO_TARGET_ROOT_ENV = 'XH_CARGO_TARGET_ROOT';

export function cargoTargetRoot({ env = {}, exists = existsSync } = {}) {
  const raw = typeof env[CARGO_TARGET_ROOT_ENV] === 'string' ? env[CARGO_TARGET_ROOT_ENV].trim() : '';
  if (raw === '') return null;
  if (!isAbsolute(raw)) {
    throw new Error(
      `${CARGO_TARGET_ROOT_ENV} must be an absolute path (got "${raw}"); ` +
        'it is the root that holds main/ stack-N/ e2e/ cargo target keys',
    );
  }
  const root = resolve(raw);
  if (!exists(root)) {
    throw new Error(
      `${CARGO_TARGET_ROOT_ENV}=${root} does not exist on this machine; ` +
        'create it (mkdir) or unset the variable — this check refuses to silently build somewhere else',
    );
  }
  return root;
}

export function isLinkedWorktree(projectRoot, exists = existsSync) {
  const dotGit = join(resolve(projectRoot), '.git');
  return exists(dotGit) && !exists(join(dotGit, 'HEAD'));
}

export function cargoTargetRootForProject(projectRoot, { env = {}, exists = existsSync } = {}) {
  const root = cargoTargetRoot({ env, exists });
  if (root === null) return null;
  if (isLinkedWorktree(projectRoot, exists)) return join(root, resolve(projectRoot).split(/[\\/]/).pop());
  return root;
}

export function cargoTargetBase(projectRoot, exists = existsSync, env = process.env) {
  const root = cargoTargetRootForProject(projectRoot, { env, exists });
  if (root !== null) return root;
  let dir = resolve(projectRoot);
  for (;;) {
    if (exists(join(dir, '.cargo', 'config.toml'))) {
      return resolve(dirname(dir), '.tmp', 'cargo-target');
    }
    const parent = dirname(dir);
    if (parent === dir) break;
    dir = parent;
  }
  return resolve(dirname(resolve(projectRoot)), '.tmp', 'cargo-target');
}

export function cargoTargetForStack({ stackId, projectRoot, env = {}, exists = existsSync } = {}) {
  const isDefault = stackId === undefined || stackId === DEFAULT_STACK_ID;
  const existing = typeof env.CARGO_TARGET_DIR === 'string' ? env.CARGO_TARGET_DIR.trim() : '';
  if (existing !== '') return existing;
  const root = cargoTargetRootForProject(projectRoot, { env, exists });
  if (root !== null) return join(root, isDefault ? 'main' : stackId);
  if (isDefault) return undefined;
  return join(cargoTargetBase(projectRoot, exists, env), stackId);
}

export function cargoTargetForStackLaunch({ stackId, projectRoot, env = {}, exists = existsSync } = {}) {
  const ambient = typeof env.CARGO_TARGET_DIR === 'string' ? env.CARGO_TARGET_DIR.trim() : '';
  const derived = cargoTargetForStack({
    stackId,
    projectRoot,
    env: { ...env, CARGO_TARGET_DIR: '' },
    exists,
  });
  if (ambient === '') return { target: derived, override: null };
  if (!derived || resolve(ambient) === resolve(derived)) return { target: ambient, override: null };
  const root = cargoTargetRootForProject(projectRoot, { env, exists });
  if (root !== null && resolve(ambient) === resolve(root)) {
    return { target: derived, override: { ambient, target: derived } };
  }
  return { target: ambient, override: null };
}
