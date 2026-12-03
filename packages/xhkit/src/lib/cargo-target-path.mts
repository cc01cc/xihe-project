import { posix } from 'node:path';

const WINDOWS_DRIVE_PATH = /^([A-Za-z]):[\\/](.*)$/;

/**
 * Convert an absolute Windows drive path to the WSL mount path.
 *
 * This is deliberately syntactic: it does not check whether the drive is mounted.
 * Cargo only needs a Linux-absolute path, and WSL exposes every mounted Windows
 * drive under `/mnt/<drive>`.
 *
 * Returns `null` for relative paths, drive-relative paths (`H:foo`), and UNC paths.
 * Already-absolute POSIX paths are normalized and returned unchanged.
 */
export function windowsDrivePathToWsl(value: string): string | null {
  const raw = value.trim();
  if (raw === '') return null;
  if (raw.startsWith('/')) return posix.normalize(raw);

  const match = WINDOWS_DRIVE_PATH.exec(raw);
  if (!match) return null;

  const drive = match[1].toLowerCase();
  const rest = match[2].replaceAll('\\', '/');
  return posix.normalize(rest === '' ? `/mnt/${drive}` : `/mnt/${drive}/${rest}`);
}

/**
 * WSL sets both variables for processes launched by `wsl.exe`. Requiring at least
 * one avoids treating a native Linux host as WSL and rewriting valid Linux paths.
 */
export function isWslRuntime({
  platform = process.platform,
  env = process.env,
}: {
  platform?: NodeJS.Platform;
  env?: Record<string, string | undefined>;
} = {}): boolean {
  if (platform !== 'linux') return false;
  return Boolean(env.WSL_DISTRO_NAME?.trim() || env.WSL_INTEROP?.trim());
}

/**
 * Normalize the two Cargo roots the repository owns before they reach Cargo.
 *
 * Windows drive paths inherited from a Windows shell are the pollution source:
 * Linux Cargo treats `H:/...` as relative and creates `A03-xihe/H:/...`. Only
 * drive paths are rewritten; relative `CARGO_TARGET_DIR` values keep Cargo's
 * existing cwd-relative semantics.
 */
export function normalizeCargoTargetEnv({
  env = process.env,
  platform = process.platform,
  wsl = undefined,
}: {
  env?: Record<string, string | undefined>;
  platform?: NodeJS.Platform;
  wsl?: boolean;
} = {}): Record<string, string | undefined> {
  const next = { ...env };
  const inWsl = wsl ?? isWslRuntime({ platform, env: next });
  if (!inWsl) return next;

  for (const key of ['XH_CARGO_TARGET_ROOT', 'CARGO_TARGET_DIR'] as const) {
    const value = next[key];
    if (typeof value !== 'string' || value.trim() === '') continue;
    const trimmed = value.trim();
    if (!/^[A-Za-z]:/.test(trimmed) && !trimmed.startsWith('\\\\')) continue;

    const converted = windowsDrivePathToWsl(value);
    if (converted === null) {
      throw new Error(
        `${key} is not a convertible absolute Windows drive path (drive-relative and UNC paths are rejected): ${value}`,
      );
    }
    next[key] = converted;
  }

  return next;
}
