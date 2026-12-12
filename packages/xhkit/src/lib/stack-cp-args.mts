
export const CP_NO_REBUILD_FLAG = '--cp-no-rebuild';

export const CP_NO_REBUILD_ENV = 'XIHE_STACK_CP_NO_REBUILD';

export const STACK_RUN_NO_REBUILD_ARG = '--no-rebuild';

const FALSEY = new Set(['', '0', 'false', 'no', 'off']);

export function resolveCpNoRebuild({ flag = false, env = {} } = {}) {
    const raw = env?.[CP_NO_REBUILD_ENV];
    const fromEnv = typeof raw === 'string' && !FALSEY.has(raw.trim().toLowerCase());
    if (flag && fromEnv) {
        throw new Error(
            `${CP_NO_REBUILD_FLAG} 与 ${CP_NO_REBUILD_ENV}=${JSON.stringify(raw)} 同时给出：` +
                '只允许一个来源生效（避免两处各说一半）',
        );
    }
    if (flag) return { active: true, source: 'flag' };
    if (fromEnv) return { active: true, source: 'env' };
    return { active: false, source: null };
}

export function serviceArgs({ stackRun, service, noRebuild = false }) {
    const args = [stackRun, service];
    if (noRebuild && service === 'cp') args.push(STACK_RUN_NO_REBUILD_ARG);
    return args;
}

export function describeCpNoRebuild(state) {
    return state.active
        ? `cp 子进程跳过重建（来源 ${state.source}）—— 反证用，正常起栈不要带`
        : 'cp 子进程按默认策略（verdict 非 fresh 会重建）';
}
