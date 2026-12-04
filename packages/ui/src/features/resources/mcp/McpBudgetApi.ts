import { request } from "../../../composables/api";

/**
 * task-1858 / D-2003: this adapter consumes the existing cap and snapshot faces. Both are backed
 * by the same mcp_budget_* ledger; MCP calls have no token usage.
 */
export type McpBudgetScopeKind = "instance" | "workspace" | "session" | "run";

export interface McpBudgetCap {
    scopeKind: McpBudgetScopeKind;
    scopeId: string;
    serverName: string;
    maxCalls: number | null;
    maxBytes: number | null;
    softPct: number;
    matchedLiveServer: boolean;
    period?: "day" | "month";
    depthLimit?: number | null;
    runFanoutLimit?: number | null;
}

export interface McpBudgetCapInput {
    scopeKind: McpBudgetScopeKind;
    scopeId?: string;
    serverName: string;
    maxCalls: number | null;
    maxBytes: number | null;
    softPct: number;
    period?: "day" | "month";
    depthLimit?: number;
    runFanoutLimit?: number;
}

export interface McpBudgetMetric {
    used: number;
    configured: number | null;
    effective: number | null;
    remaining: number | null;
    sourceLayer: string;
}

export interface McpBudgetSnapshotLayer {
    kind: McpBudgetScopeKind;
    scopeId: string;
    serverName: string;
    calls: McpBudgetMetric;
    bytes: McpBudgetMetric;
    softPct: number | null;
    softThresholdTriggered: boolean;
    period: "day" | "month";
    windowStart: string;
}

export interface McpBudgetSnapshot {
    serverName: string;
    period: "day" | "month";
    windowStart: string;
    depthLimit: number;
    runFanoutLimit: number;
    layers: McpBudgetSnapshotLayer[];
}

type JsonObject = Record<string, unknown>;

function asObject(value: unknown): JsonObject | null {
    return typeof value === "object" && value !== null && !Array.isArray(value)
        ? (value as JsonObject)
        : null;
}

function readNullableCount(value: unknown): number | null {
    if (value === null || value === undefined) return null;
    if (typeof value === "number" && Number.isSafeInteger(value) && value >= 0) return value;
    return null;
}

function readCount(value: unknown, fallback: number): number {
    return typeof value === "number" && Number.isSafeInteger(value) && value >= 0
        ? value
        : fallback;
}

function normalizeCap(value: unknown): McpBudgetCap | null {
    const row = asObject(value);
    if (row === null) return null;
    const scopeId = typeof row.scopeId === "string" ? row.scopeId : "";
    const serverName = typeof row.serverName === "string" ? row.serverName : "";
    const scopeKind = row.scopeKind;
    if (
        scopeId.length === 0 ||
        serverName.length === 0 ||
        (scopeKind !== "instance" &&
            scopeKind !== "workspace" &&
            scopeKind !== "session" &&
            scopeKind !== "run")
    ) {
        return null;
    }
    return {
        scopeKind,
        scopeId,
        serverName,
        maxCalls: readNullableCount(row.maxCalls),
        maxBytes: readNullableCount(row.maxBytes),
        // The service defaults softPct to 80 when the request omits it; this fallback mirrors
        // that default and never invents a different policy.
        softPct: Math.min(100, readCount(row.softPct, 80)),
        matchedLiveServer: row.matchedLiveServer === true,
        period: row.period === "month" ? "month" : row.period === "day" ? "day" : undefined,
        depthLimit: readNullableCount(row.depthLimit),
        runFanoutLimit: readNullableCount(row.runFanoutLimit),
    };
}

export async function listMcpBudgetCaps(
    scopeKind: McpBudgetScopeKind,
    scopeId?: string,
): Promise<McpBudgetCap[]> {
    const params = new URLSearchParams({ scopeKind });
    if (scopeId) params.set("scopeId", scopeId);
    const payload = await request<unknown>(`/instance/mcp/budget-caps?${params}`);
    if (!Array.isArray(payload)) return [];
    return payload.map(normalizeCap).filter((cap): cap is McpBudgetCap => cap !== null);
}

export async function getMcpBudgetSnapshot(
    scopeKind: McpBudgetScopeKind,
    scopeId: string | undefined,
    serverName: string,
): Promise<McpBudgetSnapshot> {
    const params = new URLSearchParams({ scopeKind, serverName });
    if (scopeId) params.set("scopeId", scopeId);
    const payload = asObject(
        await request<unknown>(`/instance/mcp/budget-caps/snapshot?${params}`),
    );
    if (!payload || typeof payload.serverName !== "string" || !Array.isArray(payload.layers)) {
        throw new Error("Invalid MCP budget snapshot response");
    }
    return payload as unknown as McpBudgetSnapshot;
}

export async function putMcpBudgetCap(input: McpBudgetCapInput): Promise<McpBudgetCap> {
    const payload = await request<unknown>("/instance/mcp/budget-caps", {
        method: "PUT",
        body: JSON.stringify({ ...input, ...(input.scopeKind === "instance" ? {} : {}) }),
    });
    const cap = normalizeCap(payload);
    if (cap === null) {
        throw new Error("Invalid MCP budget cap response");
    }
    return cap;
}

/** The instance hard bounds have no HTTP face yet; keep the type ready for the read adapter. */
export interface McpBudgetInstanceHardBounds {
    serverName: string;
    period: "day" | "month";
    maxCalls: number | null;
    maxBytes: number | null;
}
