import { shortId } from "@/lib/shortId";
import { toolLoadPolicy, toolNamespace, toolRisk } from "@/services/toolCatalog";
import type { components } from "@/types/generated/openapi";

/** 会话授权视图（CP `SessionGrantView` 的生成类型别名）。 */
export type SessionGrantView = components["schemas"]["SessionGrantView"];
export type GrantField = "mcpServers" | "toolNames" | "skillIds" | "credentialIds";
export type GrantMode = "inherit" | "none" | "custom";

export interface GrantDraftEntry {
    mode: GrantMode;
    selected: string[];
}

export type GrantDraft = Record<GrantField, GrantDraftEntry>;

export interface GrantOption {
    id: string;
    label: string;
    detail: string;
    selectable: boolean;
}

export interface GrantSummaryRow {
    id: GrantField | "fileRoot";
    label: string;
    effective: string;
    source: string;
    narrowed: string;
    /** The upper-layer boundary this field is checked against. */
    boundary: string;
}

export interface McpToolRow {
    name: string;
    description: string;
    namespace?: string;
    loading?: string;
    alwaysLoad?: boolean;
    risk?: string;
}

export interface McpToolsEnvelope {
    result?: {
        tools?: Array<McpToolRow & { name?: unknown; description?: unknown }>;
    };
    error?: { message?: unknown };
}

export const GRANT_ERROR_KEYS: Record<string, string> = {
    TOOL_GRANT_OUT_OF_BOUNDS: "sessionSettings.grantErrorToolOutOfBounds",
    SKILL_GRANT_OUT_OF_BOUNDS: "sessionSettings.grantErrorSkillOutOfBounds",
    CREDENTIAL_GRANT_OUT_OF_BOUNDS: "sessionSettings.grantErrorCredentialOutOfBounds",
    AGENT_TEMPLATE_TOOL_BOUND_EXCEEDED: "sessionSettings.grantErrorTemplateToolBound",
    AGENT_TEMPLATE_SKILL_BOUND_EXCEEDED: "sessionSettings.grantErrorTemplateSkillBound",
    MODEL_NOT_ALLOWED_BY_PRINCIPAL: "sessionSettings.grantErrorModelNotAllowed",
    SESSION_GRANT_STALE: "sessionSettings.grantStale",
};

export const FIELD_LABEL_KEYS: Record<GrantField, string> = {
    mcpServers: "sessionSettings.grantMcpServers",
    toolNames: "sessionSettings.grantTools",
    skillIds: "sessionSettings.grantSkills",
    credentialIds: "sessionSettings.grantCredentials",
};

export const SOURCE_LABEL_KEYS: Record<string, string> = {
    session: "sessionSettings.grantSourceSession",
    workspace: "sessionSettings.grantSourceWorkspace",
    binding: "sessionSettings.grantSourceBinding",
    permission: "sessionSettings.grantSourcePermission",
    workspace_default: "sessionSettings.grantSourceWorkspaceDefault",
};

type Translate = (key: string, named?: Record<string, unknown>) => string;

/** 派生所需的只读输入：全部来自调用方，函数本身不持状态。 */
export interface GrantModel {
    view: SessionGrantView | null;
    toolCatalog: readonly McpToolRow[];
    skillNames: Record<string, string>;
    credentialLabels: Record<string, string>;
    t: Translate;
}

export function isSessionGrantView(value: unknown): value is SessionGrantView {
    if (typeof value !== "object" || value === null) return false;
    const candidate = value as Partial<SessionGrantView>;
    return (
        typeof candidate.revision === "number" &&
        Array.isArray(candidate.mcpServers) &&
        Array.isArray(candidate.skillIds) &&
        typeof candidate.sources === "object" &&
        candidate.sources !== null &&
        typeof candidate.available === "object" &&
        candidate.available !== null &&
        typeof candidate.fileRoot === "object" &&
        candidate.fileRoot !== null &&
        (candidate.toolMode === "none" || candidate.toolMode === "workspace")
    );
}

export function sourceFor(view: SessionGrantView | null, field: GrantField): string {
    return view?.sources[field] ?? "";
}

export function effectiveFor(view: SessionGrantView | null, field: GrantField): string[] {
    if (!view) return [];
    const value = view[field];
    return Array.isArray(value) ? [...value] : [];
}

export function modeFromView(view: SessionGrantView | null, field: GrantField): GrantMode {
    if (!view) return "inherit";
    if (sourceFor(view, field) !== "session") return "inherit";
    return effectiveFor(view, field).length === 0 ? "none" : "custom";
}

