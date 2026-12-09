/**
 * task-1861: the pure half of the Session configuration editor.
 *
 * The editor must not carry its own vocabulary of "which keys are editable" or "which
 * group a key belongs to". CP decides both:
 *
 * - `GET /sessions/{id}/config` already contains only `session_surface` keys;
 * - `GET /config/{domain}/meta?layer=instance` exposes `overridable` (false means the
 *   instance-only guardrail) and the declared `bounds` of each storage row.
 *
 * This module only maps those server facts into rows/groups/filters and converts the
 * editor's text back into the wire value. It never infers a limit, never maintains a
 * guardrail key list, and never decides that an unknown key is safe to write.
 */

/** One snapshot entry. Task-1859 added the fields the old generated schema does not carry yet. */
export interface SessionConfigValueView {
    v: string;
    desired?: string;
    src: string;
    clamped: boolean;
    clampedFrom?: string | null;
    clampedBy?: string | null;
    boundsRevision?: string | null;
    /** task-1877: the effective (intersected) bounds CP computed for this key. */
    bounds?: SessionConfigEffectiveBoundsView | null;
}

/** Effective bounds as CP computes them; `overridable=false` is an instance-only guardrail. */
export interface SessionConfigEffectiveBoundsView {
    min?: number | null;
    max?: number | null;
    /** CP omits the field when the axis is unbounded, so null is not a wire value. */
    enumValues?: string[];
    allowlist?: string[];
    pattern?: string | null;
    mode?: string;
    revision?: string;
    overridable?: boolean;
    instanceOnly?: boolean;
    sources?: string[];
}

/** The complete snapshot document as task-1859 emits it (the generated type is older). */
export interface SessionConfigSnapshotView {
    digest: string;
    capturedAt: string;
    inheritedFrom?: string | null;
    updatedBy?: string | null;
    boundsRevision?: string | null;
    /** task-1877: content hash over every key's effective-bound signature. */
    boundsSignature?: string | null;
    bounds?: Record<string, string>;
    effectiveBounds?: Record<string, SessionConfigEffectiveBoundsView>;
    values: Record<string, SessionConfigValueView>;
}

/** One declared bound, exactly as `GET /config/{domain}/meta` sends it. */
export interface SessionConfigDeclaredBound {
    key: string;
    leaf: string;
    min?: number | null;
    max?: number | null;
    unit?: string | null;
}

/** Subset of `ConfigKeyMeta` the editor consumes (source of truth stays the server). */
export interface SessionConfigKeyMeta {
    key: string;
    overridable: boolean;
    writable?: boolean;
    locked?: boolean;
    adminLocked?: boolean;
    reason?: string | null;
    bounds?: SessionConfigDeclaredBound[];
}

export type SessionConfigGroupId = "model" | "agent" | "other";

export type SessionConfigFilter = "all" | "modified" | "inherited" | "clamped";

export type SessionConfigValueKind = "boolean" | "number" | "json" | "string";

export interface SessionConfigRow {
    key: string;
    domain: string;
    leaf: string;
    group: SessionConfigGroupId;
    value: SessionConfigValueView;
    /** Server-declared: the Session may store its own desired value. */
    overridable: boolean;
    /** Guardrail explanation: present when CP says this row is not session-overridable. */
    guardrailReason: string | null;
    /** Declared bounds of this exact leaf, if any. Not an effective-bound inference. */
    declaredBound: SessionConfigDeclaredBound | null;
    /** task-1877: CP's intersected bounds; null when the snapshot predates the field. */
    effectiveBound: SessionConfigEffectiveBoundsView | null;
    kind: SessionConfigValueKind;
    enumValues: string[];
}

export interface SessionConfigEditorMeta {
    /** Fully qualified key -> meta row from the instance layer. */
    keys: Record<string, SessionConfigKeyMeta>;
}

/**
 * The Session config editor must not render every `session_surface` row. CP currently
 * declares several creation-time, approval, tool-parameter and job-only keys on that
 * surface, but the Run payload only projects the domains below. Rendering those rows
 * made the UI claim a write that no Run reads.
 */
