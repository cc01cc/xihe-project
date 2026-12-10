import type { AuditEntry } from "@/types";

/**
 * task-2229: derive the `tool_search → tool_load → tool_call` chain from the existing audit
 * read model.
 *
 * <p>CP currently exposes one `mcp_invocation` row per tool call and no dedicated search/load
 * event. The chain is therefore a *presentation* over what the row already records: the tool
 * name, the verdict/status, the error code and (when present) a schema fingerprint. Nothing is
 * inferred that the row does not carry: an unclassifiable row stays `unknown` instead of being
 * relabelled as a call.</p>
 */
export type ToolChainStepKind = "search" | "load" | "call" | "reject" | "unknown";

export interface ToolChainStep {
    id: string;
    kind: ToolChainStepKind;
    /** Tool or meta-tool name as recorded; empty when the row has no name. */
    name: string;
    /** Optional query recorded for a search step. */
    query: string;
    /** Optional schema fingerprint recorded for load/call steps. */
    fingerprint: string;
    /** Optional rejection reason from status / error code / decision. */
    reason: string;
    createdAt: string | null;
    /** `structured` = CP tool_bridge row; `derived` = legacy mcp_invocation inference. */
    provenance: "structured" | "derived";
}

const SEARCH_NAMES = new Set(["tool_search", "search_tools", "toolsearch"]);
const LOAD_NAMES = new Set(["tool_load", "load_tools", "load_tool", "select_tools"]);
const REJECTED_STATUSES = new Set([
    "rejected",
    "denied",
    "refused",
    "failed",
    "blocked",
    "error",
    "expired",
    "cancelled",
]);
const REJECTED_ERROR_CODES = new Set([
    "TOOL_CALL_DENIED",
    "POLICY_DENIED",
    "APPROVAL_REJECTED",
    "APPROVAL_EXPIRED",
    "SCHEMA_FINGERPRINT_MISMATCH",
    "TOOL_GRANT_OUT_OF_BOUNDS",
]);

function normalizedName(entry: AuditEntry): string {
    const summary = (entry.summary ?? "").trim();
    if (summary) return summary;
    const toolName = typeof entry.toolName === "string" ? entry.toolName.trim() : "";
    return toolName;
}

function baseName(name: string): string {
    const separator = name.indexOf("__");
    return (separator >= 0 ? name.slice(separator + 2) : name).toLowerCase();
}

function rejectionReason(entry: AuditEntry): string {
    const code = (entry.errorCode ?? "").trim();
    if (code) return code;
    const decision = (entry.decisionKind ?? "").trim();
    if (decision) return decision;
    if (entry.approved === false) return "approval_rejected";
    return "";
}

function isRejected(entry: AuditEntry): boolean {
    const status = (entry.status ?? "").trim().toLowerCase();
    if (REJECTED_STATUSES.has(status)) return true;
    const code = (entry.errorCode ?? "").trim();
    if (code && REJECTED_ERROR_CODES.has(code)) return true;
    return entry.approved === false;
}

/**
 * Classify one audit row. Search/load are recognized by their meta-tool names; a rejected row
 * of any kind becomes `reject`; a remaining `mcp_invocation` is a real call.
 */
export function classifyToolChainEntry(entry: AuditEntry): ToolChainStepKind {
    if (isRejected(entry)) return "reject";
    if (entry.type === "tool_bridge") {
        const name = baseName(normalizedName(entry));
        if (entry.decisionKind === "ok" && name === "tool_search") return "search";
        if (entry.decisionKind === "ok" && name === "tool_call") return "call";
        return "reject";
    }
    const name = baseName(normalizedName(entry));
    if (SEARCH_NAMES.has(name)) return "search";
    if (LOAD_NAMES.has(name)) return "load";
    if (entry.type === "mcp_invocation") return "call";
    return "unknown";
}

/** Build the ordered chain. Rows without a timestamp sort last but keep a stable id order. */
export function buildToolChain(entries: readonly AuditEntry[]): ToolChainStep[] {
    return entries
        .filter((entry) => entry.type === "mcp_invocation" || entry.type === "tool_bridge")
        .map((entry): ToolChainStep => {
            const name = normalizedName(entry);
            const kind = classifyToolChainEntry(entry);
            return {
                id: entry.id,
                kind,
                name,
                query:
                    entry.type === "tool_bridge"
                        ? entry.searchQueryHash?.trim() || ""
                        : typeof entry.searchQuery === "string"
                          ? entry.searchQuery.trim()
                          : "",
                fingerprint:
                    typeof entry.schemaFingerprint === "string"
                        ? entry.schemaFingerprint.trim()
                        : "",
                reason: kind === "reject" ? rejectionReason(entry) : "",
                createdAt: entry.createdAt ?? null,
                provenance: entry.type === "tool_bridge" ? "structured" : "derived",
            };
        })
        .sort((left, right) => {
            const l = left.createdAt ?? "";
            const r = right.createdAt ?? "";
            return l.localeCompare(r) || left.id.localeCompare(right.id);
        });
}

/** Step counts used by the panel header; one pass over the chain. */
export function countToolChainSteps(
    steps: readonly ToolChainStep[],
): Record<ToolChainStepKind, number> {
    const counts: Record<ToolChainStepKind, number> = {
        search: 0,
        load: 0,
        call: 0,
        reject: 0,
        unknown: 0,
    };
    for (const step of steps) counts[step.kind] += 1;
    return counts;
}
