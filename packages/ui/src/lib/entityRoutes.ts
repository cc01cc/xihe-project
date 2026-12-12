/**
 * EntityRef is the single cross-page identity shape. The CP returns data only
 * (`kind`, `id`, `workspaceId`); every URL and focus query is derived here.
 */
export type EntityKind = "task" | "decision" | "calendar" | "announcement" | "session" | "run";

export interface EntityRef {
    kind: EntityKind;
    id: string;
    workspaceId?: string | null;
    /** Parent session for a run. Runs are not addressable without their session page. */
    sessionId?: string | null;
}

/** CP wire shape: `type` is the backend spelling of `kind`. Normalize at one seam. */
export interface WireEntityRef {
    type: string;
    id: string;
    workspaceId?: string | null;
    sessionId?: string | null;
}

export function wireEntityRef(value: WireEntityRef): EntityRef | null {
    if (!isEntityKind(value.type) || !value.id.trim()) return null;
    return {
        kind: value.type,
        id: value.id.trim(),
        workspaceId: value.workspaceId ?? null,
        ...(value.sessionId ? { sessionId: value.sessionId } : {}),
    };
}

const KNOWN_KINDS: readonly EntityKind[] = [
    "task",
    "decision",
    "calendar",
    "announcement",
    "session",
    "run",
];

function isEntityKind(value: string): value is EntityKind {
    return (KNOWN_KINDS as readonly string[]).includes(value);
}

function clean(value: string | null | undefined): string | null {
    const trimmed = value?.trim();
    return trimmed && trimmed.length > 0 ? trimmed : null;
}

function workspaceRoute(workspaceId: string, page: string): string {
    return `/workbench/${encodeURIComponent(workspaceId)}/${page}`;
}

function focusRoute(base: string, kind: EntityKind, id: string): string {
    return `${base}?focus=${kind}:${encodeURIComponent(id)}`;
}

/**
 * Canonical UI route for one entity. Returns null when the entity cannot be
 * addressed yet (no workspace, unknown kind, or empty id), so callers never
 * render a dead link.
 */
export function entityRoute(ref: EntityRef): string | null {
    const id = clean(ref.id);
    if (!id || !isEntityKind(ref.kind)) return null;
    const workspaceId = clean(ref.workspaceId ?? undefined);

    switch (ref.kind) {
        case "task":
            return workspaceId
                ? `${workspaceRoute(workspaceId, "tasks")}?focus=task:${encodeURIComponent(id)}`
                : null;
        case "decision":
            return workspaceId
                ? `${workspaceRoute(workspaceId, "decisions")}?focus=decision:${encodeURIComponent(id)}`
                : null;
        case "calendar": {
            const base = "/calendar";
            const query = new URLSearchParams();
            if (workspaceId) query.set("workspaceId", workspaceId);
            query.set("focus", `calendar:${id}`);
            return `${base}?${query.toString()}`;
        }
        case "announcement": {
            const query = new URLSearchParams();
            query.set("section", "announcements");
            query.set("focus", `announcement:${id}`);
            return `/notifications?${query.toString()}`;
        }
        case "session": {
            const base = workspaceId
                ? workspaceRoute(workspaceId, `session/${encodeURIComponent(id)}`)
                : `/chat/${encodeURIComponent(id)}`;
            return focusRoute(base, "session", id);
        }
        case "run": {
            const sessionId = clean(ref.sessionId);
            if (!sessionId) return null;
            const base = workspaceId
                ? workspaceRoute(workspaceId, `session/${encodeURIComponent(sessionId)}`)
                : `/chat/${encodeURIComponent(sessionId)}`;
            return focusRoute(base, "run", id);
        }
    }
}

export interface FocusTarget {
    kind: EntityKind;
    id: string;
}

/**
 * Parse the shared `?focus=<kind>:<id>` contract. The dedicated `taskId` /
 * `decisionId` / `announcementId` parameters are accepted once at this single entry point
 * so pages never each invent their own parser.
 */
export function parseFocusTarget(query: Record<string, unknown>): FocusTarget | null {
    const raw = query.focus;
    if (typeof raw === "string") {
        const separator = raw.indexOf(":");
        if (separator > 0) {
            const kind = raw.slice(0, separator);
            const id = raw.slice(separator + 1);
            if (isEntityKind(kind) && id.trim().length > 0) {
                return { kind, id: id.trim() };
            }
        }
    }

    const legacy: Array<[EntityKind, unknown]> = [
        ["task", query.taskId],
        ["decision", query.decisionId],
        ["announcement", query.announcementId],
    ];
    for (const [kind, value] of legacy) {
        if (typeof value === "string" && value.trim().length > 0) {
            return { kind, id: value.trim() };
        }
    }
    return null;
}

/** True when the parsed focus addresses this page's kind. */
export function focusIdFor(target: FocusTarget | null, kind: EntityKind): string | null {
    return target?.kind === kind ? target.id : null;
}