const RUNTIME_SESSION_DOMAINS = new Set(["model-config", "agent-config"]);

const RUNTIME_MODEL_CONFIG_UNITS = new Set(["defaults", "models", "modelParams"]);

const RUNTIME_AGENT_CONFIG_KEYS = new Set([
    "budgetAccounting",
    "loopErrorRunEscalate",
    "loopErrorRunEscalateCeiling",
    "loopErrorRunWarn",
    "loopExemptTools",
    "loopRepeatEscalate",
    "loopRepeatEscalateCeiling",
    "loopRepeatRefuse",
    "loopRepeatWarn",
    "loopStaleResultEscalate",
    "loopStaleResultEscalateCeiling",
    "loopStaleResultWarn",
    "loopWindowSize",
    "loopWindowSizeCeiling",
    "providerAudit",
    "providerRequestFingerprintEnabled",
    "runMaxElapsedSeconds",
    "runMaxElapsedSecondsCeiling",
    "runMaxTokens",
    "runMaxTokensCeiling",
    "runMaxTurns",
    "runMaxTurnsCeiling",
    "useSupervisor",
]);

/**
 * A Session row is editable only when its value reaches the Agent through the frozen
 * Run config. Approval has its own Session owner (`sessions.approval_mode`), while
 * templates, participant defaults and model defaults are creation-time facts.
 */
export function isRuntimeSessionConfigKey(key: string): boolean {
    const dot = key.indexOf(".");
    if (dot <= 0) return false;
    const domain = key.slice(0, dot);
    if (!RUNTIME_SESSION_DOMAINS.has(domain)) return false;
    const leaf = key.slice(dot + 1);
    if (domain === "model-config") {
        return RUNTIME_MODEL_CONFIG_UNITS.has(leaf.split(".")[0] ?? "");
    }
    if (domain === "agent-config") {
        return RUNTIME_AGENT_CONFIG_KEYS.has(leaf);
    }
    return true;
}

export function runtimeSessionConfigValues(
    values: Record<string, SessionConfigValueView>,
): Record<string, SessionConfigValueView> {
    return Object.fromEntries(
        Object.entries(values).filter(([key]) => isRuntimeSessionConfigKey(key)),
    );
}

/**
 * Domains whose `GET /config/{domain}/meta` endpoint exists.
 *
 * Mirrors CP's `ConfigPolicy.UI_DOMAINS`. The snapshot only tells us which domains carry
 * `session_surface` keys; it does not tell us whether a domain has UI metadata. `mcp` is the
 * counter-example: `mcp.toolAllowlist` is session-surface, but `mcp` is not a UI domain, so
 * asking for its meta answers `400 INVALID_DOMAIN`.
 *
 * Keep this list fail-closed. A domain that is not listed here is never requested and its
 * keys stay read-only (`meta-unavailable`), which is the safe behaviour for an unknown domain.
 */
export const CONFIG_META_DOMAINS: ReadonlySet<string> = new Set(["model-config", "agent-config"]);

/**
 * Task-1861: the meta endpoints to fetch for a snapshot.
 *
 * Only domains that both appear in the snapshot and declare UI metadata are requested.
 * The result is sorted so the request list (and its tests) is deterministic.
 */
export function configMetaDomains(keys: readonly string[]): string[] {
    const domains = new Set<string>();
    for (const key of keys) {
        const domain = key.split(".")[0] ?? "";
        if (domain && CONFIG_META_DOMAINS.has(domain)) domains.add(domain);
    }
    return [...domains].sort();
}

/**
 * A meta request the caller is not allowed to read is expected for non-admins: the row stays
 * read-only instead of turning into a global editor error. Any other failure is surfaced.
 */
export function isConfigMetaUnreadable(cause: unknown): boolean {
    const status = (cause as { problem?: { status?: number } } | null)?.problem?.status;
    return status === 401 || status === 403;
}

const GROUP_ORDER: readonly SessionConfigGroupId[] = ["model", "agent", "other"];

