import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { dirname, join, resolve } from 'node:path';

export const BUILD_INFO_RELATIVE_PATH = join('classes', 'META-INF', 'build-info.properties');

export const BUILD_INFO_KEYS = Object.freeze(['commit', 'builtAt', 'dirty']);

const CONTROL_OR_PRIVATE_USE = new RegExp('[\\p{Cc}\\p{Co}]', 'u');

export function cpTargetDir({ projectRoot, env = process.env }) {
  const raw = typeof env.XIHE_CP_TARGET_DIR === 'string' ? env.XIHE_CP_TARGET_DIR.trim() : '';
  return raw ? resolve(projectRoot, raw) : join(projectRoot, 'packages', 'control-plane', 'target');
}

export function mavenTargetDirArg(value) {
  const raw = typeof value === 'string' ? value.trim() : '';
  if (!raw) throw new Error('xihe.target.dir cannot be empty');
  if (CONTROL_OR_PRIVATE_USE.test(raw)) {
    throw new Error(`xihe.target.dir contains a control or private-use character: ${JSON.stringify(raw)}`);
  }
  const normalized = raw.replaceAll('\\', '/');
  if (!MAVEN_TARGET_DIR_PATTERN.test(normalized)) {
    throw new Error(`xihe.target.dir is not a forward-slash absolute path or a single relative segment: ${JSON.stringify(raw)}`);
  }
  return normalized;
}

const MAVEN_TARGET_DIR_PATTERN = new RegExp(
  '^(?:(?:[A-Za-z]:/|/)(?:[^\\p{C}:\\\\/]+(?:/|$))+?|(?![.])[^\\p{C}:\\\\/]+)$',
  'u',
);

export function buildInfoPath(targetDir) {
  return join(targetDir, BUILD_INFO_RELATIVE_PATH);
}

export function parseBuildInfo(text) {
  const values = new Map();
  for (const rawLine of String(text ?? '').split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith('#') || line.startsWith('!')) continue;
    const eq = line.indexOf('=');
    if (eq <= 0) continue;
    values.set(line.slice(0, eq).trim(), line.slice(eq + 1).trim());
  }
  const commit = values.get('commit');
  if (!commit) return null;
  return {
    commit,
    builtAt: values.get('builtAt') ?? '',
    dirty: values.get('dirty') === 'true',
  };
}

export function formatBuildInfo({ commit, builtAt, dirty }) {
  return (
    [
      '# written by packages/xhkit/src/stack-run.mts after compiling the CP tree.',
      `commit=${commit}`,
      `builtAt=${builtAt}`,
      `dirty=${dirty ? 'true' : 'false'}`,
    ].join('\n') + '\n'
  );
}

export function readBuildInfo(targetDir, read = readFileSync) {
  const file = buildInfoPath(targetDir);
  try {
    return { file, info: parseBuildInfo(read(file, 'utf8')) };
  } catch {
    return { file, info: null };
  }
}

export function writeBuildInfo({ targetDir, commit, builtAt = new Date().toISOString(), dirty = false }) {
  const file = buildInfoPath(targetDir);
  mkdirSync(dirname(file), { recursive: true });
  writeFileSync(file, formatBuildInfo({ commit, builtAt, dirty }), 'utf8');
  return file;
}

export function shortSha(sha, length = 12) {
  const text = typeof sha === 'string' ? sha.trim() : '';
  return text.length > length ? text.slice(0, length) : text;
}

export function gitHead({ cwd, run = spawnSync }) {
  const rev = run('git', ['rev-parse', 'HEAD'], { cwd, encoding: 'utf8' });
  const commit = rev.status === 0 ? String(rev.stdout ?? '').trim() : '';
  if (!commit) {
    return { commit: null, dirty: false, error: String(rev.stderr ?? '').trim() || 'git rev-parse HEAD failed' };
  }
  const status = run('git', ['status', '--porcelain', '--', 'packages/control-plane'], {
    cwd,
    encoding: 'utf8',
  });
  return { commit, dirty: status.status === 0 && String(status.stdout ?? '').trim() !== '', error: null };
}

export function sameCommit(head, recorded) {
  const left = typeof head === 'string' ? head.trim().toLowerCase() : '';
  const right = typeof recorded === 'string' ? recorded.trim().toLowerCase() : '';
  if (!left || !right) return false;
  if (left === right) return true;
  const shorter = left.length <= right.length ? left : right;
  const longer = left.length <= right.length ? right : left;
  return shorter.length >= 7 && longer.startsWith(shorter);
}

