import { mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';

import { shortSha } from './cp-build-info.mts';

export const DEFAULT_CP_BUILD_ROOT_WIN = 'C:/xihe-build/cp';
export const DEFAULT_CP_BUILD_ROOT_POSIX_NAME = 'xihe-cp-build';

export const POINTER_FILE = '.current';

export const DIRTY_SUFFIX = '-dirty';

export const DEFAULT_KEEP = 3;

const SLOT_PATTERN = /^[0-9a-f]{12}(-dirty)?$/iu;
const STACK_PATTERN = /^stack-\d+$/u;

function normalizePathForCompare(path) {
    return resolve(String(path)).replace(/\\/gu, '/').toLowerCase();
}

function trimmed(value) {
    return typeof value === 'string' ? value.trim() : '';
}

export function cpBuildRoot({ env = process.env, platform = process.platform } = {}) {
    const override = trimmed(env.XIHE_CP_BUILD_ROOT);
    if (override) return resolve(override);
    return platform === 'win32'
        ? resolve(DEFAULT_CP_BUILD_ROOT_WIN)
        : join(tmpdir(), DEFAULT_CP_BUILD_ROOT_POSIX_NAME);
}

export function cpBuildSlot({ commit, dirty = false } = {}) {
    const sha = shortSha(trimmed(commit)).toLowerCase();
    if (sha.length < 7) return null;
    return `${sha}${dirty ? DIRTY_SUFFIX : ''}`;
}

export function resolveCpTargetDir({ stackId, env = process.env, commit, dirty = false, platform }) {
    const override = trimmed(env.XIHE_CP_TARGET_DIR);
    const root = cpBuildRoot({ env, platform });
    if (override) {
        return { targetDir: resolve(override), source: 'env', root, slot: null, reason: 'XIHE_CP_TARGET_DIR override' };
    }
    const slot = cpBuildSlot({ commit, dirty });
    if (!slot) {
        return {
            targetDir: null,
            source: 'unresolved',
            root,
            slot: null,
            reason: 'cannot derive a build slot without a HEAD commit (not a git checkout?)',
        };
    }
    return { targetDir: join(root, stackId, slot), source: 'derived', root, slot };
}

export function pointerPath({ root, stackId }) {
    return join(root, stackId, POINTER_FILE);
}

export function readPointer({ root, stackId }, read = readFileSync) {
    const file = pointerPath({ root, stackId });
    try {
        const parsed = JSON.parse(read(file, 'utf8'));
        return parsed && typeof parsed.targetDir === 'string' && parsed.targetDir ? parsed : null;
    } catch {
        return null;
    }
}

export function writePointer({ root, stackId, pointer }) {
    const file = pointerPath({ root, stackId });
    mkdirSync(dirname(file), { recursive: true });
    writeFileSync(file, `${JSON.stringify({ stackId, ...pointer }, null, 2)}\n`, 'utf8');
    return file;
}

export function sameTargetDir(candidate, target) {
    if (!trimmed(candidate) || !trimmed(target)) return false;
    return normalizePathForCompare(candidate) === normalizePathForCompare(target);
}

export function scanStackBuilds({ root, stackId }, io = {}) {
    const readdir = io.readdir ?? readdirSync;
    const stat = io.stat ?? statSync;
    const dir = join(root, stackId);
    let names;
    try {
        names = readdir(dir);
    } catch {
        return [];
    }
    const entries = [];
    for (const name of names) {
        if (!SLOT_PATTERN.test(name)) continue;
        const path = join(dir, name);
        try {
            if (!stat(path).isDirectory()) continue;
            entries.push({ name, path, mtimeMs: stat(path).mtimeMs });
        } catch {
        }
    }
    return entries.sort((left, right) => right.mtimeMs - left.mtimeMs);
}

export function selectPrunable({ entries = [], keep = DEFAULT_KEEP, keepPath = null } = {}) {
    const keepCount = Number.isInteger(keep) && keep >= 0 ? keep : DEFAULT_KEEP;
    const pinned = trimmed(keepPath) ? normalizePathForCompare(keepPath) : null;
    const candidates = entries
        .filter((entry) => entry && typeof entry.name === 'string' && SLOT_PATTERN.test(entry.name))
        .filter((entry) => !pinned || !entry.path || normalizePathForCompare(entry.path) !== pinned)
        .sort((left, right) => (right.mtimeMs ?? 0) - (left.mtimeMs ?? 0));
    const kept = candidates.slice(0, keepCount);
    const pruned = candidates.slice(keepCount);
    return {
        kept: kept.map((entry) => entry.name),
        pruned: pruned.map((entry) => entry.name),
        prunedPaths: pruned.map((entry) => entry.path ?? entry.name),
    };
}

export function listStacksUnderRoot({ root }, io = {}) {
    const readdir = io.readdir ?? readdirSync;
    let names;
    try {
        names = readdir(root);
    } catch {
        return [];
    }
    return names.filter((name) => STACK_PATTERN.test(name)).sort();
}

export function resolveBuildTargetForStack({
    root,
    stackId,
    env = process.env,
    commit,
    dirty = false,
}) {
    const pointer = readPointer({ root, stackId });
    if (pointer && typeof pointer.targetDir === 'string' && pointer.targetDir) {
        return { targetDir: pointer.targetDir, source: 'pointer', root, pointer };
    }
    const entries = scanStackBuilds({ root, stackId });
    if (entries.length > 0) {
        return { targetDir: entries[0].path, source: 'newest', root, pointer: null };
    }
    const override = trimmed(env.XIHE_CP_TARGET_DIR);
    if (override) {
        return { targetDir: resolve(override), source: 'env', root, pointer: null };
    }
    const slot = cpBuildSlot({ commit, dirty });
    return {
        targetDir: slot ? join(root, stackId, slot) : null,
        source: 'derived',
        root,
        pointer: null,
    };
}
