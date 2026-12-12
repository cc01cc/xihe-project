#!/usr/bin/env node
import { spawnSync } from 'node:child_process';

import { normalizeCargoTargetEnv } from '../lib/cargo-target-path.mts';
import { DEFAULT_STACK_ID } from '../lib/stack-ports.mts';
import { cargoTargetForStack } from '../lib/stack-cargo-target.mts';
import { A03_ROOT } from "../paths.mts";

const projectRoot = A03_ROOT;
const args = process.argv.slice(2);

if (args.length === 0) {
  console.error('usage: node packages/xhkit/src/gates/cargo-run.mts <cargo args…>');
  process.exit(2);
}

let env: Record<string, string | undefined>;
try {
  env = normalizeCargoTargetEnv({ env: process.env });
} catch (err) {
  console.error(`error: ${err.message}`);
  process.exit(2);
}
let target;
try {
  target = cargoTargetForStack({ stackId: DEFAULT_STACK_ID, projectRoot, env });
} catch (err) {
  console.error(`error: ${err.message}`);
  process.exit(2);
}

const alreadySet = typeof env.CARGO_TARGET_DIR === 'string' && env.CARGO_TARGET_DIR.trim() !== '';
if (!alreadySet && typeof target === 'string' && target !== '') env.CARGO_TARGET_DIR = target;

const result = spawnSync('cargo', args, { stdio: 'inherit', env, windowsHide: true });
if (result.error) {
  console.error(`error: failed to spawn cargo: ${result.error.message}`);
  process.exit(result.error.code === 'ENOENT' ? 127 : 1);
}
process.exit(typeof result.status === 'number' ? result.status : 1);