export function evaluateCpFreshness({ targetDir, headCommit, read = readFileSync }) {
  const { file, info } = readBuildInfo(targetDir, read);
  const head = typeof headCommit === 'string' && headCommit.trim() ? headCommit.trim() : null;
  if (!info) {
    return {
      status: 'missing',
      fresh: false,
      file,
      fileCommit: null,
      builtAt: null,
      dirty: null,
      reason: 'no build-info stamp (classes were not built by the freshness-aware launcher)',
    };
  }
  if (!head) {
    return {
      status: 'unverified',
      fresh: false,
      file,
      fileCommit: info.commit,
      builtAt: info.builtAt,
      dirty: info.dirty,
      reason: 'HEAD is unknown (git rev-parse failed); cannot prove freshness',
    };
  }
  const commitMatch = sameCommit(head, info.commit);
  const dirty = info.dirty === true;
  const fresh = commitMatch && !dirty;
  const status = !commitMatch ? 'stale' : dirty ? 'dirty' : 'fresh';
  return {
    status,
    fresh,
    file,
    fileCommit: info.commit,
    builtAt: info.builtAt,
    dirty: info.dirty,
    reason: !commitMatch
      ? 'stamped commit != HEAD'
      : dirty
        ? 'stamped commit == HEAD but the stamp says the tree was dirty at build time'
        : 'stamped commit == HEAD',
  };
}

export function commitDistance({ cwd, from, to, run = spawnSync }) {
  const base = typeof from === 'string' ? from.trim() : '';
  const head = typeof to === 'string' ? to.trim() : '';
  if (!base || !head) return null;
  if (base === head) return 0;
  const result = run('git', ['rev-list', '--count', `${base}..${head}`], { cwd, encoding: 'utf8' });
  if (result.status !== 0) return null;
  const count = Number.parseInt(String(result.stdout ?? '').trim(), 10);
  return Number.isInteger(count) && count >= 0 ? count : null;
}

export function cpBuildStatus({ targetDir, headCommit, cwd, run = spawnSync, targetDirSource = 'derived' }) {
  const verdict = evaluateCpFreshness({ targetDir, headCommit });
  const head = typeof headCommit === 'string' && headCommit.trim() ? headCommit.trim() : null;
  return {
    targetDir,
    targetDirSource,
    file: verdict.file,
    runningCommit: verdict.fileCommit,
    headCommit: head,
    behind: commitDistance({ cwd, from: verdict.fileCommit, to: head, run }),
    stale: verdict.status === 'stale' || verdict.status === 'missing',
    verdict: verdict.status,
    builtAt: verdict.builtAt,
    dirty: verdict.dirty,
  };
}

export function externalCpBuildCheck({ targetDir, expectedCommit, headCommit }) {
  const declared = typeof expectedCommit === 'string' ? expectedCommit.trim().toLowerCase() : '';
  const head = typeof headCommit === 'string' && headCommit.trim() ? headCommit.trim().toLowerCase() : '';
  const expected = declared || head || null;
  const { file, info } = readBuildInfo(targetDir);
  if (!expected) {
    return {
      ok: false,
      verdict: 'unverified',
      expectedCommit: null,
      runningCommit: info?.commit ?? null,
      message:
        'cannot determine the expected CP commit (no XIHE_E2E_EXPECT_CP_COMMIT and git HEAD is unknown)'
        + ` — build-info: ${file}`,
    };
  }
  if (!info) {
    return {
      ok: false,
      verdict: 'missing',
      expectedCommit: expected,
      runningCommit: null,
      message:
        `no CP build-info at ${file}; the running CP cannot prove it was built from ${shortSha(expected)}.`
        + ' Rebuild and restart CP first: `mise run dev:cp` (or `node packages/xhkit/src/stack-run.mts cp`)',
    };
  }
  const commitMatch = sameCommit(expected, info.commit);
  const dirty = info.dirty === true;
  const ok = commitMatch && !dirty;
  return {
    ok,
    verdict: !commitMatch ? 'stale' : dirty ? 'dirty' : 'fresh',
    expectedCommit: expected,
    runningCommit: info.commit,
    message: ok
      ? `CP build commit ${shortSha(info.commit)} matches expected ${shortSha(expected)} (clean)`
      : dirty
        ? `CP build commit ${shortSha(info.commit)} matches expected ${shortSha(expected)} but the`
          + ' stamp says the tree was dirty at build time; the running CP may contain uncommitted code.'
          + ' Rebuild from a clean tree and restart CP first:'
          + ' `mise run dev:cp` (or `node packages/xhkit/src/stack-run.mts cp`)'
          + ` — stamp: ${file}`
        : `CP build commit ${shortSha(info.commit)} does not match expected ${shortSha(expected)};`
          + ' the running CP was built from a different commit. Rebuild and restart CP first:'
          + ' `mise run dev:cp` (or `node packages/xhkit/src/stack-run.mts cp`)'
          + ` — stamp: ${file}`,
  };
}
