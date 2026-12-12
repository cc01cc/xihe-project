import { cpBuildRoot, resolveBuildTargetForStack } from './cp-build-dir.mts';
import { cpBuildStatus, cpTargetDir, gitHead, readBuildInfo, shortSha } from './cp-build-info.mts';

export const BUILD_COMMIT_ENV = 'XIHE_BUILD_COMMIT';

const SHA_RE = /^[0-9a-f]{7,40}$/i;

export function unknownBuildCommit(reason, file = null) {
    return {
        value: '',
        status: 'unknown',
        commit: null,
        sha: null,
        reason,
        builtAt: '',
        dirty: null,
        file,
    };
}

export function resolveBuildCommit({ targetDir, read = readBuildInfo } = {}) {
    if (typeof targetDir !== 'string' || targetDir.trim() === '') return unknownBuildCommit('no-target-dir');

    let file = null;
    let info = null;
    try {
        const result = read(targetDir);
        file = result?.file ?? null;
        info = result?.info ?? null;
    } catch {
        return unknownBuildCommit('unreadable', file);
    }

    if (!info) return unknownBuildCommit('missing-build-info', file);

    const commit = typeof info.commit === 'string' ? info.commit.trim() : '';
    if (!SHA_RE.test(commit)) return unknownBuildCommit('invalid-commit', file);

    return {
        value: commit,
        status: 'ok',
        commit,
        sha: shortSha(commit),
        reason: null,
        builtAt: typeof info.builtAt === 'string' ? info.builtAt : '',
        dirty: info.dirty === true,
        file,
    };
}

export function buildCommitForBoot({ cpBuild, resolve = resolveBuildCommit } = {}) {
    const verdict = typeof cpBuild?.verdict === 'string' && cpBuild.verdict !== ''
        ? cpBuild.verdict
        : 'unverified';
    if (verdict !== 'fresh') return unknownBuildCommit(`cp-build-${verdict}`, cpBuild?.file ?? null);
    return resolve({ targetDir: cpBuild?.targetDir });
}

export function cpBuildForStack({ projectRoot, stackId, env = process.env, root = null }) {
    const head = gitHead({ cwd: projectRoot });
    const target = resolveBuildTargetForStack({
        root: typeof root === 'string' && root !== '' ? root : cpBuildRoot({ env }),
        stackId,
        env,
        commit: head.commit,
        dirty: head.dirty,
    });
    return cpBuildStatus({
        targetDir: target.targetDir ?? cpTargetDir({ projectRoot, env }),
        headCommit: head.commit,
        cwd: projectRoot,
        targetDirSource: target.source,
    });
}

export function buildCommitEnv(state) {
    return { [BUILD_COMMIT_ENV]: typeof state?.value === 'string' ? state.value : '' };
}

export function describeBuildCommit(state) {
    const status = state?.status ?? 'unknown';
    const shown = status === 'ok' ? state?.sha ?? shortSha(String(state?.value ?? '')) : '(none)';
    const reason = state?.reason ? ` reason=${state.reason}` : '';
    return `commit=${shown} status=${status}${reason}`;
}
