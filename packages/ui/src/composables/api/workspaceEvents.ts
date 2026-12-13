/* Workspace 事件帧的规范化：与服务端 kind 白名单绑定，供 workspace/SSE 两条入口共用。 */
import { asRecord, asNonNegativeInteger } from "./_normalize";
import type { WorkspaceEvent } from "../../types";

export const workspaceEventKinds = [
    "workspace_status",
    "file_changed",
    "snapshot_required",
    "workspace_event_error",
    "scheduled_tasks_changed",
    "plugin_binding",
    "heartbeat",
] as const;
export function normalizeWorkspaceEvent(
    value: unknown,
    fallbackWorkspaceId: string,
    fallbackKind?: string,
): WorkspaceEvent | null {
    const record = asRecord(value);
    if (
        !record ||
        typeof record.workspaceId !== "string" ||
        record.workspaceId !== fallbackWorkspaceId
    ) {
        return null;
    }
    const kind = typeof record.kind === "string" ? record.kind : fallbackKind;
    if (!kind || !workspaceEventKinds.includes(kind as (typeof workspaceEventKinds)[number])) {
        return null;
    }
    const sequence = asNonNegativeInteger(record.sequence),
        source =
            typeof record.source === "string"
                ? record.source
                : kind === "heartbeat"
                  ? "control-plane"
                  : "";
    if (sequence === null || source.length === 0) return null;
    const path = typeof record.path === "string" ? record.path : undefined;
    if (
        path !== undefined &&
        (path.length === 0 ||
            path.startsWith("/") ||
            path.includes("\\") ||
            path.includes(":") ||
            path.split("/").includes(".."))
    ) {
        return null;
    }
    return {
        workspaceId: fallbackWorkspaceId,
        sequence,
        kind: kind as WorkspaceEvent["kind"],
        path,
        changeType: typeof record.changeType === "string" ? record.changeType : undefined,
        source,
        reason: typeof record.reason === "string" ? record.reason : undefined,
        status: typeof record.status === "string" ? record.status : undefined,
        // Root attribution rides the event envelope; absent on
        // single-root events, where the primary root is implied.
        rootId:
            typeof record.rootId === "string" && record.rootId.length > 0
                ? record.rootId
                : undefined,
    };
}