/**
 * Grouping is a display concern only. It is deliberately prefix-based on the server key;
 * a key that CP newly adds still lands in `other` instead of disappearing.
 */
export function groupForConfigKey(key: string): SessionConfigGroupId {
    const domain = key.split(".")[0] ?? "";
    if (domain === "model-config") return "model";
    if (domain === "agent-config") return "agent";
    return "other";
}

export function groupSortIndex(group: SessionConfigGroupId): number {
    const index = GROUP_ORDER.indexOf(group);
    return index < 0 ? GROUP_ORDER.length : index;
}

/**
 * A snapshot value is text. Detect an obvious boolean/number so the editor offers the
 * matching control, but containers are edited as their JSON text (CP stores them as text).
 */
export function valueKindOf(value: string): SessionConfigValueKind {
    const trimmed = value.trim();
    if (trimmed === "true" || trimmed === "false") return "boolean";
    if (trimmed !== "" && !Number.isNaN(Number(trimmed)) && isFinite(Number(trimmed))) {
        return "number";
    }
    if (trimmed.startsWith("{") || trimmed.startsWith("[")) return "json";
    return "string";
}

/** A bound is for the exact leaf under this storage row; never borrow the parent's range. */
export function declaredBoundFor(
    metaKey: SessionConfigKeyMeta | undefined,
    leaf: string,
): SessionConfigDeclaredBound | null {
    return metaKey?.bounds?.find((bound) => bound.leaf === leaf) ?? null;
}

/**
 * CP protects guardrails twice: `session_surface` decides inclusion and
 * `session_overridable=false` decides whether a Session may carry a desired value.
 * The editor's read-only badge therefore comes from the meta row, not from a key regex.
 */
export function guardrailReasonFor(metaKey: SessionConfigKeyMeta | undefined): string | null {
    if (!metaKey) return "meta-unavailable";
    if (metaKey.overridable) return null;
    if (metaKey.reason) return metaKey.reason;
    if (metaKey.adminLocked) return "ADMIN_LOCKED";
    if (metaKey.locked) return "ENV_LOCKED";
    return "INSTANCE_ONLY";
}

/** Build rows from the server snapshot and the server meta. Unknown meta stays read-only. */
export function buildSessionConfigRows(
    values: Record<string, SessionConfigValueView>,
    meta: SessionConfigEditorMeta,
): SessionConfigRow[] {
    return Object.entries(runtimeSessionConfigValues(values))
        .map(([key, value]) => {
            const domain = key.split(".")[0] ?? "";
            const leaf = key.slice(domain.length + 1);
            const metaKey = meta.keys[key];
            const overridable = metaKey?.overridable === true;
            return {
                key,
                domain,
                leaf,
                group: groupForConfigKey(key),
                value,
                overridable,
                guardrailReason: overridable ? null : guardrailReasonFor(metaKey),
                declaredBound: declaredBoundFor(metaKey, leaf),
                effectiveBound: value.bounds ?? null,
                kind: valueKindOf(value.v),
                enumValues: [],
            } satisfies SessionConfigRow;
        })
        .sort((left, right) => {
            const byGroup = groupSortIndex(left.group) - groupSortIndex(right.group);
            return byGroup !== 0 ? byGroup : left.key.localeCompare(right.key);
        });
}

/**
 * Task-1877: the editor renders CP's effective bound, never the declaration range, when the
 * snapshot carries it. Empty string when neither side is bounded (the row is then unconstrained).
 */
export function effectiveRangeText(bound: SessionConfigEffectiveBoundsView | null): string {
    if (!bound) return "";
    const min = bound.min ?? null;
    const max = bound.max ?? null;
    const enumValues = bound.enumValues ?? [];
    if (min !== null && max !== null) return `${min}–${max}`;
    if (max !== null) return `≤ ${max}`;
    if (min !== null) return `≥ ${min}`;
    if (enumValues.length) return `∈ {${enumValues.join(", ")}}`;
    if (bound.allowlist?.length) return `∈ {${bound.allowlist.join(", ")}}`;
    if (bound.pattern) return `/${bound.pattern}/`;
    return "";
}

