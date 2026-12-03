import assert from 'node:assert/strict';
import { test } from 'node:test';

import {
  isWslRuntime,
  normalizeCargoTargetEnv,
  windowsDrivePathToWsl,
} from './cargo-target-path.mts';

test('Windows drive paths convert to explicit WSL mount paths', () => {
  assert.equal(
    windowsDrivePathToWsl('H:/zeolib/cargo-target/main'),
    '/mnt/h/zeolib/cargo-target/main',
  );
  assert.equal(
    windowsDrivePathToWsl('h:\\zeolib\\cargo-target\\main'),
    '/mnt/h/zeolib/cargo-target/main',
  );
  assert.equal(windowsDrivePathToWsl('H:/'), '/mnt/h');
  assert.equal(windowsDrivePathToWsl('H:/Cargo Target/main'), '/mnt/h/Cargo Target/main');
});

test('already-POSIX paths are normalized and relative/UNC paths are rejected', () => {
  assert.equal(windowsDrivePathToWsl('/mnt/h//zeolib/./cargo-target/main'), '/mnt/h/zeolib/cargo-target/main');
  assert.equal(windowsDrivePathToWsl('H:relative'), null);
  assert.equal(windowsDrivePathToWsl('relative/cargo-target'), null);
  assert.equal(windowsDrivePathToWsl('\\\\server\\share\\cargo-target'), null);
});

test('WSL detection requires Linux plus a WSL marker', () => {
  assert.equal(isWslRuntime({ platform: 'linux', env: { WSL_DISTRO_NAME: 'Ubuntu' } }), true);
  assert.equal(isWslRuntime({ platform: 'linux', env: { WSL_INTEROP: '/run/WSL/1_interop' } }), true);
  assert.equal(isWslRuntime({ platform: 'linux', env: {} }), false);
  assert.equal(isWslRuntime({ platform: 'win32', env: { WSL_DISTRO_NAME: 'Ubuntu' } }), false);
});

test('WSL normalization converts Cargo roots without mutating the input env', () => {
  const env = {
    XH_CARGO_TARGET_ROOT: 'H:\\zeolib\\cargo-target',
    CARGO_TARGET_DIR: 'H:/zeolib/cargo-target/main',
    KEEP_ME: 'yes',
  };
  const normalized = normalizeCargoTargetEnv({
    env,
    platform: 'linux',
    wsl: true,
  });

  assert.equal(normalized.XH_CARGO_TARGET_ROOT, '/mnt/h/zeolib/cargo-target');
  assert.equal(normalized.CARGO_TARGET_DIR, '/mnt/h/zeolib/cargo-target/main');
  assert.equal(normalized.KEEP_ME, 'yes');
  assert.equal(env.CARGO_TARGET_DIR, 'H:/zeolib/cargo-target/main');
});

test('Windows and native Linux keep their env unchanged', () => {
  const env = { CARGO_TARGET_DIR: 'H:\\zeolib\\cargo-target\\main' };
  assert.deepEqual(normalizeCargoTargetEnv({ env, platform: 'win32', wsl: false }), env);
  assert.deepEqual(normalizeCargoTargetEnv({ env, platform: 'linux', wsl: false }), env);
});

test('relative CARGO_TARGET_DIR values remain relative', () => {
  const normalized = normalizeCargoTargetEnv({
    env: { CARGO_TARGET_DIR: '../target' },
    platform: 'linux',
    wsl: true,
  });
  assert.equal(normalized.CARGO_TARGET_DIR, '../target');
});

test('drive-relative and UNC Cargo roots fail instead of becoming POSIX-relative paths', () => {
  for (const value of ['H:relative', '\\\\server\\share\\cargo-target']) {
    assert.throws(
      () =>
        normalizeCargoTargetEnv({
          env: { CARGO_TARGET_DIR: value },
          platform: 'linux',
          wsl: true,
        }),
      /not a convertible absolute Windows drive path/,
    );
  }
});
