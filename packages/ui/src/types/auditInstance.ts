/**
 * task-2182: the instance audit ledger (`audit_logs` without a workspace +
 * `config_audit` at instance layer). `detail` is already redacted by CP; config
 * before/after values are never on the wire.
 */
export interface AuditInstanceEntry {
    entryType: "audit_log" | "config_audit";
    id: string;
    action: string;
    resourceType: string;
    resourceId: string | null;
    actorUserId: string | null;
    createdAt: string | null;
    environment?: string | null;
    layer?: string | null;
    domain?: string | null;
    configKey?: string | null;
    detail?: string | null;
    source: "audit_logs" | "config_audit";
    requestId: string | null;
}

export interface AuditInstanceListResponse {
    entries: AuditInstanceEntry[];
    page: number;
    size: number;
    totalElements: number;
    totalPages: number;
}

/** Query parameters of `GET /api/v1/audit/instance`. */
export interface AuditInstanceListFilters {
    action?: string;
    resourceType?: string;
    from?: string;
    to?: string;
    page?: number;
    size?: number;
}
