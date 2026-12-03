import {
    focusIdFor,
    parseFocusTarget,
    type EntityKind,
    type EntityRef,
    type FocusTarget,
} from "./entityRoutes";

/**
 * Read-only entity projection consumed by `EntityPeek`. This is deliberately a
 * data-only shape: the CP stays the source of truth, while the component never
 * invents a second status model. `calendar` keeps its dedicated adapter; this
 * projection serves task / decision / session / announcement callers.
 */
export interface EntityPeekProjection {
    kind: EntityKind;
    id: string;
    workspaceId?: string | null;
    title: string;
    subtitle?: string | null;
    status?: string | null;
    statusLabel?: string | null;
    summary?: string | null;
    timeLabel?: string | null;
    participants?: string[];
    refs?: EntityRef[];
    masked?: boolean;
}

export const ENTITY_PEEK_KIND_ORDER: readonly EntityKind[] = [
    "task",
    "decision",
    "session",
    "calendar",
    "announcement",
];

export function entityPeekProjection(
    ref: EntityRef,
    projection: EntityPeekProjection | null,
): EntityPeekProjection | null {
    if (!projection) return null;
    if (!entityPeekSupports(projection.kind)) return null;
    if (projection.kind !== ref.kind || projection.id !== ref.id) return null;
    return projection;
}

export function entityPeekSupports(kind: string): kind is EntityKind {
    return (ENTITY_PEEK_KIND_ORDER as readonly string[]).includes(kind);
}

export function entityPeekFallback(ref: EntityRef): EntityPeekProjection {
    return {
        kind: ref.kind,
        id: ref.id,
        workspaceId: ref.workspaceId ?? null,
        title: `${ref.kind}:${ref.id}`,
        subtitle: null,
        status: null,
        summary: null,
        timeLabel: null,
        participants: [],
        refs: [],
    };
}

export function focusTargetForQuery(
    query: Record<string, unknown>,
    kind: EntityKind,
): string | null {
    return focusIdFor(parseFocusTarget(query), kind);
}

export interface FocusQueryState {
    key: string;
    kind: EntityKind;
    id: string;
}

/** Stable key for applying a focus target once, even across reactive reloads. */
export function focusQueryState(
    target: FocusTarget | null,
    kind: EntityKind,
): FocusQueryState | null {
    const id = focusIdFor(target, kind);
    if (!id) return null;
    return { key: `${kind}:${id}`, kind, id };
}
