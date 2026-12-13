import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const SEMVER_RE = /^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?$/;

export function parseJsonVersionText(text: string, relPath = 'manifest') {
  const value = JSON.parse(text).version;
  if (typeof value !== 'string') throw new Error(`${relPath}: version is not a string`);
  return value;
}

export function parseTomlVersionText(text: string, relPath = 'manifest') {
  const line = text
    .split(/\r?\n/)
    .find((candidate) => /^version\s*=\s*"[^"]+"/.test(candidate.trim()));
  if (!line) throw new Error(`${relPath}: version field not found`);
  const match = line.trim().match(/^version\s*=\s*"([^"]+)"/);
  if (!match) throw new Error(`${relPath}: version field not found`);
  return match[1];
}

export function parsePomVersionText(text: string, relPath = 'manifest') {
  const match = text.match(
    /<artifactId>control-plane<\/artifactId>\s*<version>([^<]+)<\/version>/,
  );
  if (!match) throw new Error(`${relPath}: control-plane <version> not found`);
  return match[1].trim();
}

export const CLI_VERSION_LABEL = 'development checkout';

const projectRoot = fileURLToPath(new URL('../../', import.meta.url));

export const VERSION_MANIFESTS = [
  { name: 'ui', manifest: 'packages/ui/package.json', parse: parseJsonVersionText },
  { name: 'cp', manifest: 'packages/control-plane/pom.xml', parse: parsePomVersionText },
  { name: 'agent', manifest: 'packages/agent/pyproject.toml', parse: parseTomlVersionText },
  { name: 'runtime', manifest: 'packages/runtime/Cargo.toml', parse: parseTomlVersionText },
];

function classifyReadError(error) {
  if (error?.code === 'ENOENT') return 'MANIFEST_MISSING';
  if (error?.code === 'EACCES' || error?.code === 'EPERM') return 'MANIFEST_UNREADABLE';
  return 'MANIFEST_INVALID';
}

function safeErrorMessage(error) {
  const code = typeof error?.code === 'string' ? error.code : '';
  const message = typeof error?.message === 'string' ? error.message.split(/\r?\n/, 1)[0] : 'unknown error';
  return `${code ? `${code}: ` : ''}${message}`.slice(0, 200);
}

export function readModuleVersions({ root = projectRoot, fsImpl = fs }: any = {}) {
  return VERSION_MANIFESTS.map(({ name, manifest, parse }) => {
    try {
      const text = fsImpl.readFileSync(path.join(root, manifest), 'utf8');
      const version = parse(text, manifest);
      return { name, manifest, version };
    } catch (error) {
      return {
        name,
        manifest,
        error: { code: classifyReadError(error), message: safeErrorMessage(error) },
      };
    }
  });
}

export function runVersion({ check = false, root = projectRoot, fsImpl = fs }: any = {}) {
  const modules = readModuleVersions({ root, fsImpl });
  const manifestsOk = modules.every((module) => typeof module.version === 'string');
  const data: any = {
    version: CLI_VERSION_LABEL,
    ok: manifestsOk,
    modules,
  };
  let exitCode = manifestsOk ? 0 : 1;
  if (check) {
    const failures: string[] = [];
    const checks: string[] = [];
    for (const mod of modules) {
      if (typeof mod.version !== 'string') {
        failures.push(`${mod.name}: ${mod.error?.message ?? 'missing version'}`);
      } else if (!SEMVER_RE.test(mod.version)) {
        failures.push(`${mod.name}: ${mod.manifest} version "${mod.version}" is not semver`);
      } else {
        checks.push(`${mod.name}: ${mod.version} (${mod.manifest})`);
      }
    }
    const ok = failures.length === 0;
    data.check = {
      ok,
      failureCount: failures.length,
      checkCount: checks.length,
      failures,
    };
    if (!ok) exitCode = 1;
  }
  return { exitCode, data };
}
