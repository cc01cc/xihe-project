import {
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
import { randomUUID } from 'node:crypto';
import { dirname, join, resolve } from 'node:path';

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;

/**
 * The dev-stack instance identity is a UUID, not the lease's human-readable
 * `host@checkout` string. One file per stack means restart and parallel-stack
 * isolation are both facts on disk, not a value invented at each process start.
 */
export function stackInstanceIdPath(projectRoot, stackId) {
  const index = String(stackId ?? '').replace(/^stack-/, '');
  if (!/^\d+$/.test(index)) {
    throw new Error(`invalid stack id for instance identity: ${JSON.stringify(stackId)}`);
  }
  return resolve(projectRoot, '.xihe-stacks', index, 'instance-id');
}

function requireUuid(value, source) {
  const text = String(value ?? '').trim();
  if (!UUID_RE.test(text)) {
    throw new Error(`${source} must be a canonical lowercase UUID`);
  }
  return text;
}

function readIdentity(file) {
  return requireUuid(readFileSync(file, 'utf8'), file);
}

function writeIdentityAtomic(file, instanceId) {
  mkdirSync(dirname(file), { recursive: true });
  const tmp = `${file}.tmp-${process.pid}`;
  const fd = openSync(tmp, 'w');
  try {
    writeFileSync(fd, `${instanceId}\n`, 'utf8');
    fsyncSync(fd);
  } finally {
    closeSync(fd);
  }
  try {
    renameSync(tmp, file);
  } catch (error) {
    rmSync(tmp, { force: true });
    throw error;
  }
}

/**
 * Resolve the UUID for one stack.
 *
 * Priority is deliberately file-first: an existing file is the stack identity
 * and an environment value that disagrees with it is an error, never an
 * implicit override. If neither exists, an explicit valid environment value is
 * persisted; otherwise a UUID is generated and persisted before the child
 * environment is built.
 */
export function resolveStackInstanceId({ projectRoot, stackId, env = process.env } = {}) {
  const file = stackInstanceIdPath(projectRoot, stackId);
  const configured = env.XIHE_INSTANCE_ID;
  let existing = null;
  try {
    existing = readIdentity(file);
  } catch (error) {
    if (error?.code !== 'ENOENT') throw error;
  }

  if (existing !== null) {
    if (configured !== undefined && String(configured).trim() !== existing) {
      throw new Error(
        `XIHE_INSTANCE_ID conflicts with ${file}; refusing to run with two identities`,
      );
    }
    return existing;
  }

  const instanceId = configured === undefined
    ? randomUUID()
    : requireUuid(configured, 'XIHE_INSTANCE_ID');
  try {
    writeIdentityAtomic(file, instanceId);
    return instanceId;
  } catch (error) {
    // Two first-start processes can race. The file, once present, is the winner;
    // a different generated value is not silently adopted.
    if (existsSync(file)) {
      const winner = readIdentity(file);
      if (winner === instanceId) return winner;
    }
    throw error;
  }
}

export function isCanonicalInstanceId(value) {
  return UUID_RE.test(String(value ?? '').trim());
}
