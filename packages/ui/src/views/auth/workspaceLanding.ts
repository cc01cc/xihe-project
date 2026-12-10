import { api } from "../../composables/api";
import { workspacePath } from "../../lib/routes";

/**
 * Post-authentication landing.
 *
 * <p>task-2282 (Lead ruling): an account without an explicit tab workspace must land in the
 * account's default workspace instead of stopping on the empty picker. The default is the same
 * server-side resolver login already uses — {@code GET /workspaces/current}, i.e.
 * {@code firstActiveWorkspace} (PLAN-0614) — so this is reuse, not a second concept.</p>
 */
export async function resolveDefaultWorkspaceId(
    currentWorkspaceId: string | null | undefined,
): Promise<string | null> {
    if (currentWorkspaceId) return currentWorkspaceId;
    try {
        const current = await api.getCurrentWorkspace();
        return current?.id ?? null;
    } catch {
        return null;
    }
}

/** The workspace root (overview), used when the caller has no more specific destination. */
export async function defaultWorkspacePath(
    currentWorkspaceId: string | null | undefined,
): Promise<string> {
    const id = await resolveDefaultWorkspaceId(currentWorkspaceId);
    return id ? workspacePath(id) : "/workbench";
}

/** A fresh session in the default workspace: the first-run welcome conversation. */
export async function welcomeSessionTarget(
    currentWorkspaceId: string | null | undefined,
): Promise<{ path: string; query: { newChat: string } } | null> {
    const id = await resolveDefaultWorkspaceId(currentWorkspaceId);
    return id ? { path: workspacePath(id), query: { newChat: "1" } } : null;
}
