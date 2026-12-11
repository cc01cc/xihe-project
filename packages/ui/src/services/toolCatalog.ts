/**
 * task-2229: one display model for the tool catalog.
 *
 * <p>CP is the owner of the catalog. These helpers only *read* the optional metadata published
 * under `_meta["xihe/catalog"]` (`namespace` / `loading` / `alwaysLoad` / `risk` /
 * bilingual `displayName` and `description`) and never invent a second catalog. When a field is
 * absent, the UI degrades to the issued tool id instead of guessing.</p>
 *
 * <p>`namespace` is the MCP-style prefix (`server__tool`, see `ToolNameRewriter`), so it can be
 * derived from the id without inventing grouping. A declared `namespace` always wins.</p>
 */
export type ToolLoadPolicy = "eager" | "deferred" | "alwaysLoad";

export type ToolRiskLevel = "low" | "medium" | "high" | "critical";

export interface ToolCatalogMetadata {
    namespace?: string;
    /** CP `loading`: `eager` or `deferred`. */
    loading?: string;
    alwaysLoad?: boolean;
    /** CP `risk`: low / medium / high / critical. */
    risk?: string;
    displayNameI18n?: { en?: string; zh?: string };
    descriptionI18n?: { en?: string; zh?: string };
}

export interface ToolCatalogEntry extends ToolCatalogMetadata {
    id: string;
    displayName: string;
    description: string;
    source?: string;
}

/**
 * task-2283: i18n keys for the built-in tools whose catalog page has human copy. This is the
 * existing descriptor-name table, moved here so approval surfaces can reuse it instead of
 * keeping a second tool-name list.
 */
export const BUILTIN_TOOL_NAME_KEYS: Readonly<Record<string, string>> = {
    read_file: "resources.toolDescriptors.tools.read_file.name",
    write_file: "resources.toolDescriptors.tools.write_file.name",
    execute_command: "resources.toolDescriptors.tools.execute_command.name",
    start_background_process: "resources.toolDescriptors.tools.start_background_process.name",
    web_fetch: "resources.toolDescriptors.tools.web_fetch.name",
    browser_navigate: "resources.toolDescriptors.tools.browser_navigate.name",
    browser_snapshot: "resources.toolDescriptors.tools.browser_snapshot.name",
    browser_click: "resources.toolDescriptors.tools.browser_click.name",
    browser_take_screenshot: "resources.toolDescriptors.tools.browser_take_screenshot.name",
    read_command_output: "resources.toolDescriptors.tools.read_command_output.name",
    terminal_start: "resources.toolDescriptors.tools.terminal_start.name",
    terminal_write: "resources.toolDescriptors.tools.terminal_write.name",
    terminal_read: "resources.toolDescriptors.tools.terminal_read.name",
    terminal_resize: "resources.toolDescriptors.tools.terminal_resize.name",
    terminal_close: "resources.toolDescriptors.tools.terminal_close.name",
    terminal_wait: "resources.toolDescriptors.tools.terminal_wait.name",
};

export function builtinToolNameKey(toolId: string): string | undefined {
    return BUILTIN_TOOL_NAME_KEYS[toolId];
}

/** The CP catalog envelope: `_meta["xihe/catalog"]` on every `tools/list` entry. */
export const CP_CATALOG_META_NAMESPACE = "xihe/catalog";

function i18nMap(value: unknown): { en?: string; zh?: string } | undefined {
    if (typeof value !== "object" || value === null) return undefined;
    const source = value as Record<string, unknown>;
    const en = typeof source.en === "string" ? source.en : undefined;
    const zh = typeof source.zh === "string" ? source.zh : undefined;
    if (en === undefined && zh === undefined) return undefined;
    return { en, zh };
}

/**
 * Read the CP catalog metadata from one MCP `tools/list` entry. A malformed or absent envelope
 * yields `{}` so the caller falls back to the plain tool name instead of throwing.
 */
