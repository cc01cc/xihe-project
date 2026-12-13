import path from "node:path";
import { fileURLToPath } from "node:url";

export const SRC_ROOT = path.dirname(fileURLToPath(import.meta.url));
export const MODULE_A03_ROOT = path.resolve(SRC_ROOT, "..");
export const PACKAGES_ROOT = path.join(MODULE_A03_ROOT, "packages");

/**
 * 仓库根。脚本自身就在 `<repo>/scripts` 下，所以默认值是模块根；`start` 启发式只用于
 * 从本仓副本之外的工作目录调用、且 cwd 明确是 `one/A03-xihe` 的场合。没有环境变量入口：
 * 换根只能靠真实工作目录，不能让门静默对着空树判绿。
 */
export function resolveA03Root(start = process.cwd()): string {
    const candidate = path.resolve(start);
    if (
        path.basename(candidate) === "A03-xihe" &&
        path.basename(path.dirname(candidate)) === "one"
    ) {
        return candidate;
    }
    return MODULE_A03_ROOT;
}

export const A03_ROOT = resolveA03Root();
export const WORKSPACE_ROOT = path.resolve(A03_ROOT, "..");
export const UI_ROOT = path.join(PACKAGES_ROOT, "ui");
export const GATES_ROOT = path.join(SRC_ROOT, "gates");
