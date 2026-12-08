import { logger } from "../lib/logger";
import { migrateLegacyWorkspace, readTabWorkspace } from "../lib/workspaceContext";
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

/** PLAN-0559：工作区是 per-tab 选择；旧 localStorage 值迁移一次后只读 sessionStorage。 */
export function readStoredWorkspace(): ApiWorkspace | null {
    migrateLegacyWorkspace();
    return readTabWorkspace() as ApiWorkspace | null;
}
