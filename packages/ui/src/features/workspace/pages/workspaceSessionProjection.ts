import type { Session } from "../../../types";

export interface WorkspaceSessionProjection {
    mainSessions: Session[];
    delegatedSessions: Session[];
}

function newestFirst(left: Session, right: Session): number {
    return (right.updatedAt || "").localeCompare(left.updatedAt || "");
}

/**
 * One workspace-session projection for the overview summary and its recent-session index.
 * Delegated `SPAWN` sessions stay available in the sidebar tree, but are split out here so
 * the headline count cannot disagree with the rows rendered beside it.
 */
export function projectWorkspaceSessions(source: readonly Session[]): WorkspaceSessionProjection {
    const mainSessions: Session[] = [];
    const delegatedSessions: Session[] = [];
    for (const session of [...source].sort(newestFirst)) {
        if (session.kind === "SPAWN") delegatedSessions.push(session);
        else mainSessions.push(session);
    }
    return { mainSessions, delegatedSessions };
}

/** Current-workspace live rows win; the per-workspace cache fills the gap after navigation. */
export function workspaceSessionSource(
    live: readonly Session[],
    cached: readonly Session[],
): readonly Session[] {
    return live.length > 0 ? live : cached;
}
