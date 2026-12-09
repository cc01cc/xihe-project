/**
 * task-1119 — UI 冻结构建的身份戳与新鲜度判定（**唯一实现**）。
 *
 * 为什么抽到这里：`packages/xhkit/src/stack-run.mts`（frozen 启动门 + `ui-status`）与
 * `packages/xhkit/src/dev-stack.mts`（`status` 的 `uiBuild` 行）问的是**同一个问题**：
 * 「这份 dist 是不是 HEAD 构建出来的」。两处各写一遍判定就会出现两个来源两个值
 * —— 与 CP 的 build-info 分叉是同一类事故。
 *
 * 戳的位置：`<stack 目录>/ui-build.json`（**不能放 dist 里**：`vite build` 会清空 dist，
 * 放里面就无法区分「dist 被外部重建」与「戳没更新」）。
 *
 * 判定词汇（与 cpBuild 同族，新增 `absent` 区分「从未 frozen 构建」）：
 *   absent     没有戳（从未用 frozen 起过，或戳被删）
 *   stale      dist 不在 / dist mtime 与戳不符 / 戳的 commit != HEAD
 *   dirty      戳的 commit == HEAD，但构建时 packages/ui 有未提交改动
 *   unverified HEAD 读不到（无 git），无法证明
 *   fresh      commit == HEAD 且 dist 未被改动
 */
import { readFileSync, statSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';

import { shortSha } from './cp-build-info.mts';

/** 戳文件名（与 dist 并列放在栈目录里）。 */
export const UI_BUILD_STAMP = 'ui-build.json';

/**
 * @param {{projectRoot: string, logDir: string}} input `logDir` 是派生出的 `<stack>/logs`
 * @returns {string} absolute path of the stamp
 */
export function uiStampPath({ projectRoot, logDir }) {
  return resolve(projectRoot, dirname(logDir), UI_BUILD_STAMP);
}

/** @param {{projectRoot: string}} input @returns {string} absolute path of dist/index.html */
export function uiDistIndex({ projectRoot }) {
  return join(projectRoot, 'packages', 'ui', 'dist', 'index.html');
}

/** @param {string} file @returns {object|null} parsed stamp, or null when absent/unreadable */
export function readUiStamp(file, read = readFileSync) {
  try {
    const parsed = JSON.parse(read(file, 'utf8'));
    return parsed && typeof parsed === 'object' ? parsed : null;
  } catch {
    return null;
  }
}

/**
 * 纯判定：只吃三个事实，不碰文件系统。
 *
 * @param {{stamp: object|null, headCommit: string|null, distMtimeMs: number|null}} input
 * @returns {{verdict: 'absent'|'stale'|'dirty'|'unverified'|'fresh', reason: string}}
 */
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

/**
 * 读盘后判定（两个入口共用）。
 *
 * @param {{projectRoot: string, logDir: string, headCommit: string|null,
 *   stampPath?: string, distIndexPath?: string, read?: typeof readFileSync, stat?: typeof statSync}} input
 */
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

/** 人类可读一行（`dev-stack status` 与 `stack-run ui-status` 共用同一措辞）。 */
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
