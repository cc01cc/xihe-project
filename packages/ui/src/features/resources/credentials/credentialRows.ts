import type { CredentialEventView, CredentialStatus, CredentialSummary } from "../../../types";
import type { InstanceCredential } from "../../../services/instanceResources";
import type { ProviderConnection } from "../../../types/providerConnection";

export type CredentialOwnership = "USER" | "WORKSPACE" | "INSTANCE";
export type CredentialPurpose = "PROVIDER" | "OTHER";

export interface UnifiedCredentialRow {
    id: string;
    label: string;
    ownership: CredentialOwnership;
    purpose: CredentialPurpose;
    status: CredentialStatus;
    fingerprint: string;
    kind: CredentialSummary["kind"];
    deliveryTier: CredentialSummary["deliveryTier"];
    referenceCount: number;
    createdAt?: string | null;
    replacedAt?: string | null;
    lastUsedAt: string | null;
}

const USAGE_EVENT_TYPES = new Set(["lease_issued", "lease_redeemed", "revealed"]);

export function fromUserCredential(row: CredentialSummary): UnifiedCredentialRow {
    return {
        id: row.id,
        label: row.label,
        ownership: row.ownerType,
        purpose: "OTHER",
        status: row.status,
        fingerprint: row.fingerprint,
        kind: row.kind,
        deliveryTier: row.deliveryTier,
        referenceCount: row.referenceCount,
        createdAt: row.createdAt,
        replacedAt: row.replacedAt,
        lastUsedAt: null,
    };
}

export function fromInstanceCredential(row: InstanceCredential): UnifiedCredentialRow {
    return {
        id: row.id,
        label: row.label,
        ownership: "INSTANCE",
        purpose: "OTHER",
        status: row.status,
        fingerprint: row.fingerprint,
        kind: row.kind,
        deliveryTier: row.deliveryTier,
        referenceCount: row.referenceCount,
        createdAt: row.createdAt,
        replacedAt: row.replacedAt,
        lastUsedAt: null,
    };
}

/** Provider connection is the only purpose the existing DTO can prove; everything else stays "other". */
export function markCredentialPurposes(
    rows: readonly UnifiedCredentialRow[],
    connections: readonly ProviderConnection[],
): UnifiedCredentialRow[] {
    const linked = new Set(
        connections
            .map((connection) => connection.credentialId)
            .filter((id): id is string => typeof id === "string" && id.length > 0),
    );
    return rows.map((row) => ({
        ...row,
        purpose: linked.has(row.id) ? "PROVIDER" : "OTHER",
    }));
}

/**
 * CP has no `lastUsedAt` field on the credential DTO. Use the existing audit trail instead and keep
 * only real delivery/view events; create/replace events are mutations, not usage.
 */
export function latestCredentialUse(events: readonly CredentialEventView[]): string | null {
    let latest: string | null = null;
    let latestMs = Number.NEGATIVE_INFINITY;
    for (const event of events) {
        if (!USAGE_EVENT_TYPES.has(event.eventType)) continue;
        const ms = Date.parse(event.createdAt);
        if (!Number.isFinite(ms) || ms <= latestMs) continue;
        latest = event.createdAt;
        latestMs = ms;
    }
    return latest;
}

export function filterCredentialRows(
    rows: readonly UnifiedCredentialRow[],
    filters: {
        ownership: CredentialOwnership | "ALL";
        status: CredentialStatus | "ALL";
        search: string;
    },
): UnifiedCredentialRow[] {
    const needle = filters.search.trim().toLocaleLowerCase();
    return rows.filter((row) => {
        if (filters.ownership !== "ALL" && row.ownership !== filters.ownership) return false;
        if (filters.status !== "ALL" && row.status !== filters.status) return false;
        if (!needle) return true;
        return (
            row.label.toLocaleLowerCase().includes(needle) ||
            row.fingerprint.toLocaleLowerCase().includes(needle)
        );
    });
}
