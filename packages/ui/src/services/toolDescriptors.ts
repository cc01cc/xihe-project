import { request, workspaceHeaders } from "../composables/api";

/**
 * task-1857 / D-2003: typed client for the schema-driven tool descriptor surface.
 *
 * <p>Instance, workspace, and session all read the same `ToolDescriptorView`; the layer only
 * changes the scope used to compute effective values and which write path is legal. The browser
 * never invents parameter names: `parameterSchema` is the source of truth.</p>
 */
/** Tool settings have their own three-layer axis; the resource layer enum has no `session`. */
export type ToolLayer = "instance" | "workspace" | "session";

export interface ToolBound {
    min?: number | null;
    max?: number | null;
    allowed?: string[];
    workspaceConfigurable?: boolean;
    sessionConfigurable?: boolean;
    unit?: string | null;
}

export interface ToolEffectiveValue {
    toolId: string;
    parameter: string;
    value: unknown;
    sourceLayer: ToolLayer;
    valueSource: "instanceValue" | "instanceDefault" | "workspaceDefault" | "sessionValue";
}

export interface ToolLayerState {
    layer: ToolLayer;
    values: Record<string, unknown>;
    bounds: Record<string, ToolBound>;
    revision: number;
}

export interface ToolParameterSchema {
    type?: string;
    properties?: Record<string, ToolParameterProperty>;
    [key: string]: unknown;
}

export interface ToolParameterProperty {
    /** Stable parameter key from `parameterSchema.properties` (not the display title). */
    name?: string;
    type?: string;
    title?: string;
    description?: string;
    minimum?: number;
    maximum?: number;
    enum?: string[];
    "x-unit"?: string;
    "x-workspace-configurable"?: boolean;
    "x-session-configurable"?: boolean;
    [key: string]: unknown;
}

export interface ToolDescriptorView {
    id: string;
    displayName: string;
    description: string;
    /**
     * task-2229: optional catalog metadata mirrored from CP `_meta["xihe/catalog"]`. Names match
     * the CP keys exactly (`loading` / `risk`, bilingual maps); absent fields are never inferred
     * as "low" or "eager".
     */
    namespace?: string;
    loading?: string;
    alwaysLoad?: boolean;
    risk?: string;
    /** CP `_meta["xihe/catalog"].displayName` mirror; optional on older rows. */
    displayNameI18n?: { en?: string; zh?: string };
    /** CP `_meta["xihe/catalog"].description` mirror; optional on older rows. */
    descriptionI18n?: { en?: string; zh?: string };
    source: "RUNTIME" | "MCP";
    parameterSchema: ToolParameterSchema;
    instanceDefaults: Record<string, unknown>;
    hardBounds: Record<string, ToolBound>;
    configurableLevels: ToolLayer[];
    capabilityAtom: string;
    enabled: boolean;
    revision: number;
    layers: ToolLayerState[];
    effectiveValues: Record<string, ToolEffectiveValue>;
}

export interface ToolWriteRequest {
    values?: Record<string, unknown>;
    bounds?: Record<string, ToolBound>;
}

export interface ToolScope {
    /** CP workspace UUID; omitted at instance scope. */
    workspaceId?: string | null;
    /** CP session UUID; when present the effective values include the session layer. */
    sessionId?: string | null;
}

function scopeQuery(scope: ToolScope): string {
    const params = new URLSearchParams();
    if (scope.workspaceId) params.set("workspaceId", scope.workspaceId);
    if (scope.sessionId) params.set("sessionId", scope.sessionId);
    const query = params.toString();
    return query ? `?${query}` : "";
}

/** Read the descriptor census at instance scope, optionally with workspace/session overlays. */
export function listToolDescriptors(scope: ToolScope = {}): Promise<ToolDescriptorView[]> {
    return request(`/instance/tools${scopeQuery(scope)}`);
}

/** Same view from the workspace write surface; CP enforces membership/owner authority. */
export function listWorkspaceToolDescriptors(
    workspaceId: string,
    sessionId?: string | null,
): Promise<ToolDescriptorView[]> {
    return request(
        `/workspaces/${encodeURIComponent(workspaceId)}/tools${scopeQuery({ sessionId })}`,
        { headers: workspaceHeaders(workspaceId) },
    );
}

/** Same view from the session surface; the session must belong to the current workspace. */
export function listSessionToolDescriptors(
    sessionId: string,
    workspaceId?: string | null,
): Promise<ToolDescriptorView[]> {
    return request(`/sessions/${encodeURIComponent(sessionId)}/tools`, {
        headers: workspaceId ? workspaceHeaders(workspaceId) : undefined,
    });
}

export function putInstanceTool(
    toolId: string,
    body: ToolWriteRequest,
): Promise<ToolDescriptorView> {
    return request(`/instance/tools/${encodeURIComponent(toolId)}`, {
        method: "PUT",
        body: JSON.stringify(body),
    });
}

export function putWorkspaceTool(
    workspaceId: string,
    toolId: string,
    body: ToolWriteRequest,
): Promise<ToolDescriptorView> {
    return request(
        `/workspaces/${encodeURIComponent(workspaceId)}/tools/${encodeURIComponent(toolId)}`,
        {
            method: "PUT",
            headers: workspaceHeaders(workspaceId),
            body: JSON.stringify(body),
        },
    );
}

export function putSessionTool(
    sessionId: string,
    toolId: string,
    requestOptions: { body: ToolWriteRequest; workspaceId?: string | null },
): Promise<ToolDescriptorView> {
    return request(
        `/sessions/${encodeURIComponent(sessionId)}/tools/${encodeURIComponent(toolId)}`,
        {
            method: "PUT",
            headers: requestOptions.workspaceId
                ? workspaceHeaders(requestOptions.workspaceId)
                : undefined,
            body: JSON.stringify(requestOptions.body),
        },
    );
}

/**
 * Return the schema property list in a stable order. The page renders only keys declared by the
 * descriptor; call invariants (`path`, `command`, ...) never appear because CP does not put them
 * in the configurable schema.
 */
export function parameterProperties(descriptor: ToolDescriptorView): ToolParameterProperty[] {
    const properties = descriptor.parameterSchema?.properties ?? {};
    const parameters: ToolParameterProperty[] = [];
    for (const [key, value] of Object.entries(properties).sort(([left], [right]) =>
        left.localeCompare(right),
    )) {
        parameters.push({ ...value, name: key });
    }
    return parameters;
}

/** Human-readable value label for the source layer shown beside each effective value. */
export function formatEffectiveValue(value: ToolEffectiveValue): string {
    if (value.value === null || value.value === undefined) return "—";
    if (typeof value.value === "string") return value.value;
    if (typeof value.value === "number" || typeof value.value === "boolean") {
        return String(value.value);
    }
    return JSON.stringify(value.value);
}
