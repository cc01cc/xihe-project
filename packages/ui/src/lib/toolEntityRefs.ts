import { entityRoute, type EntityKind, type EntityRef } from "./entityRoutes";

const MAX_TOOL_ENTITY_REFS = 20;
const MAX_TOOL_ENTITY_LABEL = 200;
const ENTITY_ID_RE = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;
const CREDENTIAL_SHAPE_RE =
    /^(?:bearer\s+|sk-[A-Za-z0-9_-]{8,}|gh[pousr]_[A-Za-z0-9]{8,}|xox[baprs]-[A-Za-z0-9-]{8,}|AKIA[A-Z0-9]{12,})/i;

const TOOL_ENTITY_KIND_ORDER = ["task", "decision", "calendar", "session", "run"] as const;
type ToolEntityKind = (typeof TOOL_ENTITY_KIND_ORDER)[number];

/** Raw, untrusted tool-result ref. Every field is narrowed at this seam. */
export interface WireToolEntityRef {
    kind?: string | null;
    id?: string | null;
    workspaceId?: string | null;
    label?: string | null;
}

/** Defensive UI copy of the wire ref. Unknown kinds remain for plain-text fallback. */
export interface ToolCallEntityRef {
    kind: string;
    id: string;
    workspaceId?: string;
    label?: string;
}

export interface ToolCallEntityRefView {
    key: string;
    kind: string;
    label: string;
    refValue: EntityRef | null;
}

function record(value: unknown): Record<string, unknown> | null {
    return typeof value === "object" && value !== null && !Array.isArray(value)
        ? (value as Record<string, unknown>)
        : null;
}

function text(value: unknown): string | null {
    return typeof value === "string" && value.trim() ? value.trim() : null;
}

function identifier(value: unknown): string | null {
    const candidate = text(value);
    return candidate && ENTITY_ID_RE.test(candidate) ? candidate : null;
}

function hasControlCharacter(value: string): boolean {
    for (const character of value) {
        const code = character.codePointAt(0) ?? 0;
        if (code <= 0x1f || code === 0x7f) return true;
    }
    return false;
}

function safeLabel(value: unknown, kind: string, id: string): string {
    const candidate = text(value);
    if (
        !candidate ||
        candidate.length > MAX_TOOL_ENTITY_LABEL ||
        hasControlCharacter(candidate) ||
        candidate.startsWith("/") ||
        candidate.startsWith("\\") ||
        /^[A-Za-z]:[\\/]/.test(candidate) ||
        /^[a-z][a-z0-9+.-]*:/i.test(candidate) ||
        candidate.includes("://") ||
        CREDENTIAL_SHAPE_RE.test(candidate)
    ) {
        return `${kind}:${id}`;
    }
    return candidate;
}

function knownKind(value: string): value is ToolEntityKind {
    return (TOOL_ENTITY_KIND_ORDER as readonly string[]).includes(value);
}

function kindRank(kind: string): number {
    const index = (TOOL_ENTITY_KIND_ORDER as readonly string[]).indexOf(kind);
    return index === -1 ? TOOL_ENTITY_KIND_ORDER.length : index;
}

/**
 * Normalize one untrusted array. Unknown kinds are kept as plain text, while
 * malformed ids/optional fields never make the surrounding tool result fail.
 */
export function normalizeToolEntityRefs(value: unknown): ToolCallEntityRef[] {
    if (!Array.isArray(value)) return [];

    const refs: Array<ToolCallEntityRef & { order: number }> = [];
    const seen = new Set<string>();
    for (const item of value) {
        const raw = record(item);
        const kind = text(raw?.kind)?.toLowerCase();
        const id = identifier(raw?.id);
        if (!kind || !id) continue;

        const workspaceId = identifier(raw?.workspaceId) ?? undefined;
        const key = `${kind}\u0000${id}\u0000${workspaceId ?? ""}`;
        if (seen.has(key)) continue;
        seen.add(key);

        const label = safeLabel(raw?.label, kind, id);
        refs.push({
            kind,
            id,
            ...(workspaceId ? { workspaceId } : {}),
            ...(label !== `${kind}:${id}` ? { label } : {}),
            order: refs.length,
        });
        if (refs.length >= MAX_TOOL_ENTITY_REFS) break;
    }

    refs.sort((a, b) => kindRank(a.kind) - kindRank(b.kind) || a.order - b.order);
    return refs.map(({ order: _order, ...ref }) => ref);
}

function entityRefsFromResult(result: unknown): unknown {
    if (typeof result === "string") {
        if (!result.trim()) return undefined;
        try {
            return record(JSON.parse(result))?.entityRefs;
        } catch {
            return undefined;
        }
    }
    return record(result)?.entityRefs;
}

/**
 * Top-level live/history refs win. Older refreshed snapshots may only carry the
 * bounded JSON result text, so that is the single fallback.
 */
export function resolveToolCallEntityRefs(toolCall: {
    entityRefs?: unknown;
    result?: unknown;
}): ToolCallEntityRef[] {
    const direct = normalizeToolEntityRefs(toolCall.entityRefs);
    if (direct.length > 0) return direct;
    return normalizeToolEntityRefs(entityRefsFromResult(toolCall.result));
}

/**
 * Build the render model. A known kind only becomes a link when the shared
 * entity route is complete; everything else stays visible as plain text.
 */
export function toolCallEntityRefViews(
    toolCall: {
        entityRefs?: unknown;
        result?: unknown;
    },
    parentSessionId?: string | null,
): ToolCallEntityRefView[] {
    return resolveToolCallEntityRefs(toolCall).map((ref) => {
        const base = `${ref.kind}:${ref.id}`;
        const label = ref.label ?? base;
        if (!knownKind(ref.kind)) {
            return { key: base, kind: ref.kind, label, refValue: null };
        }

        const candidate: EntityRef = {
            kind: ref.kind as EntityKind,
            id: ref.id,
            workspaceId: ref.workspaceId ?? null,
            ...(ref.kind === "run" && parentSessionId ? { sessionId: parentSessionId } : {}),
        };
        return {
            key: `${kindRank(ref.kind)}:${base}:${ref.workspaceId ?? ""}`,
            kind: ref.kind,
            label,
            refValue: entityRoute(candidate) ? candidate : null,
        };
    });
}
