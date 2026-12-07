/**
 * Wire parser for the workspace-scoped human subject summary (task-1888).
 *
 * The server has already applied per-session read authorization: an unreadable row has
 * `readable=false` and `title=null`. This parser preserves that decision and never derives a
 * title from another field.
 */
export interface HumanSubjectSessionRow {
    id: string;
    title: string | null;
    readable: boolean;
    archived: boolean;
    role: string;
    kind: string | null;
    spawnedFromSessionId: string | null;
    spawnedAt: string | null;
    createdAt: string | null;
    updatedAt: string | null;
}

export interface HumanSubjectSessionPage {
    counts: { all: number; owned: number; participant: number };
    sessions: HumanSubjectSessionRow[];
    truncated: boolean;
    limit: number;
}

export interface HumanSubjectSummary {
    workspaceId: string;
    subjectUserId: string;
    sessions: HumanSubjectSessionPage;
    approvals: {
        all: number;
        pending: number;
        approved: number;
        rejected: number;
        expired: number;
    };
    tasks: { all: number; pending: number; inProgress: number; completed: number };
    decisions: { all: number; allow: number; deny: number; defer: number };
}

function isRecord(raw: unknown): raw is Record<string, unknown> {
    return typeof raw === "object" && raw !== null && !Array.isArray(raw);
}

function count(value: unknown): number | null {
    return typeof value === "number" && Number.isInteger(value) && value >= 0 ? value : null;
}

function text(value: unknown): string | null {
    return typeof value === "string" ? value : null;
}

function requiredCounts(raw: unknown, fields: readonly string[]): Record<string, number> | null {
    if (!isRecord(raw)) return null;
    const result: Record<string, number> = {};
    for (const field of fields) {
        const value = count(raw[field]);
        if (value === null) return null;
        result[field] = value;
    }
    return result;
}

export function parseHumanSubjectSummary(raw: unknown): HumanSubjectSummary {
    if (!isRecord(raw)) throw new Error("subject summary is not an object");
    const sessionPage = isRecord(raw.sessions) ? raw.sessions : null;
    const sessionCounts = requiredCounts(sessionPage?.counts, ["all", "owned", "participant"]);
    const approvals = requiredCounts(raw.approvals, [
        "all",
        "pending",
        "approved",
        "rejected",
        "expired",
    ]);
    const tasks = requiredCounts(raw.tasks, ["all", "pending", "inProgress", "completed"]);
    const decisions = requiredCounts(raw.decisions, ["all", "allow", "deny", "defer"]);
    const limit = count(sessionPage?.limit);
    if (
        typeof raw.workspaceId !== "string" ||
        typeof raw.subjectUserId !== "string" ||
        !sessionPage ||
        typeof sessionPage.truncated !== "boolean" ||
        limit === null ||
        !Array.isArray(sessionPage.sessions) ||
        sessionCounts === null ||
        approvals === null ||
        tasks === null ||
        decisions === null
    ) {
        throw new Error("subject summary is malformed");
    }

    const sessions = sessionPage.sessions.flatMap((row): HumanSubjectSessionRow[] => {
        if (!isRecord(row)) return [];
        if (
            typeof row.id !== "string" ||
            row.id === "" ||
            typeof row.readable !== "boolean" ||
            typeof row.archived !== "boolean" ||
            typeof row.role !== "string" ||
            !(row.title === null || typeof row.title === "string") ||
            !(row.kind === null || typeof row.kind === "string") ||
            !(row.spawnedFromSessionId === null || typeof row.spawnedFromSessionId === "string") ||
            !(row.spawnedAt === null || typeof row.spawnedAt === "string") ||
            !(row.createdAt === null || typeof row.createdAt === "string") ||
            !(row.updatedAt === null || typeof row.updatedAt === "string")
        ) {
            return [];
        }
        return [
            {
                id: row.id,
                title: row.readable ? text(row.title) : null,
                readable: row.readable,
                archived: row.archived,
                role: row.role,
                kind: text(row.kind),
                spawnedFromSessionId: text(row.spawnedFromSessionId),
                spawnedAt: text(row.spawnedAt),
                createdAt: text(row.createdAt),
                updatedAt: text(row.updatedAt),
            },
        ];
    });

    return {
        workspaceId: raw.workspaceId,
        subjectUserId: raw.subjectUserId,
        sessions: {
            counts: sessionCounts as unknown as HumanSubjectSessionPage["counts"],
            sessions,
            truncated: sessionPage.truncated,
            limit,
        },
        approvals: approvals as unknown as HumanSubjectSummary["approvals"],
        tasks: tasks as unknown as HumanSubjectSummary["tasks"],
        decisions: decisions as unknown as HumanSubjectSummary["decisions"],
    };
}
