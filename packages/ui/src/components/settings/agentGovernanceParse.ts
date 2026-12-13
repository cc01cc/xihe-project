/**
 * Agent 治理读面的**宽松解析器**（联合摘要把这把解析器搬出组件体）。
 *
 * <p>形状跟随 `spec/protocol/http/openapi.yaml` 的 `AgentGovernanceView`；
 * 超出 `AgentGovernanceRunSummary` 的字段一律丢弃 —— 运行摘要永不携带 prompt / 消息 / 工具载荷。</p>
 */
export type AgentDataPartition = "principal" | "acting_user" | "workspace";
export type AgentContentVisibilityPolicy =
    | "owner_metadata_only"
    | "owner_content_with_consent"
    | "owner_content_always"
    | "break_glass_only";

export interface AgentGovernanceRunSummary {
    runId: string;
    sessionId: string;
    status: string;
    startedAt: string | null;
    finishedAt: string | null;
    trigger: string | null;
    origin: string | null;
    parentRunId: string | null;
    errorCode: string | null;
}

export interface AgentGovernanceDecision {
    id: string;
    principalId: string;
    onBehalfOfUserId: string;
    subjectKind: "approval" | "user_question";
    subjectId: string;
    outcome: "allow" | "deny" | "defer";
    confidence: number;
    reversible: boolean;
    basisRefs: string[];
    reason: string | null;
    createdAt: string;
}

