import { logger } from "../lib/logger";
import { readTabWorkspace } from "../lib/workspaceContext";
import type { ApiWorkspace } from "../composables/api";
import type { User } from "../types";

export function readStoredUser(): User | null {
    try {
        const raw = localStorage.getItem("xihe-user");
        return raw ? JSON.parse(raw) : null;
    } catch {
        logger.warn("Failed to parse saved user from localStorage");
        return null;
    }
}

/** 工作区选择保存在当前 tab 的 sessionStorage。 */
export function readStoredWorkspace(): ApiWorkspace | null {
    return readTabWorkspace() as ApiWorkspace | null;
}
