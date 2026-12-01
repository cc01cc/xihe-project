import path from "node:path";
import { fileURLToPath } from "node:url";

export interface XhkitContext {
    a03Root: string;
    workspaceRoot: string;
    registryPath: string;
}

export interface ContextOverrides {
    a03Root?: string;
    workspaceRoot?: string;
    registryPath?: string;
}

export function createContext(overrides: ContextOverrides = {}): XhkitContext {
    const moduleDir = path.dirname(fileURLToPath(import.meta.url));
    const a03Root = path.resolve(overrides.a03Root ?? path.resolve(moduleDir, "../../.."));
    const parentRoot = path.resolve(a03Root, "..");
    // 标准 checkout 的 workspaceRoot 是 `one/`；冻结快照（`git archive` 解包）
    // 没有 `one/` 布局，此时让 workspaceRoot 与 a03Root 同为快照根。
    const workspaceRoot = path.resolve(
        overrides.workspaceRoot ??
            (path.basename(path.dirname(path.resolve(a03Root))) === "one" ? parentRoot : a03Root),
    );
    const registryPath = path.resolve(
        overrides.registryPath ?? path.join(a03Root, "packages", "devkit-core", "gates.registry.json"),
    );
    return { a03Root, workspaceRoot, registryPath };
}
