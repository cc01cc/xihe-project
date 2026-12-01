import path from "node:path";
import { fileURLToPath } from "node:url";

export const SRC_ROOT = path.dirname(fileURLToPath(import.meta.url));
export const XHKIT_ROOT = path.resolve(SRC_ROOT, "..");
export const PACKAGES_ROOT = path.resolve(XHKIT_ROOT, "..");
export const MODULE_A03_ROOT = path.resolve(PACKAGES_ROOT, "..");

/**
 * 门默认从模块位置推导 A03 根；`process.cwd()` 是当前 checkout 的唯一可信信号。
 * `round3-preflight --snapshot-root` 会在隔离检出里以该检出的绝对路径作为 cwd，
 * 并设置 `XIHE_A03_ROOT`；两者都不成立时才回退模块位置。
 */
export function resolveA03Root(start = process.cwd()): string {
    const explicit = process.env.XIHE_A03_ROOT;
    if (explicit !== undefined && explicit.trim() !== "") return path.resolve(explicit);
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
