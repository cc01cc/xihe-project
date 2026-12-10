import { request, workspaceHeaders } from "../../composables/api";

export type WorkspaceAuditScope = "workspace" | "unattributed";

/**
 * task-2286: one workspace governance-log row from
 * `GET /api/v1/workspaces/{workspaceId}/audit-logs` (task-2275).
 *
 * <p>The DTO is intentionally narrower than the four-domain `AuditEntry`: it carries the
 * persisted action/resource/actor pair plus a server-sanitized `detail`. The UI renders the
 * fields as-is and never re-derives or re-redacts them.</p>
 */
export interface WorkspaceAuditEntry {
    id: string;
    action: string;
    resourceType: string | null;
    resourceId: string | null;
    actorUserId: string | null;
    auditScope: WorkspaceAuditScope;
    requestId: string | null;
    createdAt: string;
    detail: string | null;
}

export interface WorkspaceAuditLogPage {
    entries: WorkspaceAuditEntry[];
    page: number;
    size: number;
    totalElements: number;
    totalPages: number;
}

export interface WorkspaceAuditLogFilters {
    action?: string;
    actorId?: string;
    from?: string;
    to?: string;
    page?: number;
    size?: number;
}

function isRecord(value: unknown): value is Record<string, unknown> {
    return typeof value === "object" && value !== null && !Array.isArray(value);
}

function isNullableString(value: unknown): value is string | null {
    return value === null || typeof value === "string";
}

function isNonNegativeInteger(value: unknown): value is number {
    return typeof value === "number" && Number.isInteger(value) && value >= 0;
}

function isWorkspaceAuditEntry(value: unknown): value is WorkspaceAuditEntry {
    if (!isRecord(value)) return false;
    return (
        typeof value.id === "string" &&
        typeof value.action === "string" &&
        isNullableString(value.resourceType) &&
        isNullableString(value.resourceId) &&
        isNullableString(value.actorUserId) &&
        (value.auditScope === "workspace" || value.auditScope === "unattributed") &&
        isNullableString(value.requestId) &&
        typeof value.createdAt === "string" &&
        isNullableString(value.detail)
    );
}

export function normalizeWorkspaceAuditList(value: unknown): WorkspaceAuditLogPage {
    if (
        !isRecord(value) ||
        !Array.isArray(value.entries) ||
        !isNonNegativeInteger(value.page) ||
        !isNonNegativeInteger(value.size) ||
        !isNonNegativeInteger(value.totalElements) ||
        !isNonNegativeInteger(value.totalPages)
    ) {
        throw new Error("workspace audit response is malformed");
    }
    return {
        entries: value.entries.filter(isWorkspaceAuditEntry),
        page: value.page,
        size: Math.max(1, value.size),
        totalElements: value.totalElements,
        totalPages: value.totalPages,
    };
}

export const workspaceAuditLogsApi = {
    async list(
        workspaceId: string,
        filters: WorkspaceAuditLogFilters = {},
    ): Promise<WorkspaceAuditLogPage> {
        if (!workspaceId.trim()) throw new Error("workspaceId is required");
        const params = new URLSearchParams();
        if (filters.action) params.set("action", filters.action);
        if (filters.actorId) params.set("actorId", filters.actorId);
        if (filters.from) params.set("from", filters.from);
        if (filters.to) params.set("to", filters.to);
        if (filters.page !== undefined) params.set("page", String(filters.page));
        if (filters.size !== undefined) params.set("size", String(filters.size));
        const query = params.toString();
        return normalizeWorkspaceAuditList(
            await request<unknown>(
                `/workspaces/${encodeURIComponent(workspaceId)}/audit-logs${
                    query ? `?${query}` : ""
                }`,
                { headers: workspaceHeaders(workspaceId) },
            ),
        );
    },
};