export function parseCatalogMetadata(raw: unknown): ToolCatalogMetadata {
    if (typeof raw !== "object" || raw === null) return {};
    const outer = (raw as Record<string, unknown>)._meta;
    if (typeof outer !== "object" || outer === null) return {};
    const catalog = (outer as Record<string, unknown>)[CP_CATALOG_META_NAMESPACE];
    if (typeof catalog !== "object" || catalog === null) return {};

    const source = catalog as Record<string, unknown>;
    const result: ToolCatalogMetadata = {};
    if (typeof source.namespace === "string" && source.namespace.trim()) {
        result.namespace = source.namespace.trim();
    }
    if (typeof source.loading === "string" && source.loading.trim()) {
        result.loading = source.loading.trim();
    }
    if (typeof source.alwaysLoad === "boolean") result.alwaysLoad = source.alwaysLoad;
    if (typeof source.risk === "string" && source.risk.trim()) result.risk = source.risk.trim();
    const displayName = i18nMap(source.displayName);
    if (displayName) result.displayNameI18n = displayName;
    const description = i18nMap(source.description);
    if (description) result.descriptionI18n = description;
    return result;
}

export interface ToolNamespaceGroup<T extends ToolCatalogEntry> {
    namespace: string;
    tools: T[];
}

const NAMESPACE_SEPARATOR = "__";

/**
 * Resolve the catalog namespace: a declared one wins, otherwise the MCP prefix of the issued
 * name. A tool without a prefix belongs to the implicit `builtin` namespace.
 */
export function toolNamespace(tool: Pick<ToolCatalogEntry, "id" | "namespace">): string {
    const declared = typeof tool.namespace === "string" ? tool.namespace.trim() : "";
    if (declared) return declared;
    const separator = tool.id.indexOf(NAMESPACE_SEPARATOR);
    if (separator > 0) return tool.id.slice(0, separator);
    return "builtin";
}

/**
 * Derive the context policy. `alwaysLoad` beats `deferred` beats the explicit `eager` flag;
 * without metadata every tool is eager, which is exactly today's behavior.
 */
export function toolLoadPolicy(tool: ToolCatalogMetadata): ToolLoadPolicy {
    if (tool.alwaysLoad) return "alwaysLoad";
    if (tool.loading === "deferred") return "deferred";
    return "eager";
}

/** Unknown or absent risk is rendered as `unknown`, never as `low`. */
export function toolRisk(tool: Pick<ToolCatalogMetadata, "risk">): ToolRiskLevel | "unknown" {
    const raw = typeof tool.risk === "string" ? tool.risk.trim().toLowerCase() : "";
    if (raw === "low" || raw === "medium" || raw === "high" || raw === "critical") return raw;
    return "unknown";
}

/**
 * Group tools by namespace, namespaces ordered alphabetically and tools ordered by id.
 * The result is stable for rendering and for tests.
 */
export function groupToolsByNamespace<T extends ToolCatalogEntry>(
    tools: readonly T[],
): ToolNamespaceGroup<T>[] {
    const groups = new Map<string, T[]>();
    for (const tool of tools) {
        const namespace = toolNamespace(tool);
        const bucket = groups.get(namespace);
        if (bucket) bucket.push(tool);
        else groups.set(namespace, [tool]);
    }
    return [...groups.entries()]
        .sort(([left], [right]) => left.localeCompare(right))
        .map(([namespace, entries]) => ({
            namespace,
            tools: [...entries].sort((left, right) => left.id.localeCompare(right.id)),
        }));
}

/**
 * Preferred localized display name. A declared Chinese name wins, then the descriptor's own
 * displayName, then the issued id. The catalog page maps known built-ins to i18n copy; this
 * helper is for MCP tools, whose metadata comes from the server.
 */
export function localizedToolName(tool: ToolCatalogEntry): string {
    const zh = typeof tool.displayNameI18n?.zh === "string" ? tool.displayNameI18n.zh.trim() : "";
    if (zh) return zh;
    const declared = tool.displayName.trim();
    return declared || tool.id;
}

/** Same fallback order as {@link localizedToolName}, for the description line. */
export function localizedToolDescription(tool: ToolCatalogEntry): string {
    const zh = typeof tool.descriptionI18n?.zh === "string" ? tool.descriptionI18n.zh.trim() : "";
    if (zh) return zh;
    return tool.description.trim();
}