/** The bound's origin layers, as CP reported them (declaration + applicable layer scopes). */
export function effectiveSourcesText(bound: SessionConfigEffectiveBoundsView | null): string {
    if (!bound?.sources?.length) return "";
    return bound.sources.join(", ");
}

export function rowMatchesFilter(row: SessionConfigRow, filter: SessionConfigFilter): boolean {
    switch (filter) {
        case "modified":
            return row.value.src === "session";
        case "inherited":
            return row.value.src !== "session";
        case "clamped":
            return row.value.clamped === true;
        case "all":
        default:
            return true;
    }
}

export function filterRows(
    rows: readonly SessionConfigRow[],
    filter: SessionConfigFilter,
): SessionConfigRow[] {
    return rows.filter((row) => rowMatchesFilter(row, filter));
}

/** Only a valid JSON container may be sent as a container; otherwise keep the original text. */
export function wireValueFor(row: SessionConfigRow, draft: string): unknown {
    if (draft === "") return "";
    if (row.kind === "boolean") {
        const trimmed = draft.trim();
        if (trimmed === "true") return true;
        if (trimmed === "false") return false;
    }
    if (row.kind === "number") {
        const parsed = Number(draft);
        if (!Number.isNaN(parsed) && isFinite(parsed)) return parsed;
    }
    return draft;
}

/**
 * Task-1861: send only changed keys. Equality is the stored text, so a number typed as
 * `"500000"` against the existing `"500000"` is not a change and costs no write.
 */
export function changedDrafts(
    rows: readonly SessionConfigRow[],
    drafts: Readonly<Record<string, string>>,
): Record<string, string> {
    const changed: Record<string, string> = {};
    for (const row of rows) {
        if (!row.overridable) continue;
        const draft = drafts[row.key];
        if (draft === undefined) continue;
        if (draft === row.value.v) continue;
        changed[row.key] = draft;
    }
    return changed;
}

/** Human-facing range copy. Empty when the declaration has no bound on either side. */
export function declaredRangeText(bound: SessionConfigDeclaredBound | null): string {
    if (!bound) return "";
    const min = bound.min ?? null;
    const max = bound.max ?? null;
    if (min === null && max === null) return "";
    const unit = typeof bound.unit === "string" && bound.unit.trim() ? ` ${bound.unit.trim()}` : "";
    if (min !== null && max !== null) return `${min}–${max}${unit}`;
    if (max !== null) return `≤ ${max}${unit}`;
    return `≥ ${min}${unit}`;
}

/**
 * A snapshot can carry a desired value that differs from the effective value because the
 * effective bounds narrowed it. The editor shows `desired` when it is meaningful.
 */
export function desiredForDisplay(value: SessionConfigValueView): string {
    return value.desired ?? value.v;
}

/** Stable test id for one row's draft control. */
export function draftTestId(key: string): string {
    return `session-config-editor-draft-${key}`;
}

/** Stable test id for one row's reset-to-inherited control. */
export function resetTestId(key: string): string {
    return `session-config-editor-reset-${key}`;
}

export function rowTestId(key: string): string {
    return `session-config-editor-row-${key}`;
}

export function rowFieldTestId(key: string, field: string): string {
    return `session-config-editor-${field}-${key}`;
}

/**
 * Task-1861: CP answers a stale digest with 409 SESSION_CONFIG_CONFLICT. Keep the
 * branch explicit so the editor can preserve the user's draft and offer a re-read,
 * instead of treating the conflict as a generic save failure.
 */
export function isSessionConfigConflict(cause: unknown): boolean {
    const problem = (cause as { problem?: { code?: string; status?: number } } | null)?.problem;
    return problem?.status === 409 || problem?.code === "SESSION_CONFIG_CONFLICT";
}

/** Stable problem code for row-level/range copy, or "" when the cause is not a Problem. */
export function sessionConfigProblemCode(cause: unknown): string {
    const problem = (cause as { problem?: { code?: string } } | null)?.problem;
    return typeof problem?.code === "string" ? problem.code : "";
}