export function freshDraft(value: SessionGrantView): GrantDraft {
    const seed = (field: GrantField): GrantDraftEntry => ({
        mode:
            field === "toolNames"
                ? value.toolNames === null
                    ? "inherit"
                    : value.toolNames.length === 0
                      ? "none"
                      : "custom"
                : value.sources[field] === "session"
                  ? value[field]?.length
                      ? "custom"
                      : "none"
                  : "inherit",
        selected: Array.isArray(value[field]) ? [...value[field]] : [],
    });
    return {
        mcpServers: seed("mcpServers"),
        toolNames: seed("toolNames"),
        skillIds: seed("skillIds"),
        credentialIds: seed("credentialIds"),
    };
}

export function poolFor(
    view: SessionGrantView | null,
    toolCatalog: readonly McpToolRow[],
    field: GrantField,
): string[] {
    if (!view) return [];
    if (field === "mcpServers") return [...view.available.mcpServers];
    if (field === "skillIds") return [...view.available.skillIds];
    if (field === "credentialIds") return [...view.available.credentialIds];
    return toolCatalog.map((tool) => tool.name);
}

function knownIdsFor(
    view: SessionGrantView | null,
    toolCatalog: readonly McpToolRow[],
    field: GrantField,
): string[] {
    const values = new Set(poolFor(view, toolCatalog, field));
    for (const value of effectiveFor(view, field)) values.add(value);
    return [...values];
}

function isPoolMember(
    view: SessionGrantView | null,
    toolCatalog: readonly McpToolRow[],
    field: GrantField,
    id: string,
): boolean {
    if (field === "toolNames") return toolCatalog.some((tool) => tool.name === id);
    return poolFor(view, toolCatalog, field).includes(id);
}

function optionLabel(
    skillNames: Record<string, string>,
    credentialLabels: Record<string, string>,
    field: GrantField,
    id: string,
): string {
    if (field === "skillIds") return skillNames[id] ?? shortId(id);
    if (field === "credentialIds") return credentialLabels[id] ?? shortId(id);
    return id;
}

function optionDetail(model: GrantModel, field: GrantField, id: string): string {
    if (field === "toolNames") {
        const tool = model.toolCatalog.find((item) => item.name === id);
        if (!tool) return "";
        const namespace = toolNamespace({ id: tool.name, namespace: tool.namespace });
        const policy = toolLoadPolicy(tool);
        const loadLabel = model.t(
            policy === "deferred"
                ? "sessionSettings.grantToolLoadDeferred"
                : policy === "alwaysLoad"
                  ? "sessionSettings.grantToolLoadAlways"
                  : "sessionSettings.grantToolLoadEager",
        );
        const risk = model.t(`sessionSettings.grantToolRisk_${toolRisk(tool)}`);
        const detail = tool.description ? `${tool.description} · ` : "";
        return `${detail}${namespace} · ${loadLabel} · ${risk}`;
    }
    return id;
}

export function optionsFor(model: GrantModel, field: GrantField): GrantOption[] {
    return knownIdsFor(model.view, model.toolCatalog, field)
        .sort((left, right) =>
            optionLabel(model.skillNames, model.credentialLabels, field, left).localeCompare(
                optionLabel(model.skillNames, model.credentialLabels, field, right),
            ),
        )
        .map((id) => ({
            id,
            label: optionLabel(model.skillNames, model.credentialLabels, field, id),
            detail: optionDetail(model, field, id),
            selectable:
                isPoolMember(model.view, model.toolCatalog, field, id) ||
                (field === "toolNames" && effectiveFor(model.view, field).includes(id)),
        }));
}

export function sourceLabel(t: Translate, source: string): string {
    const key = SOURCE_LABEL_KEYS[source];
    return key ? t(key) : source || t("sessionSettings.grantSourceUnknown");
}

export function effectiveText(model: GrantModel, field: GrantField): string {
    const values = effectiveFor(model.view, field);
    if (values.length === 0) return model.t("sessionSettings.grantNone");
    return values
        .map((id) => optionLabel(model.skillNames, model.credentialLabels, field, id))
        .join(", ");
}

export function narrowedText(model: GrantModel, field: GrantField): string {
    const source = sourceFor(model.view, field);
    const effective = effectiveFor(model.view, field).length;
    const pool = poolFor(model.view, model.toolCatalog, field).length;
    if (field === "toolNames") {
        return source === "session"
            ? model.t("sessionSettings.grantToolsNarrowedBySession", { count: effective })
            : model.t("sessionSettings.grantToolsNotNarrowed");
    }
    if (source === "session") {
        if (effective === pool) {
            return model.t("sessionSettings.grantSessionSelectionNoFurtherNarrowing", {
                count: effective,
            });
        }
        return model.t("sessionSettings.grantSessionSelectionNarrowed", { effective, pool });
    }
    if (field === "skillIds" && source === "binding") {
        return model.t("sessionSettings.grantSkillsFromBinding", { count: effective });
    }
    if (field === "credentialIds" && source === "permission") {
        return model.t("sessionSettings.grantCredentialsFromPermission", { count: effective });
    }
    return model.t("sessionSettings.grantInheritedFromPool", { count: effective });
}
