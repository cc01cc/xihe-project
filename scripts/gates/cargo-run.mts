#!/usr/bin/env node
import { spawnSync } from 'node:child_process';

import { normalizeCargoTargetEnv } from '../lib/cargo-target-path.mts';
import { DEFAULT_STACK_ID } from '../lib/stack-ports.mts';
import { cargoTargetForStack } from '../lib/stack-cargo-target.mts';
import { A03_ROOT } from "../paths.mts";

const projectRoot = A03_ROOT;

/** 把抛出的任意值收窄成可打印的错误信息。 */
function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}
const args = process.argv.slice(2);

if (args.length === 0) {
  console.error('usage: node scripts/gates/cargo-run.mts <cargo args…>');
  process.exit(2);
}

let env: Record<string, string | undefined>;
try {
  env = normalizeCargoTargetEnv({ env: process.env });
} catch (err) {
  console.error(`error: ${errorMessage(err)}`);
  process.exit(2);
}
let target: string | undefined;
try {
  target = cargoTargetForStack({ stackId: DEFAULT_STACK_ID, projectRoot, env });
} catch (err) {
  console.error(`error: ${errorMessage(err)}`);
  process.exit(2);
}

const alreadySet = typeof env.CARGO_TARGET_DIR === 'string' && env.CARGO_TARGET_DIR.trim() !== '';
if (!alreadySet && typeof target === 'string' && target !== '') env.CARGO_TARGET_DIR = target;

const result = spawnSync('cargo', args, { stdio: 'inherit', env, windowsHide: true });
if (result.error) {
  console.error(`error: failed to spawn cargo: ${result.error.message}`);
  const spawnErrorCode = 'code' in result.error ? result.error.code : undefined;
  process.exit(spawnErrorCode === 'ENOENT' ? 127 : 1);
}
process.exit(typeof result.status === 'number' ? result.status : 1);
