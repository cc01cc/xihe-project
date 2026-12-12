import { readFileSync, statSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';

import { shortSha } from './cp-build-info.mts';

export const UI_BUILD_STAMP = 'ui-build.json';

export function uiStampPath({ projectRoot, logDir }) {
  return resolve(projectRoot, dirname(logDir), UI_BUILD_STAMP);
}

export function uiDistIndex({ projectRoot }) {
  return join(projectRoot, 'packages', 'ui', 'dist', 'index.html');
}

export function readUiStamp(file, read = readFileSync) {
  try {
    const parsed = JSON.parse(read(file, 'utf8'));
    return parsed && typeof parsed === 'object' ? parsed : null;
  } catch {
    return null;
  }
}

export function evaluateUiBuild({ stamp, headCommit, distMtimeMs }) {
  if (!stamp) {
    return { verdict: 'absent', reason: 'no ui-build stamp (this stack was never started in frozen mode)' };
  }
  if (distMtimeMs === null || distMtimeMs === undefined) {
    return { verdict: 'stale', reason: 'dist/index.html is missing (the stamped build is gone)' };
  }
  if (Number(stamp.distMtimeMs) !== Number(distMtimeMs)) {
    return { verdict: 'stale', reason: 'dist mtime != stamped mtime (dist was rebuilt outside the launcher)' };
  }
  const head = typeof headCommit === 'string' && headCommit.trim() ? headCommit.trim() : null;
  if (!head) {
    return { verdict: 'unverified', reason: 'HEAD is unknown (git rev-parse failed); cannot prove freshness' };
  }
  if (typeof stamp.commit !== 'string' || stamp.commit.trim() !== head) {
    return { verdict: 'stale', reason: 'stamped commit != HEAD' };
  }
  if (stamp.dirty === true) {
    return { verdict: 'dirty', reason: 'stamped commit == HEAD but packages/ui was dirty at build time' };
  }
  return { verdict: 'fresh', reason: 'stamped commit == HEAD and dist unchanged' };
}

export function readUiBuild({
  projectRoot,
  logDir,
  headCommit,
  stampPath = uiStampPath({ projectRoot, logDir }),
  distIndexPath = uiDistIndex({ projectRoot }),
  read = readFileSync,
  stat = statSync,
}) {
  const stamp = readUiStamp(stampPath, read);
  let distMtimeMs = null;
  try {
    distMtimeMs = stat(distIndexPath).mtimeMs;
  } catch {
    distMtimeMs = null;
  }
  const { verdict, reason } = evaluateUiBuild({ stamp, headCommit, distMtimeMs });
  return {
    stampFile: stampPath,
    stamp,
    commit: stamp?.commit ?? null,
    builtAt: stamp?.builtAt ?? null,
    dirty: stamp?.dirty ?? null,
    distDir: join(projectRoot, 'packages', 'ui', 'dist'),
    distMtimeMs,
    headCommit: headCommit ?? null,
    verdict,
    reason,
  };
}

export function formatUiBuild(row) {
  return (
    `commit=${shortSha(row.commit) || '(none)'}`
    + ` head=${shortSha(row.headCommit) || '(unknown)'}`
    + ` verdict=${row.verdict}`
    + ` built=${row.builtAt || '(none)'}`
    + ` dirty=${row.dirty === null ? '?' : row.dirty}`
    + ` distMtimeMs=${row.distMtimeMs ?? '(none)'}`
  );
}
