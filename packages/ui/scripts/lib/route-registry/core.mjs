/**
 * route registry 检查的入口收集、分类与契约/基路径判定。
 *
 * <p>由 `check-route-registry.mjs` 拆分而来。
 */
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

export const HERE = resolve(dirname(fileURLToPath(import.meta.url)), "..", "..");
export const DEFAULT_UI_DIR = resolve(HERE, "..");

export const EXIT = Object.freeze({ PASS: 0, FAIL: 1, BAD_INPUT: 2 });

/** 死链原因码（打印与断言都用它，避免"看了半天不知道哪条判据红"）。 */
export const REASON = Object.freeze({
    NO_NAME: "no-name",
    UNNAMED_MATCH: "unnamed-match",
    REDIRECT: "redirect",
    PATH_CHANGED: "path-changed",
    DEFAULT_MISMATCH: "default-mismatch",
    DEFAULT_TARGET: "default-target",
    ENTRY_CONTRACT: "entry-contract",
    ENTRY_TARGET: "entry-target",
});

/**
 * 全局导航真正会 `router.push()` 的路径：模块落地页 + 每个二级项。
 *
 * **口径**：`basePath` 不在此列（见文件头）；`items[].path` 必须在此列 —— 二级菜单项
 * 是用户直接点击的对象，漏一项就是一条死链。
 */
export function collectEntries(globalModules) {
    return globalModules.flatMap((module) => {
        const behavior = module.entryFromHome ? "default-landing" : "direct";
        return [
            { module: module.id, kind: "module.path", path: module.path, behavior },
            ...(module.entryFromHome?.targets ?? []).map((path, index) => ({
                module: module.id,
                kind: `entryFromHome.targets[${index}]`,
                path,
                behavior: "direct",
            })),
            ...module.items.map((item, index) => ({
                module: module.id,
                kind: `items[${index}].path`,
                path: item.path,
                behavior: "direct",
            })),
        ];
    });
}

export function pathnameOf(path) {
    return path.split(/[?#]/, 1)[0];
}

/**
 * 纯判定层：`resolveFn(path)` 返回 vue-router 的 `resolve()` 结果形态
 * （`{ name, path, matched: [{ name, path, redirect }] }`）。
 * 抽成纯函数是为了 `--selftest` 能在内存里证明「这套判据能分辨活/死」。
 */
export function classify(entries, resolveFn) {
    const failures = [];
    for (const entry of entries) {
        const defaultTarget = entry.kind.startsWith("entryFromHome.targets[");
        let resolved;
        try {
            resolved = resolveFn(entry.path);
        } catch (error) {
            failures.push({
                ...entry,
                reason: defaultTarget ? REASON.DEFAULT_TARGET : REASON.NO_NAME,
                detail: `resolve() 抛错：${message(error)}`,
            });
            continue;
        }
        const last = resolved.matched?.at(-1);
        if (entry.behavior === "default-landing") {
            const hasDefaultHandler =
                last?.meta?.entryFromHome !== undefined &&
                (typeof last?.redirect === "function" || typeof last?.beforeEnter === "function");
            if (!hasDefaultHandler) {
                failures.push({
                    ...entry,
                    reason: REASON.DEFAULT_MISMATCH,
                    detail:
                        "默认入口必须命中带 entryFromHome 标记的 redirect/guard 根，" +
                        `实际命中 ${last?.path ?? "(无匹配)"}`,
                });
            } else if (resolved.path !== pathnameOf(entry.path)) {
                failures.push({
                    ...entry,
                    reason: REASON.PATH_CHANGED,
                    detail: `resolved.path=${resolved.path} ≠ ${entry.path}`,
                });
            }
            continue;
        }
        if (!resolved.name) {
            failures.push({
                ...entry,
                reason: defaultTarget ? REASON.DEFAULT_TARGET : REASON.NO_NAME,
                detail: `命中 ${last?.path ?? "(无匹配)"}，没有命名路由`,
            });
        } else if (last?.name !== resolved.name) {
            failures.push({
                ...entry,
                reason: defaultTarget ? REASON.DEFAULT_TARGET : REASON.UNNAMED_MATCH,
                detail: `name=${resolved.name}，但末条匹配 ${last?.path ?? "(无)"} 不带同名 name`,
            });
        } else if (last?.redirect !== undefined) {
            failures.push({
                ...entry,
                reason: defaultTarget ? REASON.DEFAULT_TARGET : REASON.REDIRECT,
                detail: `命中的路由带 redirect（打开会被换到别处）`,
            });
        } else if (resolved.path !== pathnameOf(entry.path)) {
            failures.push({
                ...entry,
                reason: defaultTarget ? REASON.DEFAULT_TARGET : REASON.PATH_CHANGED,
                detail: `resolved.path=${resolved.path} ≠ ${entry.path}`,
            });
        }
    }
    return failures;
}

/**
 * 默认入口契约：声明了 `entryFromHome` 的模块，`path` 必须是稳定根，
 * 且所有候选落点都必须在该根命名空间内。候选落点本身是否真实由 `classify()` 再判。
 */
export function checkEntryContracts(globalModules) {
    const failures = [];
    for (const module of globalModules) {
        const contract = module.entryFromHome;
        if (!contract) continue;
        if (contract.root !== module.path || contract.root !== module.basePath) {
            failures.push({
                module: module.id,
                kind: "entryFromHome.root",
                path: contract.root,
                reason: REASON.ENTRY_CONTRACT,
                detail: "root 必须同时等于 module.path 与 module.basePath",
            });
        }
        if (contract.targets.length === 0) {
            failures.push({
                module: module.id,
                kind: "entryFromHome.targets",
                path: "",
                reason: REASON.ENTRY_CONTRACT,
                detail: "默认入口必须至少声明一个候选落点",
            });
        }
        for (const [index, target] of contract.targets.entries()) {
            if (
                target !== contract.root &&
                !target.startsWith(`${contract.root}/`) &&
                !target.startsWith(`${contract.root}?`)
            ) {
                failures.push({
                    module: module.id,
                    kind: `entryFromHome.targets[${index}]`,
                    path: target,
                    reason: REASON.ENTRY_TARGET,
                    detail: `候选落点必须位于默认入口根 ${contract.root} 内`,
                });
            }
        }
    }
    return failures;
}

export function message(error) {
    return error instanceof Error ? error.message : String(error);
}

/**
 * `basePath` 的弱判据：必须被某条已注册路由覆盖（精确相等或以 `basePath + "/"` 开头）。
 * 前缀写错时 rail 的激活态会静默失灵，而它不像 path 那样会被点击暴露。
 */
export function checkBasePaths(globalModules, routePaths) {
    const failures = [];
    for (const module of globalModules) {
        const base = module.basePath;
        const covered = routePaths.some((path) => path === base || path.startsWith(`${base}/`));
        if (!covered) {
            failures.push({
                module: module.id,
                kind: "basePath",
                path: base,
                reason: "uncovered-base-path",
                detail: "没有任何已注册路由的 path 落在该前缀下",
            });
        }
    }
    return failures;
}
