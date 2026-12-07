/**
 * task-1918: the three factual partitions of the agent memory panel.
 *
 * <p>The CP list face is deliberately agent-private only (`owner_kind=agent` + this principal).
 * The user's own rows come from the subject export face, which is current-user scoped across every
 * agent. This model therefore never claims that an exported `agent_user` row belongs to the agent
 * currently open; it stays in "my memories" with its owning principal metadata.</p>
 *
 * <p>Other users' rows have no wire face at all. They are rendered as a disabled metadata slot with
 * a reason, never as fabricated rows.</p>
 */
export type AgentMemoryPartition = "agent_private" | "mine" | "other_users";

export interface MyMemoryRef {
    refKind: string;
    refId: string;
    workspaceId: string | null;
    sessionId: string | null;
    runId: string | null;
    createdAt: string;
}

export interface MyMemoryRow {
    id: string;
    ownerKind: "user" | "agent_user";
    principalId: string | null;
    subjectUserId: string | null;
    content: string;
    origin: string;
    sourceRef: string | null;
    lifecycleState: string;
    pinned: boolean;
    importance: number | null;
    confidence: number | null;
    createdAt: string;
    updatedAt: string;
    refs: MyMemoryRef[];
}

export interface MyMemoryExport {
    format: "json";
    userId: string;
    exportedAt: string;
    memories: MyMemoryRow[];
}

/** The label key for one partition. Kept next to the model so no caller invents a fourth kind. */
export const AGENT_MEMORY_PARTITIONS: readonly AgentMemoryPartition[] = [
    "agent_private",
    "mine",
    "other_users",
] as const;

export function partitionLabelKey(partition: AgentMemoryPartition): string {
    return `workspace.agentMemoryPartition${
        partition === "agent_private" ? "Agent" : partition === "mine" ? "Mine" : "Others"
    }`;
}

function recordOf(raw: unknown): Record<string, unknown> | null {
    return typeof raw === "object" && raw !== null && !Array.isArray(raw)
        ? (raw as Record<string, unknown>)
        : null;
}

function stringOrNull(value: unknown): string | null {
    return typeof value === "string" ? value : null;
}

function numberOrNull(value: unknown): number | null {
    return typeof value === "number" && Number.isFinite(value) ? value : null;
}

function parseRefs(raw: unknown): MyMemoryRef[] {
    if (!Array.isArray(raw)) return [];
    return raw.flatMap((entry): MyMemoryRef[] => {
        const row = recordOf(entry);
        if (!row) return [];
        const refKind = stringOrNull(row.refKind);
        const refId = stringOrNull(row.refId);
        const createdAt = stringOrNull(row.createdAt);
        if (!refKind || refKind === "" || !refId || refId === "" || !createdAt) return [];
        return [
            {
                refKind,
                refId,
                workspaceId: stringOrNull(row.workspaceId),
                sessionId: stringOrNull(row.sessionId),
                runId: stringOrNull(row.runId),
                createdAt,
            },
        ];
    });
}

function parseOwnedMemory(raw: unknown): MyMemoryRow | null {
    const row = recordOf(raw);
    if (!row) return null;
    if (row.ownerKind !== "user" && row.ownerKind !== "agent_user") return null;
    if (
        typeof row.id !== "string" ||
        row.id === "" ||
        typeof row.content !== "string" ||
        typeof row.origin !== "string" ||
        typeof row.lifecycleState !== "string" ||
        typeof row.pinned !== "boolean" ||
        typeof row.createdAt !== "string" ||
        typeof row.updatedAt !== "string"
    ) {
        return null;
    }
    return {
        id: row.id,
        ownerKind: row.ownerKind,
        principalId: stringOrNull(row.principalId),
        subjectUserId: stringOrNull(row.subjectUserId),
        content: row.content,
        origin: row.origin,
        sourceRef: stringOrNull(row.sourceRef),
        lifecycleState: row.lifecycleState,
        pinned: row.pinned,
        importance: numberOrNull(row.importance),
        confidence: numberOrNull(row.confidence),
        createdAt: row.createdAt,
        updatedAt: row.updatedAt,
        refs: parseRefs(row.refs),
    };
}

/**
 * Strict envelope, lenient row parsing:
 * - a malformed envelope throws, so the UI can say "read failed" instead of "you have no memories";
 * - one malformed row is dropped, because the server's other rows are still valid data.
 */
export function parseMyMemoryExport(raw: unknown): MyMemoryExport {
    const envelope = recordOf(raw);
    if (!envelope) throw new Error("memory export is not an object");
    if (
        envelope.format !== "json" ||
        typeof envelope.userId !== "string" ||
        envelope.userId === "" ||
        typeof envelope.exportedAt !== "string" ||
        envelope.exportedAt === "" ||
        !Array.isArray(envelope.memories)
    ) {
        throw new Error("memory export is malformed");
    }
    return {
        format: "json",
        userId: envelope.userId,
        exportedAt: envelope.exportedAt,
        memories: envelope.memories.flatMap((row) => {
            const parsed = parseOwnedMemory(row);
            return parsed ? [parsed] : [];
        }),
    };
}

/** Download the CP-produced JSON bundle verbatim; Markdown is intentionally not invented in UI. */
export function downloadMemoryExport(bundle: MyMemoryExport): void {
    const blob = new Blob([JSON.stringify(bundle, null, 2)], {
        type: "application/json;charset=utf-8",
    });
    const anchor = document.createElement("a");
    const url = URL.createObjectURL(blob);
    anchor.href = url;
    anchor.download = `xihe-memories-${bundle.exportedAt
        .replace(/:/g, "-")
        .replace(/[^0-9A-Za-z._-]/g, "_")}.json`;
    anchor.click();
    URL.revokeObjectURL(url);
}

/**
 * task-1918: the export face is current-user scoped and does not partition rows by the principal
 * named in the route. A row is therefore "this agent-maintained memory" only when both identities
 * match; otherwise it is still the user's own memory, with an honest owning-Agent label.
 */
export function ownedByAgent(row: MyMemoryRow, principalId: string): boolean {
    return row.ownerKind === "agent_user" && row.principalId === principalId;
}
