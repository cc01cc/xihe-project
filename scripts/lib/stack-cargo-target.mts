import { existsSync } from 'node:fs';
import { basename, dirname, isAbsolute, join, resolve } from 'node:path';

import { DEFAULT_STACK_ID } from './stack-ports.mts';

export const CARGO_TARGET_ROOT_ENV = 'XH_CARGO_TARGET_ROOT';

/** 环境变量表：`process.env`、测试夹具与 WSL 归一化后的副本都满足它。 */
export type CargoTargetEnv = Record<string, string | undefined>;

/** 存在性探针：默认 `fs.existsSync`，测试注入假表。 */
export type ExistsFn = (path: string) => boolean;

export interface CargoTargetRootOptions {
  env?: CargoTargetEnv;
  exists?: ExistsFn;
}

export interface CargoTargetForStackOptions extends CargoTargetRootOptions {
  stackId?: string;
  projectRoot: string;
}

export interface CargoTargetLaunch {
  target: string | undefined;
  override: { ambient: string; target: string } | null;
}

export function cargoTargetRoot({ env = {}, exists = existsSync }: CargoTargetRootOptions = {}): string | null {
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

export function isLinkedWorktree(projectRoot: string, exists: ExistsFn = existsSync): boolean {
  const dotGit = join(resolve(projectRoot), '.git');
  return exists(dotGit) && !exists(join(dotGit, 'HEAD'));
}

export function cargoTargetRootForProject(
  projectRoot: string,
  { env = {}, exists = existsSync }: CargoTargetRootOptions = {},
): string | null {
  const root = cargoTargetRoot({ env, exists });
  if (root === null) return null;
  if (isLinkedWorktree(projectRoot, exists)) return join(root, basename(resolve(projectRoot)));
  return root;
}

export function cargoTargetBase(
  projectRoot: string,
  exists: ExistsFn = existsSync,
  env: CargoTargetEnv = process.env,
): string {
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

export function cargoTargetForStack({
  stackId,
  projectRoot,
  env = {},
  exists = existsSync,
}: CargoTargetForStackOptions): string | undefined {
  const isDefault = stackId === undefined || stackId === DEFAULT_STACK_ID;
  const existing = typeof env.CARGO_TARGET_DIR === 'string' ? env.CARGO_TARGET_DIR.trim() : '';
  if (existing !== '') return existing;
  const root = cargoTargetRootForProject(projectRoot, { env, exists });
  if (root !== null) return join(root, isDefault ? 'main' : stackId);
  if (isDefault) return undefined;
  return join(cargoTargetBase(projectRoot, exists, env), stackId);
}

export function cargoTargetForStackLaunch({
  stackId,
  projectRoot,
  env = {},
  exists = existsSync,
}: CargoTargetForStackOptions): CargoTargetLaunch {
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
