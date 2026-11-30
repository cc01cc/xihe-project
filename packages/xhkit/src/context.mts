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
    const workspaceRoot = path.resolve(overrides.workspaceRoot ?? path.resolve(a03Root, ".."));
    const registryPath = path.resolve(
        overrides.registryPath ?? path.join(a03Root, "packages", "devkit-core", "gates.registry.json"),
    );
    return { a03Root, workspaceRoot, registryPath };
}