export interface AgentGovernanceSessionRow {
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

export interface AgentGovernance {
    principalId: string;
    name: string;
    ownerUserId: string | null;
    disabled: boolean;
    disabledAt: string | null;
    origin: "USER" | "SYSTEM_PRESET";
    defaultModelProvider: string | null;
    defaultModelName: string | null;
    acceptsDelegation: boolean;
    binding: { workspaceId: string; bound: boolean; capSource: string | null };
    participationCounts: { all: number; primary: number; member: number; guard: number };
    sessions: AgentGovernanceSessionRow[];
    delegatedSessionCounts: { all: number; direct: number };
    runs: AgentGovernanceRunSummary[];
    decisions: AgentGovernanceDecision[];
}

function isRecord(raw: unknown): raw is Record<string, unknown> {
    return typeof raw === "object" && raw !== null && !Array.isArray(raw);
}

function isPartition(value: unknown): value is AgentDataPartition {
    return value === "principal" || value === "acting_user" || value === "workspace";
}

function isPolicy(value: unknown): value is AgentContentVisibilityPolicy {
    return (
        value === "owner_metadata_only" ||
        value === "owner_content_with_consent" ||
        value === "owner_content_always" ||
        value === "break_glass_only"
    );
}

function countOf(value: unknown): number | null {
    return typeof value === "number" && Number.isInteger(value) && value >= 0 ? value : null;
}

function textOrNull(value: unknown): string | null {
    return typeof value === "string" ? value : null;
}

/**
 * Strict envelope: a malformed row is dropped per row (the counts stay server-computed and
 * truthful), but a malformed envelope throws — an empty list must never stand in for "read failed".
 */
export function parseAgentGovernance(raw: unknown): AgentGovernance {
    if (!isRecord(raw)) throw new Error("governance response is not an object");
    const binding = isRecord(raw.binding) ? raw.binding : null;
    const counts = isRecord(raw.participationCounts) ? raw.participationCounts : null;
    const delegated = isRecord(raw.delegatedSessionCounts) ? raw.delegatedSessionCounts : null;
    const all = countOf(counts?.all);
    const primary = countOf(counts?.primary);
    const member = countOf(counts?.member);
    const guard = countOf(counts?.guard);
    const delegatedAll = countOf(delegated?.all);
    const delegatedDirect = countOf(delegated?.direct);
    const origin = raw.origin === "USER" || raw.origin === "SYSTEM_PRESET" ? raw.origin : null;
    if (
        typeof raw.principalId !== "string" ||
        raw.principalId === "" ||
        typeof raw.name !== "string" ||
        raw.name === "" ||
        origin === null ||
        typeof raw.disabled !== "boolean" ||
        !(raw.disabledAt === null || typeof raw.disabledAt === "string") ||
        typeof raw.acceptsDelegation !== "boolean" ||
        !(raw.ownerUserId === null || typeof raw.ownerUserId === "string") ||
        binding === null ||
        typeof binding.workspaceId !== "string" ||
        typeof binding.bound !== "boolean" ||
        !(binding.capSource === null || typeof binding.capSource === "string") ||
        all === null ||
        primary === null ||
        member === null ||
        guard === null ||
        delegatedAll === null ||
        delegatedDirect === null ||
        !Array.isArray(raw.sessions) ||
        !Array.isArray(raw.runs) ||
        !Array.isArray(raw.decisions)
    ) {
        throw new Error("governance response is malformed (AgentGovernanceView)");
    }
    const sessions = raw.sessions.flatMap((row): AgentGovernanceSessionRow[] => {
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
                title: row.readable ? textOrNull(row.title) : null,
                readable: row.readable,
                archived: row.archived,
                role: row.role,
                kind: textOrNull(row.kind),
                spawnedFromSessionId: textOrNull(row.spawnedFromSessionId),
                spawnedAt: textOrNull(row.spawnedAt),
                createdAt: textOrNull(row.createdAt),
                updatedAt: textOrNull(row.updatedAt),
            },
        ];
    });
    const runs = raw.runs.flatMap((row): AgentGovernanceRunSummary[] => {
        if (!isRecord(row)) return [];
        if (
            typeof row.runId !== "string" ||
            row.runId === "" ||
            typeof row.sessionId !== "string" ||
            row.sessionId === "" ||
            typeof row.status !== "string" ||
            row.status === "" ||
            !(row.startedAt === null || typeof row.startedAt === "string") ||
            !(row.finishedAt === null || typeof row.finishedAt === "string") ||
            !(row.errorCode === null || typeof row.errorCode === "string")
        ) {
            return [];
        }
        return [
            {
                runId: row.runId,
                sessionId: row.sessionId,
                status: row.status,
                startedAt: row.startedAt,
                finishedAt: row.finishedAt,
                trigger: textOrNull(row.trigger),
                origin: textOrNull(row.origin),
                parentRunId: textOrNull(row.parentRunId),
                errorCode: row.errorCode,
            },
        ];
    });
    const decisions = raw.decisions.flatMap((row): AgentGovernanceDecision[] => {
        if (!isRecord(row)) return [];
        const subjectKind =
            row.subjectKind === "approval" || row.subjectKind === "user_question"
                ? row.subjectKind
                : null;
        const outcome =
            row.outcome === "allow" || row.outcome === "deny" || row.outcome === "defer"
                ? row.outcome
                : null;
        if (
            typeof row.id !== "string" ||
            row.id === "" ||
            typeof row.principalId !== "string" ||
            row.principalId === "" ||
            typeof row.onBehalfOfUserId !== "string" ||
            row.onBehalfOfUserId === "" ||
            subjectKind === null ||
            typeof row.subjectId !== "string" ||
            row.subjectId === "" ||
            outcome === null ||
            typeof row.confidence !== "number" ||
            !Number.isFinite(row.confidence) ||
            row.confidence < 0 ||
            row.confidence > 1 ||
            typeof row.reversible !== "boolean" ||
            !Array.isArray(row.basisRefs) ||
            !row.basisRefs.every((basisRef) => typeof basisRef === "string") ||
            !(row.reason === null || typeof row.reason === "string") ||
            typeof row.createdAt !== "string" ||
            row.createdAt === ""
        ) {
            return [];
        }
        return [
            {
                id: row.id,
                principalId: row.principalId,
                onBehalfOfUserId: row.onBehalfOfUserId,
                subjectKind,
                subjectId: row.subjectId,
                outcome,
                confidence: row.confidence,
                reversible: row.reversible,
                basisRefs: row.basisRefs,
                reason: row.reason,
                createdAt: row.createdAt,
            },
        ];
    });
    return {
        principalId: raw.principalId,
        name: raw.name,
        ownerUserId: raw.ownerUserId,
        disabled: raw.disabled,
        disabledAt: raw.disabledAt,
        origin,
        defaultModelProvider: textOrNull(raw.defaultModelProvider),
        defaultModelName: textOrNull(raw.defaultModelName),
        acceptsDelegation: raw.acceptsDelegation,
        binding: {
            workspaceId: binding.workspaceId,
            bound: binding.bound,
            capSource: binding.capSource,
        },
        participationCounts: { all, primary, member, guard },
        sessions,
        delegatedSessionCounts: { all: delegatedAll, direct: delegatedDirect },
        runs,
        decisions,
    };
}

/** The four-tier policy and partition live on the single-principal read, not on governance. */
export function parseSubjectFacts(raw: unknown): {
    dataPartition: AgentDataPartition | null;
    contentVisibilityPolicy: AgentContentVisibilityPolicy | null;
} {
    if (!isRecord(raw)) {
        return { dataPartition: null, contentVisibilityPolicy: null };
    }
    return {
        dataPartition: isPartition(raw.dataPartition) ? raw.dataPartition : null,
        contentVisibilityPolicy: isPolicy(raw.contentVisibilityPolicy)
            ? raw.contentVisibilityPolicy
            : null,
    };
}
